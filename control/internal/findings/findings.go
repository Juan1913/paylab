// Package findings persiste los hallazgos de auditoria en un JSON con escritura atomica.
package findings

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"paylab/control/internal/fsx"
)

// Errores mapeados por la API.
var (
	ErrNotFound = errors.New("hallazgo no encontrado")
	ErrInvalid  = errors.New("hallazgo invalido")
	ErrFull     = errors.New("limite de hallazgos alcanzado")
)

const maxFindings = 2000

// Enumeraciones validas.
var (
	Severities = []string{"critical", "high", "medium", "low", "info"}
	Statuses   = []string{"open", "fixed", "verified"}
	toolRe     = regexp.MustCompile(`^[a-z0-9][a-z0-9_.\-]{0,31}$`)
	IDRe       = regexp.MustCompile(`^f_[0-9a-f]{16}$`)
)

// Finding es un hallazgo registrado por el usuario.
type Finding struct {
	ID         string     `json:"id"`
	Title      string     `json:"title"`
	Severity   string     `json:"severity"`
	Control    string     `json:"control"`
	Tool       string     `json:"tool"`
	Status     string     `json:"status"`
	Evidence   string     `json:"evidence"`
	CreatedAt  time.Time  `json:"created_at"`
	UpdatedAt  time.Time  `json:"updated_at"`
	FixedAt    *time.Time `json:"fixed_at"`
	VerifiedAt *time.Time `json:"verified_at"`
}

// Input es el cuerpo de POST; Patch el de PATCH (punteros = campo opcional).
type Input struct {
	Title    string `json:"title"`
	Severity string `json:"severity"`
	Control  string `json:"control"`
	Tool     string `json:"tool"`
	Status   string `json:"status"`
	Evidence string `json:"evidence"`
}

// Patch es una actualizacion parcial.
type Patch struct {
	Title    *string `json:"title"`
	Severity *string `json:"severity"`
	Control  *string `json:"control"`
	Tool     *string `json:"tool"`
	Status   *string `json:"status"`
	Evidence *string `json:"evidence"`
}

// Store es el almacen persistente.
type Store struct {
	mu   sync.Mutex
	path string
	list []Finding
	now  func() time.Time
}

// Open carga (o crea vacio) el almacen en path.
func Open(path string) (*Store, error) {
	s := &Store{path: path, list: []Finding{}, now: func() time.Time { return time.Now().UTC() }}
	b, err := os.ReadFile(path)
	switch {
	case err == nil:
		if err := json.Unmarshal(b, &s.list); err != nil {
			return nil, fmt.Errorf("%s corrupto: %v", path, err)
		}
	case os.IsNotExist(err):
	default:
		return nil, err
	}
	return s, nil
}

func in(v string, set []string) bool {
	for _, s := range set {
		if s == v {
			return true
		}
	}
	return false
}

func text(field, v string, max int, required bool) error {
	if required && strings.TrimSpace(v) == "" {
		return fmt.Errorf("%w: %s es obligatorio", ErrInvalid, field)
	}
	if len(v) > max || !utf8.ValidString(v) || strings.ContainsRune(v, 0) {
		return fmt.Errorf("%w: %s excede %d bytes o tiene caracteres no validos", ErrInvalid, field, max)
	}
	return nil
}

func validate(f *Finding) error {
	if err := text("title", f.Title, 200, true); err != nil {
		return err
	}
	if !in(f.Severity, Severities) {
		return fmt.Errorf("%w: severity debe ser %s", ErrInvalid, strings.Join(Severities, "|"))
	}
	if !in(f.Status, Statuses) {
		return fmt.Errorf("%w: status debe ser %s", ErrInvalid, strings.Join(Statuses, "|"))
	}
	if !toolRe.MatchString(f.Tool) {
		return fmt.Errorf("%w: tool debe cumplir %s", ErrInvalid, toolRe)
	}
	if err := text("control", f.Control, 120, false); err != nil {
		return err
	}
	return text("evidence", f.Evidence, 10000, false)
}

func (s *Store) save() error {
	b, err := json.MarshalIndent(s.list, "", "  ")
	if err != nil {
		return err
	}
	return fsx.WriteAtomic(s.path, b, 0o600)
}

func stamp(f *Finding, now time.Time) {
	switch f.Status {
	case "open":
		f.FixedAt, f.VerifiedAt = nil, nil
	case "fixed":
		if f.FixedAt == nil {
			t := now
			f.FixedAt = &t
		}
		f.VerifiedAt = nil
	case "verified":
		if f.FixedAt == nil {
			t := now
			f.FixedAt = &t
		}
		if f.VerifiedAt == nil {
			t := now
			f.VerifiedAt = &t
		}
	}
}

// Create valida y guarda un hallazgo nuevo.
func (s *Store) Create(in Input) (Finding, error) {
	if in.Status == "" {
		in.Status = "open"
	}
	if in.Tool == "" {
		in.Tool = "manual"
	}
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	now := s.now()
	f := Finding{ID: "f_" + hex.EncodeToString(b), Title: strings.TrimSpace(in.Title), Severity: in.Severity,
		Control: in.Control, Tool: in.Tool, Status: in.Status, Evidence: in.Evidence, CreatedAt: now, UpdatedAt: now}
	if err := validate(&f); err != nil {
		return Finding{}, err
	}
	stamp(&f, now)
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.list) >= maxFindings {
		return Finding{}, ErrFull
	}
	s.list = append(s.list, f)
	if err := s.save(); err != nil {
		s.list = s.list[:len(s.list)-1]
		return Finding{}, err
	}
	return f, nil
}

// List devuelve los hallazgos (mas recientes primero).
func (s *Store) List() []Finding {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := append([]Finding{}, s.list...)
	sort.SliceStable(out, func(i, j int) bool { return out[i].CreatedAt.After(out[j].CreatedAt) })
	return out
}

// Update aplica un patch validado.
func (s *Store) Update(id string, p Patch) (Finding, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := range s.list {
		if s.list[i].ID != id {
			continue
		}
		f := s.list[i]
		if p.Title != nil {
			f.Title = strings.TrimSpace(*p.Title)
		}
		if p.Severity != nil {
			f.Severity = *p.Severity
		}
		if p.Control != nil {
			f.Control = *p.Control
		}
		if p.Tool != nil {
			f.Tool = *p.Tool
		}
		if p.Status != nil {
			f.Status = *p.Status
		}
		if p.Evidence != nil {
			f.Evidence = *p.Evidence
		}
		if err := validate(&f); err != nil {
			return Finding{}, err
		}
		now := s.now()
		f.UpdatedAt = now
		stamp(&f, now)
		old := s.list[i]
		s.list[i] = f
		if err := s.save(); err != nil {
			s.list[i] = old
			return Finding{}, err
		}
		return f, nil
	}
	return Finding{}, ErrNotFound
}

// Delete elimina un hallazgo.
func (s *Store) Delete(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := range s.list {
		if s.list[i].ID == id {
			old := append([]Finding{}, s.list...)
			s.list = append(s.list[:i], s.list[i+1:]...)
			if err := s.save(); err != nil {
				s.list = old
				return err
			}
			return nil
		}
	}
	return ErrNotFound
}

// Summary cuenta por estado y severidad (todas las claves presentes).
func (s *Store) Summary() map[string]any {
	s.mu.Lock()
	defer s.mu.Unlock()
	bs, bv := map[string]int{}, map[string]int{}
	for _, k := range Statuses {
		bs[k] = 0
	}
	for _, k := range Severities {
		bv[k] = 0
	}
	for _, f := range s.list {
		bs[f.Status]++
		bv[f.Severity]++
	}
	return map[string]any{"total": len(s.list), "by_status": bs, "by_severity": bv}
}

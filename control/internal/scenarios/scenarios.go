// Package scenarios lista los escenarios YAML y los ejecuta contra merchantsim.
package scenarios

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync/atomic"
	"time"
	"unicode/utf8"

	"paylab/control/internal/jobs"
	"paylab/control/internal/logx"
)

// Errores mapeados por la API.
var (
	ErrNotFound = errors.New("escenario no encontrado")
	ErrInvalid  = errors.New("escenario invalido")
	ErrBusy     = errors.New("ya hay un escenario en ejecucion")
)

// MaxYAML es el tamano maximo de un escenario enviado inline.
const MaxYAML = 64 << 10

var (
	profileRe  = regexp.MustCompile(`^[a-z]{3,20}$`)
	nameRe     = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$`)
	paymentsRe = regexp.MustCompile(`(?m)^payments:\s*(\d+)\s*(?:#.*)?$`)
)

// Info describe un escenario.
type Info struct {
	Name        string `json:"name"`
	Description string `json:"description"`
	Payments    int    `json:"payments"`
}

// Service lista y ejecuta escenarios.
type Service struct {
	Dir     string
	SimURL  string
	Timeout time.Duration
	Jobs    *jobs.Store
	Log     *logx.Logger
	HTTP    *http.Client
	running atomic.Bool
}

// List devuelve los escenarios disponibles ordenados por nombre.
func (s *Service) List() ([]Info, error) {
	ents, err := os.ReadDir(s.Dir)
	if err != nil {
		if os.IsNotExist(err) {
			return []Info{}, nil
		}
		return nil, err
	}
	out := []Info{}
	for _, e := range ents {
		n := e.Name()
		if !e.Type().IsRegular() || !strings.HasSuffix(n, ".yaml") { // ignora symlinks y directorios
			continue
		}
		name := strings.TrimSuffix(n, ".yaml")
		if !nameRe.MatchString(name) {
			continue
		}
		b, err := readLimited(filepath.Join(s.Dir, n))
		if err != nil {
			continue
		}
		out = append(out, parse(name, b))
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out, nil
}

func readLimited(p string) ([]byte, error) {
	f, err := os.Open(p)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	return io.ReadAll(io.LimitReader(f, MaxYAML))
}

func parse(name string, b []byte) Info {
	info := Info{Name: name}
	for _, l := range strings.Split(string(b), "\n") {
		l = strings.TrimSpace(l)
		if strings.HasPrefix(l, "#") {
			info.Description = strings.TrimSpace(strings.TrimLeft(l, "#"))
			break
		}
		if l != "" {
			break
		}
	}
	if m := paymentsRe.FindSubmatch(b); m != nil {
		info.Payments, _ = strconv.Atoi(string(m[1]))
	}
	return info
}

// Get devuelve el YAML de un escenario validando el nombre contra la lista (sin traversal).
func (s *Service) Get(name string) ([]byte, error) {
	if !nameRe.MatchString(name) {
		return nil, ErrNotFound
	}
	list, err := s.List()
	if err != nil {
		return nil, err
	}
	for _, i := range list {
		if i.Name == name {
			return readLimited(filepath.Join(s.Dir, i.Name+".yaml"))
		}
	}
	return nil, ErrNotFound
}

// Opts son los valores de carga elegidos en el panel (todos opcionales).
type Opts struct {
	TPM             float64 // transacciones por minuto; 0 = el del escenario
	DurationSeconds int     // 0 = el del escenario
	Arrival         string  // "", constant o poisson
	Profile         string  // "" = el del escenario
	Merchant        string  // "" = el del escenario; "1" o "2"
}

// Query devuelve la cadena de consulta para merchantsim (ya validada por Validate).
func (o Opts) Query() string {
	v := url.Values{}
	if o.TPM > 0 {
		v.Set("tpm", strconv.FormatFloat(o.TPM, 'f', -1, 64))
	}
	if o.DurationSeconds > 0 {
		v.Set("duration_seconds", strconv.Itoa(o.DurationSeconds))
	}
	if o.Arrival != "" {
		v.Set("arrival", o.Arrival)
	}
	if o.Profile != "" {
		v.Set("profile", o.Profile)
	}
	if o.Merchant != "" {
		v.Set("merchant", o.Merchant)
	}
	if len(v) == 0 {
		return ""
	}
	return "?" + v.Encode()
}

// Validate acota los valores (el simulador vuelve a validar; esto da un 400 temprano y claro).
func (o Opts) Validate() error {
	if o.TPM < 0 || o.TPM > 600000 {
		return fmt.Errorf("%w: tpm debe estar entre 1 y 600000", ErrInvalid)
	}
	if o.DurationSeconds < 0 || o.DurationSeconds > 3600 {
		return fmt.Errorf("%w: duration_seconds debe estar entre 1 y 3600", ErrInvalid)
	}
	if o.Arrival != "" && o.Arrival != "constant" && o.Arrival != "poisson" {
		return fmt.Errorf("%w: arrival debe ser constant o poisson", ErrInvalid)
	}
	if o.Profile != "" && !profileRe.MatchString(o.Profile) {
		return fmt.Errorf("%w: profile invalido", ErrInvalid)
	}
	if o.Merchant != "" && o.Merchant != "1" && o.Merchant != "2" {
		return fmt.Errorf("%w: merchant debe ser 1 o 2", ErrInvalid)
	}
	if o.TPM > 0 && o.DurationSeconds == 0 {
		return fmt.Errorf("%w: con tpm indica tambien duration_seconds", ErrInvalid)
	}
	return nil
}

// Run lanza un job asincrono. Exactamente uno de name o yaml debe venir informado.
func (s *Service) Run(name, yaml string, o Opts) (string, error) {
	if err := o.Validate(); err != nil {
		return "", err
	}
	var body []byte
	label := "inline"
	switch {
	case name != "" && yaml != "":
		return "", fmt.Errorf("%w: indica name o yaml, no ambos", ErrInvalid)
	case name != "":
		b, err := s.Get(name)
		if err != nil {
			return "", err
		}
		body, label = b, name
	case yaml != "":
		if len(yaml) > MaxYAML || !utf8.ValidString(yaml) || strings.ContainsRune(yaml, 0) {
			return "", fmt.Errorf("%w: yaml demasiado grande o con caracteres no validos", ErrInvalid)
		}
		body = []byte(yaml)
	default:
		return "", fmt.Errorf("%w: falta name o yaml", ErrInvalid)
	}
	if !s.running.CompareAndSwap(false, true) {
		return "", ErrBusy
	}
	id := s.Jobs.New("scenario")
	s.Log.Event("scenario_run_started", map[string]any{"job_id": id, "scenario": label})
	go func() {
		defer s.running.Store(false)
		s.exec(id, label, body, o.Query())
	}()
	return id, nil
}

func (s *Service) exec(id, label string, body []byte, query string) {
	ctx, cancel := context.WithTimeout(context.Background(), s.Timeout)
	defer cancel()
	s.Jobs.Log(id, "Ejecutando escenario "+label+" en merchantsim")
	req, _ := http.NewRequestWithContext(ctx, "POST", s.SimURL+"/run"+query, bytes.NewReader(body))
	req.Header.Set("Content-Type", "application/yaml")
	resp, err := s.HTTP.Do(req)
	if err != nil {
		s.fail(id, label, "no se pudo contactar con merchantsim (esta levantado y es alcanzable en MERCHANTSIM_URL?)")
		return
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
	if resp.StatusCode != 200 {
		msg := fmt.Sprintf("merchantsim respondio http %d", resp.StatusCode)
		var e struct {
			Error struct{ Message string } `json:"error"`
		}
		if json.Unmarshal(b, &e) == nil && e.Error.Message != "" {
			m := e.Error.Message
			if len(m) > 300 {
				m = m[:300]
			}
			msg += ": " + m
		}
		s.fail(id, label, msg)
		return
	}
	if !json.Valid(b) {
		s.fail(id, label, "merchantsim devolvio una respuesta que no es JSON")
		return
	}
	s.Jobs.Log(id, "Escenario terminado")
	s.Jobs.Finish(id, "", json.RawMessage(b))
	s.Log.Event("scenario_run_finished", map[string]any{"job_id": id, "scenario": label})
}

func (s *Service) fail(id, label, msg string) {
	s.Jobs.Log(id, "ERROR: "+msg)
	s.Jobs.Finish(id, msg, nil)
	s.Log.Error("scenario_run_failed", map[string]any{"job_id": id, "scenario": label, "error": msg})
}

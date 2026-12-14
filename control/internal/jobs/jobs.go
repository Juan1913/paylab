// Package jobs guarda en memoria el estado de los trabajos asincronos.
package jobs

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"sync"
	"time"

	"paylab/control/internal/redact"
)

const (
	maxJobs = 100
	maxTail = 200
)

// Job es la vista JSON de un trabajo.
type Job struct {
	ID         string          `json:"id"`
	Kind       string          `json:"kind"`
	State      string          `json:"state"`
	LogTail    []string        `json:"log_tail"`
	StartedAt  time.Time       `json:"started_at"`
	FinishedAt *time.Time      `json:"finished_at"`
	Error      string          `json:"error,omitempty"`
	Result     json.RawMessage `json:"result,omitempty"`
}

// Store es un almacen concurrente de trabajos.
type Store struct {
	mu    sync.Mutex
	jobs  map[string]*Job
	order []string
	red   *redact.Redactor
}

// NewStore crea un almacen; los logs pasan por red antes de guardarse.
func NewStore(red *redact.Redactor) *Store {
	return &Store{jobs: map[string]*Job{}, red: red}
}

// New crea un trabajo en estado running y devuelve su id.
func (s *Store) New(kind string) string {
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	id := "job_" + hex.EncodeToString(b)
	s.mu.Lock()
	defer s.mu.Unlock()
	s.jobs[id] = &Job{ID: id, Kind: kind, State: "running", LogTail: []string{}, StartedAt: time.Now().UTC()}
	s.order = append(s.order, id)
	for len(s.order) > maxJobs {
		delete(s.jobs, s.order[0])
		s.order = s.order[1:]
	}
	return id
}

// Log anade una linea (redactada) al log del trabajo.
func (s *Store) Log(id, line string) {
	line = s.red.Line(line)
	s.mu.Lock()
	defer s.mu.Unlock()
	if j := s.jobs[id]; j != nil {
		j.LogTail = append(j.LogTail, line)
		if len(j.LogTail) > maxTail {
			j.LogTail = j.LogTail[len(j.LogTail)-maxTail:]
		}
	}
}

// Finish marca el trabajo como ok o error. errMsg vacio = ok.
func (s *Store) Finish(id, errMsg string, result json.RawMessage) {
	now := time.Now().UTC()
	s.mu.Lock()
	defer s.mu.Unlock()
	j := s.jobs[id]
	if j == nil {
		return
	}
	j.FinishedAt = &now
	if errMsg != "" {
		j.State = "error"
		j.Error = s.red.Line(errMsg)
		return
	}
	j.State = "ok"
	j.Result = result
}

// Get devuelve una copia del trabajo.
func (s *Store) Get(id string) (Job, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	j := s.jobs[id]
	if j == nil {
		return Job{}, false
	}
	c := *j
	c.LogTail = append([]string{}, j.LogTail...)
	return c, true
}

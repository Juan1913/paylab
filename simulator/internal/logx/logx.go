// Package logx escribe logs JSON, una linea por evento, en stdout.
package logx

import (
	"encoding/json"
	"io"
	"os"
	"sync"
	"time"
)

// Logger escribe eventos JSON de un servicio.
type Logger struct {
	service string
	mu      sync.Mutex
	w       io.Writer
}

// New crea un logger que escribe en stdout.
func New(service string) *Logger { return &Logger{service: service, w: os.Stdout} }

// NewWriter crea un logger con destino arbitrario (tests).
func NewWriter(service string, w io.Writer) *Logger { return &Logger{service: service, w: w} }

// Event escribe una linea con ts, service, event y los campos extra.
// Quien llama es responsable de no pasar datos sensibles (PAN, CVV).
func (l *Logger) Event(event string, fields map[string]any) {
	m := make(map[string]any, len(fields)+3)
	for k, v := range fields {
		m[k] = v
	}
	m["ts"] = time.Now().UTC().Format(time.RFC3339Nano)
	m["service"] = l.service
	m["event"] = event
	b, err := json.Marshal(m)
	if err != nil {
		return
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	_, _ = l.w.Write(append(b, '\n'))
}

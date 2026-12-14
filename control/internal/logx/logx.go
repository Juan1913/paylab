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

// Event escribe una linea con ts, service, level, event y los campos extra.
// Quien llama es responsable de no pasar datos sensibles (tokens, claves).
func (l *Logger) Event(event string, fields map[string]any) {
	l.write("info", event, fields)
}

// Warn es Event con level=warn.
func (l *Logger) Warn(event string, fields map[string]any) { l.write("warn", event, fields) }

// Error es Event con level=error.
func (l *Logger) Error(event string, fields map[string]any) { l.write("error", event, fields) }

func (l *Logger) write(level, event string, fields map[string]any) {
	m := make(map[string]any, len(fields)+4)
	for k, v := range fields {
		m[k] = v
	}
	m["ts"] = time.Now().UTC().Format(time.RFC3339Nano)
	m["service"] = l.service
	m["level"] = level
	m["event"] = event
	b, err := json.Marshal(m)
	if err != nil {
		return
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	_, _ = l.w.Write(append(b, '\n'))
}

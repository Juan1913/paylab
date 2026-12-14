// Package redact elimina secretos de lineas de log antes de devolverlas por la API.
package redact

import (
	"regexp"
	"strings"
)

const mask = "[REDACTED]"

var patterns = []*regexp.Regexp{
	regexp.MustCompile(`lab_sk_[A-Za-z0-9_\-]+`),
	regexp.MustCompile(`(?i)bearer\s+[A-Za-z0-9._~+/=\-]{8,}`),
	regexp.MustCompile(`(?i)("?(?:authorization|x-admin-token|token|secret|password|passwd|api[_-]?key|whsec|auth[_-]?token|vault_key|checkout_secret)[a-z0-9_]*"?\s*[:=]\s*)"?[^\s",}&]{3,}"?`),
	regexp.MustCompile(`whsec_[A-Za-z0-9_\-]+`),
	regexp.MustCompile(`(?i)\bv1=[0-9a-f]{32,}`),
}

// Redactor reemplaza valores secretos conocidos y patrones tipicos.
type Redactor struct{ secrets []string }

// New crea un Redactor; los secretos vacios o muy cortos se ignoran.
func New(secrets ...string) *Redactor {
	r := &Redactor{}
	for _, s := range secrets {
		if len(s) >= 6 {
			r.secrets = append(r.secrets, s)
		}
	}
	return r
}

// Line devuelve la linea sin secretos y truncada a 2000 caracteres.
func (r *Redactor) Line(s string) string {
	if r != nil {
		for _, sec := range r.secrets {
			s = strings.ReplaceAll(s, sec, mask)
		}
	}
	for i, p := range patterns {
		if i == 2 {
			s = p.ReplaceAllString(s, "${1}"+mask)
		} else {
			s = p.ReplaceAllString(s, mask)
		}
	}
	if len(s) > 2000 {
		s = s[:2000] + "..."
	}
	return s
}

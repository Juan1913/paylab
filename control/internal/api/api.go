// Package api implementa la API HTTP del plano de control y sirve el panel.
package api

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"regexp"
	"strings"
	"time"

	"paylab/control/internal/cloud"
	"paylab/control/internal/config"
	"paylab/control/internal/dockerapi"
	"paylab/control/internal/findings"
	"paylab/control/internal/jobs"
	"paylab/control/internal/logx"
	"paylab/control/internal/redact"
	"paylab/control/internal/scenarios"
)

const maxBody = 64 << 10

var (
	svcRe = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{0,63}$`)
	jobRe = regexp.MustCompile(`^job_[0-9a-f]{16}$`)
)

// Server agrupa dependencias y handlers.
type Server struct {
	Cfg      *config.Config
	Log      *logx.Logger
	Docker   dockerapi.API
	Cloud    *cloud.Manager
	Jobs     *jobs.Store
	Scen     *scenarios.Service
	Findings *findings.Store
	Redact   *redact.Redactor
	HTTP     *http.Client // cliente hacia core admin

	tokenHash [32]byte
	rl        *limiter
	authFail  *limiter
}

// New prepara el servidor.
func New(s *Server) *Server {
	s.tokenHash = sha256.Sum256([]byte(s.Cfg.ControlToken))
	s.rl = newLimiter(s.Cfg.RatePerSec, s.Cfg.RateBurst)
	s.authFail = newLimiter(s.Cfg.AuthFailPerMn/60, s.Cfg.AuthFailPerMn)
	if s.HTTP == nil {
		s.HTTP = &http.Client{Timeout: 10 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	}
	return s
}

// Handler devuelve el handler raiz con todos los middlewares.
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /api/health", func(w http.ResponseWriter, r *http.Request) { writeJSON(w, 200, map[string]any{"ok": true}) })
	a := func(pattern string, h http.HandlerFunc) { mux.Handle(pattern, s.auth(h)) }

	a("GET /api/platform", s.platform)
	a("POST /api/platform/services/{name}/{action}", s.serviceAction)
	a("GET /api/platform/services/{name}/logs", s.serviceLogs)
	a("POST /api/cloud", s.cloudApply)
	a("GET /api/cloud/resources", s.cloudResources)
	a("GET /api/jobs/{id}", s.getJob)

	a("GET /api/scenarios", s.listScenarios)
	a("POST /api/scenarios/run", s.runScenario)
	a("GET /api/payments", s.proxy("/admin/payments", "limit", "status"))
	a("GET /api/webhooks", s.proxy("/admin/webhooks", "limit"))
	a("GET /api/fraud", s.proxy("/admin/fraud", "limit"))
	a("GET /api/stats", s.proxy("/admin/stats"))
	a("GET /api/limits", s.limitsGet)
	a("PATCH /api/limits", s.limitsPatch)
	a("DELETE /api/limits", s.limitsReset)

	a("GET /api/access", s.access)
	a("GET /api/findings/summary", s.findingsSummary)
	a("GET /api/findings", s.findingsList)
	a("POST /api/findings", s.findingsCreate)
	a("PATCH /api/findings/{id}", s.findingsPatch)
	a("DELETE /api/findings/{id}", s.findingsDelete)
	mux.Handle("/api/", s.auth(func(w http.ResponseWriter, r *http.Request) {
		writeErr(w, 404, "not_found", "ruta de API inexistente")
	}))
	mux.HandleFunc("/", s.static)
	return s.secure(s.logged(s.rateLimited(mux)))
}

// ---------- middlewares ----------

const csp = "default-src 'none'; script-src 'self'; style-src 'self'; style-src-attr 'unsafe-inline'; " +
	"img-src 'self' data:; font-src 'self'; connect-src 'self'; manifest-src 'self'; " +
	"object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'"

func (s *Server) secure(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h := w.Header()
		h.Set("Content-Security-Policy", csp)
		h.Set("X-Content-Type-Options", "nosniff")
		h.Set("X-Frame-Options", "DENY")
		h.Set("Referrer-Policy", "no-referrer")
		h.Set("Cross-Origin-Opener-Policy", "same-origin")
		h.Set("Cross-Origin-Resource-Policy", "same-origin")
		h.Set("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=()")
		if strings.HasPrefix(r.URL.Path, "/api/") {
			h.Set("Cache-Control", "no-store")
		}
		next.ServeHTTP(w, r)
	})
}

type statusWriter struct {
	http.ResponseWriter
	code int
}

func (w *statusWriter) WriteHeader(c int) { w.code = c; w.ResponseWriter.WriteHeader(c) }

func clientIP(r *http.Request) string {
	h, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return h
}

func (s *Server) logged(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sw := &statusWriter{ResponseWriter: w, code: 200}
		start := time.Now()
		defer func() {
			if rec := recover(); rec != nil {
				s.Log.Error("panic", map[string]any{"path": r.URL.Path})
				if sw.code == 200 {
					writeErr(sw, 500, "internal", "error interno")
				}
			}
			if r.URL.Path != "/api/health" {
				s.Log.Event("http_request", map[string]any{"method": r.Method, "path": r.URL.Path, "status": sw.code,
					"src_ip": clientIP(r), "dur_ms": time.Since(start).Milliseconds()})
			}
		}()
		next.ServeHTTP(sw, r)
	})
}

func (s *Server) rateLimited(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !s.rl.allow(clientIP(r)) {
			s.Log.Warn("rate_limited", map[string]any{"src_ip": clientIP(r), "path": r.URL.Path})
			w.Header().Set("Retry-After", "1")
			writeErr(w, 429, "rate_limited", "demasiadas peticiones")
			return
		}
		next.ServeHTTP(w, r)
	})
}

func (s *Server) auth(next http.HandlerFunc) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ip := clientIP(r)
		if !s.authFail.peek(ip) {
			s.Log.Warn("rate_limited", map[string]any{"src_ip": ip, "path": r.URL.Path, "reason": "auth_failures"})
			w.Header().Set("Retry-After", "60")
			writeErr(w, 429, "rate_limited", "demasiados intentos de autenticacion fallidos")
			return
		}
		tok, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		got := sha256.Sum256([]byte(strings.TrimSpace(tok)))
		if !ok || subtle.ConstantTimeCompare(got[:], s.tokenHash[:]) != 1 {
			s.authFail.allow(ip)
			s.Log.Warn("auth_failed", map[string]any{"src_ip": ip, "path": r.URL.Path, "method": r.Method})
			w.Header().Set("WWW-Authenticate", `Bearer realm="paylab-control"`)
			writeErr(w, 401, "unauthorized", "token ausente o invalido")
			return
		}
		next(w, r)
	})
}

// ---------- helpers ----------

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func writeErr(w http.ResponseWriter, code int, c, msg string) {
	writeJSON(w, code, map[string]any{"error": map[string]string{"code": c, "message": msg}})
}

// decode lee un cuerpo JSON estricto (tope de tamano, sin campos desconocidos, sin basura final).
func decode(w http.ResponseWriter, r *http.Request, dst any) bool {
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBody))
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil {
		var mbe *http.MaxBytesError
		if errors.As(err, &mbe) {
			writeErr(w, 413, "body_too_large", "cuerpo demasiado grande")
		} else {
			writeErr(w, 400, "invalid_request", "JSON invalido o con campos no permitidos")
		}
		return false
	}
	if _, err := dec.Token(); err != io.EOF {
		writeErr(w, 400, "invalid_request", "datos tras el JSON")
		return false
	}
	return true
}

func (s *Server) event(r *http.Request, ev string, f map[string]any) {
	f["src_ip"] = clientIP(r)
	s.Log.Event(ev, f)
}

func ctxTO(r *http.Request, d time.Duration) (context.Context, context.CancelFunc) {
	return context.WithTimeout(r.Context(), d)
}

package api

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"sort"
	"strconv"
	"sync"
	"time"

	"paylab/control/internal/cloud"
	"paylab/control/internal/config"
	"paylab/control/internal/dockerapi"
	"paylab/control/internal/findings"
	"paylab/control/internal/scenarios"
)

type serviceInfo struct {
	Name    string `json:"name"`
	State   string `json:"state"`
	Health  string `json:"health"`
	UptimeS int64  `json:"uptime_s"`
	MemMB   int64  `json:"mem_mb"`
}

var profiles = []map[string]string{
	{"name": "generic", "status": "ready"},
	{"name": "placetopay", "status": "experimental"},
	{"name": "mercadopago", "status": "experimental"},
	{"name": "wompi", "status": "experimental"},
	{"name": "stripe", "status": "experimental"},
	{"name": "payu", "status": "experimental"},
	{"name": "paypal", "status": "experimental"},
	{"name": "transbank", "status": "experimental"},
}

func (s *Server) platform(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := ctxTO(r, 20*time.Second)
	defer cancel()
	svcs, err := s.services(ctx)
	if err != nil {
		s.Log.Warn("docker_unavailable", map[string]any{"error": s.Redact.Line(err.Error())})
		svcs = []serviceInfo{}
		for n := range s.Cfg.Allowed {
			svcs = append(svcs, serviceInfo{Name: n, State: "absent", Health: "none"})
		}
		sort.Slice(svcs, func(i, j int) bool { return svcs[i].Name < svcs[j].Name })
	}
	st := s.Cloud.Status()
	writeJSON(w, 200, map[string]any{
		"stack":    map[string]any{"services": svcs},
		"cloud":    st,
		"profiles": profiles,
	})
}

func (s *Server) services(ctx context.Context) ([]serviceInfo, error) {
	cs, err := s.Docker.ListProject(ctx, s.Cfg.Project)
	if err != nil {
		return nil, err
	}
	byName := map[string]dockerapi.Container{}
	for _, c := range cs {
		byName[c.Service] = c
	}
	names := map[string]bool{}
	for n := range s.Cfg.Allowed {
		names[n] = true
	}
	for n := range byName {
		names[n] = true
	}
	order := make([]string, 0, len(names))
	for n := range names {
		order = append(order, n)
	}
	sort.Strings(order)
	out := make([]serviceInfo, len(order))
	var wg sync.WaitGroup
	sem := make(chan struct{}, 6)
	for i, n := range order {
		out[i] = serviceInfo{Name: n, State: "absent", Health: "none"}
		c, ok := byName[n]
		if !ok {
			continue
		}
		out[i].State = normState(c.State)
		if c.State != "running" && c.State != "restarting" {
			continue
		}
		wg.Add(1)
		go func(i int, c dockerapi.Container) {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()
			if d, err := s.Docker.Inspect(ctx, c.ID); err == nil {
				if d.Health == "healthy" || d.Health == "unhealthy" {
					out[i].Health = d.Health
				}
				if !d.StartedAt.IsZero() && d.Running {
					out[i].UptimeS = int64(time.Since(d.StartedAt).Seconds())
				}
			}
			if out[i].State == "running" {
				if mb, err := s.Docker.MemMB(ctx, c.ID); err == nil {
					out[i].MemMB = int64(mb + 0.5)
				}
			}
		}(i, c)
	}
	wg.Wait()
	return out, nil
}

func normState(s string) string {
	switch s {
	case "running", "restarting":
		return s
	default:
		return "exited"
	}
}

// resolveService valida el nombre: protegido -> 403, fuera de lista blanca -> 404.
func (s *Server) resolveService(w http.ResponseWriter, r *http.Request, name string) (string, bool) {
	if !svcRe.MatchString(name) {
		writeErr(w, 404, "not_found", "servicio desconocido")
		return "", false
	}
	if config.Protected[name] {
		s.event(r, "service_action_denied", map[string]any{"service": name, "reason": "protected"})
		writeErr(w, 403, "forbidden", "este servicio esta protegido y no se puede gestionar desde la API")
		return "", false
	}
	if !s.Cfg.Allowed[name] {
		writeErr(w, 404, "not_found", "servicio desconocido")
		return "", false
	}
	ctx, cancel := ctxTO(r, 10*time.Second)
	defer cancel()
	cs, err := s.Docker.ListProject(ctx, s.Cfg.Project)
	if err != nil {
		s.Log.Warn("docker_unavailable", map[string]any{"error": s.Redact.Line(err.Error())})
		writeErr(w, 502, "docker_unavailable", "no se puede hablar con Docker (revisa dockerproxy)")
		return "", false
	}
	for _, c := range cs {
		if c.Service == name {
			return c.ID, true
		}
	}
	writeErr(w, 404, "not_found", "el servicio no tiene contenedor en el proyecto (esta creado?)")
	return "", false
}

func (s *Server) serviceAction(w http.ResponseWriter, r *http.Request) {
	name, action := r.PathValue("name"), r.PathValue("action")
	if action != "start" && action != "stop" && action != "restart" {
		writeErr(w, 400, "invalid_request", "accion debe ser start, stop o restart")
		return
	}
	id, ok := s.resolveService(w, r, name)
	if !ok {
		return
	}
	ctx, cancel := ctxTO(r, 60*time.Second)
	defer cancel()
	if err := s.Docker.Action(ctx, id, action); err != nil {
		s.Log.Error("service_action_failed", map[string]any{"service": name, "action": action, "error": s.Redact.Line(err.Error())})
		writeErr(w, 502, "docker_error", "Docker rechazo la accion")
		return
	}
	s.event(r, "service_action", map[string]any{"service": name, "action": action})
	writeJSON(w, 200, map[string]any{"ok": true, "service": name, "action": action})
}

func (s *Server) serviceLogs(w http.ResponseWriter, r *http.Request) {
	tail := 200
	if v := r.URL.Query().Get("tail"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 || n > 1000 {
			writeErr(w, 400, "invalid_request", "tail debe estar entre 1 y 1000")
			return
		}
		tail = n
	}
	name := r.PathValue("name")
	id, ok := s.resolveService(w, r, name)
	if !ok {
		return
	}
	ctx, cancel := ctxTO(r, 15*time.Second)
	defer cancel()
	lines, err := s.Docker.Logs(ctx, id, tail)
	if err != nil {
		writeErr(w, 502, "docker_error", "no se pudieron leer los logs")
		return
	}
	for i, l := range lines {
		lines[i] = s.Redact.Line(l)
	}
	s.event(r, "service_logs_read", map[string]any{"service": name, "tail": tail})
	writeJSON(w, 200, map[string]any{"lines": lines})
}

// ---------- nube y jobs ----------

func (s *Server) cloudApply(w http.ResponseWriter, r *http.Request) {
	var req cloud.Request
	if !decode(w, r, &req) {
		return
	}
	id, err := s.Cloud.Submit(req)
	switch {
	case errors.Is(err, cloud.ErrInvalid):
		writeErr(w, 400, "invalid_request", err.Error())
	case errors.Is(err, cloud.ErrConflict):
		writeErr(w, 409, "conflict", err.Error())
	case err != nil:
		writeErr(w, 500, "internal", "error interno")
	default:
		writeJSON(w, 202, map[string]any{"job_id": id})
	}
}

func (s *Server) cloudResources(w http.ResponseWriter, r *http.Request) {
	prov, res, err := s.Cloud.Resources(r.Context())
	if err != nil {
		s.Log.Warn("cloud_resources_failed", map[string]any{"error": s.Redact.Line(err.Error())})
		writeErr(w, 502, "cloud_unavailable", s.Redact.Line(err.Error()))
		return
	}
	writeJSON(w, 200, map[string]any{"provider": prov, "resources": res})
}

func (s *Server) getJob(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if !jobRe.MatchString(id) {
		writeErr(w, 404, "not_found", "job inexistente")
		return
	}
	j, ok := s.Jobs.Get(id)
	if !ok {
		writeErr(w, 404, "not_found", "job inexistente")
		return
	}
	writeJSON(w, 200, j)
}

// ---------- escenarios ----------

func (s *Server) listScenarios(w http.ResponseWriter, r *http.Request) {
	l, err := s.Scen.List()
	if err != nil {
		s.Log.Error("scenarios_list_failed", map[string]any{"error": err.Error()})
		writeErr(w, 500, "internal", "no se pudieron leer los escenarios")
		return
	}
	writeJSON(w, 200, l)
}

func (s *Server) runScenario(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Name            string  `json:"name"`
		YAML            string  `json:"yaml"`
		TPM             float64 `json:"tpm"`
		DurationSeconds int     `json:"duration_seconds"`
		Arrival         string  `json:"arrival"`
		Profile         string  `json:"profile"`
		Merchant        string  `json:"merchant"`
	}
	if !decode(w, r, &req) {
		return
	}
	id, err := s.Scen.Run(req.Name, req.YAML, scenarios.Opts{TPM: req.TPM, DurationSeconds: req.DurationSeconds, Arrival: req.Arrival, Profile: req.Profile, Merchant: req.Merchant})
	switch {
	case errors.Is(err, scenarios.ErrNotFound):
		writeErr(w, 404, "not_found", "escenario inexistente")
	case errors.Is(err, scenarios.ErrInvalid):
		writeErr(w, 400, "invalid_request", err.Error())
	case errors.Is(err, scenarios.ErrBusy):
		writeErr(w, 409, "conflict", err.Error())
	case err != nil:
		writeErr(w, 500, "internal", "error interno")
	default:
		writeJSON(w, 202, map[string]any{"job_id": id})
	}
}

// ---------- proxies a core admin ----------

var paymentStatuses = map[string]bool{"CREATED": true, "PENDING_AUTH": true, "THREEDS_REQUIRED": true,
	"APPROVED": true, "DECLINED": true, "EXPIRED": true, "CANCELLED": true, "ERROR": true}

func (s *Server) proxy(path string, allowed ...string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		out := map[string]string{}
		for _, k := range allowed {
			v := q.Get(k)
			switch k {
			case "limit":
				if v == "" {
					v = "50"
				}
				n, err := strconv.Atoi(v)
				if err != nil || n < 1 || n > 200 {
					writeErr(w, 400, "invalid_request", "limit debe estar entre 1 y 200")
					return
				}
				out[k] = strconv.Itoa(n)
			case "status":
				if v == "" {
					continue
				}
				if !paymentStatuses[v] {
					writeErr(w, 400, "invalid_request", "status no permitido")
					return
				}
				out[k] = v
			}
		}
		u := s.Cfg.CoreAdminURL + path
		sep := "?"
		for _, k := range []string{"limit", "status"} {
			if v, ok := out[k]; ok {
				u += sep + k + "=" + v
				sep = "&"
			}
		}
		ctx, cancel := ctxTO(r, 10*time.Second)
		defer cancel()
		req, _ := http.NewRequestWithContext(ctx, "GET", u, nil)
		req.Header.Set("X-Admin-Token", s.Cfg.AdminToken)
		req.Header.Set("Accept", "application/json")
		resp, err := s.HTTP.Do(req)
		if err != nil {
			s.Log.Warn("core_unreachable", map[string]any{"path": path})
			writeErr(w, 502, "upstream_unavailable", "el nucleo no esta disponible")
			return
		}
		defer resp.Body.Close()
		b := make([]byte, 0, 4096)
		buf := make([]byte, 32<<10)
		for len(b) <= 8<<20 {
			n, err := resp.Body.Read(buf)
			b = append(b, buf[:n]...)
			if err != nil {
				break
			}
		}
		if resp.StatusCode != 200 || len(b) > 8<<20 {
			s.Log.Warn("core_error", map[string]any{"path": path, "status": resp.StatusCode})
			writeErr(w, 502, "upstream_error", "el nucleo devolvio un error")
			return
		}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(200)
		_, _ = w.Write(b)
	}
}

// ---------- limites de tasa del nucleo ----------

// limitsCall reenvia al nucleo (GET, PUT o DELETE sobre /admin/limits) y devuelve su JSON.
func (s *Server) limitsCall(w http.ResponseWriter, r *http.Request, method string, body []byte) {
	ctx, cancel := ctxTO(r, 10*time.Second)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, method, s.Cfg.CoreAdminURL+"/admin/limits", bytes.NewReader(body))
	req.Header.Set("X-Admin-Token", s.Cfg.AdminToken)
	req.Header.Set("Accept", "application/json")
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := s.HTTP.Do(req)
	if err != nil {
		s.Log.Warn("core_unreachable", map[string]any{"path": "/admin/limits"})
		writeErr(w, 502, "upstream_unavailable", "el nucleo no esta disponible")
		return
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	if resp.StatusCode != 200 {
		s.Log.Warn("core_error", map[string]any{"path": "/admin/limits", "status": resp.StatusCode})
		writeErr(w, 502, "upstream_error", "el nucleo rechazo el cambio")
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(200)
	_, _ = w.Write(b)
}

func (s *Server) limitsGet(w http.ResponseWriter, r *http.Request) { s.limitsCall(w, r, "GET", nil) }

func (s *Server) limitsReset(w http.ResponseWriter, r *http.Request) {
	s.event(r, "limits_reset", map[string]any{})
	s.limitsCall(w, r, "DELETE", nil)
}

func (s *Server) limitsPatch(w http.ResponseWriter, r *http.Request) {
	var in struct {
		APIPerMin      *int `json:"api_per_min"`
		CheckoutPerMin *int `json:"checkout_per_min"`
	}
	if !decode(w, r, &in) {
		return
	}
	if in.APIPerMin == nil && in.CheckoutPerMin == nil {
		writeErr(w, 400, "invalid_request", "indica api_per_min y/o checkout_per_min")
		return
	}
	for _, v := range []*int{in.APIPerMin, in.CheckoutPerMin} {
		if v != nil && (*v < 1 || *v > 1000000) {
			writeErr(w, 400, "invalid_request", "los limites deben estar entre 1 y 1000000 por minuto")
			return
		}
	}
	b, _ := json.Marshal(in)
	fields := map[string]any{}
	if in.APIPerMin != nil {
		fields["api_per_min"] = *in.APIPerMin
	}
	if in.CheckoutPerMin != nil {
		fields["checkout_per_min"] = *in.CheckoutPerMin
	}
	s.event(r, "limits_set", fields)
	s.limitsCall(w, r, "PUT", b) // el nucleo lo expone como PUT; hacia fuera es PATCH (parcial)
}

// ---------- accesos ----------

func (s *Server) access(w http.ResponseWriter, r *http.Request) {
	ms := make([]map[string]string, 0, len(s.Cfg.Merchants))
	for _, m := range s.Cfg.Merchants {
		ms = append(ms, map[string]string{"name": m.Name, "profile": m.Profile, "api_key": m.Key})
	}
	s.event(r, "access_read", map[string]any{"merchants": len(ms)}) // nunca se registran las claves
	writeJSON(w, 200, map[string]any{
		"edge_url": s.Cfg.EdgeURL, "control_url": s.Cfg.ControlURL,
		"log_files": s.Cfg.LogFiles, "events": s.Cfg.Events, "merchants": ms,
	})
}

// ---------- hallazgos ----------

func (s *Server) findingsList(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, 200, s.Findings.List())
}
func (s *Server) findingsSummary(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, 200, s.Findings.Summary())
}

func (s *Server) findingErr(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, findings.ErrInvalid):
		writeErr(w, 400, "invalid_request", err.Error())
	case errors.Is(err, findings.ErrNotFound):
		writeErr(w, 404, "not_found", "hallazgo inexistente")
	case errors.Is(err, findings.ErrFull):
		writeErr(w, 409, "conflict", err.Error())
	default:
		s.Log.Error("findings_store_failed", map[string]any{"error": err.Error()})
		writeErr(w, 500, "internal", "no se pudo guardar el hallazgo")
	}
}

func (s *Server) findingsCreate(w http.ResponseWriter, r *http.Request) {
	var in findings.Input
	if !decode(w, r, &in) {
		return
	}
	f, err := s.Findings.Create(in)
	if err != nil {
		s.findingErr(w, err)
		return
	}
	s.event(r, "finding_created", map[string]any{"id": f.ID, "severity": f.Severity})
	writeJSON(w, 201, f)
}

func (s *Server) findingsPatch(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if !findings.IDRe.MatchString(id) {
		writeErr(w, 404, "not_found", "hallazgo inexistente")
		return
	}
	var p findings.Patch
	if !decode(w, r, &p) {
		return
	}
	f, err := s.Findings.Update(id, p)
	if err != nil {
		s.findingErr(w, err)
		return
	}
	s.event(r, "finding_updated", map[string]any{"id": id, "status": f.Status})
	writeJSON(w, 200, f)
}

func (s *Server) findingsDelete(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if !findings.IDRe.MatchString(id) {
		writeErr(w, 404, "not_found", "hallazgo inexistente")
		return
	}
	if err := s.Findings.Delete(id); err != nil {
		s.findingErr(w, err)
		return
	}
	s.event(r, "finding_deleted", map[string]any{"id": id})
	w.WriteHeader(204)
}

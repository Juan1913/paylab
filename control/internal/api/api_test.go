package api_test

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"paylab/control/internal/api"
	"paylab/control/internal/cloud"
	"paylab/control/internal/config"
	"paylab/control/internal/dockerapi"
	"paylab/control/internal/findings"
	"paylab/control/internal/jobs"
	"paylab/control/internal/logx"
	"paylab/control/internal/redact"
	"paylab/control/internal/scenarios"
)

const (
	ctrlTok  = "control-token-0123456789abcdef-xyz"
	adminTok = "admin-token-0123456789abcdef-xyz"
)

// ---- Docker falso ----

type fakeDocker struct {
	mu      sync.Mutex
	posts   []string
	running map[string]bool
	srv     *httptest.Server
	noAWS   bool
}

func newFakeDocker(t *testing.T) *fakeDocker {
	f := &fakeDocker{running: map[string]bool{"core": true, "db": true, "control": true, "dockerproxy": true, "merchantsim": true}}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /containers/json", func(w http.ResponseWriter, r *http.Request) {
		if !strings.Contains(r.URL.Query().Get("filters"), "com.docker.compose.project=paylab") {
			http.Error(w, "filtro", 400)
			return
		}
		f.mu.Lock()
		defer f.mu.Unlock()
		var out []map[string]any
		for _, n := range []string{"core", "db", "control", "dockerproxy", "merchantsim", "localstack-aws", "localstack-azure"} {
			if n == "localstack-aws" && f.noAWS {
				continue
			}
			st := "exited"
			if f.running[n] {
				st = "running"
			}
			out = append(out, map[string]any{"Id": "id-" + n, "State": st, "Status": st, "Labels": map[string]string{"com.docker.compose.service": n}})
		}
		_ = json.NewEncoder(w).Encode(out)
	})
	mux.HandleFunc("GET /containers/{id}/json", func(w http.ResponseWriter, r *http.Request) {
		n := strings.TrimPrefix(r.PathValue("id"), "id-")
		f.mu.Lock()
		defer f.mu.Unlock()
		_ = json.NewEncoder(w).Encode(map[string]any{"State": map[string]any{"Running": f.running[n], "StartedAt": time.Now().Add(-90 * time.Second).UTC().Format(time.RFC3339Nano),
			"Health": map[string]string{"Status": "healthy"}}, "Config": map[string]any{"Tty": false}})
	})
	mux.HandleFunc("POST /containers/{id}/{action}", func(w http.ResponseWriter, r *http.Request) {
		n := strings.TrimPrefix(r.PathValue("id"), "id-")
		f.mu.Lock()
		defer f.mu.Unlock()
		f.posts = append(f.posts, n+":"+r.PathValue("action"))
		f.running[n] = r.PathValue("action") != "stop"
		w.WriteHeader(204)
	})
	mux.HandleFunc("GET /containers/{id}/logs", func(w http.ResponseWriter, r *http.Request) {
		var b bytes.Buffer
		for _, l := range []string{"hello world\n", "key=lab_sk_supersecret123 used\n", "Authorization: Bearer abcdefgh12345678\n"} {
			h := make([]byte, 8)
			h[0] = 1
			binary.BigEndian.PutUint32(h[4:], uint32(len(l)))
			b.Write(h)
			b.WriteString(l)
		}
		_, _ = w.Write(b.Bytes())
	})
	mux.HandleFunc("GET /containers/{id}/stats", func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`{"memory_stats":{"usage":314572800,"stats":{"inactive_file":104857600}}}`))
	})
	f.srv = httptest.NewServer(mux)
	t.Cleanup(f.srv.Close)
	return f
}

func (f *fakeDocker) actions() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string{}, f.posts...)
}

// ---- entorno de pruebas ----

type env struct {
	ts      *httptest.Server
	docker  *fakeDocker
	cloud   *cloud.Manager
	logs    *bytes.Buffer
	dataDir string
	gate    string
	coreURL string
	coreReq chan string
	panel   string
	scen    string
}

const fakeTofu = `#!/bin/sh
case "$1" in
 init) echo "init ok";;
 apply) while [ ! -f "GATE" ]; do sleep 0.05; done; echo "apply ok";;
 destroy) echo "destroy ok";;
 show) echo '{"values":{"root_module":{"resources":[{"address":"aws_kms_key.vault","mode":"managed","type":"aws_kms_key","name":"vault","values":{"id":"key-1"}},{"address":"data.x.y","mode":"data","type":"x","name":"y","values":{}}],"child_modules":[{"resources":[{"address":"module.n.aws_s3_bucket.b","mode":"managed","type":"aws_s3_bucket","name":"b","values":{"id":"bkt"}}]}]}}}';;
esac
`

func setup(t *testing.T, mut func(e *env, c *config.Config, cc *cloud.Config)) *env {
	t.Helper()
	e := &env{docker: newFakeDocker(t), logs: &bytes.Buffer{}, dataDir: t.TempDir(), coreReq: make(chan string, 16)}
	root := t.TempDir()
	e.gate = filepath.Join(root, "gate")
	bin := filepath.Join(root, "tofu")
	_ = os.WriteFile(bin, []byte(strings.ReplaceAll(fakeTofu, "GATE", e.gate)), 0o755)
	infra := filepath.Join(root, "infra")
	for _, p := range []string{"aws", "azure"} {
		_ = os.MkdirAll(filepath.Join(infra, p), 0o755)
		_ = os.WriteFile(filepath.Join(infra, p, "main.tf"), []byte("# fake"), 0o644)
	}
	e.scen = filepath.Join(root, "scenarios")
	_ = os.MkdirAll(e.scen, 0o755)
	_ = os.WriteFile(filepath.Join(e.scen, "basico.yaml"), []byte("# Flujo feliz de prueba.\nname: basico\npayments: 5\n"), 0o644)
	_ = os.WriteFile(filepath.Join(e.scen, "otro.yml"), []byte("x"), 0o644)
	_ = os.WriteFile(filepath.Join(root, "secret.yaml"), []byte("# secreto\npayments: 1\n"), 0o644)
	e.panel = filepath.Join(root, "panel")
	_ = os.MkdirAll(filepath.Join(e.panel, "assets"), 0o755)
	_ = os.WriteFile(filepath.Join(e.panel, "index.html"), []byte("<html>spa</html>"), 0o644)
	_ = os.WriteFile(filepath.Join(e.panel, "assets", "a.js"), []byte("console.log(1)"), 0o644)

	core := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		e.coreReq <- r.URL.RequestURI() + "|" + r.Header.Get("X-Admin-Token")
		if r.URL.Path == "/admin/fraud" {
			w.WriteHeader(500)
			_, _ = w.Write([]byte("java.lang.NullPointerException at secret.Internal"))
			return
		}
		_, _ = w.Write([]byte(`{"items":[]}`))
	}))
	t.Cleanup(core.Close)
	sim := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		if strings.Contains(string(b), "bad") {
			w.WriteHeader(400)
			_, _ = w.Write([]byte(`{"error":{"code":"invalid_request","message":"escenario malo"}}`))
			return
		}
		_, _ = w.Write([]byte(`{"payments":5,"approved":5}`))
	}))
	t.Cleanup(sim.Close)

	cfg := &config.Config{ControlToken: ctrlTok, AdminToken: adminTok, CoreAdminURL: core.URL, MerchantSim: sim.URL,
		Project: "paylab", ScenariosDir: e.scen, InfraDir: infra, DataDir: e.dataDir, PanelDir: e.panel,
		Allowed:    map[string]bool{"core": true, "merchantsim": true, "localstack-aws": true, "localstack-azure": true},
		RatePerSec: 1000, RateBurst: 1000, AuthFailPerMn: 5, EdgeURL: "http://localhost:8080", ControlURL: "http://localhost:8090",
		LogFiles: []string{"./logs/core.json"}, Events: []string{"auth_failed"},
		Merchants: []config.Merchant{{Name: "Comercio demo 1", Profile: "generic", Key: "lab_sk_demo1"}}}
	cc := &cloud.Config{InfraDir: infra, DataDir: e.dataDir, Project: "paylab", Binaries: []string{bin},
		HealthTimeout: 3 * time.Second, PollEvery: 10 * time.Millisecond}
	e.coreURL = core.URL
	if mut != nil {
		mut(e, cfg, cc)
	}

	log := logx.NewWriter("control", e.logs)
	red := redact.New(ctrlTok, adminTok, "lab_sk_demo1")
	dock, err := dockerapi.New(e.docker.srv.URL)
	if err != nil {
		t.Fatal(err)
	}
	js := jobs.NewStore(red)
	e.cloud = cloud.New(*cc, dock, js, log)
	fs, err := findings.Open(filepath.Join(e.dataDir, "findings.json"))
	if err != nil {
		t.Fatal(err)
	}
	sc := &scenarios.Service{Dir: cfg.ScenariosDir, SimURL: cfg.MerchantSim, Timeout: 5 * time.Second, Jobs: js, Log: log, HTTP: http.DefaultClient}
	srv := api.New(&api.Server{Cfg: cfg, Log: log, Docker: dock, Cloud: e.cloud, Jobs: js, Scen: sc, Findings: fs, Redact: red})
	e.ts = httptest.NewServer(srv.Handler())
	t.Cleanup(func() { e.ts.Close(); e.cloud.Wait() })
	return e
}

func (e *env) do(t *testing.T, method, path, body string, hdr ...string) (int, map[string]any, []byte, http.Header) {
	t.Helper()
	var rd io.Reader
	if body != "" {
		rd = strings.NewReader(body)
	}
	req, _ := http.NewRequest(method, e.ts.URL+path, rd)
	req.Header.Set("Authorization", "Bearer "+ctrlTok)
	for i := 0; i+1 < len(hdr); i += 2 {
		if hdr[i+1] == "" {
			req.Header.Del(hdr[i])
		} else {
			req.Header.Set(hdr[i], hdr[i+1])
		}
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	var m map[string]any
	_ = json.Unmarshal(b, &m)
	return resp.StatusCode, m, b, resp.Header
}

func (e *env) waitJob(t *testing.T, id string) map[string]any {
	t.Helper()
	for i := 0; i < 300; i++ {
		_, m, _, _ := e.do(t, "GET", "/api/jobs/"+id, "")
		if m["state"] != "running" {
			return m
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatal("job no termino")
	return nil
}

func errCode(m map[string]any) string {
	if e, ok := m["error"].(map[string]any); ok {
		s, _ := e["code"].(string)
		return s
	}
	return ""
}

// ---- pruebas ----

func TestAuth(t *testing.T) {
	e := setup(t, nil)
	if c, m, _, _ := e.do(t, "GET", "/api/health", "", "Authorization", ""); c != 200 || m["ok"] != true {
		t.Fatalf("health sin auth: %d", c)
	}
	for _, h := range []string{"", "Bearer wrong", "Basic " + ctrlTok, ctrlTok} {
		c, m, _, hd := e.do(t, "GET", "/api/platform", "", "Authorization", h)
		if c != 401 || errCode(m) != "unauthorized" || hd.Get("WWW-Authenticate") == "" {
			t.Fatalf("auth %q -> %d", h, c)
		}
	}
	// 5 fallos permitidos (arriba hubo 4, el 5o agota): despues 429 incluso con token correcto.
	e.do(t, "GET", "/api/platform", "", "Authorization", "Bearer x")
	if c, _, _, _ := e.do(t, "GET", "/api/platform", ""); c != 429 {
		t.Fatalf("esperaba 429 tras fallos repetidos, got %d", c)
	}
	out := e.logs.String()
	if !strings.Contains(out, `"event":"auth_failed"`) || !strings.Contains(out, `"event":"rate_limited"`) {
		t.Fatal("faltan eventos auth_failed/rate_limited")
	}
	if strings.Contains(out, ctrlTok) || strings.Contains(out, "Bearer wrong") {
		t.Fatal("el log contiene tokens")
	}
}

func TestSecurityHeadersAndNoCORS(t *testing.T) {
	e := setup(t, nil)
	_, _, _, h := e.do(t, "GET", "/api/health", "")
	for _, k := range []string{"Content-Security-Policy", "X-Content-Type-Options", "X-Frame-Options", "Referrer-Policy"} {
		if h.Get(k) == "" {
			t.Errorf("falta %s", k)
		}
	}
	if !strings.Contains(h.Get("Content-Security-Policy"), "script-src 'self'") || h.Get("Access-Control-Allow-Origin") != "" {
		t.Error("CSP/CORS incorrectos")
	}
	c, _, _, h2 := e.do(t, "OPTIONS", "/api/platform", "", "Origin", "http://evil.example")
	if c == 200 || h2.Get("Access-Control-Allow-Origin") != "" {
		t.Errorf("preflight no debe aceptarse: %d", c)
	}
}

func TestPlatformAndServices(t *testing.T) {
	e := setup(t, nil)
	c, m, _, _ := e.do(t, "GET", "/api/platform", "")
	if c != 200 {
		t.Fatal(c)
	}
	svcs := m["stack"].(map[string]any)["services"].([]any)
	found := false
	for _, s := range svcs {
		sm := s.(map[string]any)
		if sm["name"] == "core" {
			found = true
			if sm["state"] != "running" || sm["health"] != "healthy" || sm["mem_mb"].(float64) != 200 || sm["uptime_s"].(float64) < 80 {
				t.Errorf("core mal: %v", sm)
			}
		}
	}
	if !found || m["cloud"].(map[string]any)["state"] != "down" || m["cloud"].(map[string]any)["provider"] != "none" {
		t.Errorf("platform: %v", m)
	}

	if c, _, _, _ := e.do(t, "POST", "/api/platform/services/core/restart", ""); c != 200 {
		t.Fatalf("restart core: %d", c)
	}
	for _, n := range []string{"control", "dockerproxy", "db"} {
		for _, a := range []string{"stop", "restart", "start"} {
			c, m, _, _ := e.do(t, "POST", "/api/platform/services/"+n+"/"+a, "")
			if c != 403 || errCode(m) != "forbidden" {
				t.Errorf("%s/%s -> %d", n, a, c)
			}
		}
		if c, _, _, _ := e.do(t, "GET", "/api/platform/services/"+n+"/logs", ""); c != 403 {
			t.Errorf("logs %s -> %d", n, c)
		}
	}
	if c, _, _, _ := e.do(t, "POST", "/api/platform/services/merchantsim/explode", ""); c != 400 {
		t.Errorf("accion invalida: %d", c)
	}
	for _, n := range []string{"unknown", "..%2f..", "Core", "acquirer"} {
		if c, _, _, _ := e.do(t, "POST", "/api/platform/services/"+n+"/stop", ""); c != 404 {
			t.Errorf("%s -> %d", n, c)
		}
	}
	if got := e.docker.actions(); len(got) != 1 || got[0] != "core:restart" {
		t.Fatalf("acciones Docker inesperadas: %v", got)
	}
	if !strings.Contains(e.logs.String(), `"event":"service_action"`) {
		t.Error("falta service_action")
	}
}

func TestServiceLogsRedacted(t *testing.T) {
	e := setup(t, nil)
	c, m, raw, _ := e.do(t, "GET", "/api/platform/services/core/logs?tail=50", "")
	if c != 200 {
		t.Fatal(c)
	}
	lines := m["lines"].([]any)
	if len(lines) != 3 || lines[0] != "hello world" {
		t.Fatalf("lines: %v", lines)
	}
	if strings.Contains(string(raw), "supersecret123") || strings.Contains(string(raw), "abcdefgh12345678") {
		t.Fatal("logs con secretos")
	}
	if c, _, _, _ := e.do(t, "GET", "/api/platform/services/core/logs?tail=99999", ""); c != 400 {
		t.Errorf("tail grande: %d", c)
	}
}

func TestCloudConcurrencyAndResources(t *testing.T) {
	e := setup(t, nil)
	c, m, _, _ := e.do(t, "POST", "/api/cloud", `{"provider":"aws","compute":"ecs","region":"us-east-1","action":"apply"}`)
	if c != 202 {
		t.Fatalf("apply: %d %v", c, m)
	}
	id := m["job_id"].(string)
	// Mientras el job esta bloqueado: otra nube y la misma -> 409.
	for _, body := range []string{
		`{"provider":"azure","compute":"aks","region":"eastus","action":"apply"}`,
		`{"provider":"aws","compute":"ecs","region":"us-east-1","action":"apply"}`,
		`{"provider":"aws","compute":"ecs","region":"us-east-1","action":"destroy"}`,
	} {
		if c, m, _, _ := e.do(t, "POST", "/api/cloud", body); c != 409 || errCode(m) != "conflict" {
			t.Fatalf("esperaba 409: %d %v", c, m)
		}
	}
	_, pm, _, _ := e.do(t, "GET", "/api/platform", "")
	if st := pm["cloud"].(map[string]any)["state"]; st != "applying" {
		t.Errorf("estado durante apply: %v", st)
	}
	_ = os.WriteFile(e.gate, nil, 0o600)
	j := e.waitJob(t, id)
	if j["state"] != "ok" || j["kind"] != "cloud_apply" {
		t.Fatalf("job: %v", j)
	}
	_, pm, _, _ = e.do(t, "GET", "/api/platform", "")
	if st := pm["cloud"].(map[string]any); st["state"] != "up" || st["provider"] != "aws" || st["compute"] != "ecs" {
		t.Errorf("cloud: %v", st)
	}
	if got := e.docker.actions(); len(got) == 0 || got[0] != "localstack-aws:start" {
		t.Errorf("no arranco el emulador: %v", got)
	}
	_, rm, _, _ := e.do(t, "GET", "/api/cloud/resources", "")
	res := rm["resources"].([]any)
	if rm["provider"] != "aws" || len(res) != 2 || res[0].(map[string]any)["id"] != "key-1" || res[1].(map[string]any)["type"] != "aws_s3_bucket" {
		t.Errorf("resources: %v", rm)
	}
	// Otra nube mientras aws esta up -> 409; destroy valido.
	if c, _, _, _ := e.do(t, "POST", "/api/cloud", `{"provider":"azure","compute":"aks","region":"eastus","action":"apply"}`); c != 409 {
		t.Errorf("azure con aws up: %d", c)
	}
	c, m, _, _ = e.do(t, "POST", "/api/cloud", `{"provider":"aws","compute":"ecs","region":"us-east-1","action":"destroy"}`)
	if c != 202 {
		t.Fatalf("destroy: %d", c)
	}
	if j := e.waitJob(t, m["job_id"].(string)); j["state"] != "ok" {
		t.Fatalf("destroy job: %v", j)
	}
	_, pm, _, _ = e.do(t, "GET", "/api/platform", "")
	if pm["cloud"].(map[string]any)["state"] != "down" {
		t.Errorf("tras destroy: %v", pm["cloud"])
	}
	if got := e.docker.actions(); got[len(got)-1] != "localstack-aws:stop" {
		t.Errorf("no detuvo el emulador: %v", got)
	}
	if !strings.Contains(e.logs.String(), `"event":"cloud_apply_started"`) {
		t.Error("falta cloud_apply_started")
	}
	// Estado persistido.
	if b, err := os.ReadFile(filepath.Join(e.dataDir, "cloud.json")); err != nil || !strings.Contains(string(b), `"down"`) {
		t.Errorf("cloud.json: %v %s", err, b)
	}
}

func TestCloudValidation(t *testing.T) {
	e := setup(t, nil)
	for _, b := range []string{
		`{"provider":"gcp","compute":"ecs","region":"x","action":"apply"}`,
		`{"provider":"aws","compute":"aks","region":"us-east-1","action":"apply"}`,
		`{"provider":"aws","compute":"ecs","region":"us east; rm","action":"apply"}`,
		`{"provider":"aws","compute":"ecs","region":"us-east-1","action":"nuke"}`,
		`{"provider":"aws","compute":"ecs","region":"us-east-1","action":"apply","extra":1}`,
		`not json`,
	} {
		if c, _, _, _ := e.do(t, "POST", "/api/cloud", b); c != 400 {
			t.Errorf("%s -> %d", b, c)
		}
	}
	if c, _, _, _ := e.do(t, "POST", "/api/cloud", `{"provider":"aws","compute":"ecs","region":"us-east-1","action":"destroy"}`); c != 409 {
		t.Errorf("destroy sin nube: %d", c)
	}
	if c, _, _, _ := e.do(t, "POST", "/api/cloud", `{"x":"`+strings.Repeat("a", 70000)+`"}`); c != 413 {
		t.Errorf("cuerpo grande: %d", c)
	}
}

func TestCloudJobErrors(t *testing.T) {
	// Sin binario.
	e := setup(t, func(e *env, c *config.Config, cc *cloud.Config) { cc.Binaries = []string{"/nonexistent/tofu-xyz"} })
	_, m, _, _ := e.do(t, "POST", "/api/cloud", `{"provider":"aws","compute":"ecs","region":"us-east-1","action":"apply"}`)
	j := e.waitJob(t, m["job_id"].(string))
	if j["state"] != "error" || !strings.Contains(j["error"].(string), "OpenTofu") {
		t.Fatalf("sin binario: %v", j)
	}
	_, pm, _, _ := e.do(t, "GET", "/api/platform", "")
	if cl := pm["cloud"].(map[string]any); cl["state"] != "error" || cl["last_error"] == nil {
		t.Errorf("estado: %v", cl)
	}
	// Se puede reintentar tras el error (no queda busy) y destroy esta permitido.
	if c, _, _, _ := e.do(t, "POST", "/api/cloud", `{"provider":"aws","compute":"ecs","region":"us-east-1","action":"destroy"}`); c != 202 {
		t.Errorf("destroy tras error: %d", c)
	}

	// Emulador inexistente.
	e2 := setup(t, func(e *env, c *config.Config, cc *cloud.Config) { e.docker.noAWS = true })
	_, m, _, _ = e2.do(t, "POST", "/api/cloud", `{"provider":"aws","compute":"ecs","region":"us-east-1","action":"apply"}`)
	j = e2.waitJob(t, m["job_id"].(string))
	if j["state"] != "error" || !strings.Contains(j["error"].(string), "localstack-aws") {
		t.Fatalf("sin emulador: %v", j)
	}
}

func TestFindings(t *testing.T) {
	e := setup(t, nil)
	bad := []string{
		`{"title":"","severity":"high"}`,
		`{"title":"x","severity":"urgent"}`,
		`{"title":"x","severity":"high","status":"done"}`,
		`{"title":"x","severity":"high","tool":"../../etc"}`,
		`{"title":"x","severity":"high","unknown":1}`,
		`{"title":"x","severity":"high","evidence":"` + strings.Repeat("a", 10001) + `"}`,
	}
	for _, b := range bad {
		if c, _, _, _ := e.do(t, "POST", "/api/findings", b); c != 400 {
			t.Errorf("%.60s -> %d", b, c)
		}
	}
	c, f, _, _ := e.do(t, "POST", "/api/findings", `{"title":"TLS debil","severity":"high","control":"PCI DSS 4.2.1","tool":"zap","evidence":"x"}`)
	if c != 201 || f["status"] != "open" || f["fixed_at"] != nil {
		t.Fatalf("create: %d %v", c, f)
	}
	id := f["id"].(string)
	if c, f, _, _ := e.do(t, "PATCH", "/api/findings/"+id, `{"status":"fixed"}`); c != 200 || f["fixed_at"] == nil || f["verified_at"] != nil {
		t.Fatalf("patch fixed: %d %v", c, f)
	}
	if c, f, _, _ := e.do(t, "PATCH", "/api/findings/"+id, `{"status":"verified"}`); c != 200 || f["verified_at"] == nil {
		t.Fatalf("patch verified: %d %v", c, f)
	}
	if c, _, _, _ := e.do(t, "PATCH", "/api/findings/"+id, `{"severity":"bogus"}`); c != 400 {
		t.Errorf("patch severity: %d", c)
	}
	if c, _, _, _ := e.do(t, "PATCH", "/api/findings/f_0000000000000000", `{"status":"fixed"}`); c != 404 {
		t.Errorf("patch 404: %d", c)
	}
	if c, _, _, _ := e.do(t, "PATCH", "/api/findings/..%2f..", `{}`); c != 404 {
		t.Errorf("id invalido: %d", c)
	}
	_, _, raw, _ := e.do(t, "GET", "/api/findings", "")
	var list []map[string]any
	if json.Unmarshal(raw, &list) != nil || len(list) != 1 {
		t.Fatalf("list: %s", raw)
	}
	_, sm, _, _ := e.do(t, "GET", "/api/findings/summary", "")
	if sm["total"].(float64) != 1 || sm["by_status"].(map[string]any)["verified"].(float64) != 1 || sm["by_severity"].(map[string]any)["high"].(float64) != 1 {
		t.Errorf("summary: %v", sm)
	}
	if b, err := os.ReadFile(filepath.Join(e.dataDir, "findings.json")); err != nil || !strings.Contains(string(b), id) {
		t.Errorf("persistencia: %v", err)
	}
	if c, _, _, _ := e.do(t, "DELETE", "/api/findings/"+id, ""); c != 204 {
		t.Errorf("delete: %d", c)
	}
	if c, _, _, _ := e.do(t, "DELETE", "/api/findings/"+id, ""); c != 404 {
		t.Errorf("delete 2: %d", c)
	}
}

func TestFindingsConcurrent(t *testing.T) {
	e := setup(t, nil)
	var wg sync.WaitGroup
	for i := 0; i < 20; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			e.do(t, "POST", "/api/findings", `{"title":"c","severity":"low"}`)
		}()
	}
	wg.Wait()
	_, sm, _, _ := e.do(t, "GET", "/api/findings/summary", "")
	if sm["total"].(float64) != 20 {
		t.Errorf("total: %v", sm["total"])
	}
	b, _ := os.ReadFile(filepath.Join(e.dataDir, "findings.json"))
	var l []any
	if json.Unmarshal(b, &l) != nil || len(l) != 20 {
		t.Error("fichero inconsistente")
	}
}

func TestScenarios(t *testing.T) {
	e := setup(t, nil)
	_, _, raw, _ := e.do(t, "GET", "/api/scenarios", "")
	var l []map[string]any
	if json.Unmarshal(raw, &l) != nil || len(l) != 1 || l[0]["name"] != "basico" || l[0]["description"] != "Flujo feliz de prueba." || l[0]["payments"].(float64) != 5 {
		t.Fatalf("list: %s", raw)
	}
	for _, n := range []string{"../secret", "..%2fsecret", "/etc/passwd", "basico.yaml", "nope", `..\\secret`, "otro"} {
		body, _ := json.Marshal(map[string]string{"name": strings.ReplaceAll(n, "%2f", "/")})
		if c, _, _, _ := e.do(t, "POST", "/api/scenarios/run", string(body)); c != 404 {
			t.Errorf("name %q -> %d", n, c)
		}
	}
	if c, _, _, _ := e.do(t, "POST", "/api/scenarios/run", `{"name":"basico","yaml":"x"}`); c != 400 {
		t.Error("ambos campos")
	}
	if c, _, _, _ := e.do(t, "POST", "/api/scenarios/run", `{}`); c != 400 {
		t.Error("vacio")
	}
	c, m, _, _ := e.do(t, "POST", "/api/scenarios/run", `{"name":"basico"}`)
	if c != 202 {
		t.Fatal(c)
	}
	j := e.waitJob(t, m["job_id"].(string))
	if j["state"] != "ok" || j["kind"] != "scenario" || j["result"].(map[string]any)["approved"].(float64) != 5 {
		t.Fatalf("job: %v", j)
	}
	c, m, _, _ = e.do(t, "POST", "/api/scenarios/run", `{"yaml":"bad: true"}`)
	if c != 202 {
		t.Fatal(c)
	}
	j = e.waitJob(t, m["job_id"].(string))
	if j["state"] != "error" || !strings.Contains(j["error"].(string), "escenario malo") {
		t.Fatalf("job malo: %v", j)
	}
}

func TestProxies(t *testing.T) {
	e := setup(t, nil)
	if c, _, _, _ := e.do(t, "GET", "/api/payments?limit=10&status=APPROVED&evil=1", ""); c != 200 {
		t.Fatal(c)
	}
	if got := <-e.coreReq; got != "/admin/payments?limit=10&status=APPROVED|"+adminTok {
		t.Errorf("peticion a core: %q", got)
	}
	e.do(t, "GET", "/api/stats", "")
	if got := <-e.coreReq; got != "/admin/stats|"+adminTok {
		t.Errorf("stats: %q", got)
	}
	e.do(t, "GET", "/api/webhooks", "")
	if got := <-e.coreReq; got != "/admin/webhooks?limit=50|"+adminTok {
		t.Errorf("webhooks: %q", got)
	}
	for _, q := range []string{"limit=0", "limit=201", "limit=abc", "limit=-1", "status=HACK", "status=approved", "status=APPROVED%27%20OR%201%3D1"} {
		if c, _, _, _ := e.do(t, "GET", "/api/payments?"+q, ""); c != 400 {
			t.Errorf("%s -> %d", q, c)
		}
	}
	c, m, raw, _ := e.do(t, "GET", "/api/fraud", "")
	<-e.coreReq
	if c != 502 || errCode(m) != "upstream_error" || strings.Contains(string(raw), "NullPointer") {
		t.Errorf("error crudo filtrado: %d %s", c, raw)
	}
}

func TestAccess(t *testing.T) {
	e := setup(t, nil)
	c, m, _, _ := e.do(t, "GET", "/api/access", "")
	ms := m["merchants"].([]any)
	if c != 200 || len(ms) != 1 || ms[0].(map[string]any)["api_key"] != "lab_sk_demo1" || m["edge_url"] != "http://localhost:8080" {
		t.Errorf("access: %v", m)
	}
	if strings.Contains(e.logs.String(), "lab_sk_demo1") {
		t.Error("clave en logs")
	}
	if c, _, _, _ := e.do(t, "GET", "/api/access", "", "Authorization", ""); c != 401 {
		t.Error("access sin auth")
	}
}

func TestStaticSPA(t *testing.T) {
	e := setup(t, nil)
	get := func(p string) (int, string) {
		resp, err := http.Get(e.ts.URL + p)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		return resp.StatusCode, string(b)
	}
	if c, b := get("/"); c != 200 || !strings.Contains(b, "spa") {
		t.Errorf("/: %d", c)
	}
	if c, b := get("/pagos/detalle"); c != 200 || !strings.Contains(b, "spa") {
		t.Errorf("fallback: %d", c)
	}
	if c, b := get("/assets/a.js"); c != 200 || !strings.Contains(b, "console") {
		t.Errorf("asset: %d", c)
	}
	if c, _ := get("/assets/missing.js"); c != 404 {
		t.Errorf("asset faltante: %d", c)
	}
	if c, b := get("/..%2f..%2fsecret.yaml"); strings.Contains(b, "secreto") || c == 500 {
		t.Errorf("traversal: %d %s", c, b)
	}
	if c, b := get("/%2e%2e/%2e%2e/etc/passwd"); strings.Contains(b, "root:") {
		t.Errorf("traversal2: %d", c)
	}
	if c, _ := get("/api/nope"); c != 401 {
		t.Errorf("api desconocida sin auth: %d", c)
	}
	if c, _, _, _ := e.do(t, "GET", "/api/nope", ""); c != 404 {
		t.Errorf("api desconocida: %d", c)
	}
}

func TestConfigRejectsWeakToken(t *testing.T) {
	base := map[string]string{"LAB_CONTROL_TOKEN": ctrlTok, "LAB_ADMIN_TOKEN": adminTok}
	get := func(m map[string]string) func(string) string { return func(k string) string { return m[k] } }
	if _, err := config.Load(get(base)); err != nil {
		t.Fatal(err)
	}
	for name, mut := range map[string]map[string]string{
		"vacio":  {"LAB_CONTROL_TOKEN": ""},
		"corto":  {"LAB_CONTROL_TOKEN": "short"},
		"admin":  {"LAB_ADMIN_TOKEN": ""},
		"igual":  {"LAB_ADMIN_TOKEN": ctrlTok},
		"socket": {"DOCKER_HOST": "unix:///var/run/docker.sock"},
	} {
		m := map[string]string{}
		for k, v := range base {
			m[k] = v
		}
		for k, v := range mut {
			m[k] = v
		}
		if _, err := config.Load(get(m)); err == nil {
			t.Errorf("%s: debia fallar", name)
		}
	}
	c, _ := config.Load(get(map[string]string{"LAB_CONTROL_TOKEN": ctrlTok, "LAB_ADMIN_TOKEN": adminTok, "ALLOWED_SERVICES": "core,db,control,dockerproxy"}))
	if c.Allowed["db"] || c.Allowed["control"] || c.Allowed["dockerproxy"] || !c.Allowed["core"] {
		t.Errorf("protegidos en lista blanca: %v", c.Allowed)
	}
}

func TestLimitsValidation(t *testing.T) {
	e := setup(t, nil)
	for _, body := range []string{`{}`, `{"api_per_min":0}`, `{"api_per_min":2000000}`, `{"checkout_per_min":-5}`, `{"api_per_min":"mil"}`, `{"otro":1}`} {
		if c, _, _, _ := e.do(t, "PATCH", "/api/limits", body); c != 400 {
			t.Errorf("PATCH /api/limits %s -> %d, esperado 400", body, c)
		}
	}
	if c, _, _, _ := e.do(t, "PATCH", "/api/limits", `{"api_per_min":500}`, "Authorization", ""); c != 401 {
		t.Errorf("sin token debe dar 401, dio %d", c)
	}
	// Con valores validos la peticion llega al nucleo falso; lo importante: no es 400/401/403.
	if c, _, _, _ := e.do(t, "PATCH", "/api/limits", `{"api_per_min":500}`); c == 400 || c == 401 || c == 403 {
		t.Errorf("valor valido rechazado: %d", c)
	}
}

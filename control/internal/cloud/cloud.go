// Package cloud orquesta el emulador (contenedor localstack-*) y OpenTofu/Terraform.
package cloud

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"

	"paylab/control/internal/dockerapi"
	"paylab/control/internal/fsx"
	"paylab/control/internal/jobs"
	"paylab/control/internal/logx"
)

// Errores de validacion/conflicto mapeados por la API a 400 / 409.
var (
	ErrInvalid  = errors.New("peticion de nube invalida")
	ErrConflict = errors.New("conflicto de nube")
)

var regionRe = regexp.MustCompile(`^[a-z0-9]+(-[a-z0-9]+){0,3}$`)

var computeByProvider = map[string][]string{
	"aws":   {"ecs", "eks"},
	"azure": {"container_apps", "aks"},
}

var defaultRegion = map[string]string{"aws": "us-east-1", "azure": "eastus"}

// Request es el cuerpo de POST /api/cloud.
type Request struct {
	Provider string `json:"provider"`
	Compute  string `json:"compute"`
	Region   string `json:"region"`
	Action   string `json:"action"`
}

// State es el estado persistente de la nube.
type State struct {
	Provider  string     `json:"provider"`
	Compute   string     `json:"compute"`
	Region    string     `json:"region"`
	State     string     `json:"state"`
	LastError *string    `json:"last_error"`
	StartedAt *time.Time `json:"started_at"`
}

// Resource es un recurso del estado de OpenTofu.
type Resource struct {
	Type    string `json:"type"`
	Name    string `json:"name"`
	ID      string `json:"id"`
	Address string `json:"address,omitempty"`
}

// Config de Manager.
type Config struct {
	InfraDir      string
	DataDir       string
	Project       string
	PluginDir     string
	Binaries      []string // candidatos, por defecto tofu y terraform
	HealthTimeout time.Duration
	JobTimeout    time.Duration
	PollEvery     time.Duration
}

// Manager serializa las operaciones de nube (una a la vez).
type Manager struct {
	cfg  Config
	dock dockerapi.API
	jobs *jobs.Store
	log  *logx.Logger

	mu     sync.Mutex
	st     State
	busy   bool
	wg     sync.WaitGroup
	baseCt context.Context
}

// New crea el manager y carga el estado persistido.
func New(cfg Config, dock dockerapi.API, js *jobs.Store, log *logx.Logger) *Manager {
	if len(cfg.Binaries) == 0 {
		cfg.Binaries = []string{"tofu", "terraform"}
	}
	if cfg.HealthTimeout == 0 {
		cfg.HealthTimeout = 180 * time.Second
	}
	if cfg.JobTimeout == 0 {
		cfg.JobTimeout = 30 * time.Minute
	}
	if cfg.PollEvery == 0 {
		cfg.PollEvery = 2 * time.Second
	}
	m := &Manager{cfg: cfg, dock: dock, jobs: js, log: log, baseCt: context.Background()}
	m.st = State{Provider: "none", State: "down"}
	if b, err := os.ReadFile(m.statePath()); err == nil {
		var s State
		if json.Unmarshal(b, &s) == nil && s.State != "" {
			m.st = s
			switch s.State {
			case "starting", "applying", "destroying":
				msg := "operacion interrumpida por un reinicio del servicio control; revisa el estado y reintenta apply o destroy"
				m.st.State, m.st.LastError = "error", &msg
				m.persistLocked()
			}
		}
	}
	return m
}

// Wait espera a que terminen los trabajos en curso (tests / apagado).
func (m *Manager) Wait() { m.wg.Wait() }

func (m *Manager) statePath() string { return filepath.Join(m.cfg.DataDir, "cloud.json") }

func (m *Manager) persistLocked() {
	b, _ := json.MarshalIndent(m.st, "", "  ")
	if err := fsx.WriteAtomic(m.statePath(), b, 0o600); err != nil {
		m.log.Error("cloud_state_persist_failed", map[string]any{"error": err.Error()})
	}
}

func (m *Manager) set(f func(s *State)) {
	m.mu.Lock()
	defer m.mu.Unlock()
	f(&m.st)
	m.persistLocked()
}

// Status devuelve una copia del estado.
func (m *Manager) Status() State {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.st
}

// Validate normaliza y valida una peticion.
func Validate(r *Request) error {
	comps, ok := computeByProvider[r.Provider]
	if !ok {
		return fmt.Errorf("%w: provider debe ser aws o azure", ErrInvalid)
	}
	if r.Action != "apply" && r.Action != "destroy" {
		return fmt.Errorf("%w: action debe ser apply o destroy", ErrInvalid)
	}
	okc := false
	for _, c := range comps {
		okc = okc || c == r.Compute
	}
	if !okc {
		return fmt.Errorf("%w: compute para %s debe ser uno de %s", ErrInvalid, r.Provider, strings.Join(comps, ", "))
	}
	if r.Region == "" {
		r.Region = defaultRegion[r.Provider]
	}
	if len(r.Region) > 32 || !regionRe.MatchString(r.Region) {
		return fmt.Errorf("%w: region invalida", ErrInvalid)
	}
	return nil
}

// Submit valida, reserva el turno y lanza el job asincrono. Devuelve el id.
func (m *Manager) Submit(r Request) (string, error) {
	if err := Validate(&r); err != nil {
		return "", err
	}
	m.mu.Lock()
	if m.busy {
		m.mu.Unlock()
		return "", fmt.Errorf("%w: hay una operacion de nube en curso (estado %s)", ErrConflict, m.st.State)
	}
	active := m.st.Provider != "none" && m.st.Provider != "" && m.st.State != "down"
	if active && m.st.Provider != r.Provider {
		m.mu.Unlock()
		return "", fmt.Errorf("%w: la nube activa es %s; destruyela antes de usar %s", ErrConflict, m.st.Provider, r.Provider)
	}
	if r.Action == "destroy" && !active {
		m.mu.Unlock()
		return "", fmt.Errorf("%w: no hay nube activa que destruir", ErrConflict)
	}
	m.busy = true
	now := time.Now().UTC()
	kind, st := "cloud_apply", "starting"
	if r.Action == "destroy" {
		kind, st = "cloud_destroy", "destroying"
	}
	m.st = State{Provider: r.Provider, Compute: r.Compute, Region: r.Region, State: st, StartedAt: &now}
	if r.Action == "destroy" {
		m.st.Compute = orStr(m.st.Compute, r.Compute)
	}
	m.persistLocked()
	id := m.jobs.New(kind)
	m.mu.Unlock()

	m.log.Event("cloud_"+r.Action+"_started", map[string]any{"job_id": id, "provider": r.Provider, "compute": r.Compute, "region": r.Region})
	m.wg.Add(1)
	go func() {
		defer m.wg.Done()
		m.run(id, r)
	}()
	return id, nil
}

func orStr(a, b string) string {
	if a != "" {
		return a
	}
	return b
}

func (m *Manager) run(id string, r Request) {
	ctx, cancel := context.WithTimeout(m.baseCt, m.cfg.JobTimeout)
	defer cancel()
	err := m.steps(ctx, id, r)
	m.mu.Lock()
	defer m.mu.Unlock()
	m.busy = false
	if err != nil {
		if ctx.Err() == context.DeadlineExceeded {
			err = fmt.Errorf("tiempo maximo del job agotado (%s): %w", m.cfg.JobTimeout, err)
		}
		msg := err.Error()
		m.st.State, m.st.LastError = "error", &msg
		m.persistLocked()
		m.jobs.Log(id, "ERROR: "+msg)
		m.jobs.Finish(id, msg, nil)
		m.log.Error("cloud_"+r.Action+"_failed", map[string]any{"job_id": id, "provider": r.Provider, "error": msg})
		return
	}
	if r.Action == "destroy" {
		m.st = State{Provider: "none", State: "down"}
	} else {
		m.st.State, m.st.LastError = "up", nil
	}
	m.persistLocked()
	m.jobs.Finish(id, "", nil)
	m.log.Event("cloud_"+r.Action+"_finished", map[string]any{"job_id": id, "provider": r.Provider, "state": m.st.State})
}

func (m *Manager) steps(ctx context.Context, id string, r Request) error {
	bin, err := m.findBinary()
	if err != nil {
		return err
	}
	svc := "localstack-" + r.Provider
	m.jobs.Log(id, "Arrancando emulador "+svc)
	if err := m.ensureEmulator(ctx, id, svc, r.Provider); err != nil {
		return err
	}
	work, err := m.prepareWorkdir(r.Provider)
	if err != nil {
		return err
	}
	if r.Action == "apply" {
		m.set(func(s *State) { s.State = "applying" })
	}
	if err := m.tofu(ctx, id, bin, work, r, "init"); err != nil {
		return err
	}
	if r.Action == "apply" {
		if err := m.tofu(ctx, id, bin, work, r, "apply"); err != nil {
			return err
		}
		return nil
	}
	if err := m.tofu(ctx, id, bin, work, r, "destroy"); err != nil {
		return err
	}
	m.jobs.Log(id, "Deteniendo emulador "+svc)
	if cid, err := m.findService(ctx, svc); err == nil {
		if err := m.dock.Action(ctx, cid, "stop"); err != nil {
			m.jobs.Log(id, "aviso: no se pudo detener "+svc+": "+err.Error())
		}
	}
	return nil
}

func (m *Manager) findBinary() (string, error) {
	for _, b := range m.cfg.Binaries {
		if p, err := exec.LookPath(b); err == nil {
			return p, nil
		}
	}
	return "", fmt.Errorf("no se encontro el binario %s en el contenedor control: reconstruye la imagen con OpenTofu (ver control/Dockerfile, ARG TOFU_VERSION/TOFU_SHA256_*)", strings.Join(m.cfg.Binaries, " ni "))
}

func (m *Manager) findService(ctx context.Context, svc string) (string, error) {
	cs, err := m.dock.ListProject(ctx, m.cfg.Project)
	if err != nil {
		return "", fmt.Errorf("no se puede hablar con Docker (revisa DOCKER_HOST y el servicio dockerproxy): %v", err)
	}
	for _, c := range cs {
		if c.Service == svc {
			return c.ID, nil
		}
	}
	return "", fmt.Errorf("no existe el contenedor del servicio %s en el proyecto %s: crealo con `docker compose --profile <aws|azure> create %s` y reintenta", svc, m.cfg.Project, svc)
}

var authHintRe = regexp.MustCompile(`(?i)auth[ _-]?token|license|licence|activation`)

func (m *Manager) ensureEmulator(ctx context.Context, id, svc, provider string) error {
	cid, err := m.findService(ctx, svc)
	if err != nil {
		return err
	}
	if err := m.dock.Action(ctx, cid, "start"); err != nil {
		return fmt.Errorf("no se pudo arrancar %s: %v", svc, err)
	}
	deadline := time.Now().Add(m.cfg.HealthTimeout)
	var last dockerapi.Detail
	for {
		d, err := m.dock.Inspect(ctx, cid)
		if err != nil {
			return fmt.Errorf("no se pudo inspeccionar %s: %v", svc, err)
		}
		last = d
		if d.Running && (d.Health == "healthy" || d.Health == "") {
			m.jobs.Log(id, svc+" listo")
			return nil
		}
		exited := !d.Running && !d.Restarting
		if exited || time.Now().After(deadline) || ctx.Err() != nil {
			break
		}
		select {
		case <-ctx.Done():
		case <-time.After(m.cfg.PollEvery):
		}
	}
	// Fallo: recoger pistas de los logs del emulador.
	hint := ""
	lines, _ := m.dock.Logs(ctx, cid, 40)
	for _, l := range lines {
		m.jobs.Log(id, svc+": "+l)
		if authHintRe.MatchString(l) {
			hint = fmt.Sprintf(" Falta o es invalido LOCALSTACK_AUTH_TOKEN: definelo en .env (cuenta LocalStack) y recrea %s con `docker compose up -d --force-recreate %s`.", svc, svc)
		}
	}
	if provider == "azure" && hint == "" {
		hint = " (el emulador de Azure de LocalStack requiere LOCALSTACK_AUTH_TOKEN en .env)"
	}
	if !last.Running && !last.Restarting {
		return fmt.Errorf("el emulador %s se detuvo (codigo %d) antes de estar sano.%s", svc, last.ExitCode, hint)
	}
	return fmt.Errorf("el emulador %s no estuvo sano en %s (salud=%q).%s", svc, m.cfg.HealthTimeout, last.Health, hint)
}

// prepareWorkdir copia INFRA_DIR/<provider> a DATA_DIR/tf/<provider> conservando el estado.
func (m *Manager) prepareWorkdir(provider string) (string, error) {
	src := filepath.Join(m.cfg.InfraDir, provider)
	n := 0
	_ = filepath.WalkDir(src, func(p string, d os.DirEntry, err error) error {
		if err == nil && !d.IsDir() && strings.HasSuffix(p, ".tf") {
			n++
		}
		return nil
	})
	if n == 0 {
		return "", fmt.Errorf("no hay ficheros .tf en %s: monta ./infra en INFRA_DIR (/infra) y escribe el modulo de %s", src, provider)
	}
	dst := filepath.Join(m.cfg.DataDir, "tf", provider)
	if err := os.MkdirAll(dst, 0o700); err != nil {
		return "", fmt.Errorf("no se pudo crear el directorio de trabajo %s (volumen /data con escritura?): %v", dst, err)
	}
	ents, _ := os.ReadDir(dst)
	for _, e := range ents {
		n := e.Name()
		if strings.HasPrefix(n, "terraform.tfstate") || strings.HasPrefix(n, ".terraform") {
			continue
		}
		_ = os.RemoveAll(filepath.Join(dst, n))
	}
	if err := copyTree(src, dst, 0); err != nil {
		return "", fmt.Errorf("no se pudo copiar la infraestructura: %v", err)
	}
	_ = os.MkdirAll(filepath.Join(m.cfg.DataDir, "plugin-cache"), 0o700)
	return dst, nil
}

func copyTree(src, dst string, depth int) error {
	if depth > 6 {
		return nil
	}
	ents, err := os.ReadDir(src)
	if err != nil {
		return err
	}
	for _, e := range ents {
		name := e.Name()
		if name == ".git" || strings.HasPrefix(name, ".terraform") || strings.HasPrefix(name, "terraform.tfstate") {
			continue
		}
		s, d := filepath.Join(src, name), filepath.Join(dst, name)
		switch {
		case e.IsDir():
			if err := os.MkdirAll(d, 0o700); err != nil {
				return err
			}
			if err := copyTree(s, d, depth+1); err != nil {
				return err
			}
		case e.Type().IsRegular():
			b, err := os.ReadFile(s)
			if err != nil {
				return err
			}
			if err := os.WriteFile(d, b, 0o600); err != nil {
				return err
			}
		}
	}
	return nil
}

func (m *Manager) env(work, region string) []string {
	return []string{
		"PATH=" + os.Getenv("PATH"),
		"HOME=" + m.cfg.DataDir,
		"TMPDIR=/tmp",
		"TF_IN_AUTOMATION=1",
		"TF_INPUT=0",
		"CHECKPOINT_DISABLE=1",
		"TF_DATA_DIR=" + filepath.Join(work, ".terraform"),
		"TF_PLUGIN_CACHE_DIR=" + filepath.Join(m.cfg.DataDir, "plugin-cache"),
		// Credenciales ficticias: el emulador las acepta y nunca se usan contra una nube real.
		"AWS_ACCESS_KEY_ID=test", "AWS_SECRET_ACCESS_KEY=test", "AWS_DEFAULT_REGION=" + region,
	}
}

func varArgs(r Request) []string {
	return []string{
		"-var=compute=" + r.Compute,
		"-var=region=" + r.Region,
		"-var=use_emulator=true",
	}
}

func (m *Manager) tofu(ctx context.Context, id, bin, work string, r Request, sub string) error {
	args := []string{sub, "-input=false", "-no-color"}
	switch sub {
	case "init":
		if m.cfg.PluginDir != "" {
			args = append(args, "-plugin-dir="+m.cfg.PluginDir)
		}
	case "apply", "destroy":
		args = append(args, "-auto-approve")
		args = append(args, varArgs(r)...)
	}
	m.jobs.Log(id, "$ "+filepath.Base(bin)+" "+sub)
	cmd := exec.CommandContext(ctx, bin, args...)
	cmd.Dir = work
	cmd.Env = m.env(work, r.Region)
	w := &lineWriter{emit: func(l string) { m.jobs.Log(id, l) }}
	cmd.Stdout, cmd.Stderr = w, w
	cmd.WaitDelay = 5 * time.Second
	err := cmd.Run()
	w.flush()
	if err != nil {
		hint := ""
		if sub == "init" {
			hint = " (si falla la descarga de providers, el contenedor no tiene salida a internet: precarga un espejo y define TOFU_PLUGIN_DIR)"
		}
		return fmt.Errorf("%s %s fallo: %v%s", filepath.Base(bin), sub, err, hint)
	}
	return nil
}

type lineWriter struct {
	buf  []byte
	emit func(string)
}

func (w *lineWriter) Write(p []byte) (int, error) {
	w.buf = append(w.buf, p...)
	for {
		i := bytes.IndexByte(w.buf, '\n')
		if i < 0 {
			break
		}
		w.emit(strings.TrimRight(string(w.buf[:i]), "\r"))
		w.buf = w.buf[i+1:]
	}
	if len(w.buf) > 8192 {
		w.emit(string(w.buf))
		w.buf = nil
	}
	return len(p), nil
}

func (w *lineWriter) flush() {
	if len(w.buf) > 0 {
		w.emit(string(w.buf))
		w.buf = nil
	}
}

// Resources devuelve los recursos del estado actual (tofu show -json).
func (m *Manager) Resources(ctx context.Context) (string, []Resource, error) {
	st := m.Status()
	if st.Provider == "" || st.Provider == "none" || st.State == "down" {
		return "none", []Resource{}, nil
	}
	bin, err := m.findBinary()
	if err != nil {
		return st.Provider, nil, err
	}
	work := filepath.Join(m.cfg.DataDir, "tf", st.Provider)
	ctx, cancel := context.WithTimeout(ctx, 60*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, bin, "show", "-json", "-no-color")
	cmd.Dir = work
	cmd.Env = m.env(work, st.Region)
	cmd.WaitDelay = 3 * time.Second
	out, err := cmd.Output()
	if err != nil {
		return st.Provider, nil, fmt.Errorf("%s show fallo: %v", filepath.Base(bin), err)
	}
	res, err := ParseShow(out)
	return st.Provider, res, err
}

// ParseShow extrae los recursos gestionados de la salida de `tofu show -json`.
func ParseShow(b []byte) ([]Resource, error) {
	var doc struct {
		Values *struct {
			RootModule module `json:"root_module"`
		} `json:"values"`
	}
	if err := json.Unmarshal(b, &doc); err != nil {
		return nil, fmt.Errorf("salida de show no es JSON valido: %v", err)
	}
	out := []Resource{}
	if doc.Values != nil {
		collect(doc.Values.RootModule, &out)
	}
	return out, nil
}

type module struct {
	Resources []struct {
		Address string         `json:"address"`
		Mode    string         `json:"mode"`
		Type    string         `json:"type"`
		Name    string         `json:"name"`
		Values  map[string]any `json:"values"`
	} `json:"resources"`
	ChildModules []module `json:"child_modules"`
}

func collect(mod module, out *[]Resource) {
	for _, r := range mod.Resources {
		if r.Mode != "" && r.Mode != "managed" {
			continue
		}
		id := ""
		for _, k := range []string{"id", "arn", "name"} {
			if s, ok := r.Values[k].(string); ok && s != "" {
				id = s
				break
			}
		}
		*out = append(*out, Resource{Type: r.Type, Name: r.Name, ID: id, Address: r.Address})
	}
	for _, c := range mod.ChildModules {
		collect(c, out)
	}
}

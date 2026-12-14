// Comando control: plano de control del laboratorio PayLab (API + panel estatico) en :9300.
package main

import (
	"context"
	"fmt"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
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

func main() {
	if len(os.Args) > 1 && os.Args[1] == "healthcheck" {
		os.Exit(healthcheck())
	}
	log := logx.New("control")
	cfg, err := config.Load(os.Getenv)
	if err != nil {
		log.Error("config_invalid", map[string]any{"error": err.Error()})
		fmt.Fprintln(os.Stderr, "configuracion invalida:", err)
		os.Exit(1)
	}
	red := redact.New(cfg.SecretValues(os.Getenv)...)
	dock, err := dockerapi.New(cfg.DockerHost)
	if err != nil {
		log.Error("config_invalid", map[string]any{"error": err.Error()})
		os.Exit(1)
	}
	if err := os.MkdirAll(cfg.DataDir, 0o700); err != nil {
		log.Error("data_dir_failed", map[string]any{"error": err.Error()})
		os.Exit(1)
	}
	fs, err := findings.Open(filepath.Join(cfg.DataDir, "findings.json"))
	if err != nil {
		log.Error("findings_open_failed", map[string]any{"error": err.Error()})
		os.Exit(1)
	}
	js := jobs.NewStore(red)
	cm := cloud.New(cloud.Config{InfraDir: cfg.InfraDir, DataDir: cfg.DataDir, Project: cfg.Project,
		PluginDir: cfg.PluginDir, HealthTimeout: cfg.HealthTimeout, JobTimeout: cfg.JobTimeout}, dock, js, log)
	sc := &scenarios.Service{Dir: cfg.ScenariosDir, SimURL: cfg.MerchantSim, Timeout: cfg.ScenarioTO, Jobs: js, Log: log,
		HTTP: &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}}
	srv := api.New(&api.Server{Cfg: cfg, Log: log, Docker: dock, Cloud: cm, Jobs: js, Scen: sc, Findings: fs, Redact: red})

	hs := &http.Server{
		Addr:              cfg.Addr,
		Handler:           srv.Handler(),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		WriteTimeout:      90 * time.Second,
		IdleTimeout:       60 * time.Second,
		MaxHeaderBytes:    16 << 10,
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	go func() {
		<-ctx.Done()
		sctx, c := context.WithTimeout(context.Background(), 5*time.Second)
		defer c()
		_ = hs.Shutdown(sctx)
	}()
	log.Event("start", map[string]any{"addr": cfg.Addr, "project": cfg.Project, "panel_dir": cfg.PanelDir, "services": len(cfg.Allowed)})
	if err := hs.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		log.Error("listen_failed", map[string]any{"error": err.Error()})
		os.Exit(1)
	}
}

func healthcheck() int {
	addr := os.Getenv("CONTROL_ADDR")
	if addr == "" {
		addr = ":9300"
	}
	port := addr[lastColon(addr)+1:]
	c := http.Client{Timeout: 3 * time.Second}
	resp, err := c.Get("http://127.0.0.1:" + port + "/api/health")
	if err != nil {
		return 1
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return 1
	}
	return 0
}

func lastColon(s string) int {
	for i := len(s) - 1; i >= 0; i-- {
		if s[i] == ':' {
			return i
		}
	}
	return 0
}

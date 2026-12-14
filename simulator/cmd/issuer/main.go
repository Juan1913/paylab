// Comando issuer: emisor ficticio ISO 8583 (TCP :9300, solo red cde) y control interno HTTP (:9301, solo red mgmt).
package main

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"paylab/simulator/internal/issuer"
	"paylab/simulator/internal/logx"
)

func envStr(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func envInt(k string, def int) (int, bool) {
	if v := os.Getenv(k); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 0 {
			return n, true
		}
	}
	return def, false
}

func envRate(k string, def float64) (float64, bool) {
	if v := os.Getenv(k); v != "" {
		if f, err := strconv.ParseFloat(v, 64); err == nil && f >= 0 && f <= 1 {
			return f, true
		}
	}
	return def, false
}

func envBool(k string) (bool, bool) {
	switch strings.ToLower(os.Getenv(k)) {
	case "1", "true", "yes":
		return true, true
	case "0", "false", "no":
		return false, true
	}
	return false, false
}

// profileFrom lee <prefix>LATENCY_P50_MS... Devuelve ok=true si se definio alguna variable.
func profileFrom(base issuer.Profile, p50, p95, er, tr, down string) (issuer.Profile, bool) {
	any := false
	if v, ok := envInt(p50, 0); ok {
		base.P50MS, any = v, true
	}
	if v, ok := envInt(p95, 0); ok {
		base.P95MS, any = v, true
	}
	if v, ok := envRate(er, 0); ok {
		base.ErrorRate, any = v, true
	}
	if v, ok := envRate(tr, 0); ok {
		base.TimeoutRate, any = v, true
	}
	if v, ok := envBool(down); ok {
		base.Down, any = v, true
	}
	return base, any
}

func main() {
	addr := envStr("ISSUER_ADDR", ":9300")
	if len(os.Args) > 1 && os.Args[1] == "healthcheck" {
		os.Exit(healthcheck(addr))
	}
	log := logx.New("issuer")

	cfg := issuer.Config{ControlToken: os.Getenv("ISSUER_CONTROL_TOKEN"), Overrides: map[string]issuer.Profile{}}
	if v, ok := envBool("ISSUER_DOWN"); ok {
		cfg.Down = v
	}
	srv := issuer.New(cfg, log)
	// Parametros globales (ISSUER_LATENCY_P50_MS...) se aplican a todos los emisores; ISSUER_<ID>_* los pisan por emisor.
	for _, id := range issuer.IDs() {
		U := strings.ToUpper(id)
		p, _ := profileFrom(srv.Profile(id), "ISSUER_LATENCY_P50_MS", "ISSUER_LATENCY_P95_MS", "ISSUER_ERROR_RATE", "ISSUER_TIMEOUT_RATE", "ISSUER_ALL_DOWN")
		p, _ = profileFrom(p, "ISSUER_"+U+"_P50_MS", "ISSUER_"+U+"_P95_MS", "ISSUER_"+U+"_ERROR_RATE", "ISSUER_"+U+"_TIMEOUT_RATE", "ISSUER_"+U+"_DOWN")
		srv.SetProfile(id, p)
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	l, err := net.Listen("tcp", addr)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}

	// Control: solo en la IP de la red mgmt. En Docker, el alias "issuer-ctl" existe solo en mgmt y resuelve a nuestra IP en esa red.
	ctlAddr := os.Getenv("ISSUER_CTL_ADDR")
	if ctlAddr == "" {
		port := envStr("ISSUER_CTL_PORT", "9301")
		host := ""
		for i := 0; i < 10 && host == ""; i++ {
			if ips, err := net.LookupHost("issuer-ctl"); err == nil && len(ips) > 0 {
				host = ips[0]
			} else {
				time.Sleep(300 * time.Millisecond)
			}
		}
		if host == "" {
			log.Event("control_bind_warning", map[string]any{"detail": "alias issuer-ctl no resuelve; control en todas las interfaces (protegido por token)"})
		}
		ctlAddr = net.JoinHostPort(host, port)
	}
	if cfg.ControlToken == "" {
		log.Event("control_disabled", map[string]any{"detail": "ISSUER_CONTROL_TOKEN vacio"})
	}
	hs := &http.Server{Addr: ctlAddr, Handler: srv.ControlHandler(), ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout: 10 * time.Second, WriteTimeout: 10 * time.Second, IdleTimeout: 30 * time.Second}
	go func() {
		if err := hs.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			log.Event("control_error", map[string]any{"detail": err.Error()})
		}
	}()
	go func() {
		<-ctx.Done()
		sctx, c := context.WithTimeout(context.Background(), 3*time.Second)
		defer c()
		_ = hs.Shutdown(sctx)
	}()
	log.Event("start", map[string]any{"addr": addr, "control_addr": ctlAddr, "down": cfg.Down})
	if err := srv.Serve(ctx, l); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

// healthcheck: basta con que el puerto ISO acepte conexiones TCP (no se envia trafico).
func healthcheck(addr string) int {
	port := addr
	for i := len(addr) - 1; i >= 0; i-- {
		if addr[i] == ':' {
			port = addr[i+1:]
			break
		}
	}
	c, err := net.DialTimeout("tcp", "127.0.0.1:"+port, 3*time.Second)
	if err != nil {
		return 1
	}
	_ = c.Close()
	return 0
}

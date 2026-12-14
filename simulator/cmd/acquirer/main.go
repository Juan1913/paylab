// Comando acquirer: adquirente simulado en :9100 (HTTP hacia el nucleo, ISO 8583 hacia el emisor).
package main

import (
	"context"
	"fmt"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"

	"paylab/simulator/internal/acquirer"
	"paylab/simulator/internal/logx"
)

func envInt(k string, def int) int {
	if v := os.Getenv(k); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 0 {
			return n
		}
	}
	return def
}

func envStr(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func main() {
	addr := os.Getenv("ACQ_ADDR")
	if addr == "" {
		addr = ":9100"
	}
	if len(os.Args) > 1 && os.Args[1] == "healthcheck" {
		os.Exit(healthcheck(addr))
	}
	cfg := acquirer.Config{
		LatencyMS:       envInt("ACQ_LATENCY_MS", 20),
		JitterPct:       envInt("ACQ_JITTER_PCT", 30),
		IssuerTimeout:   time.Duration(envInt("ACQ_ISSUER_TIMEOUT_MS", 2000)) * time.Millisecond,
		ReversalTimeout: time.Duration(envInt("ACQ_REVERSAL_TIMEOUT_MS", 800)) * time.Millisecond,
		ReversalRetries: envInt("ACQ_REVERSAL_RETRIES", 1),
		StandIn:         envStr("ACQ_STANDIN", "off"),
		StandInLimit:    int64(envInt("ACQ_STANDIN_LIMIT", 100000)),
		MsgType:         envStr("ACQ_MSG_TYPE", "0200"),
	}
	if cfg.StandIn != "off" && cfg.StandIn != "approve" {
		fmt.Fprintln(os.Stderr, "ACQ_STANDIN debe ser off|approve")
		os.Exit(2)
	}
	if cfg.MsgType != "0100" && cfg.MsgType != "0200" {
		fmt.Fprintln(os.Stderr, "ACQ_MSG_TYPE debe ser 0100|0200")
		os.Exit(2)
	}
	if v := os.Getenv("ACQ_ERROR_RATE"); v != "" {
		if f, err := strconv.ParseFloat(v, 64); err == nil && f >= 0 && f <= 1 {
			cfg.ErrorRate = f
		}
	}
	log := logx.New("acquirer")
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	var srv0 *acquirer.Server
	link := acquirer.NewLink(acquirer.LinkConfig{
		Addr:         envStr("ACQ_ISSUER_ADDR", "issuer:9300"),
		EchoInterval: time.Duration(envInt("ACQ_ECHO_INTERVAL_S", 30)) * time.Second,
		NextSTAN:     func() string { return srv0.NextSTAN() },
	}, log)
	srv0 = acquirer.New(cfg, link, log)
	go link.Run(ctx)
	go func() {
		t := time.NewTicker(time.Duration(envInt("ACQ_METRICS_INTERVAL_S", 30)) * time.Second)
		defer t.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-t.C:
				srv0.LogMetrics(link)
			}
		}
	}()
	srv := &http.Server{
		Addr:              addr,
		Handler:           srv0.Handler(),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      30 * time.Second,
		IdleTimeout:       60 * time.Second,
	}
	go func() {
		<-ctx.Done()
		sctx, c := context.WithTimeout(context.Background(), 5*time.Second)
		defer c()
		_ = srv.Shutdown(sctx)
	}()
	log.Event("start", map[string]any{"addr": addr, "latency_ms": cfg.LatencyMS, "jitter_pct": cfg.JitterPct, "issuer_addr": envStr("ACQ_ISSUER_ADDR", "issuer:9300"),
		"issuer_timeout_ms": cfg.IssuerTimeout.Milliseconds(), "standin": cfg.StandIn, "msg_type": cfg.MsgType})
	if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func healthcheck(addr string) int {
	port := addr
	for i := len(addr) - 1; i >= 0; i-- {
		if addr[i] == ':' {
			port = addr[i+1:]
			break
		}
	}
	c := http.Client{Timeout: 3 * time.Second}
	resp, err := c.Get("http://127.0.0.1:" + port + "/health")
	if err != nil {
		return 1
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return 1
	}
	return 0
}

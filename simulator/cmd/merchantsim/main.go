// Comando merchantsim: comercios virtuales, receptor de webhooks y ejecutor de escenarios.
//
//	merchantsim                    # servidor :9200 (por defecto)
//	merchantsim serve
//	merchantsim run -f scenario.yaml [-core URL] [-events URL]
//	merchantsim healthcheck
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	_ "paylab/simulator/internal/driver/all"
	"paylab/simulator/internal/logx"
	"paylab/simulator/internal/merchant"
	"paylab/simulator/internal/scenario"
)

func main() {
	cmd := "serve"
	args := os.Args[1:]
	if len(args) > 0 {
		cmd, args = args[0], args[1:]
	}
	switch cmd {
	case "serve":
		os.Exit(serve())
	case "run":
		os.Exit(runCLI(args))
	case "healthcheck":
		os.Exit(healthcheck())
	default:
		fmt.Fprintln(os.Stderr, "uso: merchantsim [serve | run -f escenario.yaml | healthcheck]")
		os.Exit(2)
	}
}

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func newRunner(log *logx.Logger, src scenario.EventSource, coreURL string) *scenario.Runner {
	return &scenario.Runner{
		CoreURL:         coreURL,
		Merchants:       merchant.FromEnv(),
		Events:          src,
		Log:             log,
		RewriteCheckout: env("CHECKOUT_REWRITE_HOST", "true") != "false",
	}
}

func serve() int {
	addr := env("MERCHANTSIM_ADDR", ":9200")
	log := logx.New("merchantsim")
	ms := merchant.FromEnv()
	rcv := merchant.NewReceiver(ms, log)
	mux := http.NewServeMux()
	rcv.Register(mux)

	runner := newRunner(log, func(_ context.Context, id string) ([]merchant.Event, error) {
		return rcv.Store.List(id, ""), nil
	}, env("CORE_URL", "http://core:8080"))
	mux.HandleFunc("POST /run", func(w http.ResponseWriter, r *http.Request) {
		body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 1<<20))
		if err != nil {
			jsonErr(w, 413, "body too large")
			return
		}
		var ov scenario.Overrides
		q := r.URL.Query()
		if v := q.Get("tpm"); v != "" {
			f, perr := strconv.ParseFloat(v, 64)
			if perr != nil || f <= 0 {
				jsonErr(w, 400, "tpm debe ser un numero > 0")
				return
			}
			ov.TPM = &f
		}
		if v := q.Get("duration_seconds"); v != "" {
			n, perr := strconv.Atoi(v)
			if perr != nil || n < 1 {
				jsonErr(w, 400, "duration_seconds debe ser un entero >= 1")
				return
			}
			ov.DurationSeconds = &n
		}
		ov.Arrival, ov.Profile, ov.Merchant = q.Get("arrival"), q.Get("profile"), q.Get("merchant")
		sc, err := scenario.ParseWith(body, ov)
		if err != nil {
			jsonErr(w, 400, err.Error())
			return
		}
		sum, err := runner.Run(r.Context(), sc)
		if sum == nil {
			jsonErr(w, 422, err.Error())
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(sum)
	})

	srv := &http.Server{Addr: addr, Handler: mux, ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout: 30 * time.Second, IdleTimeout: 60 * time.Second} // sin WriteTimeout: /run es largo
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	go func() {
		<-ctx.Done()
		sctx, c := context.WithTimeout(context.Background(), 5*time.Second)
		defer c()
		_ = srv.Shutdown(sctx)
	}()
	ids := []string{}
	for id := range ms {
		ids = append(ids, id)
	}
	log.Event("start", map[string]any{"addr": addr, "merchants": ids})
	if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		fmt.Fprintln(os.Stderr, err)
		return 1
	}
	return 0
}

func jsonErr(w http.ResponseWriter, code int, msg string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(map[string]any{"error": map[string]string{"code": "invalid_request", "message": msg}})
}

func runCLI(args []string) int {
	fs := flag.NewFlagSet("run", flag.ExitOnError)
	file := fs.String("f", "", "archivo de escenario (YAML o JSON)")
	core := fs.String("core", env("CORE_URL", "http://core:8080"), "URL del nucleo")
	events := fs.String("events", env("MERCHANTSIM_URL", "http://127.0.0.1:9200"), "URL del receptor de webhooks (GET /events); vacio = no verificar")
	tpm := fs.Float64("tpm", 0, "transacciones por minuto (sustituye al ritmo del escenario; exige -duration)")
	dur := fs.Int("duration", 0, "duracion en segundos (con -tpm fija el numero de pagos)")
	arrival := fs.String("arrival", "", "llegada: constant | poisson")
	profile := fs.String("profile", "", "perfil de proveedor (sustituye al del escenario)")
	merch := fs.String("merchant", "", "comercio virtual 1 o 2 (sustituye al del escenario)")
	_ = fs.Parse(args)
	if *file == "" {
		fmt.Fprintln(os.Stderr, "falta -f escenario.yaml")
		return 2
	}
	data, err := os.ReadFile(*file)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		return 2
	}
	var ov scenario.Overrides
	if *tpm > 0 {
		ov.TPM = tpm
	}
	if *dur > 0 {
		ov.DurationSeconds = dur
	}
	ov.Arrival, ov.Profile, ov.Merchant = *arrival, *profile, *merch
	sc, err := scenario.ParseWith(data, ov)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		return 2
	}
	var src scenario.EventSource
	if *events != "" {
		src = httpEvents(strings.TrimRight(*events, "/"))
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	sum, err := newRunner(logx.NewWriter("merchantsim", os.Stderr), src, *core).Run(ctx, sc)
	if sum == nil {
		fmt.Fprintln(os.Stderr, err)
		return 1
	}
	enc := json.NewEncoder(os.Stdout)
	enc.SetIndent("", "  ")
	_ = enc.Encode(sum)
	if sum.Errors > 0 || sum.Mismatches > 0 {
		return 3
	}
	return 0
}

func httpEvents(base string) scenario.EventSource {
	c := &http.Client{Timeout: 5 * time.Second}
	return func(ctx context.Context, id string) ([]merchant.Event, error) {
		req, _ := http.NewRequestWithContext(ctx, "GET", base+"/events?merchant="+id, nil)
		resp, err := c.Do(req)
		if err != nil {
			return nil, err
		}
		defer resp.Body.Close()
		if resp.StatusCode != 200 {
			return nil, fmt.Errorf("events: http %d", resp.StatusCode)
		}
		var out struct {
			Events []merchant.Event `json:"events"`
		}
		if err := json.NewDecoder(io.LimitReader(resp.Body, 64<<20)).Decode(&out); err != nil {
			return nil, err
		}
		return out.Events, nil
	}
}

func healthcheck() int {
	addr := env("MERCHANTSIM_ADDR", ":9200")
	port := addr[strings.LastIndex(addr, ":")+1:]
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

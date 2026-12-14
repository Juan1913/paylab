package scenario

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"paylab/simulator/internal/driver"
	"paylab/simulator/internal/driver/generic"
	"paylab/simulator/internal/logx"
	"paylab/simulator/internal/merchant"
	"paylab/simulator/internal/webhook"
)

// fakeCore imita lo justo del nucleo: API, checkout con CSRF/cookies, 3DS y webhooks firmados.
type fakeCore struct {
	ips      map[string][]string // ruta -> X-Real-IP recibidos
	mu       sync.Mutex
	sessions map[string]*fs
	hookURL  string
	whsec    string
	srv      *httptest.Server
}

type fs struct{ pan, status string }

func newFakeCore(hookURL, whsec string) *fakeCore {
	f := &fakeCore{sessions: map[string]*fs{}, ips: map[string][]string{}, hookURL: hookURL, whsec: whsec}
	mux := http.NewServeMux()
	f.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		kind := "client"
		if strings.HasPrefix(r.URL.Path, "/v1/") {
			kind = "merchant"
		}
		key := kind
		if kind == "client" {
			key = "client:" + strings.Split(r.URL.Path, "/")[2]
		}
		f.mu.Lock()
		f.ips[key] = append(f.ips[key], r.Header.Get("X-Real-IP"))
		f.ips[kind+"*"] = append(f.ips[kind+"*"], r.Header.Get("X-Real-IP"))
		f.mu.Unlock()
		mux.ServeHTTP(w, r)
	}))
	mux.HandleFunc("POST /v1/sessions", func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer lab_sk_t" || r.Header.Get("Idempotency-Key") == "" {
			http.Error(w, `{"error":{"code":"unauthorized"}}`, 401)
			return
		}
		f.mu.Lock()
		id := fmt.Sprintf("ses_%026d", len(f.sessions))
		f.sessions[id] = &fs{status: "CREATED"}
		f.mu.Unlock()
		w.WriteHeader(201)
		// host publico "falso": el runner debe reescribirlo al de CoreURL
		_ = json.NewEncoder(w).Encode(map[string]any{"id": id, "status": "CREATED", "checkout_url": "http://localhost:1/checkout/" + id + "?t=tok"})
	})
	mux.HandleFunc("GET /v1/sessions/{id}", func(w http.ResponseWriter, r *http.Request) {
		f.mu.Lock()
		s := f.sessions[r.PathValue("id")]
		st := s.status
		f.mu.Unlock()
		_ = json.NewEncoder(w).Encode(map[string]any{"id": r.PathValue("id"), "status": st})
	})
	mux.HandleFunc("GET /checkout/{id}", func(w http.ResponseWriter, r *http.Request) {
		http.SetCookie(w, &http.Cookie{Name: "sid", Value: "c-" + r.PathValue("id"), Path: "/"})
		fmt.Fprintf(w, `<form method="post" action="/checkout/%s/pay"><input type="hidden" name="_csrf" value="CS&amp;1"><input name="pan"></form>`, r.PathValue("id"))
	})
	mux.HandleFunc("POST /checkout/{id}/pay", func(w http.ResponseWriter, r *http.Request) {
		id := r.PathValue("id")
		c, err := r.Cookie("sid")
		_ = r.ParseForm()
		if err != nil || c.Value != "c-"+id || r.PostForm.Get("_csrf") != "CS&1" {
			http.Error(w, "csrf", 403)
			return
		}
		f.mu.Lock()
		f.sessions[id].pan = r.PostForm.Get("pan")
		f.mu.Unlock()
		if r.PostForm.Get("pan") == "4000002500003155" {
			http.Redirect(w, r, "/checkout/"+id+"/3ds", 303)
			return
		}
		f.finish(id, r.PostForm.Get("pan") == "4242424242424242")
		http.Redirect(w, r, "https://merchant.invalid/return?session_id="+id, 303)
	})
	mux.HandleFunc("GET /checkout/{id}/3ds", func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprintf(w, `<form method='post'><input type='hidden' name='_csrf' value='CS&amp;1'><input name="otp"></form>`)
	})
	mux.HandleFunc("POST /checkout/{id}/3ds", func(w http.ResponseWriter, r *http.Request) {
		_ = r.ParseForm()
		f.finish(r.PathValue("id"), r.PostForm.Get("otp") == "123456" && r.PostForm.Get("_csrf") == "CS&1")
		http.Redirect(w, r, "https://merchant.invalid/return", 303)
	})
	return f
}

func (f *fakeCore) finish(id string, ok bool) {
	st, typ := "DECLINED", "payment.declined"
	if ok {
		st, typ = "APPROVED", "payment.approved"
	}
	f.mu.Lock()
	f.sessions[id].status = st
	f.mu.Unlock()
	body := fmt.Sprintf(`{"id":"evt_%s","type":"%s","created":1,"data":{"session_id":"%s","status":"%s"}}`, id, typ, id, st)
	go func() {
		req, _ := http.NewRequest("POST", f.hookURL, strings.NewReader(body))
		req.Header.Set("Lab-Event-Id", "evt_"+id)
		req.Header.Set("Lab-Signature", webhook.Sign(f.whsec, time.Now().Unix(), []byte(body)))
		if resp, err := http.DefaultClient.Do(req); err == nil {
			resp.Body.Close()
		}
	}()
}

func TestRunnerEndToEnd(t *testing.T) {
	logs := logx.NewWriter("merchantsim", &strings.Builder{})
	ms := map[string]*merchant.Merchant{"1": {ID: "1", Key: "lab_sk_t", WhSec: "whsec_t", ReturnURL: "https://merchant.invalid/return"}}
	rcv := merchant.NewReceiver(ms, logs)
	mux := http.NewServeMux()
	rcv.Register(mux)
	hook := httptest.NewServer(mux)
	defer hook.Close()
	core := newFakeCore(hook.URL+"/webhooks/1", "whsec_t")
	defer core.srv.Close()

	sc, err := Parse([]byte(`
name: t
payments: 30
concurrency: 5
rate_per_sec: 500
webhook_wait_seconds: 5
cards:
  - {pan: "4242424242424242", weight: 6, expect: APPROVED}
  - {pan: "4000000000000002", weight: 2, expect: DECLINED}
  - {pan: "4000002500003155", weight: 2, three_ds: true, expect: APPROVED}
`))
	if err != nil {
		t.Fatal(err)
	}
	r := &Runner{CoreURL: core.srv.URL, Merchants: ms, Log: logs, RewriteCheckout: true,
		Events: func(_ context.Context, id string) ([]merchant.Event, error) { return rcv.Store.List(id, ""), nil }}
	sum, err := r.Run(context.Background(), sc)
	if err != nil {
		t.Fatal(err)
	}
	if sum.Completed != 30 || sum.Errors != 0 || sum.Mismatches != 0 {
		t.Fatalf("%+v", sum)
	}
	if sum.ByStatus["APPROVED"]+sum.ByStatus["DECLINED"] != 30 || sum.ByStatus["DECLINED"] == 0 && sum.ThreeDS.Seen == 0 {
		t.Fatalf("estados: %+v", sum.ByStatus)
	}
	if sum.ThreeDS.Seen != sum.ThreeDS.Expected {
		t.Fatalf("3ds: %+v", sum.ThreeDS)
	}
	if !sum.Webhooks.Checked || sum.Webhooks.Expected != 30 || sum.Webhooks.Received != 30 {
		t.Fatalf("webhooks: %+v", sum.Webhooks)
	}
	if sum.LatencyMS.P95 < sum.LatencyMS.P50 {
		t.Fatalf("percentiles: %+v", sum.LatencyMS)
	}
}

func TestCardTestingGeneratesDistinctCards(t *testing.T) {
	sc, _ := Parse([]byte("type: card_testing\npayments: 5\n"))
	st := &state{sc: sc}
	seen := map[string]bool{}
	for i := 0; i < 200; i++ {
		c := st.randomCard()
		if len(c.PAN) != 16 || !strings.HasPrefix(c.PAN, "400000") {
			t.Fatalf("pan %s", c.PAN)
		}
		seen[c.PAN] = true
	}
	if len(seen) < 190 {
		t.Fatalf("poca variedad: %d", len(seen))
	}
	if sc.Amount.Max != 500 {
		t.Fatalf("importe pequeno por defecto: %+v", sc.Amount)
	}
}

func TestPercentile(t *testing.T) {
	s := []int64{10, 20, 30, 40, 50, 60, 70, 80, 90, 100}
	if Percentile(s, 50) != 50 || Percentile(s, 95) != 100 || Percentile(nil, 50) != 0 {
		t.Fatal("percentil")
	}
}

func runIPs(t *testing.T, yaml string) *fakeCore {
	t.Helper()
	ms := map[string]*merchant.Merchant{"1": {ID: "1", Key: "lab_sk_t", WhSec: "w", ReturnURL: "https://merchant.invalid/r"}}
	core := newFakeCore("http://127.0.0.1:1/x", "w")
	t.Cleanup(core.srv.Close)
	sc, err := Parse([]byte(yaml))
	if err != nil {
		t.Fatal(err)
	}
	r := &Runner{CoreURL: core.srv.URL, Merchants: ms, RewriteCheckout: true}
	if _, err := r.Run(context.Background(), sc); err != nil {
		t.Fatal(err)
	}
	return core
}

func docIP(ip string) bool {
	return strings.HasPrefix(ip, "198.51.100.") || strings.HasPrefix(ip, "203.0.113.")
}

func distinct(v []string) map[string]bool {
	m := map[string]bool{}
	for _, x := range v {
		m[x] = true
	}
	return m
}

func TestXRealIPPerPaymentAndNotOnMerchantCalls(t *testing.T) {
	core := runIPs(t, "payments: 20\nconcurrency: 4\nexpect_webhooks: false\n")
	for _, ip := range core.ips["merchant*"] {
		if ip != "" {
			t.Fatalf("X-Real-IP en llamada de comercio: %s", ip)
		}
	}
	if len(core.ips["merchant*"]) == 0 {
		t.Fatal("sin llamadas de comercio")
	}
	// por pago: GET checkout y POST pay comparten IP (2 peticiones por pago)
	all := core.ips["client*"]
	if len(all) != 40 {
		t.Fatalf("peticiones cliente: %d", len(all))
	}
	for _, ip := range all {
		if !docIP(ip) {
			t.Fatalf("IP fuera de RFC 5737: %q", ip)
		}
	}
	if len(distinct(all)) < 10 {
		t.Fatalf("poca variedad de IP: %d", len(distinct(all)))
	}
}

func TestXRealIPStableDuring3DS(t *testing.T) {
	core := runIPs(t, "payments: 1\nexpect_webhooks: false\ncards: [{pan: \"4000002500003155\"}]\n")
	all := core.ips["client*"] // GET, POST pay, GET 3ds, POST 3ds
	if len(all) != 4 || len(distinct(all)) != 1 || !docIP(all[0]) {
		t.Fatalf("%v", all)
	}
}

func TestClientIPsPool(t *testing.T) {
	core := runIPs(t, "payments: 40\nclient_ips: 3\nexpect_webhooks: false\n")
	if n := len(distinct(core.ips["client*"])); n < 1 || n > 3 {
		t.Fatalf("IPs distintas: %d", n)
	}
}

func TestCardTestingFixedSourceIP(t *testing.T) {
	core := runIPs(t, "type: card_testing\npayments: 10\nexpect_webhooks: false\n")
	d := distinct(core.ips["client*"])
	if len(d) != 1 || !d["203.0.113.77"] {
		t.Fatalf("%v", d)
	}
	core = runIPs(t, "type: card_testing\npayments: 5\nsource_ip: 198.51.100.9\nexpect_webhooks: false\n")
	if d := distinct(core.ips["client*"]); len(d) != 1 || !d["198.51.100.9"] {
		t.Fatalf("%v", d)
	}
}

func TestIPValidation(t *testing.T) {
	for _, in := range []string{"source_ip: nope", "client_ips: 501", "client_ips: -1"} {
		if _, err := Parse([]byte(in)); err == nil {
			t.Errorf("deberia fallar: %s", in)
		}
	}
}

// locDriver envuelve al generico y guarda el Location que recibe Finish.
type locDriver struct {
	*generic.Driver
	mu  sync.Mutex
	loc []string
}

func (d *locDriver) Profile() string { return "locprof" }
func (d *locDriver) Merchants(func(string) string) map[string]*driver.Merchant {
	return map[string]*driver.Merchant{"1": {ID: "1", Profile: "locprof", ReturnURL: "https://merchant.invalid/return", Cred: map[string]string{"key": "lab_sk_t"}}}
}
func (d *locDriver) Finish(_ context.Context, _ driver.Env, _ *driver.Merchant, _ *driver.Created, loc string) error {
	d.mu.Lock()
	d.loc = append(d.loc, loc)
	d.mu.Unlock()
	return nil
}

// El Location de la redireccion final al comercio debe llegar a Driver.Finish (Transbank hace su commit con el).
func TestFinishReceivesReturnLocation(t *testing.T) {
	core := newFakeCore("http://127.0.0.1:1/x", "w")
	defer core.srv.Close()
	d := &locDriver{Driver: generic.New()}
	driver.Register(d)
	sc, err := Parse([]byte("profile: locprof\npayments: 3\nexpect_webhooks: false\n"))
	if err != nil {
		t.Fatal(err)
	}
	r := &Runner{CoreURL: core.srv.URL, RewriteCheckout: true}
	sum, err := r.Run(context.Background(), sc)
	if err != nil || sum.Completed != 3 {
		t.Fatalf("run: %v %+v", err, sum)
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	if len(d.loc) != 3 {
		t.Fatalf("Finish llamado %d veces", len(d.loc))
	}
	for _, l := range d.loc {
		if !strings.HasPrefix(l, "https://merchant.invalid/return") {
			t.Fatalf("Finish no recibio el Location del retorno: %q", l)
		}
	}
}

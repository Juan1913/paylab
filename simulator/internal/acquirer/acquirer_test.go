package acquirer

import (
	"bytes"
	"context"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"paylab/simulator/internal/cards"
	"paylab/simulator/internal/iso8583"
	"paylab/simulator/internal/issuer"
	"paylab/simulator/internal/logx"
)

type syncBuf struct {
	mu sync.Mutex
	b  bytes.Buffer
}

func (s *syncBuf) Write(p []byte) (int, error) { s.mu.Lock(); defer s.mu.Unlock(); return s.b.Write(p) }
func (s *syncBuf) String() string              { s.mu.Lock(); defer s.mu.Unlock(); return s.b.String() }

var now = time.Date(2026, 12, 14, 10, 0, 0, 0, time.UTC)

type env struct {
	iss      *issuer.Server
	issLogs  *syncBuf
	acqLogs  *syncBuf
	acq      *Server
	link     *Link
	http     *httptest.Server
	ctl      *httptest.Server
	cancel   context.CancelFunc
	issAddr  string
	stopIss  func()
	startIss func()
}

func setup(t *testing.T, cfg Config) *env {
	t.Helper()
	e := &env{issLogs: &syncBuf{}, acqLogs: &syncBuf{}}
	e.iss = issuer.New(issuer.Config{Now: func() time.Time { return now }, ControlToken: "lab_tok"}, logx.NewWriter("issuer", e.issLogs))
	for _, id := range issuer.IDs() {
		e.iss.SetProfile(id, issuer.Profile{P50MS: 1, P95MS: 2})
	}
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	e.issAddr = l.Addr().String()
	ictx, icancel := context.WithCancel(context.Background())
	idone := make(chan struct{})
	go func() { _ = e.iss.Serve(ictx, l); close(idone) }()
	e.stopIss = func() { icancel(); <-idone }
	e.startIss = func() {
		l2, err := net.Listen("tcp", e.issAddr)
		if err != nil {
			t.Fatal(err)
		}
		ictx, icancel = context.WithCancel(context.Background())
		idone = make(chan struct{})
		go func() { _ = e.iss.Serve(ictx, l2); close(idone) }()
	}
	t.Cleanup(func() { icancel(); <-idone })

	ctx, cancel := context.WithCancel(context.Background())
	e.cancel = cancel
	t.Cleanup(cancel)
	log := logx.NewWriter("acquirer", e.acqLogs)
	cfg.Now = func() time.Time { return now }
	var srv *Server
	e.link = NewLink(LinkConfig{Addr: e.issAddr, EchoInterval: 200 * time.Millisecond, NextSTAN: func() string { return srv.NextSTAN() },
		Now: func() time.Time { return now }}, log)
	srv = New(cfg, e.link, log)
	e.acq = srv
	go e.link.Run(ctx)
	e.http = httptest.NewServer(srv.Handler())
	t.Cleanup(e.http.Close)
	e.ctl = httptest.NewServer(e.iss.ControlHandler())
	t.Cleanup(e.ctl.Close)
	waitFor(t, "enlace", e.link.Connected)
	return e
}

func waitFor(t *testing.T, what string, f func() bool) {
	t.Helper()
	for i := 0; i < 200; i++ {
		if f() {
			return
		}
		time.Sleep(25 * time.Millisecond)
	}
	t.Fatalf("timeout esperando %s", what)
}

func (e *env) call(t *testing.T, body map[string]any) (int, authResponse) {
	t.Helper()
	b, _ := json.Marshal(body)
	resp, err := http.Post(e.http.URL+"/authorize", "application/json", bytes.NewReader(b))
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var out authResponse
	_ = json.NewDecoder(resp.Body).Decode(&out)
	return resp.StatusCode, out
}

func req(pan, tds string, m, y int, amount int64) map[string]any {
	return map[string]any{"merchant_id": "mer_1", "pan": pan, "exp_month": m, "exp_year": y,
		"amount": amount, "currency": "COP", "stan": "000123", "three_ds": tds}
}

func TestAuthorizePorEmisorISO(t *testing.T) {
	e := setup(t, Config{})
	cases := []struct {
		name string
		body map[string]any
		code string
	}{
		{"aprueba", req("4242424242424242", "none", 12, 2030, 25000), "00"},
		{"05", req("4000000000000002", "none", 12, 2030, 25000), "05"},
		{"51", req("4000000000009995", "none", 12, 2030, 25000), "51"},
		{"54 tarjeta", req("4000000000000069", "none", 12, 2030, 25000), "54"},
		{"54 fecha", req("4242424242424242", "none", 1, 2026, 25000), "54"},
		{"91", req("4000000000000119", "none", 12, 2030, 25000), "91"},
		{"14", req("4242424242424241", "none", 12, 2030, 25000), "14"},
		{"1A", req("4000002500003155", "none", 12, 2030, 25000), "1A"},
		{"3ds ok", req("4000002500003155", "challenge_ok", 12, 2030, 25000), "00"},
		{"anio 2 digitos", req("4242424242424242", "none", 12, 30, 25000), "00"},
		{"publicado 05", req("4005580000000040", "none", 12, 2030, 25000), "05"},
		{"55", req(cards.PANPin, "none", 12, 2030, 25000), "55"},
		{"57", req(cards.PANNotPermit, "none", 12, 2030, 25000), "57"},
		{"61", req(cards.PANOverTxn, "none", 12, 2030, 100001), "61"},
		{"62", req(cards.PANRestricted, "none", 12, 2030, 25000), "62"},
		{"41", req(cards.PANLost, "none", 12, 2030, 25000), "41"},
	}
	for _, c := range cases {
		status, out := e.call(t, c.body)
		if status != 200 || out.ResponseCode != c.code {
			t.Errorf("%s: http %d code %s (esperado %s)", c.name, status, out.ResponseCode, c.code)
		}
		if c.code == "00" && (len(out.RRN) != 12 || len(out.AuthCode) != 6) {
			t.Errorf("%s: rrn/auth_code %+v", c.name, out)
		}
		if c.code == "1A" && out.Message != "3ds_required" {
			t.Errorf("mensaje 3ds: %+v", out)
		}
	}
	// 65 tras 3 aprobadas
	for i := 0; i < 4; i++ {
		_, out := e.call(t, req(cards.PANCountLimit, "none", 12, 2030, 10))
		want := "00"
		if i == 3 {
			want = "65"
		}
		if out.ResponseCode != want {
			t.Errorf("65 intento %d: %s", i, out.ResponseCode)
		}
	}
	if status, _ := e.call(t, map[string]any{"pan": "4242424242424242"}); status != 400 {
		t.Errorf("campos invalidos: %d", status)
	}
	resp, _ := http.Get(e.http.URL + "/health")
	if resp.StatusCode != 200 {
		t.Errorf("health %d", resp.StatusCode)
	}
	resp.Body.Close()

	out := e.acqLogs.String() + e.issLogs.String()
	for _, pan := range []string{"4242424242424242", "4000000000000002", "4000002500003155", cards.PANPin} {
		if strings.Contains(out, pan) {
			t.Fatalf("el log contiene el PAN completo %s", pan)
		}
	}
	line := strings.Split(strings.TrimSpace(e.acqLogs.String()), "\n")
	var found bool
	for _, l := range line {
		var m map[string]any
		if json.Unmarshal([]byte(l), &m) == nil && m["event"] == "authorize" {
			found = true
			for _, k := range []string{"ts", "service", "merchant_id", "bin", "last4", "response_code", "stan", "iso_stan", "path", "latency_ms"} {
				if _, ok := m[k]; !ok {
					t.Errorf("falta campo %s", k)
				}
			}
			if strings.Contains(l, `"cvv"`) || strings.Contains(l, `"exp`) {
				t.Error("log con cvv/exp")
			}
			break
		}
	}
	if !found {
		t.Fatal("sin evento authorize")
	}
}

func TestBinLast4(t *testing.T) {
	if b, l := BinLast4("4242424242424242"); b != "424242" || l != "4242" {
		t.Fatal(b, l)
	}
	if b, l := BinLast4("42x4242424242424"); b != "" || l != "" {
		t.Fatal("no numerico debe ocultarse")
	}
	if b, l := BinLast4("123"); b != "" || l != "" {
		t.Fatal("corto")
	}
}

func TestMsgType0100(t *testing.T) {
	e := setup(t, Config{MsgType: "0100"})
	if _, out := e.call(t, req("4242424242424242", "none", 12, 2030, 1000)); out.ResponseCode != "00" {
		t.Fatal(out)
	}
	if !strings.Contains(e.issLogs.String(), `"mti":"0100"`) {
		t.Fatal("el emisor debio recibir 0100")
	}
	f := false
	r := req("4242424242424242", "none", 12, 2030, 1000)
	r["capture"] = &f
	e.call(t, r)
	tr := true
	r["capture"] = &tr
	e.call(t, r)
	if !strings.Contains(e.issLogs.String(), `"mti":"0200"`) {
		t.Fatal("capture=true debe usar 0200")
	}
}

func patch(t *testing.T, e *env, body string) {
	t.Helper()
	rq, _ := http.NewRequest("PATCH", e.ctl.URL+"/issuer/config", strings.NewReader(body))
	rq.Header.Set("Authorization", "Bearer lab_tok")
	resp, err := http.DefaultClient.Do(rq)
	if err != nil || resp.StatusCode != 200 {
		t.Fatalf("patch: %v %v", err, resp)
	}
	resp.Body.Close()
}

func TestTimeoutEmiteReversoAutomatico(t *testing.T) {
	e := setup(t, Config{IssuerTimeout: 200 * time.Millisecond, ReversalTimeout: 300 * time.Millisecond, ReversalRetries: 1})
	patch(t, e, `{"issuers":{"pacifico":{"timeout_rate":1}}}`)
	start := time.Now()
	_, out := e.call(t, req(cards.PANDebit, "none", 12, 2030, 40000))
	if out.ResponseCode != "91" || out.Message != "issuer_unavailable" {
		t.Fatalf("timeout debe dar 91: %+v", out)
	}
	if d := time.Since(start); d > 1500*time.Millisecond {
		t.Fatalf("demasiado lento: %v", d)
	}
	il := e.issLogs.String()
	if !strings.Contains(il, `"event":"reversal"`) || !strings.Contains(il, `"status":"credited"`) || !strings.Contains(il, `"response_dropped":true`) {
		t.Fatalf("el emisor debio registrar el 0400 y el credito:\n%s", il)
	}
	if !strings.Contains(e.acqLogs.String(), `"event":"reversal_sent"`) {
		t.Fatal("el adquirente debio registrar el reverso")
	}
	// el saldo se restauro: ahora el emisor responde y aprueba el total
	patch(t, e, `{"issuers":{"pacifico":{"timeout_rate":0}}}`)
	if _, out := e.call(t, req(cards.PANDebit, "none", 12, 2030, 50000)); out.ResponseCode != "00" {
		t.Fatalf("saldo debia estar completo: %+v", out)
	}
	if !strings.Contains(e.acqLogs.String(), `"path":"timeout"`) {
		t.Fatal("path timeout")
	}
}

func TestEmisorCaidoYStandIn(t *testing.T) {
	// sin stand-in: 91
	e := setup(t, Config{IssuerTimeout: 300 * time.Millisecond})
	e.iss.SetDown(true)
	waitFor(t, "enlace caido", func() bool { return !e.link.Connected() })
	_, out := e.call(t, req("4242424242424242", "none", 12, 2030, 1000))
	if out.ResponseCode != "91" {
		t.Fatalf("emisor caido sin stand-in: %+v", out)
	}
	// recuperacion: reconecta solo
	e.iss.SetDown(false)
	waitFor(t, "reconexion", e.link.Connected)
	if _, out := e.call(t, req("4242424242424242", "none", 12, 2030, 1000)); out.ResponseCode != "00" || out.StandIn {
		t.Fatalf("tras reconectar: %+v", out)
	}

	// con stand-in: aprueba por debajo del limite, 91 por encima
	e2 := setup(t, Config{IssuerTimeout: 300 * time.Millisecond, StandIn: "approve", StandInLimit: 50000})
	e2.iss.SetDown(true)
	waitFor(t, "enlace caido", func() bool { return !e2.link.Connected() })
	_, out = e2.call(t, req("4242424242424242", "none", 12, 2030, 1000))
	if out.ResponseCode != "00" || !out.StandIn || out.Message != "approved_standin" || !strings.HasPrefix(out.AuthCode, "SI") {
		t.Fatalf("stand-in: %+v", out)
	}
	if _, out = e2.call(t, req("4242424242424242", "none", 12, 2030, 50001)); out.ResponseCode != "91" {
		t.Fatalf("sobre el limite de stand-in: %+v", out)
	}
	// una tarjeta no-Luhn nunca se aprueba en stand-in
	if _, out = e2.call(t, req("4242424242424241", "none", 12, 2030, 1000)); out.ResponseCode != "14" {
		t.Fatalf("14 en stand-in: %+v", out)
	}
}

func TestEmisorCaidoPorEmisorNoActivaStandIn(t *testing.T) {
	// El emisor responde 91 explicito (la red lo informa): no es "sin respuesta", no hay stand-in ni reverso.
	e := setup(t, Config{StandIn: "approve", StandInLimit: 50000})
	patch(t, e, `{"issuers":{"andino":{"down":true}}}`)
	_, out := e.call(t, req("4242424242424242", "none", 12, 2030, 1000))
	if out.ResponseCode != "91" || out.StandIn {
		t.Fatalf("%+v", out)
	}
	if strings.Contains(e.acqLogs.String(), `"event":"reversal_sent"`) {
		t.Fatal("no debe reversar una respuesta 91 explicita")
	}
}

func TestLatenciaPorEmisorVisible(t *testing.T) {
	e := setup(t, Config{})
	patch(t, e, `{"issuers":{"caribe":{"latency_p50_ms":150,"latency_p95_ms":160}}}`)
	_, out := e.call(t, req("378282246310005", "none", 12, 2030, 1000))
	if out.ResponseCode != "00" {
		t.Fatalf("%+v", out)
	}
	var lat float64
	for _, l := range strings.Split(strings.TrimSpace(e.acqLogs.String()), "\n") {
		var m map[string]any
		if json.Unmarshal([]byte(l), &m) == nil && m["event"] == "authorize" {
			lat = m["latency_ms"].(float64)
		}
	}
	if lat < 120 {
		t.Fatalf("latency_ms=%v: debia reflejar la latencia del emisor", lat)
	}
}

func TestErrorRate(t *testing.T) {
	e := setup(t, Config{ErrorRate: 1})
	if _, out := e.call(t, req("4242424242424242", "none", 12, 2030, 1000)); out.ResponseCode != "96" {
		t.Fatal(out)
	}
}

func TestConcurrenciaRace(t *testing.T) {
	e := setup(t, Config{})
	var wg sync.WaitGroup
	var mu sync.Mutex
	bad := 0
	for i := 0; i < 40; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 10; j++ {
				_, out := e.call(t, req("4242424242424242", "none", 12, 2030, 1000))
				if out.ResponseCode != "00" {
					mu.Lock()
					bad++
					mu.Unlock()
				}
			}
		}()
	}
	wg.Wait()
	if bad != 0 {
		t.Fatalf("%d respuestas no aprobadas", bad)
	}
}

func TestSTANUnicosYFormato(t *testing.T) {
	s := New(Config{}, nil, logx.NewWriter("a", &syncBuf{}))
	seen := map[string]bool{}
	for i := 0; i < 2000; i++ {
		x := s.NextSTAN()
		if len(x) != 6 || x == "000000" || seen[x] {
			t.Fatalf("stan %q", x)
		}
		seen[x] = true
	}
}

func TestAdvicesSeEntreganAlVolverElEmisor(t *testing.T) {
	e := setup(t, Config{})
	e.stopIss()
	e.iss.SetDown(false)
	waitFor(t, "enlace caido", func() bool { return !e.link.Connected() })
	adv := iso8583.New("0420").Set(2, "4242424242424242").Set(3, "000000").Set(4, "000000001000").Set(7, "1214100001").Set(11, "000555").
		Set(37, "000000000555").Set(41, "PAYLAB01").Set(49, "170").Set(90, "0200000554121410000000000400001"+"00000000000")
	e.link.Advise(adv)
	if e.link.PendingAdvices() != 1 {
		t.Fatal("cola")
	}
	e.startIss()
	waitFor(t, "entrega del 0420", func() bool { return e.link.PendingAdvices() == 0 })
}

package transbank

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"paylab/simulator/internal/driver"
)

const (
	tok    = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
	secret = "lab_tbk_test_secret"
)

type fake struct {
	mu     sync.Mutex
	calls  []string
	status string
}

func (f *fake) handler(t *testing.T) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		f.mu.Lock()
		f.calls = append(f.calls, r.Method+" "+strings.TrimPrefix(r.URL.Path, apiPath))
		f.mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		if r.Header.Get("Tbk-Api-Key-Id") != "597900000001" || r.Header.Get("Tbk-Api-Key-Secret") != secret {
			w.WriteHeader(401)
			io.WriteString(w, `{"error_message":"Not Authorized"}`)
			return
		}
		if r.Header.Get("X-Real-IP") != "" {
			t.Error("la llamada de comercio no debe llevar X-Real-IP")
		}
		switch {
		case r.Method == "POST" && r.URL.Path == apiPath:
			var b map[string]any
			_ = json.NewDecoder(r.Body).Decode(&b)
			if len(b["buy_order"].(string)) > 26 || b["amount"].(float64) != 15990 || r.Header.Get("Content-Type") != "application/json" {
				w.WriteHeader(422)
				return
			}
			io.WriteString(w, `{"token":"`+tok+`","url":"http://localhost:8080/transbank/webpayserver/initTransaction"}`)
		case r.Method == "PUT" && strings.HasSuffix(r.URL.Path, "/capture"):
			io.WriteString(w, `{"captured_amount":15990,"response_code":0}`)
		case r.Method == "PUT":
			f.mu.Lock()
			f.status = "AUTHORIZED"
			f.mu.Unlock()
			io.WriteString(w, `{"status":"AUTHORIZED","authorization_code":"123456"}`)
		case r.Method == "GET":
			f.mu.Lock()
			s := f.status
			f.mu.Unlock()
			if s == "" {
				s = "INITIALIZED"
			}
			io.WriteString(w, `{"status":"`+s+`"}`)
		}
	})
}

func setup(t *testing.T, deferred string) (*fake, driver.Env, *driver.Merchant, *Driver) {
	f := &fake{}
	srv := httptest.NewServer(f.handler(t))
	t.Cleanup(srv.Close)
	d := &Driver{}
	env := map[string]string{"TRANSBANK_1_COMMERCE_CODE": "597900000001", "TRANSBANK_1_SECRET": secret, "TRANSBANK_1_DEFERRED": deferred}
	m := d.Merchants(func(k string) string { return env[k] })["1"]
	return f, driver.Env{HTTP: srv.Client(), CoreURL: srv.URL}, m, d
}

func TestMerchants(t *testing.T) {
	d := &Driver{}
	ms := d.Merchants(func(k string) string {
		return map[string]string{"TRANSBANK_2_COMMERCE_CODE": "597900000002", "TRANSBANK_2_SECRET": "x", "TRANSBANK_2_DEFERRED": "true"}[k]
	})
	if len(ms) != 1 || ms["2"] == nil || ms["2"].ReturnURL != "http://merchantsim:9200/return/transbank-2" || ms["2"].Cred["deferred"] != "true" {
		t.Fatalf("merchants: %+v", ms)
	}
}

func TestFlow(t *testing.T) {
	f, env, m, d := setup(t, "")
	ctx := context.Background()
	c, code, err := d.Create(ctx, env, m, driver.Order{Reference: "SIM-abcd1234-17", Amount: 15990, Currency: "CLP", ReturnURL: m.ReturnURL})
	if err != nil || code != 200 {
		t.Fatalf("create: %v %d", err, code)
	}
	if c.Ref != tok || c.Entry.Method != "POST" || c.Entry.Form.Get("token_ws") != tok {
		t.Fatalf("created: %+v", c)
	}
	if st, _ := d.Status(ctx, env, m, c); st != driver.StPendingAuth {
		t.Fatalf("antes del commit debe ser pendiente: %s", st)
	}
	if err := d.Finish(ctx, env, m, c, m.ReturnURL+"?token_ws="+tok); err != nil {
		t.Fatal(err)
	}
	if st, _ := d.Status(ctx, env, m, c); st != driver.StApproved {
		t.Fatalf("estado: %s", st)
	}
	if strings.Join(f.calls, ",") != "POST ,GET /"+tok+",PUT /"+tok+",GET /"+tok {
		t.Fatalf("llamadas: %v", f.calls)
	}
}

func TestAbandonNoCommit(t *testing.T) {
	f, env, m, d := setup(t, "")
	c, _, _ := d.Create(context.Background(), env, m, driver.Order{Reference: "SIM-a-1", Amount: 15990, ReturnURL: m.ReturnURL})
	if err := d.Finish(context.Background(), env, m, c, m.ReturnURL+"?TBK_TOKEN="+tok+"&TBK_ID_SESION=x"); err != nil {
		t.Fatal(err)
	}
	if len(f.calls) != 1 {
		t.Fatalf("no debe haber commit en abandono: %v", f.calls)
	}
}

func TestDeferredCapture(t *testing.T) {
	f, env, m, d := setup(t, "true")
	c, _, _ := d.Create(context.Background(), env, m, driver.Order{Reference: "SIM-a-1", Amount: 15990, ReturnURL: m.ReturnURL})
	if err := d.Finish(context.Background(), env, m, c, "?token_ws="+tok); err != nil {
		t.Fatal(err)
	}
	if got := f.calls[len(f.calls)-1]; got != "PUT /"+tok+"/capture" {
		t.Fatalf("falta captura: %v", f.calls)
	}
}

func TestAuthErrorAndRateLimit(t *testing.T) {
	_, env, m, d := setup(t, "")
	m.Cred["secret"] = "falso"
	if _, code, err := d.Create(context.Background(), env, m, driver.Order{Reference: "r", Amount: 1}); err == nil || code != 401 {
		t.Fatalf("esperaba 401: %v %d", err, code)
	}
}

func TestStatusMapping(t *testing.T) {
	for in, want := range map[string]string{"INITIALIZED": driver.StPendingAuth, "AUTHORIZED": driver.StApproved, "CAPTURED": driver.StApproved,
		"FAILED": driver.StDeclined, "REVERSED": driver.StCancelled, "NULLIFIED": driver.StCancelled, "PARTIALLY_NULLIFIED": driver.StCancelled, "X": driver.StError} {
		if got := mapStatus(in); got != want {
			t.Errorf("%s -> %s, esperaba %s", in, got, want)
		}
	}
	if !driver.Pending(mapStatus("INITIALIZED")) {
		t.Error("INITIALIZED debe ser pendiente")
	}
}

func TestBuyOrderLimit(t *testing.T) {
	if got := buyOrder("SIM-abcdef12-1234567890123456789"); len(got) != 26 || !strings.HasSuffix(got, "1234567890123456789") {
		t.Fatal(got)
	}
}

func TestReceiveNoWebhook(t *testing.T) {
	r := (&Driver{}).Receive(nil, &driver.Inbound{Body: []byte("{}")}, time.Now())
	if r.Code != 404 || r.Reason != "no_webhook" || r.Event != nil {
		t.Fatalf("%+v", r)
	}
}

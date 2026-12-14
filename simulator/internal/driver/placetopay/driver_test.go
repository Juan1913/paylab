package placetopay

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"paylab/simulator/internal/driver"
)

const secret = "lab_ptp_secret_test_0123456789"

func merch() *driver.Merchant {
	return &driver.Merchant{ID: "1", Profile: "placetopay", Cred: map[string]string{"login": "lab_ptp_x", "secret": secret}}
}

func TestMerchants(t *testing.T) {
	env := map[string]string{"PLACETOPAY_1_LOGIN": "a", "PLACETOPAY_1_SECRET": "s", "PLACETOPAY_2_LOGIN": "b", "PLACETOPAY_2_SECRET": "t"}
	ms := (&Driver{}).Merchants(func(k string) string { return env[k] })
	if len(ms) != 2 || ms["2"].Cred["login"] != "b" || ms["1"].ReturnURL != "http://merchantsim:9200/return/placetopay-1" {
		t.Fatalf("%+v", ms)
	}
}

func TestTranKeyVector(t *testing.T) {
	// Vector de la ficha (SHA-256 con el nonce/seed/secreto oficiales del SDK).
	got := TranKey([]byte("ifYEPnAcJbpDVR1t"), "2016-10-26T21:37:00+00:00", "ABCD1234")
	if got != "NDlpEEAIe8sbKZ6mGWQrZwbyBB62J1LcyP/a/o7LRqY=" {
		t.Fatalf("tranKey: %s", got)
	}
}

func TestCreateAndStatus(t *testing.T) {
	seen := map[string]bool{}
	var statusBody string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		var q struct {
			Auth    map[string]string `json:"auth"`
			Payment struct {
				Reference string `json:"reference"`
				Amount    struct {
					Total json.Number `json:"total"`
				} `json:"amount"`
			} `json:"payment"`
		}
		_ = json.Unmarshal(b, &q)
		raw, err := base64.StdEncoding.DecodeString(q.Auth["nonce"])
		if err != nil || q.Auth["login"] != "lab_ptp_x" || q.Auth["tranKey"] != TranKey(raw, q.Auth["seed"], secret) {
			w.WriteHeader(401)
			return
		}
		if _, err := time.Parse(time.RFC3339, q.Auth["seed"]); err != nil || seen[q.Auth["nonce"]] {
			w.WriteHeader(401)
			return
		}
		seen[q.Auth["nonce"]] = true
		if r.URL.Path == "/placetopay/api/session" {
			if q.Payment.Amount.Total.String() != "1234.50" || len(q.Payment.Reference) > 32 {
				w.WriteHeader(400)
				return
			}
			_, _ = w.Write([]byte(`{"status":{"status":"OK","reason":"PC"},"requestId":1234567890123,"processUrl":"http://localhost:8080/checkout/abc"}`))
			return
		}
		_, _ = w.Write([]byte(statusBody))
	}))
	defer srv.Close()
	env := driver.Env{HTTP: srv.Client(), CoreURL: srv.URL}
	d := &Driver{}
	c, code, err := d.Create(context.Background(), env, merch(), driver.Order{Reference: "SIM-0123456789abcdef-1234567", Amount: 123450, Currency: "COP"})
	if err != nil || code != 200 || c.Ref != "1234567890123" || c.Entry.URL == "" {
		t.Fatalf("%v %d %+v", err, code, c)
	}
	for body, want := range map[string]string{
		`{"status":{"status":"APPROVED","reason":"00"}}`:                                                                 driver.StApproved,
		`{"status":{"status":"PENDING","reason":"PT"}}`:                                                                  driver.StPendingAuth,
		`{"status":{"status":"REJECTED","reason":"XN","message":"The request has been rejected"}}`:                       driver.StDeclined,
		`{"status":{"status":"REJECTED","reason":"XN","message":"The request has expired without an approved payment"}}`: driver.StExpired,
		`{"status":{"status":"REJECTED","reason":"MC"}}`:                                                                 driver.StCancelled,
		`{"status":{"status":"REJECTED","reason":"?C"}}`:                                                                 driver.StCancelled,
	} {
		statusBody = body
		got, err := d.Status(context.Background(), env, merch(), c)
		if err != nil || got != want {
			t.Fatalf("%s -> %q %v (esperado %s)", body, got, err, want)
		}
	}
	// credenciales malas -> 401 propagado
	bad := merch()
	bad.Cred = map[string]string{"login": "lab_ptp_x", "secret": "otro"}
	if _, code, err := d.Create(context.Background(), env, bad, driver.Order{Reference: "r", Amount: 100, Currency: "COP"}); err == nil || code != 401 {
		t.Fatalf("esperaba 401: %d %v", code, err)
	}
}

func body(status, date string, id int64, sec string) []byte {
	rid := "1234567890123"
	if id != 0 {
		rid = json.Number(strings.TrimSpace(strings.Repeat(" ", 0)) + itoa(id)).String()
	}
	b, _ := json.Marshal(map[string]any{
		"status":    map[string]string{"status": status, "reason": "00", "message": "m", "date": date},
		"requestId": json.Number(rid), "reference": "SIM-1", "signature": Signature(rid, status, date, sec),
	})
	return b
}

func itoa(i int64) string { b, _ := json.Marshal(i); return string(b) }

func TestReceive(t *testing.T) {
	d := &Driver{}
	now := time.Date(2026, 12, 14, 10, 0, 0, 0, time.FixedZone("", -5*3600))
	date := now.Format(time.RFC3339)
	in := func(b []byte) *driver.Inbound { return &driver.Inbound{Body: b} }

	// (a) valida
	rc := d.Receive(merch(), in(body("APPROVED", date, 0, secret)), now)
	if rc.Code != 200 || rc.Event == nil || rc.Event.Ref != "1234567890123" || rc.Event.Status != driver.StApproved || rc.Event.ID == "" {
		t.Fatalf("valida: %+v", rc)
	}
	// (b) firma falsa
	if rc := d.Receive(merch(), in(body("APPROVED", date, 0, "otro-secreto")), now); rc.Code != 401 || rc.Event != nil {
		t.Fatalf("firma falsa: %+v", rc)
	}
	// SHA-1 sin prefijo (deprecado) rechazado
	var m map[string]any
	_ = json.Unmarshal(body("APPROVED", date, 0, secret), &m)
	m["signature"] = strings.TrimPrefix(m["signature"].(string), "sha256:")
	b, _ := json.Marshal(m)
	if rc := d.Receive(merch(), in(b), now); rc.Event != nil {
		t.Fatalf("sin prefijo: %+v", rc)
	}
	// (c) cuerpo alterado: estado, requestId, fecha
	for _, alter := range [][2]string{{`"APPROVED"`, `"REJECTED"`}, {"1234567890123", "1234567890124"}} {
		b := strings.Replace(string(body("APPROVED", date, 0, secret)), alter[0], alter[1], 1)
		if rc := d.Receive(merch(), in([]byte(b)), now); rc.Code != 401 || rc.Event != nil {
			t.Fatalf("alterado %v: %+v", alter, rc)
		}
	}
	// (d) marca de tiempo fuera de ventana (firma valida)
	old := now.Add(-6 * time.Minute).Format(time.RFC3339)
	if rc := d.Receive(merch(), in(body("APPROVED", old, 0, secret)), now); rc.Code != 401 || rc.Reason != "stale" || rc.Event != nil {
		t.Fatalf("antigua: %+v", rc)
	}
	fut := now.Add(6 * time.Minute).Format(time.RFC3339)
	if rc := d.Receive(merch(), in(body("APPROVED", fut, 0, secret)), now); rc.Event != nil {
		t.Fatalf("futura: %+v", rc)
	}
	// dentro de ventana
	ok := now.Add(-4 * time.Minute).Format(time.RFC3339)
	if rc := d.Receive(merch(), in(body("REJECTED", ok, 0, secret)), now); rc.Event == nil || rc.Event.Status != driver.StDeclined {
		t.Fatalf("en ventana: %+v", rc)
	}
	// malformado
	if rc := d.Receive(merch(), in([]byte("{")), now); rc.Code != 400 || rc.Event != nil {
		t.Fatalf("malformado: %+v", rc)
	}
}

func TestReceiveOfficialSignatureVector(t *testing.T) {
	// Vector oficial del SDK dnetix (SHA-1, sin prefijo): requestId 83, APPROVED, 2016-10-10T16:39:57-05:00, tranKey 024h1IlD.
	// Es el algoritmo deprecado: el driver NO lo acepta (decision de laboratorio, igual que el nucleo); se comprueba que la
	// entrada oficial con SHA-256 se firma/verifica de extremo a extremo.
	date := "2016-10-10T16:39:57-05:00"
	sig := Signature("83", "APPROVED", date, "024h1IlD")
	if !strings.HasPrefix(sig, "sha256:") || len(sig) != 7+64 {
		t.Fatalf("formato: %s", sig)
	}
	b, _ := json.Marshal(map[string]any{"status": map[string]string{"status": "APPROVED", "reason": "00", "message": "m", "date": date},
		"requestId": 83, "reference": "r", "signature": sig})
	m := merch()
	m.Cred["secret"] = "024h1IlD"
	now, _ := time.Parse(time.RFC3339, date)
	if rc := (&Driver{}).Receive(m, &driver.Inbound{Body: b}, now); rc.Event == nil || rc.Event.Ref != "83" {
		t.Fatalf("%+v", rc)
	}
}

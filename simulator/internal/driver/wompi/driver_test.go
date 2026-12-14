package wompi

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"paylab/simulator/internal/driver"
)

const evSecret = "lab_events_0123456789abcdef"

func merch() *driver.Merchant {
	return &driver.Merchant{ID: "1", Profile: "wompi", Cred: map[string]string{
		"public_key": "pub_lab_x", "private_key": "prv_lab_x", "events_secret": evSecret, "integrity_secret": "lab_integrity_x"}}
}

func sha(s string) string { h := sha256.Sum256([]byte(s)); return hex.EncodeToString(h[:]) }

func TestIntegrityOfficialVector(t *testing.T) {
	// Vector oficial publico (docs.wompi.co widget-checkout-web).
	got := Integrity("sk8-438k4-xmxm392-sn2m", 2490000, "COP", "prod_integrity_Z5mMke9x0k8gpErbDqwrJXMqsI6SFli6")
	if got != "37c8407747e595535433ef8f6a811d853cd943046624a0ec04662b17bbf33bf5" {
		t.Fatal(got)
	}
}

func TestChecksumOfficialString(t *testing.T) {
	// Cadena oficial de ejemplo: id + status + amount_in_cents + timestamp + secreto.
	data := map[string]any{"transaction": map[string]any{"id": "1234-1610641025-49201", "status": "APPROVED", "amount_in_cents": mustNum("4490000")}}
	got, ok := Checksum(data, []string{"transaction.id", "transaction.status", "transaction.amount_in_cents"}, "1530291411", "prod_events_x")
	want := strings.ToUpper(sha("1234-1610641025-49201APPROVED44900001530291411prod_events_x"))
	if !ok || got != want {
		t.Fatal(got, want)
	}
}

func TestMapStatus(t *testing.T) {
	for in, want := range map[string]string{"APPROVED": driver.StApproved, "DECLINED": driver.StDeclined, "VOIDED": driver.StCancelled,
		"ERROR": driver.StError, "PENDING": driver.StPendingAuth} {
		if g := MapStatus(in); g != want {
			t.Errorf("%s -> %s", in, g)
		}
	}
	if !driver.Pending(MapStatus("PENDING")) || driver.Pending(MapStatus("APPROVED")) {
		t.Error("pendiente mal mapeado")
	}
}

func jwt(exp int64) string {
	e := base64.RawURLEncoding.EncodeToString
	return e([]byte(`{"alg":"HS256"}`)) + "." + e([]byte(fmt.Sprintf(`{"exp":%d}`, exp))) + ".sig"
}

func TestCreateStatusFlow(t *testing.T) {
	var infos, creates atomic.Int32
	mux := http.NewServeMux()
	mux.HandleFunc("GET /wompi/v1/merchants/info", func(w http.ResponseWriter, r *http.Request) {
		infos.Add(1)
		if r.Header.Get("x-merchant-public-key") != "pub_lab_x" {
			w.WriteHeader(401)
			return
		}
		exp := time.Now().Add(30 * time.Minute).Unix()
		fmt.Fprintf(w, `{"data":{"presigned_acceptance":{"acceptance_token":%q},"presigned_personal_data_auth":{"acceptance_token":%q}}}`, jwt(exp), jwt(exp+1))
	})
	mux.HandleFunc("POST /wompi/v1/transactions", func(w http.ResponseWriter, r *http.Request) {
		creates.Add(1)
		if r.Header.Get("Authorization") != "Bearer prv_lab_x" {
			w.WriteHeader(401)
			return
		}
		var b map[string]any
		_ = decode(r, &b)
		wantSig := Integrity(b["reference"].(string), int64(b["amount_in_cents"].(float64)), b["currency"].(string), "lab_integrity_x")
		if b["signature"] != wantSig || b["acceptance_token"] == "" || b["accept_personal_auth"] == "" || b["currency"] != "COP" {
			w.WriteHeader(422)
			return
		}
		w.WriteHeader(201)
		fmt.Fprint(w, `{"data":{"id":"11111-2222222222-33333","status":"PENDING","payment_method":{"extra":{"async_payment_url":"http://localhost:8080/checkout/s1"}}}}`)
	})
	mux.HandleFunc("GET /wompi/v1/transactions/{id}", func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer prv_lab_x" {
			w.WriteHeader(404)
			return
		}
		fmt.Fprint(w, `{"data":{"id":"`+r.PathValue("id")+`","status":"VOIDED"}}`)
	})
	srv := httptest.NewServer(mux)
	defer srv.Close()
	env := driver.Env{HTTP: srv.Client(), CoreURL: srv.URL}
	d := New()
	m := merch()
	var wg sync.WaitGroup
	for i := 0; i < 10; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			c, code, err := d.Create(context.Background(), env, m, driver.Order{Index: i, Reference: fmt.Sprintf("SIM-r-%d", i), Amount: 1500000, Currency: "COP", ReturnURL: "http://merchantsim:9200/return/wompi-1"})
			if err != nil || code != 201 || c.Ref != "11111-2222222222-33333" || c.Entry.URL != "http://localhost:8080/checkout/s1" {
				t.Errorf("create: %v %d %+v", err, code, c)
			}
		}()
	}
	wg.Wait()
	if infos.Load() != 1 || creates.Load() != 10 {
		t.Fatalf("tokens no cacheados: infos=%d creates=%d", infos.Load(), creates.Load())
	}
	st, err := d.Status(context.Background(), env, m, &driver.Created{Ref: "11111-2222222222-33333"})
	if err != nil || st != driver.StCancelled {
		t.Fatal(st, err)
	}
	bad := merch()
	bad.Cred["private_key"] = "nope"
	if _, code, _ := d.Create(context.Background(), env, bad, driver.Order{Reference: "x", Amount: 1, Currency: "COP"}); code != 401 {
		t.Fatalf("esperaba 401, got %d", code)
	}
}

func TestMerchantsFromEnv(t *testing.T) {
	env := map[string]string{"WOMPI_2_PUBLIC_KEY": "p", "WOMPI_2_PRIVATE_KEY": "q", "WOMPI_2_EVENTS_SECRET": "e", "WOMPI_2_INTEGRITY_SECRET": "i"}
	ms := New().Merchants(func(k string) string { return env[k] })
	if len(ms) != 1 || ms["2"].ReturnURL != "http://merchantsim:9200/return/wompi-2" || ms["2"].Cred["integrity_secret"] != "i" {
		t.Fatalf("%+v", ms)
	}
}

// ---- Receive ----

func eventBody(id, status string, ts int64, secret string) ([]byte, string) {
	sum := strings.ToUpper(sha(fmt.Sprintf("%s%s%d%d%s", id, status, 1500000, ts, secret)))
	return []byte(fmt.Sprintf(`{"event":"transaction.updated","data":{"transaction":{"id":%q,"amount_in_cents":1500000,"reference":"SIM-r-1","status":%q}},`+
		`"signature":{"properties":["transaction.id","transaction.status","transaction.amount_in_cents"],"checksum":%q},"timestamp":%d,"sent_at":"2026-12-14T10:00:00.000Z"}`,
		id, status, sum, ts)), sum
}

func inb(body []byte, sum string) *driver.Inbound {
	h := http.Header{}
	if sum != "" {
		h.Set("X-Event-Checksum", sum)
	}
	return &driver.Inbound{Header: h, Body: body}
}

func TestReceive(t *testing.T) {
	d := New()
	now := time.Now()
	ts := now.Unix()
	body, sum := eventBody("11111-2222222222-33333", "APPROVED", ts, evSecret)

	// (a) valida
	r := d.Receive(merch(), inb(body, sum), now)
	if r.Code != 200 || r.Event == nil || r.Event.Ref != "11111-2222222222-33333" || r.Event.Status != driver.StApproved || r.Event.Type != "transaction.updated" {
		t.Fatalf("valida: %+v", r)
	}
	if want := fmt.Sprintf("11111-2222222222-33333:APPROVED:%d", ts); r.Event.ID != want {
		t.Fatal(r.Event.ID)
	}
	// minusculas tambien valen; sin cabecera, vale signature.checksum
	if r := d.Receive(merch(), inb(body, strings.ToLower(sum)), now); r.Code != 200 {
		t.Fatalf("minusculas: %+v", r)
	}
	if r := d.Receive(merch(), inb(body, ""), now); r.Code != 200 {
		t.Fatalf("sin cabecera: %+v", r)
	}
	// repeticion: mismo ID de evento
	r2 := d.Receive(merch(), inb(body, sum), now)
	if r2.Event == nil || r2.Event.ID != r.Event.ID {
		t.Fatal("el ID debe ser estable entre reintentos")
	}

	// (b) firma falsa (cabecera y/o campo)
	if r := d.Receive(merch(), inb(body, strings.Repeat("A", 64)), now); r.Code != 401 || r.Event != nil {
		t.Fatalf("cabecera falsa: %+v", r)
	}
	forged := strings.Replace(string(body), sum, strings.Repeat("B", 64), 1)
	if r := d.Receive(merch(), inb([]byte(forged), strings.Repeat("B", 64)), now); r.Code != 401 || r.Event != nil {
		t.Fatalf("firma falsa: %+v", r)
	}
	// secreto de otro comercio
	other, osum := eventBody("11111-2222222222-33333", "APPROVED", ts, "lab_events_otro")
	if r := d.Receive(merch(), inb(other, osum), now); r.Code != 401 {
		t.Fatalf("otro secreto: %+v", r)
	}

	// (c) cuerpo alterado
	for _, alt := range []string{`"status":"APPROVED"`, `"amount_in_cents":1500000`, `"id":"11111-2222222222-33333"`, fmt.Sprintf(`"timestamp":%d`, ts)} {
		repl := map[string]string{`"status":"APPROVED"`: `"status":"DECLINED"`, `"amount_in_cents":1500000`: `"amount_in_cents":1`,
			`"id":"11111-2222222222-33333"`: `"id":"99999-2222222222-33333"`, fmt.Sprintf(`"timestamp":%d`, ts): fmt.Sprintf(`"timestamp":%d`, ts+1)}[alt]
		mod := strings.Replace(string(body), alt, repl, 1)
		if r := d.Receive(merch(), inb([]byte(mod), sum), now); r.Code != 401 || r.Event != nil {
			t.Errorf("alterado %s: %+v", alt, r)
		}
	}
	if r := d.Receive(merch(), inb([]byte("no json"), sum), now); r.Code != 400 || r.Event != nil {
		t.Fatalf("malformado: %+v", r)
	}

	// (d) anti-replay segun perfil: antiguo (reintento a 24 h) SI se acepta; futuro lejano NO.
	old := now.Add(-24 * time.Hour)
	ob, os := eventBody("11111-2222222222-33333", "APPROVED", old.Unix(), evSecret)
	if r := d.Receive(merch(), inb(ob, os), now); r.Code != 200 || r.Event == nil {
		t.Fatalf("reintento antiguo: %+v", r)
	}
	fb, fs := eventBody("11111-2222222222-33333", "APPROVED", now.Add(time.Hour).Unix(), evSecret)
	if r := d.Receive(merch(), inb(fb, fs), now); r.Code != 401 || r.Reason != "future_timestamp" {
		t.Fatalf("futuro: %+v", r)
	}
	// el mismo pago con otro status/timestamp tiene otro ID (no es una repeticion)
	b2, s2 := eventBody("11111-2222222222-33333", "DECLINED", ts+10, evSecret)
	if r3 := d.Receive(merch(), inb(b2, s2), now.Add(20*time.Second)); r3.Event == nil || r3.Event.ID == r.Event.ID {
		t.Fatal("id debe cambiar con status/timestamp")
	}
}

func TestReceiveRejectsNonScalarProperty(t *testing.T) {
	body := []byte(`{"event":"x","data":{"transaction":{"id":"a","status":"APPROVED"}},"signature":{"properties":["transaction"],"checksum":"AA"},"timestamp":1}`)
	if r := New().Receive(merch(), inb(body, ""), time.Now()); r.Code != 400 || r.Event != nil {
		t.Fatalf("%+v", r)
	}
}

func mustNum(s string) any { return jsonNumber(s) }

package mercadopago

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"testing"
	"time"

	"paylab/simulator/internal/driver"
)

const (
	tok = "LAB-123456789-0123456789abcdef0123456789abcdef"
	sec = "lab_whsec_test_secret"
)

func merch() *driver.Merchant {
	return &driver.Merchant{ID: "1", Profile: "mercadopago", Cred: map[string]string{
		"access_token": tok, "webhook_secret": sec, "webhook_url": "http://merchantsim:9200/webhooks/mercadopago/1"}}
}

func TestMerchants(t *testing.T) {
	env := map[string]string{"MERCADOPAGO_1_ACCESS_TOKEN": tok, "MERCADOPAGO_1_WEBHOOK_SECRET": sec, "MERCADOPAGO_2_WEBHOOK_SECRET": "x"}
	ms := New().Merchants(func(k string) string { return env[k] })
	if len(ms) != 2 || ms["1"].ReturnURL != "http://merchantsim:9200/return/mercadopago-1" ||
		ms["2"].Cred["webhook_url"] != "http://merchantsim:9200/webhooks/mercadopago/2" {
		t.Fatalf("merchants: %+v", ms)
	}
}

func TestCreateAuthAndShape(t *testing.T) {
	var got map[string]any
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/mercadopago/checkout/preferences" || r.Method != "POST" {
			t.Errorf("ruta %s %s", r.Method, r.URL.Path)
		}
		if r.Header.Get("Authorization") != "Bearer "+tok || r.Header.Get("X-Real-IP") != "" {
			t.Errorf("auth/cabeceras: %v", r.Header)
		}
		_ = json.NewDecoder(r.Body).Decode(&got)
		w.WriteHeader(201)
		_, _ = w.Write([]byte(`{"id":"123-abc","init_point":"http://localhost:8080/checkout/ses_1?t=x"}`))
	}))
	defer srv.Close()
	c, code, err := New().Create(context.Background(), driver.Env{HTTP: srv.Client(), CoreURL: srv.URL}, merch(),
		driver.Order{Index: 3, Reference: "SIM-r-3", Amount: 1234505, Currency: "COP", ReturnURL: "http://merchantsim:9200/return/mercadopago-1"})
	if err != nil || code != 201 || c.Ref != "SIM-r-3" || c.Entry.URL == "" {
		t.Fatalf("create: %v %d %+v", err, code, c)
	}
	it := got["items"].([]any)[0].(map[string]any)
	if it["unit_price"].(float64) != 12345.05 || it["currency_id"] != "COP" || got["external_reference"] != "SIM-r-3" {
		t.Fatalf("cuerpo: %v", got)
	}
	if !strings.HasSuffix(got["notification_url"].(string), "/webhooks/mercadopago/1?ref=SIM-r-3") {
		t.Fatalf("notification_url: %v", got["notification_url"])
	}
}

func TestCreate429(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(429)
		_, _ = w.Write([]byte(`{"message":"Too many requests","error":"too_many_requests","status":429}`))
	}))
	defer srv.Close()
	_, code, err := New().Create(context.Background(), driver.Env{HTTP: srv.Client(), CoreURL: srv.URL}, merch(), driver.Order{})
	if code != 429 || err == nil {
		t.Fatalf("429: %d %v", code, err)
	}
}

func TestFinishAndStatus(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/mercadopago/v1/payments/12345678901" || r.Header.Get("Authorization") != "Bearer "+tok {
			w.WriteHeader(404)
			return
		}
		_, _ = w.Write([]byte(`{"status":"rejected","status_detail":"cc_rejected_other_reason"}`))
	}))
	defer srv.Close()
	d, env := New(), driver.Env{HTTP: srv.Client(), CoreURL: srv.URL}
	c := &driver.Created{Ref: "x"}
	if st, _ := d.Status(context.Background(), env, merch(), c); st != driver.StCreated {
		t.Fatalf("sin pago: %s", st)
	}
	_ = d.Finish(context.Background(), env, merch(), c, "http://merchantsim:9200/return/mercadopago-1?payment_id=12345678901&status=rejected")
	if st, err := d.Status(context.Background(), env, merch(), c); err != nil || st != driver.StDeclined {
		t.Fatalf("status: %s %v", st, err)
	}
	c2 := &driver.Created{}
	_ = d.Finish(context.Background(), env, merch(), c2, "http://x/?payment_id=null&status=null")
	if c2.Extra["payment_id"] != "" {
		t.Fatal("payment_id null no debe guardarse")
	}
}

func TestMapStatus(t *testing.T) {
	cases := []struct{ s, d, want string }{
		{"approved", "accredited", driver.StApproved}, {"rejected", "cc_rejected_other_reason", driver.StDeclined},
		{"cancelled", "expired", driver.StExpired}, {"cancelled", "by_collector", driver.StCancelled},
		{"pending", "pending_challenge", driver.StThreeDS}, {"pending", "pending_waiting_payment", driver.StCreated},
		{"in_process", "pending_contingency", driver.StPendingAuth}, {"raro", "", driver.StError},
	}
	for _, c := range cases {
		if g := mapStatus(c.s, c.d); g != c.want {
			t.Errorf("%s/%s = %s, quiero %s", c.s, c.d, g, c.want)
		}
	}
}

// ---- Receive ----

func body(id string) []byte {
	return []byte(`{"action":"payment.created","api_version":"v1","data":{"id":"` + id + `"},"id":98765432101,"live_mode":false,"type":"payment","user_id":123456789}`)
}

func signed(id, reqID string, ts time.Time) *driver.Inbound {
	tss := strconv.FormatInt(ts.UnixMilli(), 10)
	h := http.Header{}
	h.Set("x-signature", "ts="+tss+",v1="+Sign(sec, id, reqID, tss))
	h.Set("x-request-id", reqID)
	return &driver.Inbound{Header: h, Query: url.Values{"data.id": {id}, "type": {"payment"}, "ref": {"SIM-r-1"}}, Body: body(id)}
}

func TestReceiveValid(t *testing.T) {
	now := time.Now()
	r := New().Receive(merch(), signed("12345678901", "req-1", now), now)
	if r.Code != 200 || r.Event == nil || r.Event.Ref != "SIM-r-1" || r.Event.ID != "98765432101" || r.Event.Type != "payment.created" {
		t.Fatalf("valida: %+v", r)
	}
	// sin ref: Ref = id del pago
	in := signed("12345678901", "req-2", now)
	in.Query.Del("ref")
	if r := New().Receive(merch(), in, now); r.Event == nil || r.Event.Ref != "12345678901" {
		t.Fatalf("sin ref: %+v", r)
	}
}

func TestReceiveForgedAndTampered(t *testing.T) {
	now := time.Now()
	d := New()
	in := signed("12345678901", "req-1", now)
	in.Header.Set("x-signature", "ts="+strconv.FormatInt(now.UnixMilli(), 10)+",v1="+strings.Repeat("0", 64))
	if r := d.Receive(merch(), in, now); r.Code != 401 || r.Event != nil || r.Reason != "invalid_signature" {
		t.Fatalf("firma falsa: %+v", r)
	}
	in = signed("12345678901", "req-1", now)
	in.Header.Del("x-signature")
	if r := d.Receive(merch(), in, now); r.Code != 401 || r.Event != nil {
		t.Fatalf("sin firma: %+v", r)
	}
	// data.id de la query alterado: la firma ya no cuadra
	in = signed("12345678901", "req-1", now)
	in.Query.Set("data.id", "99999999999")
	if r := d.Receive(merch(), in, now); r.Event != nil || r.Reason != "invalid_signature" {
		t.Fatalf("query alterada: %+v", r)
	}
	// request-id alterado
	in = signed("12345678901", "req-1", now)
	in.Header.Set("x-request-id", "otro")
	if r := d.Receive(merch(), in, now); r.Event != nil {
		t.Fatalf("request-id alterado: %+v", r)
	}
	// cuerpo alterado (otro data.id): la firma no cubre el cuerpo, pero la incoherencia se rechaza
	in = signed("12345678901", "req-1", now)
	in.Body = body("11111111111")
	if r := d.Receive(merch(), in, now); r.Code != 400 || r.Event != nil || r.Reason != "data_id_mismatch" {
		t.Fatalf("cuerpo alterado: %+v", r)
	}
	in = signed("12345678901", "req-1", now)
	in.Body = []byte("{no json")
	if r := d.Receive(merch(), in, now); r.Code != 400 || r.Event != nil {
		t.Fatalf("cuerpo malformado: %+v", r)
	}
	// firma de otro comercio (otro secreto)
	m2 := merch()
	m2.Cred["webhook_secret"] = "otro_secreto"
	if r := d.Receive(m2, signed("12345678901", "req-1", now), now); r.Event != nil {
		t.Fatalf("secreto distinto: %+v", r)
	}
}

func TestReceiveTimestampWindowAndReplay(t *testing.T) {
	now := time.Now()
	d := New()
	if r := d.Receive(merch(), signed("12345678901", "old", now.Add(-6*time.Minute)), now); r.Reason != "stale_timestamp" || r.Event != nil {
		t.Fatalf("antigua: %+v", r)
	}
	if r := d.Receive(merch(), signed("12345678901", "fut", now.Add(6*time.Minute)), now); r.Reason != "stale_timestamp" {
		t.Fatalf("futura: %+v", r)
	}
	if r := d.Receive(merch(), signed("12345678901", "edge", now.Add(-4*time.Minute)), now); r.Event == nil {
		t.Fatalf("dentro de ventana: %+v", r)
	}
	// ts en segundos (unidad equivocada) cae fuera de ventana
	in := signed("12345678901", "sec", now)
	tss := strconv.FormatInt(now.Unix(), 10)
	in.Header.Set("x-signature", "ts="+tss+",v1="+Sign(sec, "12345678901", "sec", tss))
	if r := d.Receive(merch(), in, now); r.Reason != "stale_timestamp" {
		t.Fatalf("ts en segundos: %+v", r)
	}
	// replay exacto: misma firma y request-id
	in = signed("12345678901", "rp", now)
	if r := d.Receive(merch(), in, now); r.Event == nil {
		t.Fatalf("primera: %+v", r)
	}
	if r := d.Receive(merch(), in, now.Add(time.Second)); r.Event != nil || r.Reason != "replay" {
		t.Fatalf("replay: %+v", r)
	}
	// reintento legitimo: nuevo request-id, mismo id de evento -> acepta con 200 (duplicado lo decide el receptor)
	r := d.Receive(merch(), signed("12345678901", "rp2", now), now)
	if r.Event == nil || r.Event.ID != "98765432101" || r.DuplicateCode != 200 {
		t.Fatalf("reintento: %+v", r)
	}
}

// El manifest y el HMAC se comprueban contra un valor calculado de forma independiente (openssl):
//
//	printf 'id:12345678901;request-id:bb56a2f1-6aae-46ac-982e-9dcd3581d08e;ts:1742505638683;' | openssl dgst -sha256 -hmac 'lab_whsec_test_secret'
//
// (La doc de MP no publica un vector con clave conocida: vector de laboratorio.)
func TestManifestAndVector(t *testing.T) {
	if m := Manifest("ABC123", "rid", "1700000000000"); m != "id:abc123;request-id:rid;ts:1700000000000;" {
		t.Fatalf("manifest: %q", m)
	}
	if m := Manifest("", "", "5"); m != "ts:5;" {
		t.Fatalf("manifest sin id/request-id: %q", m)
	}
	const want = "b604dd4a1dfb29737915405992027de4104ebce66e1222ccf71e392b0426937a"
	got := Sign("lab_whsec_test_secret", "12345678901", "bb56a2f1-6aae-46ac-982e-9dcd3581d08e", "1742505638683")
	if got != want {
		t.Fatalf("v1 = %s", got)
	}
}

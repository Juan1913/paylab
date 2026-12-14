package stripe

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"testing"
	"time"

	"paylab/simulator/internal/driver"
)

const wh = "whsec_test_secret"

var m = &driver.Merchant{ID: "1", Profile: "stripe", Cred: map[string]string{"sk": "sk_test_lab_x", "whsec": wh}}

func TestOfficialVector(t *testing.T) {
	// vector de stripe-java/stripe-python (ver docs/providers/stripe.md): clave = cadena whsec_ completa
	body := "{\n  \"id\": \"evt_test_webhook\",\n  \"object\": \"event\"\n}"
	const want = "4f1cd7feda9826e746b7d482c4badebb657398df1099e1046364f6196a230150"
	if got := Sign(wh, 1700000000, []byte(body)); got != want {
		t.Fatalf("vector: %s", got)
	}
	if Sign("test_secret", 1700000000, []byte(body)) == want {
		t.Fatal("la clave sin prefijo no debe dar la misma firma")
	}
}

func TestCreateAuthAndForm(t *testing.T) {
	var got *http.Request
	var form url.Values
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got = r
		_ = r.ParseForm()
		form = r.PostForm
		w.Write([]byte(`{"id":"cs_test_1","url":"http://localhost:8080/checkout/ses_1?t=x","status":"open"}`))
	}))
	defer srv.Close()
	d := &Driver{}
	c, code, err := d.Create(context.Background(), driver.Env{HTTP: srv.Client(), CoreURL: srv.URL}, m,
		driver.Order{Reference: "SIM-a-1", Amount: 12345, Currency: "COP", ReturnURL: "http://merchantsim:9200/return/stripe-1", IdemKey: "k1"})
	if err != nil || code != 200 || c.Ref != "cs_test_1" || c.Entry.URL == "" {
		t.Fatalf("%v %d %+v", err, code, c)
	}
	if got.URL.Path != "/stripe/v1/checkout/sessions" || got.Header.Get("Authorization") != "Bearer sk_test_lab_x" ||
		got.Header.Get("Stripe-Version") != apiVersion || got.Header.Get("Idempotency-Key") != "k1" ||
		got.Header.Get("X-Real-IP") != "" || !strings.HasPrefix(got.Header.Get("Content-Type"), "application/x-www-form-urlencoded") {
		t.Fatalf("cabeceras: %v", got.Header)
	}
	for k, v := range map[string]string{"mode": "payment", "ui_mode": "hosted_page", "line_items[0][price_data][currency]": "cop",
		"line_items[0][price_data][unit_amount]": "12345", "line_items[0][quantity]": "1", "client_reference_id": "SIM-a-1",
		"success_url": "http://merchantsim:9200/return/stripe-1?session_id={CHECKOUT_SESSION_ID}"} {
		if form.Get(k) != v {
			t.Errorf("%s=%q", k, form.Get(k))
		}
	}
}

func TestCreateErrorCodes(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(429)
		w.Write([]byte(`{"error":{"type":"invalid_request_error","code":"rate_limit"}}`))
	}))
	defer srv.Close()
	_, code, err := (&Driver{}).Create(context.Background(), driver.Env{HTTP: srv.Client(), CoreURL: srv.URL}, m, driver.Order{})
	if code != 429 || err == nil {
		t.Fatalf("%d %v", code, err)
	}
}

func TestStatusMapping(t *testing.T) {
	cases := []struct{ cs, pi, want string }{
		{`{"status":"open","payment_status":"unpaid"}`, ``, driver.StCreated},
		{`{"status":"complete","payment_status":"paid","payment_intent":"pi_1"}`, ``, driver.StApproved},
		{`{"status":"expired","payment_status":"unpaid","payment_intent":null}`, ``, driver.StExpired},
		{`{"status":"expired","payment_status":"unpaid","payment_intent":"pi_1"}`, `{"status":"requires_payment_method"}`, driver.StDeclined},
		{`{"status":"expired","payment_status":"unpaid","payment_intent":"pi_1"}`, `{"status":"canceled","cancellation_reason":"requested_by_customer"}`, driver.StCancelled},
		{`{"status":"expired","payment_status":"unpaid","payment_intent":"pi_1"}`, `{"status":"canceled","cancellation_reason":"abandoned"}`, driver.StExpired},
	}
	for _, c := range cases {
		c := c
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Header.Get("Authorization") != "Bearer sk_test_lab_x" {
				w.WriteHeader(401)
				return
			}
			if strings.Contains(r.URL.Path, "payment_intents") {
				w.Write([]byte(c.pi))
				return
			}
			w.Write([]byte(c.cs))
		}))
		st, err := (&Driver{}).Status(context.Background(), driver.Env{HTTP: srv.Client(), CoreURL: srv.URL}, m, &driver.Created{Ref: "cs_test_1"})
		srv.Close()
		if err != nil || st != c.want {
			t.Errorf("%s -> %q %v (quiero %s)", c.cs, st, err, c.want)
		}
	}
}

func inbound(body, header string) *driver.Inbound {
	h := http.Header{}
	if header != "" {
		h.Set("Stripe-Signature", header)
	}
	return &driver.Inbound{Header: h, Body: []byte(body)}
}

func signed(body string, t time.Time) string {
	return "t=" + strconv.FormatInt(t.Unix(), 10) + ",v1=" + Sign(wh, t.Unix(), []byte(body))
}

const evBody = `{"id":"evt_1","object":"event","type":"checkout.session.completed","data":{"object":{"id":"cs_test_9","object":"checkout.session","status":"complete","payment_status":"paid"}}}`
const piBody = `{"id":"evt_2","object":"event","type":"payment_intent.succeeded","data":{"object":{"id":"pi_9","object":"payment_intent","status":"succeeded"}}}`

func TestReceive(t *testing.T) {
	d := &Driver{}
	now := time.Now()
	rc := d.Receive(m, inbound(evBody, signed(evBody, now)), now)
	if rc.Code != 200 || rc.Event == nil || rc.Event.Ref != "cs_test_9" || rc.Event.ID != "evt_1" || rc.Event.Status != driver.StApproved {
		t.Fatalf("valida: %+v", rc)
	}
	if rc = d.Receive(m, inbound(piBody, signed(piBody, now)), now); rc.Code != 200 || rc.Event == nil || rc.Event.Ref != "" || rc.Event.Status != driver.StApproved {
		t.Fatalf("pi: %+v", rc)
	}
	// firma falsa
	fake := "t=" + strconv.FormatInt(now.Unix(), 10) + ",v1=" + strings.Repeat("0", 64)
	if rc = d.Receive(m, inbound(evBody, fake), now); rc.Event != nil || rc.Code != 400 {
		t.Fatalf("falsa: %+v", rc)
	}
	// cuerpo alterado
	if rc = d.Receive(m, inbound(strings.Replace(evBody, "cs_test_9", "cs_test_8", 1), signed(evBody, now)), now); rc.Event != nil {
		t.Fatalf("alterado: %+v", rc)
	}
	// sin cabecera / sin v1
	if rc = d.Receive(m, inbound(evBody, ""), now); rc.Event != nil {
		t.Fatal("sin firma")
	}
	if rc = d.Receive(m, inbound(evBody, "t=1,v0=abc"), now); rc.Event != nil {
		t.Fatal("solo v0")
	}
	// anti-replay: 301 s antiguo se rechaza, 299 s se acepta; el t nuevo en un reintento con el mismo cuerpo es valido
	if rc = d.Receive(m, inbound(evBody, signed(evBody, now.Add(-301*time.Second))), now); rc.Event != nil || rc.Reason != "stale_timestamp" {
		t.Fatalf("stale: %+v", rc)
	}
	if rc = d.Receive(m, inbound(evBody, signed(evBody, now.Add(-299*time.Second))), now); rc.Event == nil {
		t.Fatalf("dentro de tolerancia: %+v", rc)
	}
	// rotacion: varias v1, una valida, mas v0 ignorada
	multi := signed(evBody, now) + ",v1=" + strings.Repeat("a", 64) + ",v0=zz"
	if rc = d.Receive(m, inbound(evBody, multi), now); rc.Event == nil {
		t.Fatalf("multi v1: %+v", rc)
	}
	// firma valida con clave sin prefijo whsec_ => rechazada
	bad := "t=" + strconv.FormatInt(now.Unix(), 10) + ",v1=" + Sign("lab_x", now.Unix(), []byte(evBody))
	if rc = d.Receive(m, inbound(evBody, bad), now); rc.Event != nil {
		t.Fatal("otra clave")
	}
}

func TestMerchants(t *testing.T) {
	env := map[string]string{"STRIPE_MERCHANT_1_SK": "a", "STRIPE_MERCHANT_1_WHSEC": "b", "STRIPE_MERCHANT_2_SK": "c", "STRIPE_MERCHANT_2_WHSEC": "d"}
	ms := (&Driver{}).Merchants(func(k string) string { return env[k] })
	if len(ms) != 2 || ms["2"].Cred["sk"] != "c" || ms["1"].ReturnURL != "http://merchantsim:9200/return/stripe-1" {
		t.Fatalf("%+v", ms)
	}
}

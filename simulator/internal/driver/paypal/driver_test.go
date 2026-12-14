package paypal

import (
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/pem"
	"fmt"
	"hash/crc32"
	"math/big"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"paylab/simulator/internal/driver"
)

func TestCRC32Vector(t *testing.T) {
	if got := crc32.ChecksumIEEE([]byte("123456789")); got != 3421780262 {
		t.Fatalf("crc32 = %d", got)
	}
}

func TestAmountString(t *testing.T) {
	for in, want := range map[int64]string{1000: "10.00", 1005: "10.05", 5: "0.05", 99999999: "999999.99"} {
		if got := amountString(in); got != want {
			t.Fatalf("%d -> %s", in, got)
		}
	}
}

func TestMapStatus(t *testing.T) {
	for in, want := range map[string]string{
		"CREATED": driver.StCreated, "PAYER_ACTION_REQUIRED": driver.StThreeDS, "APPROVED": driver.StPendingAuth,
		"COMPLETED": driver.StApproved, "VOIDED": driver.StCancelled, "XYZ": driver.StError,
	} {
		if got := mapStatus(orderResp{Status: in}); got != want {
			t.Fatalf("%s -> %s, quiero %s", in, got, want)
		}
	}
	var o orderResp
	o.Status = "COMPLETED"
	o.PurchaseUnits = make([]struct {
		Payments struct {
			Captures []struct {
				Status string `json:"status"`
			} `json:"captures"`
		} `json:"payments"`
	}, 1)
	o.PurchaseUnits[0].Payments.Captures = []struct {
		Status string `json:"status"`
	}{{Status: "PENDING"}}
	if mapStatus(o) != driver.StPendingAuth {
		t.Fatal("captura PENDING debe ser pendiente")
	}
}

// ---- API de comercio

type fakeCore struct {
	tokens   atomic.Int32
	orders   atomic.Int32
	captures atomic.Int32
	rejectN  atomic.Int32 // cuantos 401 dar a la siguiente llamada autenticada
	srv      *httptest.Server
	lastBody atomic.Value
}

func newFakeCore(t *testing.T) *fakeCore {
	f := &fakeCore{}
	mux := http.NewServeMux()
	mux.HandleFunc("POST /paypal/v1/oauth2/token", func(w http.ResponseWriter, r *http.Request) {
		u, p, ok := r.BasicAuth()
		_ = r.ParseForm()
		if !ok || u != "cid" || p != "sec" || r.Form.Get("grant_type") != "client_credentials" ||
			r.Header.Get("Content-Type") != "application/x-www-form-urlencoded" {
			w.WriteHeader(401)
			_, _ = w.Write([]byte(`{"error":"invalid_client"}`))
			return
		}
		n := f.tokens.Add(1)
		_, _ = fmt.Fprintf(w, `{"access_token":"A21AAtok%d","token_type":"Bearer","expires_in":900}`, n)
	})
	auth := func(w http.ResponseWriter, r *http.Request) bool {
		if f.rejectN.Load() > 0 {
			f.rejectN.Add(-1)
			w.WriteHeader(401)
			return false
		}
		if !strings.HasPrefix(r.Header.Get("Authorization"), "Bearer A21AAtok") {
			w.WriteHeader(401)
			return false
		}
		return true
	}
	mux.HandleFunc("POST /paypal/v2/checkout/orders", func(w http.ResponseWriter, r *http.Request) {
		if !auth(w, r) {
			return
		}
		b := make([]byte, 4096)
		n, _ := r.Body.Read(b)
		f.lastBody.Store(string(b[:n]))
		if r.Header.Get("PayPal-Request-Id") == "" {
			w.WriteHeader(400)
			return
		}
		f.orders.Add(1)
		w.WriteHeader(201)
		_, _ = w.Write([]byte(`{"id":"5O190127TN364715T","status":"PAYER_ACTION_REQUIRED","links":[{"href":"http://localhost:8080/checkout/ses_1?t=x","rel":"payer-action","method":"GET"}]}`))
	})
	mux.HandleFunc("POST /paypal/v2/checkout/orders/{id}/capture", func(w http.ResponseWriter, r *http.Request) {
		if !auth(w, r) {
			return
		}
		f.captures.Add(1)
		w.WriteHeader(201)
		_, _ = w.Write([]byte(`{"id":"` + r.PathValue("id") + `","status":"COMPLETED"}`))
	})
	mux.HandleFunc("GET /paypal/v2/checkout/orders/{id}", func(w http.ResponseWriter, r *http.Request) {
		if !auth(w, r) {
			return
		}
		_, _ = w.Write([]byte(`{"id":"` + r.PathValue("id") + `","status":"COMPLETED"}`))
	})
	f.srv = httptest.NewServer(mux)
	t.Cleanup(f.srv.Close)
	return f
}

func merchant() *driver.Merchant {
	env := map[string]string{"PAYPAL_MERCHANT_1_CLIENT_ID": "cid", "PAYPAL_MERCHANT_1_CLIENT_SECRET": "sec", "PAYPAL_MERCHANT_1_WEBHOOK_ID": "WH1"}
	return New().Merchants(func(k string) string { return env[k] })["1"]
}

func TestMerchants(t *testing.T) {
	m := merchant()
	if m == nil || m.ID != "1" || m.ReturnURL != "http://merchantsim:9200/return/paypal-1" {
		t.Fatalf("merchant: %+v", m)
	}
	if New().Merchants(func(string) string { return "" })["2"] != nil {
		t.Fatal("sin variables no hay comercio")
	}
}

func TestCreateFinishStatus(t *testing.T) {
	f := newFakeCore(t)
	d := New()
	m := merchant()
	env := driver.Env{HTTP: f.srv.Client(), CoreURL: f.srv.URL}
	ctx := context.Background()
	o := driver.Order{Reference: "SIM-x-1", Amount: 12345, Currency: "USD", ReturnURL: "http://merchantsim:9200/return/paypal-1", IdemKey: "sim-x-1"}
	cr, code, err := d.Create(ctx, env, m, o)
	if err != nil || code != 201 || cr.Ref != "5O190127TN364715T" || cr.Entry.URL == "" {
		t.Fatalf("create: %v %d %+v", err, code, cr)
	}
	body := f.lastBody.Load().(string)
	for _, s := range []string{`"intent":"CAPTURE"`, `"value":"123.45"`, `"currency_code":"USD"`, `"return_url"`} {
		if !strings.Contains(body, s) {
			t.Fatalf("falta %s en %s", s, body)
		}
	}
	if strings.Contains(body, "card") {
		t.Fatal("no debe enviar payment_source de tarjeta")
	}
	// Finish sin PayerID: no captura
	if err := d.Finish(ctx, env, m, cr, "http://merchantsim:9200/return/paypal-1?token="+cr.Ref); err != nil || f.captures.Load() != 0 {
		t.Fatalf("no debia capturar: %v", err)
	}
	if err := d.Finish(ctx, env, m, cr, "http://merchantsim:9200/return/paypal-1?token="+cr.Ref+"&PayerID=ABC"); err != nil || f.captures.Load() != 1 {
		t.Fatalf("captura: %v", err)
	}
	if st, err := d.Status(ctx, env, m, cr); err != nil || st != driver.StApproved {
		t.Fatalf("status %s %v", st, err)
	}
	if f.tokens.Load() != 1 {
		t.Fatalf("el token debe cachearse: %d", f.tokens.Load())
	}
}

func TestTokenRenewOn401(t *testing.T) {
	f := newFakeCore(t)
	d := New()
	m := merchant()
	env := driver.Env{HTTP: f.srv.Client(), CoreURL: f.srv.URL}
	cr := &driver.Created{Ref: "X"}
	if _, err := d.Status(context.Background(), env, m, cr); err != nil {
		t.Fatal(err)
	}
	f.rejectN.Store(1)
	if _, err := d.Status(context.Background(), env, m, cr); err != nil {
		t.Fatal(err)
	}
	if f.tokens.Load() != 2 {
		t.Fatalf("tras 401 debe pedir token nuevo: %d", f.tokens.Load())
	}
}

func TestBadCredentials(t *testing.T) {
	f := newFakeCore(t)
	m := merchant()
	m.Cred["client_secret"] = "mal"
	env := driver.Env{HTTP: f.srv.Client(), CoreURL: f.srv.URL}
	_, code, err := New().Create(context.Background(), env, m, driver.Order{IdemKey: "k", Currency: "USD", Amount: 100})
	if err == nil || code != 401 {
		t.Fatalf("esperaba 401: %v %d", err, code)
	}
}

func TestTokenConcurrent(t *testing.T) {
	f := newFakeCore(t)
	d := New()
	m := merchant()
	env := driver.Env{HTTP: f.srv.Client(), CoreURL: f.srv.URL}
	var wg sync.WaitGroup
	for i := 0; i < 30; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, _ = d.Status(context.Background(), env, m, &driver.Created{Ref: "X"})
		}()
	}
	wg.Wait()
	if f.tokens.Load() != 1 {
		t.Fatalf("un solo token por comercio: %d", f.tokens.Load())
	}
}

// ---- Webhooks

type signer struct {
	key  *rsa.PrivateKey
	srv  *httptest.Server
	url  string
	host string
}

func newSigner(t *testing.T) *signer {
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	tpl := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "lab"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(24 * time.Hour), SignatureAlgorithm: x509.SHA256WithRSA}
	der, err := x509.CreateCertificate(rand.Reader, tpl, tpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	pemb := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	mux := http.NewServeMux()
	mux.HandleFunc("/paypal/certs/CERT-aaaa-bbbb.pem", func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write(pemb) })
	s := httptest.NewServer(mux)
	t.Cleanup(s.Close)
	u, _ := url.Parse(s.URL)
	return &signer{key: key, srv: s, url: s.URL + "/paypal/certs/CERT-aaaa-bbbb.pem", host: u.Hostname()}
}

func (s *signer) sign(tid, ts, wid string, body []byte) string {
	msg := fmt.Sprintf("%s|%s|%s|%d", tid, ts, wid, crc32.ChecksumIEEE(body))
	h := sha256.Sum256([]byte(msg))
	sig, _ := rsa.SignPKCS1v15(rand.Reader, s.key, crypto.SHA256, h[:])
	return base64.StdEncoding.EncodeToString(sig)
}

func (s *signer) inbound(tid string, ts time.Time, body string) *driver.Inbound {
	t := ts.UTC().Format("2006-01-02T15:04:05Z")
	h := http.Header{}
	h.Set("PAYPAL-TRANSMISSION-ID", tid)
	h.Set("PAYPAL-TRANSMISSION-TIME", t)
	h.Set("PAYPAL-TRANSMISSION-SIG", s.sign(tid, t, "WH1", []byte(body)))
	h.Set("PAYPAL-CERT-URL", s.url)
	h.Set("PAYPAL-AUTH-ALGO", "SHA256withRSA")
	return &driver.Inbound{Header: h, Body: []byte(body)}
}

const capBody = `{"id":"WH-1","event_type":"PAYMENT.CAPTURE.COMPLETED","resource":{"id":"CAP1","status":"COMPLETED","supplementary_data":{"related_ids":{"order_id":"ORD1"}}}}`
const ordBody = `{"id":"WH-2","event_type":"CHECKOUT.ORDER.APPROVED","resource":{"id":"ORD2","status":"APPROVED"}}`

func wm(s *signer) *driver.Merchant {
	m := merchant()
	m.Cred["cert_hosts"] = s.host
	return m
}

func TestReceiveValid(t *testing.T) {
	s := newSigner(t)
	d, m, now := New(), wm(s), time.Now()
	r := d.Receive(m, s.inbound("t1", now, capBody), now)
	if r.Code != 200 || r.Event == nil || r.Event.Ref != "ORD1" || r.Event.ID != "WH-1" || r.Event.Status != driver.StApproved {
		t.Fatalf("%+v", r)
	}
	r = d.Receive(m, s.inbound("t2", now, ordBody), now)
	if r.Event == nil || r.Event.Ref != "ORD2" {
		t.Fatalf("order approved: %+v", r)
	}
}

func TestReceiveFakeSignature(t *testing.T) {
	s := newSigner(t)
	d, m, now := New(), wm(s), time.Now()
	in := s.inbound("t1", now, capBody)
	in.Header.Set("PAYPAL-TRANSMISSION-SIG", base64.StdEncoding.EncodeToString(make([]byte, 256)))
	if r := d.Receive(m, in, now); r.Code != 401 || r.Event != nil || r.Reason != "invalid_signature" {
		t.Fatalf("%+v", r)
	}
	// firmada por otra clave
	other := newSigner(t)
	in = s.inbound("t3", now, capBody)
	in.Header.Set("PAYPAL-TRANSMISSION-SIG", other.sign("t3", in.Header.Get("PAYPAL-TRANSMISSION-TIME"), "WH1", []byte(capBody)))
	if r := d.Receive(m, in, now); r.Code != 401 || r.Event != nil {
		t.Fatalf("otra clave: %+v", r)
	}
}

func TestReceiveTamperedBody(t *testing.T) {
	s := newSigner(t)
	d, m, now := New(), wm(s), time.Now()
	in := s.inbound("t1", now, capBody)
	in.Body = []byte(strings.Replace(capBody, "ORD1", "ORD9", 1))
	if r := d.Receive(m, in, now); r.Code != 401 || r.Event != nil {
		t.Fatalf("%+v", r)
	}
}

func TestReceiveWrongWebhookID(t *testing.T) {
	s := newSigner(t)
	d, m, now := New(), wm(s), time.Now()
	m.Cred["webhook_id"] = "OTRO"
	if r := d.Receive(m, s.inbound("t1", now, capBody), now); r.Code != 401 || r.Event != nil {
		t.Fatalf("%+v", r)
	}
}

func TestReceiveWindow(t *testing.T) {
	s := newSigner(t)
	d, m, now := New(), wm(s), time.Now()
	if r := d.Receive(m, s.inbound("old", now.Add(-6*time.Minute), capBody), now); r.Code != 401 || r.Reason != "stale_timestamp" || r.Event != nil {
		t.Fatalf("antigua: %+v", r)
	}
	if r := d.Receive(m, s.inbound("fut", now.Add(6*time.Minute), capBody), now); r.Code != 401 || r.Event != nil {
		t.Fatalf("futura: %+v", r)
	}
	if r := d.Receive(m, s.inbound("ok", now.Add(-4*time.Minute), capBody), now); r.Code != 200 {
		t.Fatalf("dentro de ventana: %+v", r)
	}
}

func TestReceiveReplay(t *testing.T) {
	s := newSigner(t)
	d, m, now := New(), wm(s), time.Now()
	if r := d.Receive(m, s.inbound("same", now, capBody), now); r.Code != 200 {
		t.Fatalf("%+v", r)
	}
	if r := d.Receive(m, s.inbound("same", now, capBody), now); r.Code != 409 || r.Event != nil {
		t.Fatalf("replay: %+v", r)
	}
	// mismo evento con transmission-id nuevo (reintento): entregado; dedup por Event.ID a cargo del receptor
	if r := d.Receive(m, s.inbound("other", now, capBody), now); r.Code != 200 || r.Event == nil || r.Event.ID != "WH-1" {
		t.Fatalf("reintento: %+v", r)
	}
}

func TestReceiveCertURLPolicy(t *testing.T) {
	s := newSigner(t)
	d, m, now := New(), wm(s), time.Now()
	in := s.inbound("t1", now, capBody)
	m.Cred["cert_hosts"] = "edge" // host del servidor de prueba no esta en la lista blanca
	if r := d.Receive(m, in, now); r.Code != 401 || r.Reason != "cert_host" {
		t.Fatalf("host: %+v", r)
	}
	m.Cred["cert_hosts"] = s.host
	in.Header.Set("PAYPAL-CERT-URL", s.srv.URL+"/otra/ruta.pem")
	if r := d.Receive(m, in, now); r.Code != 401 || r.Reason != "cert_url" {
		t.Fatalf("ruta: %+v", r)
	}
	in.Header.Set("PAYPAL-CERT-URL", strings.Replace(s.url, "http://", "http://u:p@", 1))
	if r := d.Receive(m, in, now); r.Code != 401 || r.Reason != "cert_url" {
		t.Fatalf("userinfo: %+v", r)
	}
	for _, h := range []string{"PAYPAL-AUTH-ALGO", "PAYPAL-TRANSMISSION-ID"} {
		in := s.inbound("t9", now, capBody)
		in.Header.Del(h)
		if r := d.Receive(wm(s), in, now); r.Code != 400 || r.Event != nil {
			t.Fatalf("sin %s: %+v", h, r)
		}
	}
	in = s.inbound("t10", now, capBody)
	in.Header.Set("PAYPAL-AUTH-ALGO", "SHA1withRSA")
	if r := d.Receive(wm(s), in, now); r.Code != 401 {
		t.Fatalf("algo: %+v", r)
	}
}

func TestFinishWithoutLocationCapturesApproved(t *testing.T) {
	f := newFakeCore(t)
	f.srv.Config.Handler.(*http.ServeMux).HandleFunc("GET /paypal/v2/checkout/orders/APPR", func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`{"id":"APPR","status":"APPROVED"}`))
	})
	d, m := New(), merchant()
	env := driver.Env{HTTP: f.srv.Client(), CoreURL: f.srv.URL}
	if err := d.Finish(context.Background(), env, m, &driver.Created{Ref: "APPR", Extra: map[string]string{"idem": "k"}}, ""); err != nil || f.captures.Load() != 1 {
		t.Fatalf("debe capturar APPROVED: %v", err)
	}
	// COMPLETED (ruta generica del fake): no captura de nuevo
	if err := d.Finish(context.Background(), env, m, &driver.Created{Ref: "OTHER", Extra: map[string]string{"idem": "k"}}, ""); err != nil || f.captures.Load() != 1 {
		t.Fatalf("no debe capturar: %v", err)
	}
}

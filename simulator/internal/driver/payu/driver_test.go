package payu

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	"paylab/simulator/internal/driver"
)

// Clave y datos publicos de los ejemplos oficiales de PayU (no son secretos).
const (
	pubKey = "4Vj8eK4rloUd272L48hsrarnUA"
	pubMID = "508029"
)

func merch() *driver.Merchant {
	return &driver.Merchant{ID: "1", Profile: "payu", Cred: map[string]string{
		"merchant_id": pubMID, "account_id": "512321", "api_login": "lab_login_abcdef", "api_key": pubKey}}
}

func TestMerchantsFromEnv(t *testing.T) {
	env := map[string]string{"PAYU_2_MERCHANT_ID": "7100102", "PAYU_2_ACCOUNT_ID": "710012", "PAYU_2_API_LOGIN": "lg", "PAYU_2_API_KEY": "k"}
	ms := (&Driver{}).Merchants(func(k string) string { return env[k] })
	if len(ms) != 1 || ms["2"] == nil || ms["2"].ReturnURL != "http://merchantsim:9200/return/payu-2" || ms["2"].Cred["api_key"] != "k" {
		t.Fatalf("merchants: %+v", ms)
	}
}

func TestCreateFormSigned(t *testing.T) {
	m := merch()
	c, code, err := (&Driver{}).Create(context.Background(), driver.Env{CoreURL: "http://core:8080/"}, m,
		driver.Order{Index: 3, Reference: "SIM-x-3", Amount: 2000000, Currency: "COP", ReturnURL: "http://merchantsim:9200/return/payu-1"})
	if err != nil || code != 200 || c.Ref != "SIM-x-3" {
		t.Fatal(c, code, err)
	}
	if c.Entry.Method != "POST" || c.Entry.URL != "http://core:8080/payu/ppp-web-gateway-payu/" {
		t.Fatalf("entry: %+v", c.Entry)
	}
	f := c.Entry.Form
	if f.Get("amount") != "20000" || f.Get("referenceCode") != "SIM-x-3" || f.Get("merchantId") != pubMID {
		t.Fatalf("form: %v", f)
	}
	want := digest("MD5", pubKey+"~"+pubMID+"~SIM-x-3~20000~COP", "")
	if f.Get("signature") != want {
		t.Fatal("firma de formulario distinta")
	}
	if strings.Contains(f.Encode(), pubKey) {
		t.Fatal("la apiKey no debe viajar en el formulario")
	}
	if amountString(1234550) != "12345.50" || amountString(100) != "1" {
		t.Fatal("amountString")
	}
	// vector oficial del formulario: apiKey~508029~TestPayU~20000~COP -> 7ee7cf80...
	if g := formSignature(pubKey, pubMID, "TestPayU", "20000", "COP"); !strings.HasPrefix(g, "7ee7cf80") {
		t.Fatalf("vector formulario: %s", g)
	}
}

func TestStatusReports(t *testing.T) {
	var gotBody map[string]any
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/payu/reports-api/4.0/service.cgi" || r.Header.Get("X-Real-IP") != "" {
			t.Errorf("ruta/cabecera: %s", r.URL.Path)
		}
		b, _ := io.ReadAll(r.Body)
		_ = json.Unmarshal(b, &gotBody)
		w.Header().Set("Content-Type", "application/json")
		ref := gotBody["details"].(map[string]any)["referenceCode"].(string)
		switch ref {
		case "none":
			_, _ = w.Write([]byte(`{"code":"SUCCESS","error":null,"result":{"payload":[]}}`))
		case "429":
			w.WriteHeader(429)
		default:
			_, _ = w.Write([]byte(`{"code":"SUCCESS","error":null,"result":{"payload":[{"status":"` + ref + `"}]}}`))
		}
	}))
	defer srv.Close()
	env := driver.Env{HTTP: srv.Client(), CoreURL: srv.URL}
	for in, want := range map[string]string{"CAPTURED": driver.StApproved, "DECLINED": driver.StDeclined, "EXPIRED": driver.StExpired,
		"CANCELLED": driver.StCancelled, "ERROR": driver.StError, "NEW": driver.StCreated, "IN_PROGRESS": driver.StPendingAuth, "none": driver.StCreated} {
		got, err := (&Driver{}).Status(context.Background(), env, merch(), &driver.Created{Ref: in})
		if err != nil || got != want {
			t.Errorf("%s -> %s (%v), esperado %s", in, got, err, want)
		}
	}
	mer := gotBody["merchant"].(map[string]any)
	if mer["apiLogin"] != "lab_login_abcdef" || mer["apiKey"] != pubKey || gotBody["command"] != "ORDER_DETAIL_BY_REFERENCE_CODE" {
		t.Fatalf("autenticacion mal formada: %v", gotBody)
	}
	if _, err := (&Driver{}).Status(context.Background(), env, merch(), &driver.Created{Ref: "429"}); err == nil {
		t.Fatal("429 debe ser error")
	}
}

func TestStatePol(t *testing.T) {
	for k, v := range map[string]string{"4": driver.StApproved, "6": driver.StDeclined, "5": driver.StExpired, "7": driver.StPendingAuth, "104": driver.StError} {
		if statePolStatus(k) != v {
			t.Errorf("state_pol %s", k)
		}
	}
}

func TestConfirmationValue(t *testing.T) {
	for in, want := range map[string]string{"150.00": "150.0", "150.0": "150.0", "150": "150.0", "150.25": "150.25", "150.26": "150.26",
		"20000.00": "20000.0", "20000.50": "20000.5", "0.125": "0.12", "0.135": "0.14", "10.10": "10.1"} {
		if g, ok := confirmationValue(in); !ok || g != want {
			t.Errorf("%s -> %s, esperado %s", in, g, want)
		}
	}
	if _, ok := confirmationValue("abc"); ok {
		t.Fatal("valor invalido")
	}
}

func notif(m *driver.Merchant, ref, value, state, tx string, alg string) url.Values {
	nv, _ := confirmationValue(value)
	msg := strings.Join([]string{m.Cred["api_key"], m.Cred["merchant_id"], ref, nv, "COP", state}, "~")
	return url.Values{"merchant_id": {m.Cred["merchant_id"]}, "reference_sale": {ref}, "state_pol": {state}, "value": {value}, "currency": {"COP"},
		"transaction_id": {tx}, "attempts": {"1"}, "sign": {digest(alg, msg, m.Cred["api_key"])}}
}

func recv(m *driver.Merchant, body string) driver.Receipt {
	return (&Driver{}).Receive(m, &driver.Inbound{Header: http.Header{"Content-Type": {"application/x-www-form-urlencoded"}}, Body: []byte(body)}, time.Now())
}

func TestReceive(t *testing.T) {
	m := merch()
	for _, alg := range []string{"MD5", "SHA", "SHA256", "HMAC-SHA256"} {
		rc := recv(m, notif(m, "SIM-r-1", "20000.00", "4", "tx-1", alg).Encode())
		if rc.Code != 200 || rc.Event == nil || rc.Event.Ref != "SIM-r-1" || rc.Event.Status != driver.StApproved || rc.Event.ID != "tx-1:4" {
			t.Fatalf("%s valida: %+v", alg, rc)
		}
	}
	// firma falsa
	f := notif(m, "SIM-r-1", "20000.00", "4", "tx-1", "MD5")
	f.Set("sign", strings.Repeat("0", 32))
	if rc := recv(m, f.Encode()); rc.Event != nil || rc.Code != 401 || rc.Reason != "invalid_signature" {
		t.Fatalf("firma falsa: %+v", rc)
	}
	// cuerpo alterado: cambia valor, estado o referencia tras firmar
	for k, v := range map[string]string{"value": "1.00", "state_pol": "6", "reference_sale": "SIM-otro", "currency": "USD"} {
		g := notif(m, "SIM-r-1", "20000.00", "4", "tx-1", "MD5")
		g.Set(k, v)
		if rc := recv(m, g.Encode()); rc.Event != nil || rc.Code != 401 {
			t.Fatalf("alterado %s: %+v", k, rc)
		}
	}
	// valor con distinta representacion pero igual cantidad (20000.0 vs 20000.00) firma igual
	g := notif(m, "SIM-r-1", "20000.00", "4", "tx-1", "MD5")
	g.Set("value", "20000.0")
	if rc := recv(m, g.Encode()); rc.Event == nil {
		t.Fatalf("20000.0 equivale a 20000.00: %+v", rc)
	}
	// comercio ajeno / campos que faltan / tipo de contenido
	other := merch()
	other.Cred = map[string]string{"merchant_id": "999", "api_key": "otra"}
	if rc := recv(other, notif(m, "SIM-r-1", "20000.00", "4", "tx-1", "MD5").Encode()); rc.Event != nil {
		t.Fatal("comercio ajeno")
	}
	g = notif(m, "SIM-r-1", "20000.00", "4", "tx-1", "MD5")
	g.Del("transaction_id")
	if rc := recv(m, g.Encode()); rc.Event != nil || rc.Code != 400 {
		t.Fatalf("falta transaction_id: %+v", rc)
	}
	if rc := (&Driver{}).Receive(m, &driver.Inbound{Header: http.Header{"Content-Type": {"application/json"}}, Body: []byte("{}")}, time.Now()); rc.Event != nil || rc.Code != 415 {
		t.Fatalf("json: %+v", rc)
	}
}

// Anti-replay: PayU no firma marca de tiempo; una firma valida de hace dias sigue siendo valida (decision documentada) y
// la repeticion se identifica por ID estable (transaction_id:state_pol) para que el receptor deduplique.
func TestReceiveNoTimeWindowStableID(t *testing.T) {
	m := merch()
	body := notif(m, "SIM-r-2", "150.25", "6", "tx-9", "MD5").Encode()
	d := &Driver{}
	in := &driver.Inbound{Header: http.Header{}, Body: []byte(body)}
	a, b := d.Receive(m, in, time.Now()), d.Receive(m, in, time.Now().Add(72*time.Hour))
	if a.Event == nil || b.Event == nil || a.Event.ID != b.Event.ID || a.Event.Status != driver.StDeclined || a.Code != 200 || b.Code != 200 {
		t.Fatalf("%+v %+v", a, b)
	}
}

// Vectores oficiales de la pagina de confirmacion (ver docs/providers/payu.md): HMAC-SHA256 con clave "test123".
func TestOfficialConfirmationVectors(t *testing.T) {
	cases := []struct{ ref, value, want string }{
		{"PayUTest01", "150.00", "65fb2b3452572784e23e7d6480359fd2507c54dd285ca3c4dceffb8764cfb66f"},
		{"PayUTest01", "150.25", "7770a7933b90570a078fcacce1790eb13079cdf8f8a6e900b79f4f5eb96b8024"},
	}
	for _, c := range cases {
		nv, _ := confirmationValue(c.value)
		msg := strings.Join([]string{pubKey, pubMID, c.ref, nv, "USD", "4"}, "~")
		if g := digest("HMAC-SHA256", msg, "test123"); g != c.want {
			t.Errorf("%s: %s", c.value, g)
		}
	}
	nv, _ := confirmationValue("150.26")
	if g := digest("MD5", strings.Join([]string{pubKey, pubMID, "TestPayU05", nv, "USD", "4"}, "~"), ""); g != "1d95778a651e11a0ab93c2169a519cd6" {
		t.Errorf("MD5 150.26: %s", g)
	}
}

// Package payu es el driver del perfil PayU Latam (Colombia). Flujo: WebCheckout (formulario POST firmado con MD5 hacia la
// entrada de PayU del nucleo -> pagina alojada), consulta de estado por Reports API 4.0 (ORDER_DETAIL_BY_REFERENCE_CODE) y
// recepcion de la "confirmation page" (POST form-urlencoded) verificando la firma con el algoritmo real de PayU.
package payu

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/md5"
	"crypto/sha1"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"

	"paylab/simulator/internal/driver"
)

// Driver implementa driver.Driver para PayU. No guarda estado mutable: es seguro entre goroutines.
type Driver struct{}

func init() { driver.Register(&Driver{}) }

func (*Driver) Profile() string { return "payu" }

// Merchants lee PAYU_<n>_{MERCHANT_ID,ACCOUNT_ID,API_LOGIN,API_KEY,RETURN_URL}.
func (*Driver) Merchants(getenv func(string) string) map[string]*driver.Merchant {
	if getenv == nil {
		getenv = os.Getenv
	}
	out := map[string]*driver.Merchant{}
	for _, id := range []string{"1", "2"} {
		p := "PAYU_" + id + "_"
		mid, key := getenv(p+"MERCHANT_ID"), getenv(p+"API_KEY")
		if mid == "" || key == "" {
			continue
		}
		ru := getenv(p + "RETURN_URL")
		if ru == "" {
			ru = "http://merchantsim:9200/return/payu-" + id
		}
		out[id] = &driver.Merchant{ID: id, Profile: "payu", ReturnURL: ru, Cred: map[string]string{
			"merchant_id": mid, "account_id": getenv(p + "ACCOUNT_ID"), "api_login": getenv(p + "API_LOGIN"), "api_key": key}}
	}
	return out
}

// amountString formatea centavos como PayU en el formulario: entero si no hay centavos, si no x.yz. Se firma TAL COMO SE ENVIA.
func amountString(cents int64) string {
	if cents%100 == 0 {
		return fmt.Sprintf("%d", cents/100)
	}
	return fmt.Sprintf("%d.%02d", cents/100, cents%100)
}

func digest(alg, msg, key string) string {
	switch alg {
	case "SHA":
		h := sha1.Sum([]byte(msg))
		return hex.EncodeToString(h[:])
	case "SHA256":
		h := sha256.Sum256([]byte(msg))
		return hex.EncodeToString(h[:])
	case "HMAC-SHA256":
		m := hmac.New(sha256.New, []byte(key))
		m.Write([]byte(msg))
		return hex.EncodeToString(m.Sum(nil))
	}
	h := md5.Sum([]byte(msg))
	return hex.EncodeToString(h[:])
}

// formSignature: MD5(ApiKey~merchantId~referenceCode~amount~currency).
func formSignature(apiKey, merchantID, ref, amount, currency string) string {
	return digest("MD5", strings.Join([]string{apiKey, merchantID, ref, amount, currency}, "~"), "")
}

// Create arma el formulario firmado del WebCheckout. No hay llamada HTTP del comercio: el "navegador" lo envia por POST
// (la orden nace en el nucleo al recibirlo), por eso el codigo devuelto es 200 sin ida a la red.
func (*Driver) Create(_ context.Context, env driver.Env, m *driver.Merchant, o driver.Order) (*driver.Created, int, error) {
	if len(o.Reference) == 0 || len(o.Reference) > 64 {
		return nil, 0, fmt.Errorf("payu: referenceCode invalido (1-64)")
	}
	amount := amountString(o.Amount)
	f := url.Values{}
	f.Set("merchantId", m.Cred["merchant_id"])
	f.Set("accountId", m.Cred["account_id"])
	f.Set("description", "Pedido "+o.Reference)
	f.Set("referenceCode", o.Reference)
	f.Set("amount", amount)
	f.Set("tax", "0")
	f.Set("taxReturnBase", "0")
	f.Set("currency", o.Currency)
	f.Set("signature", formSignature(m.Cred["api_key"], m.Cred["merchant_id"], o.Reference, amount, o.Currency))
	f.Set("test", "1")
	f.Set("buyerEmail", "cliente"+fmt.Sprint(o.Index)+"@example.test")
	f.Set("buyerFullName", "Cliente Prueba")
	f.Set("responseUrl", o.ReturnURL)
	f.Set("algorithmSignature", "MD5")
	return &driver.Created{Ref: o.Reference, Entry: driver.Entry{Method: "POST",
		URL: strings.TrimRight(env.CoreURL, "/") + "/payu/ppp-web-gateway-payu/", Form: f}}, 200, nil
}

// Finish: PayU no exige accion del comercio tras el pago (la verdad llega por confirmacion/Reports).
func (*Driver) Finish(context.Context, driver.Env, *driver.Merchant, *driver.Created, string) error {
	return nil
}

type reportsResp struct {
	Code   string `json:"code"`
	Error  string `json:"error"`
	Result struct {
		Payload json.RawMessage `json:"payload"`
	} `json:"result"`
}

// Status consulta Reports API 4.0: ORDER_DETAIL_BY_REFERENCE_CODE con merchant.apiLogin/apiKey en el cuerpo.
func (*Driver) Status(ctx context.Context, env driver.Env, m *driver.Merchant, c *driver.Created) (string, error) {
	body, _ := json.Marshal(map[string]any{
		"language": "es", "command": "ORDER_DETAIL_BY_REFERENCE_CODE",
		"merchant": map[string]string{"apiLogin": m.Cred["api_login"], "apiKey": m.Cred["api_key"]},
		"details":  map[string]string{"referenceCode": c.Ref}, "test": true})
	req, err := http.NewRequestWithContext(ctx, "POST", strings.TrimRight(env.CoreURL, "/")+"/payu/reports-api/4.0/service.cgi", bytes.NewReader(body))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	resp, err := env.HTTP.Do(req)
	if err != nil {
		return "", fmt.Errorf("payu reports: %w", err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != 200 {
		return "", fmt.Errorf("payu reports: http %d", resp.StatusCode)
	}
	return parseReports(b)
}

func parseReports(b []byte) (string, error) {
	var r reportsResp
	if err := json.Unmarshal(b, &r); err != nil {
		return "", fmt.Errorf("payu reports: respuesta invalida")
	}
	if r.Code != "SUCCESS" {
		return "", fmt.Errorf("payu reports: code=%s %s", r.Code, r.Error)
	}
	var orders []struct {
		Status string `json:"status"`
	}
	if p := bytes.TrimSpace(r.Result.Payload); len(p) > 0 && p[0] == '[' {
		_ = json.Unmarshal(p, &orders)
	}
	if len(orders) == 0 {
		return driver.StCreated, nil // aun no hay orden (el formulario no se ha enviado/procesado)
	}
	return MapStatus(orders[len(orders)-1].Status), nil
}

// MapStatus traduce el status de la orden (Reports) a estado canonico.
func MapStatus(s string) string {
	switch strings.ToUpper(s) {
	case "NEW":
		return driver.StCreated
	case "IN_PROGRESS":
		return driver.StPendingAuth
	case "CAPTURED", "APPROVED":
		return driver.StApproved
	case "DECLINED", "REJECTED":
		return driver.StDeclined
	case "EXPIRED":
		return driver.StExpired
	case "CANCELLED":
		return driver.StCancelled
	}
	return driver.StError
}

// statePolStatus traduce state_pol de la confirmacion.
func statePolStatus(s string) string {
	switch s {
	case "4":
		return driver.StApproved
	case "6":
		return driver.StDeclined
	case "5":
		return driver.StExpired
	case "7":
		return driver.StPendingAuth
	}
	return driver.StError
}

// confirmationValue: new_value de la firma de confirmacion: redondeo half-even a 2 decimales y, si el segundo es 0, 1 decimal.
func confirmationValue(v string) (string, bool) {
	r, ok := new(big.Rat).SetString(strings.TrimSpace(v))
	if !ok || r.Sign() < 0 {
		return "", false
	}
	cents := roundHalfEven(new(big.Rat).Mul(r, big.NewRat(100, 1)))
	q, rem := new(big.Int).QuoRem(cents, big.NewInt(100), new(big.Int))
	d := rem.Int64()
	if d%10 == 0 {
		return fmt.Sprintf("%s.%d", q.String(), d/10), true
	}
	return fmt.Sprintf("%s.%02d", q.String(), d), true
}

func roundHalfEven(r *big.Rat) *big.Int {
	q, rem := new(big.Int).QuoRem(r.Num(), r.Denom(), new(big.Int))
	twice := new(big.Int).Mul(rem, big.NewInt(2))
	switch c := twice.CmpAbs(r.Denom()); {
	case c > 0, c == 0 && q.Bit(0) == 1:
		q.Add(q, big.NewInt(1))
	}
	return q
}

// confirmationSignatures devuelve las firmas validas posibles de la confirmacion. El algoritmo no viaja en la peticion;
// se deduce por la longitud del hex (32 MD5, 40 SHA-1, 64 SHA-256 o HMAC-SHA256 con la apiKey como clave).
func confirmationSignatures(apiKey, merchantID, ref, newValue, currency, statePol string) []string {
	msg := strings.Join([]string{apiKey, merchantID, ref, newValue, currency, statePol}, "~")
	return []string{digest("MD5", msg, ""), digest("SHA", msg, ""), digest("SHA256", msg, ""), digest("HMAC-SHA256", msg, apiKey)}
}

func reject(code int, reason string) driver.Receipt {
	return driver.Receipt{Code: code, Reason: reason, ContentType: "text/plain; charset=utf-8"}
}

// Receive verifica la confirmacion (confirmation page): POST x-www-form-urlencoded con sign, firma
// ApiKey~merchant_id~reference_sale~new_value~currency~state_pol. HTTP 200 = entregado. PayU no define marca de tiempo ni
// ventana anti-replay en la notificacion: la repeticion se detecta por transaction_id+state_pol y se contesta 200 igual.
func (*Driver) Receive(m *driver.Merchant, in *driver.Inbound, _ time.Time) driver.Receipt {
	apiKey := m.Cred["api_key"]
	if apiKey == "" {
		return reject(404, "unknown_merchant")
	}
	if ct := in.Header.Get("Content-Type"); ct != "" && !strings.HasPrefix(strings.ToLower(ct), "application/x-www-form-urlencoded") {
		return reject(415, "bad_content_type")
	}
	f, err := url.ParseQuery(string(in.Body))
	if err != nil {
		return reject(400, "malformed")
	}
	ref, state, value, cur, sign, tx := f.Get("reference_sale"), f.Get("state_pol"), f.Get("value"), f.Get("currency"), f.Get("sign"), f.Get("transaction_id")
	if ref == "" || state == "" || value == "" || cur == "" || sign == "" || tx == "" || len(ref) > 64 {
		return reject(400, "missing_fields")
	}
	if f.Get("merchant_id") != m.Cred["merchant_id"] {
		return reject(401, "merchant_mismatch")
	}
	nv, ok := confirmationValue(value)
	if !ok {
		return reject(400, "bad_value")
	}
	got := strings.ToLower(strings.TrimSpace(sign))
	valid := 0
	for _, want := range confirmationSignatures(apiKey, m.Cred["merchant_id"], ref, nv, cur, state) {
		valid |= subtle.ConstantTimeCompare([]byte(want), []byte(got))
	}
	if valid != 1 {
		return reject(401, "invalid_signature")
	}
	return driver.Receipt{Code: 200, ContentType: "text/plain; charset=utf-8", Event: &driver.Event{
		Ref: ref, Type: "confirmation", Status: statePolStatus(state), ID: tx + ":" + state, Attempt: f.Get("attempts")}}
}

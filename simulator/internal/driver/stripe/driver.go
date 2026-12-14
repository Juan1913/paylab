// Package stripe implementa el driver del perfil Stripe (Checkout Sessions, API 2026-11-18.endive):
// auth Bearer sk_test_..., cuerpos form anidados, pagina alojada y webhooks Stripe-Signature (t=,v1=).
package stripe

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"

	"paylab/simulator/internal/driver"
)

const (
	apiVersion = "2026-11-18.endive"
	tolerance  = 300 * time.Second // por defecto de las librerias oficiales
)

type Driver struct{}

func init() { driver.Register(&Driver{}) }

func (*Driver) Profile() string { return "stripe" }

func (*Driver) Merchants(getenv func(string) string) map[string]*driver.Merchant {
	if getenv == nil {
		getenv = os.Getenv
	}
	out := map[string]*driver.Merchant{}
	for _, id := range []string{"1", "2"} {
		p := "STRIPE_MERCHANT_" + id + "_"
		sk, wh := getenv(p+"SK"), getenv(p+"WHSEC")
		if sk == "" && wh == "" {
			continue
		}
		ru := getenv(p + "RETURN_URL")
		if ru == "" {
			ru = "http://merchantsim:9200/return/stripe-" + id
		}
		out[id] = &driver.Merchant{ID: id, Profile: "stripe", ReturnURL: ru, Cred: map[string]string{"sk": sk, "whsec": wh}}
	}
	return out
}

// auth fija la autenticacion y la version de API como lo hace el SDK oficial.
func auth(req *http.Request, m *driver.Merchant) {
	req.Header.Set("Authorization", "Bearer "+m.Cred["sk"])
	req.Header.Set("Stripe-Version", apiVersion)
	req.Header.Set("Accept", "application/json")
}

type session struct {
	ID            string `json:"id"`
	URL           string `json:"url"`
	Status        string `json:"status"`
	PaymentStatus string `json:"payment_status"`
	PaymentIntent string `json:"payment_intent"`
}

type apiError struct {
	Error struct {
		Type    string `json:"type"`
		Code    string `json:"code"`
		Message string `json:"message"`
	} `json:"error"`
}

func errInfo(b []byte) string {
	var e apiError
	if json.Unmarshal(b, &e) == nil {
		if e.Error.Code != "" {
			return e.Error.Code
		}
		return e.Error.Type
	}
	return ""
}

func orderForm(o driver.Order) url.Values {
	sep := "?"
	if strings.Contains(o.ReturnURL, "?") {
		sep = "&"
	}
	f := url.Values{}
	f.Set("mode", "payment")
	f.Set("ui_mode", "hosted_page")
	f.Set("line_items[0][price_data][currency]", strings.ToLower(o.Currency))
	f.Set("line_items[0][price_data][unit_amount]", strconv.FormatInt(o.Amount, 10))
	f.Set("line_items[0][price_data][product_data][name]", "Pedido "+o.Reference)
	f.Set("line_items[0][quantity]", "1")
	f.Set("success_url", o.ReturnURL+sep+"session_id={CHECKOUT_SESSION_ID}")
	f.Set("cancel_url", o.ReturnURL+sep+"cancelled=1")
	f.Set("client_reference_id", o.Reference)
	f.Set("metadata[order_ref]", o.Reference)
	return f
}

func (*Driver) Create(ctx context.Context, env driver.Env, m *driver.Merchant, o driver.Order) (*driver.Created, int, error) {
	req, err := http.NewRequestWithContext(ctx, "POST", strings.TrimRight(env.CoreURL, "/")+"/stripe/v1/checkout/sessions", strings.NewReader(orderForm(o).Encode()))
	if err != nil {
		return nil, 0, err
	}
	auth(req, m)
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	if o.IdemKey != "" {
		req.Header.Set("Idempotency-Key", o.IdemKey)
	}
	resp, err := env.HTTP.Do(req)
	if err != nil {
		return nil, 0, fmt.Errorf("create_session: %w", err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != 200 {
		return nil, resp.StatusCode, fmt.Errorf("create_session: http %d %s", resp.StatusCode, errInfo(b))
	}
	var s session
	if err := json.Unmarshal(b, &s); err != nil || s.ID == "" || s.URL == "" {
		return nil, resp.StatusCode, errors.New("create_session: respuesta invalida")
	}
	return &driver.Created{Ref: s.ID, Entry: driver.Entry{Method: "GET", URL: s.URL}}, resp.StatusCode, nil
}

// Finish: con Checkout alojado el comercio no ejecuta nada tras el retorno (la verdad es API/webhook).
func (*Driver) Finish(context.Context, driver.Env, *driver.Merchant, *driver.Created, string) error {
	return nil
}

func get(ctx context.Context, env driver.Env, m *driver.Merchant, path string, out any) error {
	req, err := http.NewRequestWithContext(ctx, "GET", strings.TrimRight(env.CoreURL, "/")+path, nil)
	if err != nil {
		return err
	}
	auth(req, m)
	resp, err := env.HTTP.Do(req)
	if err != nil {
		return fmt.Errorf("get: %w", err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != 200 {
		return fmt.Errorf("get: http %d %s", resp.StatusCode, errInfo(b))
	}
	return json.Unmarshal(b, out)
}

func (*Driver) Status(ctx context.Context, env driver.Env, m *driver.Merchant, c *driver.Created) (string, error) {
	var s session
	if err := get(ctx, env, m, "/stripe/v1/checkout/sessions/"+url.PathEscape(c.Ref), &s); err != nil {
		return "", err
	}
	switch {
	case s.PaymentStatus == "paid" || s.Status == "complete":
		return driver.StApproved, nil
	case s.Status == "open":
		return driver.StCreated, nil
	case s.Status == "expired":
		// una sesion expirada puede ser rechazo (PI requires_payment_method), cancelacion o expiracion
		if s.PaymentIntent == "" {
			return driver.StExpired, nil
		}
		var pi struct {
			Status             string `json:"status"`
			CancellationReason string `json:"cancellation_reason"`
		}
		if err := get(ctx, env, m, "/stripe/v1/payment_intents/"+url.PathEscape(s.PaymentIntent), &pi); err != nil {
			return "", err
		}
		return mapIntent(pi.Status, pi.CancellationReason), nil
	}
	return driver.StError, nil
}

func mapIntent(status, reason string) string {
	switch status {
	case "succeeded":
		return driver.StApproved
	case "requires_payment_method":
		return driver.StDeclined
	case "canceled":
		if reason == "requested_by_customer" {
			return driver.StCancelled
		}
		return driver.StExpired
	case "requires_action":
		return driver.StThreeDS
	case "processing":
		return driver.StPendingAuth
	}
	return driver.StError
}

// ---- webhooks ----

// Sign calcula Stripe-Signature como el servidor real: HMAC-SHA256 hex de "t.cuerpo" con la cadena whsec_ completa.
func Sign(whsec string, t int64, body []byte) string {
	mac := hmac.New(sha256.New, []byte(whsec))
	mac.Write([]byte(strconv.FormatInt(t, 10) + "."))
	mac.Write(body)
	return hex.EncodeToString(mac.Sum(nil))
}

type verifyErr string

func (e verifyErr) Error() string { return string(e) }

// verify replica Webhook.Signature.verifyHeader de las librerias oficiales: solo t y v1 (se ignora v0 y lo
// desconocido), comparacion en tiempo constante, y rechazo de marcas de tiempo mas antiguas que la tolerancia.
func verify(header string, body []byte, whsec string, now time.Time) error {
	if header == "" {
		return verifyErr("missing_signature")
	}
	var t int64
	haveT := false
	var v1 []string
	for _, item := range strings.Split(header, ",") {
		kv := strings.SplitN(strings.TrimSpace(item), "=", 2)
		if len(kv) != 2 {
			continue
		}
		switch kv[0] {
		case "t":
			n, err := strconv.ParseInt(kv[1], 10, 64)
			if err != nil {
				return verifyErr("invalid_signature")
			}
			t, haveT = n, true
		case "v1":
			v1 = append(v1, kv[1])
		}
	}
	if !haveT || len(v1) == 0 {
		return verifyErr("invalid_signature")
	}
	want, _ := hex.DecodeString(Sign(whsec, t, body))
	ok := false
	for _, s := range v1 {
		if got, err := hex.DecodeString(s); err == nil && hmac.Equal(got, want) {
			ok = true
		}
	}
	if !ok {
		return verifyErr("invalid_signature")
	}
	if now.Unix()-t > int64(tolerance/time.Second) {
		return verifyErr("stale_timestamp")
	}
	return nil
}

type event struct {
	ID   string `json:"id"`
	Type string `json:"type"`
	Data struct {
		Object struct {
			ID            string `json:"id"`
			Object        string `json:"object"`
			Status        string `json:"status"`
			PaymentStatus string `json:"payment_status"`
		} `json:"object"`
	} `json:"data"`
}

func reject(code int, reason string) driver.Receipt {
	return driver.Receipt{Code: code, Reason: reason, ContentType: "application/json",
		Body: []byte(`{"error":"` + reason + `"}`)}
}

func (*Driver) Receive(m *driver.Merchant, in *driver.Inbound, now time.Time) driver.Receipt {
	whsec := m.Cred["whsec"]
	if whsec == "" {
		return reject(404, "unknown_merchant")
	}
	if err := verify(in.Header.Get("Stripe-Signature"), in.Body, whsec, now); err != nil {
		return reject(400, err.Error()) // el ejemplo oficial responde 400 ante firma invalida
	}
	var e event
	if json.Unmarshal(in.Body, &e) != nil || e.ID == "" || e.Type == "" {
		return reject(400, "invalid_payload")
	}
	ref := ""
	st := ""
	switch e.Data.Object.Object {
	case "checkout.session":
		ref = e.Data.Object.ID // los payment_intent.* no llevan el id de sesion: Ref vacio
		if e.Data.Object.PaymentStatus == "paid" {
			st = driver.StApproved
		} else if e.Data.Object.Status == "expired" {
			st = driver.StExpired
		}
	case "payment_intent":
		st = mapIntent(e.Data.Object.Status, "")
	}
	// Stripe solo exige 2xx; una repeticion se responde igual (el comercio debe ser idempotente)
	return driver.Receipt{Code: 200, ContentType: "application/json", Body: []byte(`{"received":true}`),
		Event: &driver.Event{Ref: ref, Type: e.Type, Status: st, ID: e.ID}}
}

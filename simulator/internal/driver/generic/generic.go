// Package generic es el driver del perfil Generico (API /v1, firma Lab-Signature). Sirve de referencia para los demas.
package generic

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"time"

	"paylab/simulator/internal/driver"
	"paylab/simulator/internal/webhook"
)

// Driver implementa driver.Driver para el perfil generico.
type Driver struct{}

// New devuelve el driver generico.
func New() *Driver { return &Driver{} }

func init() { driver.Register(New()) }

func (*Driver) Profile() string { return "generic" }

// Merchants lee MERCHANT_<n>_KEY / _WHSEC / _RETURN_URL.
func (*Driver) Merchants(getenv func(string) string) map[string]*driver.Merchant {
	if getenv == nil {
		getenv = os.Getenv
	}
	out := map[string]*driver.Merchant{}
	for _, id := range []string{"1", "2"} {
		p := "MERCHANT_" + id + "_"
		key, wh := getenv(p+"KEY"), getenv(p+"WHSEC")
		if key == "" && wh == "" {
			continue
		}
		ru := getenv(p + "RETURN_URL")
		if ru == "" {
			ru = "http://merchantsim:9200/return/" + id
		}
		out[id] = &driver.Merchant{ID: id, Profile: "generic", ReturnURL: ru, Cred: map[string]string{"key": key, "whsec": wh}}
	}
	return out
}

type session struct {
	ID          string `json:"id"`
	Status      string `json:"status"`
	CheckoutURL string `json:"checkout_url"`
}

// Create: POST /v1/sessions con Bearer e Idempotency-Key.
func (*Driver) Create(ctx context.Context, env driver.Env, m *driver.Merchant, o driver.Order) (*driver.Created, int, error) {
	body, _ := json.Marshal(map[string]any{
		"reference": o.Reference, "amount": o.Amount, "currency": o.Currency,
		"return_url": o.ReturnURL, "cancel_url": o.ReturnURL,
	})
	req, _ := http.NewRequestWithContext(ctx, "POST", strings.TrimRight(env.CoreURL, "/")+"/v1/sessions", bytes.NewReader(body))
	req.Header.Set("Authorization", "Bearer "+m.Cred["key"])
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Idempotency-Key", o.IdemKey)
	resp, err := env.HTTP.Do(req)
	if err != nil {
		return nil, 0, fmt.Errorf("create_session: %w", err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != 201 && resp.StatusCode != 200 {
		return nil, resp.StatusCode, fmt.Errorf("create_session: http %d %s", resp.StatusCode, errCode(b))
	}
	var ss session
	if err := json.Unmarshal(b, &ss); err != nil || ss.ID == "" || ss.CheckoutURL == "" {
		return nil, resp.StatusCode, errors.New("create_session: respuesta invalida")
	}
	return &driver.Created{Ref: ss.ID, Entry: driver.Entry{Method: "GET", URL: ss.CheckoutURL}}, resp.StatusCode, nil
}

// Finish: el generico no exige nada al comercio tras el pago.
func (*Driver) Finish(context.Context, driver.Env, *driver.Merchant, *driver.Created, string) error {
	return nil
}

// Status: GET /v1/sessions/{id}.
func (*Driver) Status(ctx context.Context, env driver.Env, m *driver.Merchant, c *driver.Created) (string, error) {
	req, _ := http.NewRequestWithContext(ctx, "GET", strings.TrimRight(env.CoreURL, "/")+"/v1/sessions/"+c.Ref, nil)
	req.Header.Set("Authorization", "Bearer "+m.Cred["key"])
	resp, err := env.HTTP.Do(req)
	if err != nil {
		return "", fmt.Errorf("get_session: %w", err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != 200 {
		return "", fmt.Errorf("get_session: http %d %s", resp.StatusCode, errCode(b))
	}
	var ss session
	_ = json.Unmarshal(b, &ss)
	return ss.Status, nil
}

type payload struct {
	ID   string `json:"id"`
	Type string `json:"type"`
	Data struct {
		SessionID string `json:"session_id"`
		Status    string `json:"status"`
	} `json:"data"`
}

// Receive verifica Lab-Signature (HMAC-SHA256 de "t.cuerpo", ventana de 5 min) y exige Lab-Event-Id.
func (*Driver) Receive(m *driver.Merchant, in *driver.Inbound, now time.Time) driver.Receipt {
	secret := m.Cred["whsec"]
	if secret == "" {
		return reject(404, "unknown_merchant")
	}
	switch err := webhook.Verify(secret, in.Header.Get("Lab-Signature"), in.Body, now); err {
	case nil:
	case webhook.ErrStale:
		return reject(401, "stale_timestamp")
	default:
		return reject(401, "invalid_signature")
	}
	id := in.Header.Get("Lab-Event-Id")
	if id == "" {
		return reject(400, "missing_event_id")
	}
	var p payload
	_ = json.Unmarshal(in.Body, &p)
	return driver.Receipt{Code: 200, DuplicateCode: 409, ContentType: "application/json", Body: []byte(`{"status":"ok"}`),
		Event: &driver.Event{Ref: p.Data.SessionID, Type: p.Type, Status: p.Data.Status, ID: id, Attempt: in.Header.Get("Lab-Delivery-Attempt")}}
}

func reject(code int, reason string) driver.Receipt {
	return driver.Receipt{Code: code, Reason: reason, ContentType: "application/json", Body: []byte(`{"status":"` + reason + `"}`)}
}

func errCode(b []byte) string {
	var e struct {
		Error struct {
			Code string `json:"code"`
		} `json:"error"`
	}
	if json.Unmarshal(b, &e) == nil {
		return e.Error.Code
	}
	return ""
}

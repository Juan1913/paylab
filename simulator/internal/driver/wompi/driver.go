// Package wompi implementa el driver del perfil wompi (Wompi Colombia API v1, emulada por el nucleo bajo /wompi/v1).
//
// Flujo: GET /merchants/info (llave publica) -> acceptance tokens (cacheados por comercio) -> POST /transactions
// (llave privada Bearer + firma de integridad SHA-256 simple) -> pagina alojada (payment_method.extra.async_payment_url)
// -> GET /transactions/{id} -> evento transaction.updated verificado con el checksum SHA-256 de eventos.
package wompi

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"paylab/simulator/internal/driver"
)

type Driver struct {
	mu     sync.Mutex
	tokens map[string]*tokenEntry
}

func New() *Driver { return &Driver{tokens: map[string]*tokenEntry{}} }

func init() { driver.Register(New()) }

func (*Driver) Profile() string { return "wompi" }

func (*Driver) Merchants(getenv func(string) string) map[string]*driver.Merchant {
	if getenv == nil {
		getenv = os.Getenv
	}
	out := map[string]*driver.Merchant{}
	for _, id := range []string{"1", "2"} {
		p := "WOMPI_" + id + "_"
		pub, prv := getenv(p+"PUBLIC_KEY"), getenv(p+"PRIVATE_KEY")
		ev, integ := getenv(p+"EVENTS_SECRET"), getenv(p+"INTEGRITY_SECRET")
		if pub == "" && prv == "" && ev == "" && integ == "" {
			continue
		}
		ru := getenv(p + "RETURN_URL")
		if ru == "" {
			ru = "http://merchantsim:9200/return/wompi-" + id
		}
		out[id] = &driver.Merchant{ID: id, Profile: "wompi", ReturnURL: ru,
			Cred: map[string]string{"public_key": pub, "private_key": prv, "events_secret": ev, "integrity_secret": integ}}
	}
	return out
}

// ---- tokens de aceptacion ----

type tokenEntry struct {
	mu      sync.Mutex
	acc     string
	pers    string
	expires time.Time
}

func (d *Driver) entry(env driver.Env, m *driver.Merchant) *tokenEntry {
	k := env.CoreURL + "|" + m.ID + "|" + m.Cred["public_key"]
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.tokens == nil {
		d.tokens = map[string]*tokenEntry{}
	}
	e := d.tokens[k]
	if e == nil {
		e = &tokenEntry{}
		d.tokens[k] = e
	}
	return e
}

// jwtExp devuelve el exp del JWT (sin verificar la firma: solo para decidir cuando renovar).
func jwtExp(tok string) (time.Time, bool) {
	parts := strings.Split(tok, ".")
	if len(parts) != 3 {
		return time.Time{}, false
	}
	b, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		return time.Time{}, false
	}
	var c struct {
		Exp int64 `json:"exp"`
	}
	if json.Unmarshal(b, &c) != nil || c.Exp == 0 {
		return time.Time{}, false
	}
	return time.Unix(c.Exp, 0), true
}

// acceptance devuelve ambos tokens, cacheados por comercio y protegidos por mutex (una sola consulta concurrente).
func (d *Driver) acceptance(ctx context.Context, env driver.Env, m *driver.Merchant, force bool) (acc, pers string, status int, err error) {
	e := d.entry(env, m)
	e.mu.Lock()
	defer e.mu.Unlock()
	if !force && e.acc != "" && time.Until(e.expires) > time.Minute {
		return e.acc, e.pers, 200, nil
	}
	req, _ := http.NewRequestWithContext(ctx, "GET", base(env)+"/merchants/info", nil)
	req.Header.Set("x-merchant-public-key", m.Cred["public_key"])
	req.Header.Set("Accept", "application/json")
	resp, err := env.HTTP.Do(req)
	if err != nil {
		return "", "", 0, fmt.Errorf("merchants_info: %w", err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != 200 {
		return "", "", resp.StatusCode, fmt.Errorf("merchants_info: http %d %s", resp.StatusCode, errType(b))
	}
	var r struct {
		Data struct {
			A struct {
				Token string `json:"acceptance_token"`
			} `json:"presigned_acceptance"`
			P struct {
				Token string `json:"acceptance_token"`
			} `json:"presigned_personal_data_auth"`
		} `json:"data"`
	}
	if json.Unmarshal(b, &r) != nil || r.Data.A.Token == "" || r.Data.P.Token == "" {
		return "", "", resp.StatusCode, errors.New("merchants_info: respuesta invalida")
	}
	e.acc, e.pers = r.Data.A.Token, r.Data.P.Token
	e.expires = time.Now().Add(10 * time.Minute) // sin exp legible: renovacion conservadora
	for _, t := range []string{e.acc, e.pers} {
		if x, ok := jwtExp(t); ok && x.Before(e.expires) {
			e.expires = x
		}
	}
	return e.acc, e.pers, 200, nil
}

func base(env driver.Env) string { return strings.TrimRight(env.CoreURL, "/") + "/wompi/v1" }

// Integrity: SHA-256 simple (NO HMAC) de reference + amount_in_cents + currency + integrity_secret.
func Integrity(reference string, cents int64, currency, secret string) string {
	h := sha256.Sum256([]byte(reference + strconv.FormatInt(cents, 10) + currency + secret))
	return hex.EncodeToString(h[:])
}

// ---- Create / Status ----

type txResp struct {
	Data struct {
		ID     string `json:"id"`
		Status string `json:"status"`
		PM     struct {
			Extra struct {
				URL string `json:"async_payment_url"`
			} `json:"extra"`
		} `json:"payment_method"`
	} `json:"data"`
}

func (d *Driver) Create(ctx context.Context, env driver.Env, m *driver.Merchant, o driver.Order) (*driver.Created, int, error) {
	for attempt := 0; ; attempt++ {
		acc, pers, st, err := d.acceptance(ctx, env, m, attempt > 0)
		if err != nil {
			return nil, st, err
		}
		body, _ := json.Marshal(map[string]any{
			"acceptance_token":     acc,
			"accept_personal_auth": pers,
			"amount_in_cents":      o.Amount,
			"currency":             o.Currency,
			"customer_email":       fmt.Sprintf("cliente%d@example.com", o.Index),
			"reference":            o.Reference,
			"signature":            Integrity(o.Reference, o.Amount, o.Currency, m.Cred["integrity_secret"]),
			"redirect_url":         o.ReturnURL,
			"payment_method":       map[string]any{"type": "CARD"},
		})
		req, _ := http.NewRequestWithContext(ctx, "POST", base(env)+"/transactions", bytes.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+m.Cred["private_key"])
		req.Header.Set("Content-Type", "application/json")
		resp, err := env.HTTP.Do(req)
		if err != nil {
			return nil, 0, fmt.Errorf("create_transaction: %w", err)
		}
		b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
		resp.Body.Close()
		if resp.StatusCode == 400 && attempt == 0 && strings.Contains(string(b), "acceptance_token") {
			continue // token caducado o invalidado: renovar una vez
		}
		if resp.StatusCode != 201 && resp.StatusCode != 200 {
			return nil, resp.StatusCode, fmt.Errorf("create_transaction: http %d %s", resp.StatusCode, errType(b))
		}
		var r txResp
		if json.Unmarshal(b, &r) != nil || r.Data.ID == "" || r.Data.PM.Extra.URL == "" {
			return nil, resp.StatusCode, errors.New("create_transaction: respuesta invalida")
		}
		return &driver.Created{Ref: r.Data.ID, Entry: driver.Entry{Method: "GET", URL: r.Data.PM.Extra.URL}}, resp.StatusCode, nil
	}
}

func (*Driver) Finish(context.Context, driver.Env, *driver.Merchant, *driver.Created, string) error {
	return nil // el retorno es informativo (?id=); la verdad es la consulta por API y el evento
}

// MapStatus convierte un estado de Wompi al canonico.
func MapStatus(s string) string {
	switch s {
	case "APPROVED":
		return driver.StApproved
	case "DECLINED":
		return driver.StDeclined
	case "VOIDED":
		return driver.StCancelled
	case "ERROR":
		return driver.StError
	case "PENDING":
		return driver.StPendingAuth
	}
	return s
}

func (*Driver) Status(ctx context.Context, env driver.Env, m *driver.Merchant, c *driver.Created) (string, error) {
	req, _ := http.NewRequestWithContext(ctx, "GET", base(env)+"/transactions/"+c.Ref, nil)
	req.Header.Set("Authorization", "Bearer "+m.Cred["private_key"])
	resp, err := env.HTTP.Do(req)
	if err != nil {
		return "", fmt.Errorf("get_transaction: %w", err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != 200 {
		return "", fmt.Errorf("get_transaction: http %d %s", resp.StatusCode, errType(b))
	}
	var r txResp
	if json.Unmarshal(b, &r) != nil || r.Data.Status == "" {
		return "", errors.New("get_transaction: respuesta invalida")
	}
	return MapStatus(r.Data.Status), nil
}

// ---- Receive ----

// maxFutureSkew: el timestamp del evento no puede estar en el futuro mas alla de este margen. NO hay limite de antiguedad:
// los reintentos del proveedor llegan hasta 24 h despues con el mismo timestamp; la defensa anti-replay es deduplicar por
// transaction.id + status + timestamp (Event.ID).
const maxFutureSkew = 5 * time.Minute

type event struct {
	Event     string         `json:"event"`
	Data      map[string]any `json:"data"`
	Timestamp json.Number    `json:"timestamp"`
	Signature struct {
		Properties []string `json:"properties"`
		Checksum   string   `json:"checksum"`
	} `json:"signature"`
}

// Checksum calcula SHA-256 (hex MAYUSCULAS) de los valores de properties (rutas bajo data) + timestamp + secreto.
func Checksum(data map[string]any, props []string, ts, secret string) (string, bool) {
	var sb strings.Builder
	for _, p := range props {
		var cur any = data
		for _, part := range strings.Split(p, ".") {
			mm, ok := cur.(map[string]any)
			if !ok {
				return "", false
			}
			cur = mm[part]
		}
		switch v := cur.(type) {
		case nil:
		case string:
			sb.WriteString(v)
		case json.Number:
			sb.WriteString(v.String())
		case bool:
			sb.WriteString(strconv.FormatBool(v))
		default:
			return "", false // objetos/listas no son valores validos de firma
		}
	}
	sb.WriteString(ts)
	sb.WriteString(secret)
	h := sha256.Sum256([]byte(sb.String()))
	return strings.ToUpper(hex.EncodeToString(h[:])), true
}

func reject(code int, reason string) driver.Receipt {
	return driver.Receipt{Code: code, Reason: reason}
}

func (*Driver) Receive(m *driver.Merchant, in *driver.Inbound, now time.Time) driver.Receipt {
	secret := m.Cred["events_secret"]
	if secret == "" {
		return reject(404, "unknown_merchant")
	}
	var ev event
	dec := json.NewDecoder(bytes.NewReader(in.Body))
	dec.UseNumber()
	if err := dec.Decode(&ev); err != nil || ev.Data == nil || len(ev.Signature.Properties) == 0 || ev.Signature.Checksum == "" || ev.Timestamp == "" {
		return reject(400, "malformed")
	}
	want, ok := Checksum(ev.Data, ev.Signature.Properties, ev.Timestamp.String(), secret)
	if !ok {
		return reject(400, "malformed")
	}
	if !eqFold(want, ev.Signature.Checksum) {
		return reject(401, "invalid_signature")
	}
	// La doc admite verificar con la cabecera o con signature.checksum: si la cabecera viene, tambien debe coincidir.
	if h := in.Header.Get("X-Event-Checksum"); h != "" && !eqFold(want, h) {
		return reject(401, "invalid_signature")
	}
	tsec, err := ev.Timestamp.Int64()
	if err != nil {
		return reject(400, "malformed")
	}
	if time.Unix(tsec, 0).After(now.Add(maxFutureSkew)) {
		return reject(401, "future_timestamp")
	}
	tx, _ := ev.Data["transaction"].(map[string]any)
	id, _ := tx["id"].(string)
	status, _ := tx["status"].(string)
	if id == "" || status == "" {
		return reject(400, "malformed")
	}
	return driver.Receipt{Code: 200, ContentType: "application/json", Body: []byte(`{"status":"ok"}`),
		Event: &driver.Event{Ref: id, Type: ev.Event, Status: MapStatus(status), ID: id + ":" + status + ":" + ev.Timestamp.String()}}
}

func eqFold(a, b string) bool {
	return subtle.ConstantTimeCompare([]byte(strings.ToUpper(a)), []byte(strings.ToUpper(b))) == 1
}

func errType(b []byte) string {
	var e struct {
		Error struct {
			Type string `json:"type"`
		} `json:"error"`
	}
	if json.Unmarshal(b, &e) == nil {
		return e.Error.Type
	}
	return ""
}

// Package mercadopago implementa el driver de Mercado Pago (Checkout Pro + Webhooks) para el generador de carga.
//
// Flujo real que reproduce:
//  1. POST /mercadopago/checkout/preferences (Bearer token) -> init_point (pagina alojada).
//  2. El "navegador" paga en la pagina alojada y vuelve a back_urls con payment_id/status en la query.
//  3. El comercio confirma con GET /mercadopago/v1/payments/{payment_id} (Finish toma el payment_id del retorno).
//  4. Mercado Pago notifica por webhook: POST <notification_url>?data.id=<id>&type=payment con x-signature
//     "ts=<ms>,v1=<hmac>" y x-request-id; manifest "id:<data.id>;request-id:<x-request-id>;ts:<ts>;" (HMAC-SHA256).
//
// Correlacion: la notificacion solo trae el id del pago (que no existe hasta pagar). Como el MP real, la query del
// notification_url se conserva en la entrega: se envia "?ref=<external_reference>" y Receive la devuelve como Event.Ref.
package mercadopago

import (
	"bytes"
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
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"paylab/simulator/internal/driver"
)

const (
	// Tolerancia de ts: decision de laboratorio (la doc no fija ventana; el SDK Go la deja opcional).
	tolerance = 5 * time.Minute
	maxBody   = 1 << 20
)

type Driver struct {
	mu   sync.Mutex
	seen map[string]time.Time // (comercio, x-request-id, v1) ya recibidos: anti-replay exacto
}

func New() *Driver { return &Driver{seen: map[string]time.Time{}} }

func init() { driver.Register(New()) }

func (*Driver) Profile() string { return "mercadopago" }

func (*Driver) Merchants(getenv func(string) string) map[string]*driver.Merchant {
	if getenv == nil {
		getenv = os.Getenv
	}
	out := map[string]*driver.Merchant{}
	for _, id := range []string{"1", "2"} {
		p := "MERCADOPAGO_" + id + "_"
		tok, sec := getenv(p+"ACCESS_TOKEN"), getenv(p+"WEBHOOK_SECRET")
		if tok == "" && sec == "" {
			continue
		}
		ru := getenv(p + "RETURN_URL")
		if ru == "" {
			ru = "http://merchantsim:9200/return/mercadopago-" + id
		}
		wh := getenv(p + "WEBHOOK_URL")
		if wh == "" {
			wh = "http://merchantsim:9200/webhooks/mercadopago/" + id
		}
		out[id] = &driver.Merchant{ID: id, Profile: "mercadopago", ReturnURL: ru, Cred: map[string]string{
			"access_token": tok, "webhook_secret": sec, "public_key": getenv(p + "PUBLIC_KEY"), "webhook_url": wh}}
	}
	return out
}

func apiURL(env driver.Env, path string) string {
	return strings.TrimRight(env.CoreURL, "/") + "/mercadopago" + path
}

// money formatea unidades menores (centavos) como importe decimal exacto con 2 decimales.
func money(minor int64) json.Number {
	return json.Number(fmt.Sprintf("%d.%02d", minor/100, minor%100))
}

type preference struct {
	ID        string `json:"id"`
	InitPoint string `json:"init_point"`
}

func (*Driver) Create(ctx context.Context, env driver.Env, m *driver.Merchant, o driver.Order) (*driver.Created, int, error) {
	notif := m.Cred["webhook_url"] + "?ref=" + url.QueryEscape(o.Reference)
	body, _ := json.Marshal(map[string]any{
		"items": []map[string]any{{
			"id": "item-" + strconv.Itoa(o.Index), "title": "Pedido " + o.Reference, "description": "Compra de laboratorio",
			"quantity": 1, "currency_id": o.Currency, "unit_price": money(o.Amount)}},
		"payer":                map[string]any{"email": "comprador" + strconv.Itoa(o.Index) + "@example.com"},
		"back_urls":            map[string]string{"success": o.ReturnURL, "pending": o.ReturnURL, "failure": o.ReturnURL},
		"external_reference":   o.Reference,
		"notification_url":     notif,
		"statement_descriptor": "PAYLAB",
	})
	req, _ := http.NewRequestWithContext(ctx, "POST", apiURL(env, "/checkout/preferences"), bytes.NewReader(body))
	req.Header.Set("Authorization", "Bearer "+m.Cred["access_token"])
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	resp, err := env.HTTP.Do(req)
	if err != nil {
		return nil, 0, fmt.Errorf("create_preference: %w", err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, maxBody))
	if resp.StatusCode != 201 && resp.StatusCode != 200 {
		return nil, resp.StatusCode, fmt.Errorf("create_preference: http %d %s", resp.StatusCode, errMsg(b))
	}
	var p preference
	if err := json.Unmarshal(b, &p); err != nil || p.ID == "" || p.InitPoint == "" {
		return nil, resp.StatusCode, errors.New("create_preference: respuesta invalida")
	}
	return &driver.Created{Ref: o.Reference, Entry: driver.Entry{Method: "GET", URL: p.InitPoint},
		Extra: map[string]string{"preference_id": p.ID}}, resp.StatusCode, nil
}

// Finish toma el payment_id de la query del retorno a back_urls (como hace un comercio real) para confirmar luego el pago.
func (*Driver) Finish(_ context.Context, _ driver.Env, _ *driver.Merchant, c *driver.Created, returnLocation string) error {
	if returnLocation == "" {
		return nil
	}
	u, err := url.Parse(returnLocation)
	if err != nil {
		return nil
	}
	if id := u.Query().Get("payment_id"); paymentID.MatchString(id) {
		if c.Extra == nil {
			c.Extra = map[string]string{}
		}
		c.Extra["payment_id"] = id
	}
	return nil
}

var paymentID = regexp.MustCompile(`^\d{1,18}$`)

type payment struct {
	Status string `json:"status"`
	Detail string `json:"status_detail"`
}

// Status consulta GET /v1/payments/{id}. Sin payment_id (el cliente no llego a pagar) el pago no existe: pendiente.
func (*Driver) Status(ctx context.Context, env driver.Env, m *driver.Merchant, c *driver.Created) (string, error) {
	id := c.Extra["payment_id"]
	if id == "" {
		return driver.StCreated, nil
	}
	req, _ := http.NewRequestWithContext(ctx, "GET", apiURL(env, "/v1/payments/"+id), nil)
	req.Header.Set("Authorization", "Bearer "+m.Cred["access_token"])
	req.Header.Set("Accept", "application/json")
	resp, err := env.HTTP.Do(req)
	if err != nil {
		return "", fmt.Errorf("get_payment: %w", err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, maxBody))
	if resp.StatusCode != 200 {
		return "", fmt.Errorf("get_payment: http %d %s", resp.StatusCode, errMsg(b))
	}
	var p payment
	if err := json.Unmarshal(b, &p); err != nil {
		return "", errors.New("get_payment: respuesta invalida")
	}
	return mapStatus(p.Status, p.Detail), nil
}

// mapStatus traduce status/status_detail de Mercado Pago a estados canonicos.
func mapStatus(status, detail string) string {
	switch status {
	case "approved", "refunded", "charged_back":
		return driver.StApproved
	case "rejected":
		return driver.StDeclined
	case "cancelled":
		if detail == "expired" {
			return driver.StExpired
		}
		return driver.StCancelled
	case "pending":
		if detail == "pending_challenge" {
			return driver.StThreeDS
		}
		return driver.StCreated // pending_waiting_payment
	case "in_process", "authorized":
		return driver.StPendingAuth
	}
	return driver.StError
}

// notification es el cuerpo del webhook (la firma NO cubre el cuerpo: solo data.id, request-id y ts).
type notification struct {
	Action string `json:"action"`
	Type   string `json:"type"`
	ID     any    `json:"id"`
	Data   struct {
		ID any `json:"id"`
	} `json:"data"`
}

func idString(v any) string {
	switch x := v.(type) {
	case string:
		return x
	case float64:
		return strconv.FormatInt(int64(x), 10)
	}
	return ""
}

// Manifest literal de la doc: valores ausentes (data.id, request-id) se omiten; ts siempre va; data.id en minusculas.
func Manifest(dataID, requestID, ts string) string {
	var sb strings.Builder
	if dataID != "" {
		sb.WriteString("id:" + strings.ToLower(dataID) + ";")
	}
	if requestID != "" {
		sb.WriteString("request-id:" + requestID + ";")
	}
	sb.WriteString("ts:" + ts + ";")
	return sb.String()
}

// Sign calcula v1 (HMAC-SHA256 hex minuscula del manifest con la clave secreta).
func Sign(secret, dataID, requestID, ts string) string {
	h := hmac.New(sha256.New, []byte(secret))
	h.Write([]byte(Manifest(dataID, requestID, ts)))
	return hex.EncodeToString(h.Sum(nil))
}

func parseSignature(h string) (ts, v1 string, ok bool) {
	for _, part := range strings.Split(h, ",") {
		i := strings.IndexByte(part, '=')
		if i < 1 {
			continue
		}
		k, v := strings.ToLower(strings.TrimSpace(part[:i])), strings.TrimSpace(part[i+1:])
		switch k {
		case "ts":
			ts = v
		case "v1":
			v1 = v
		}
	}
	return ts, v1, ts != "" && v1 != ""
}

func (d *Driver) Receive(m *driver.Merchant, in *driver.Inbound, now time.Time) driver.Receipt {
	secret := m.Cred["webhook_secret"]
	if secret == "" {
		return reject(404, "unknown_merchant")
	}
	ts, v1, ok := parseSignature(in.Header.Get("x-signature"))
	if !ok {
		return reject(401, "missing_or_malformed_signature")
	}
	tsMs, err := strconv.ParseInt(ts, 10, 64)
	if err != nil || tsMs < 0 {
		return reject(401, "malformed_ts")
	}
	reqID := in.Header.Get("x-request-id")
	qid := in.Query.Get("data.id")
	want := Sign(secret, qid, reqID, ts)
	if !hmac.Equal([]byte(want), []byte(strings.ToLower(v1))) {
		return reject(401, "invalid_signature")
	}
	// Como el SDK Go: la ventana se comprueba despues de validar la firma.
	if delta := now.UnixMilli() - tsMs; delta > tolerance.Milliseconds() || delta < -tolerance.Milliseconds() {
		return reject(401, "stale_timestamp")
	}
	var n notification
	if err := json.Unmarshal(in.Body, &n); err != nil {
		return reject(400, "invalid_body")
	}
	bid := idString(n.Data.ID)
	if bid == "" || (qid != "" && !strings.EqualFold(bid, qid)) {
		return reject(400, "data_id_mismatch") // el cuerpo no esta firmado: se exige coherencia con el id firmado
	}
	if d.replayed(m.ID, reqID, v1, now) {
		return reject(409, "replay")
	}
	ref := in.Query.Get("ref")
	if ref == "" {
		ref = bid
	}
	typ := n.Action
	if typ == "" {
		typ = n.Type
	}
	// id estable del evento (el x-request-id cambia en cada reintento): sirve para detectar repeticiones.
	eid := idString(n.ID)
	if eid == "" {
		eid = bid + ":" + n.Action
	}
	return driver.Receipt{Code: 200, DuplicateCode: 200, ContentType: "application/json", Body: []byte(`{"status":"ok"}`),
		Event: &driver.Event{Ref: ref, Type: typ, Status: typ, ID: eid}}
}

// replayed registra (comercio, request-id, firma) y dice si ya se habia visto dentro de la ventana.
func (d *Driver) replayed(mid, reqID, v1 string, now time.Time) bool {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.seen == nil {
		d.seen = map[string]time.Time{}
	}
	if len(d.seen) > 4096 {
		for k, t := range d.seen {
			if now.Sub(t) > 2*tolerance {
				delete(d.seen, k)
			}
		}
	}
	k := mid + "|" + reqID + "|" + v1
	if t, ok := d.seen[k]; ok && now.Sub(t) <= 2*tolerance {
		return true
	}
	d.seen[k] = now
	return false
}

func reject(code int, reason string) driver.Receipt {
	return driver.Receipt{Code: code, Reason: reason, ContentType: "application/json", Body: []byte(`{"status":"` + reason + `"}`)}
}

// errMsg extrae message/error del formato de error de MP, sin datos sensibles.
func errMsg(b []byte) string {
	var e struct {
		Message string `json:"message"`
		Error   string `json:"error"`
	}
	if json.Unmarshal(b, &e) == nil && (e.Message != "" || e.Error != "") {
		return e.Error + ": " + e.Message
	}
	return ""
}

// Package placetopay implementa el driver de PlacetoPay WebCheckout: auth {login,tranKey,nonce,seed},
// POST /api/session, POST /api/session/{requestId} y notificacion firmada (sha256 de requestId+status+date+secretKey).
package placetopay

import (
	"bytes"
	"context"
	"crypto/rand"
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
	"time"

	"paylab/simulator/internal/driver"
)

// Ventana de la marca de tiempo: la doc exige +-5 min para el seed; se aplica igual a status.date de la
// notificacion (DECISION DE LABORATORIO: la doc no define anti-replay para la notificacion).
const window = 5 * time.Minute

type Driver struct{}

func init() { driver.Register(&Driver{}) }

func (*Driver) Profile() string { return "placetopay" }

func (*Driver) Merchants(getenv func(string) string) map[string]*driver.Merchant {
	if getenv == nil {
		getenv = os.Getenv
	}
	out := map[string]*driver.Merchant{}
	for _, id := range []string{"1", "2"} {
		p := "PLACETOPAY_" + id + "_"
		login, secret := getenv(p+"LOGIN"), getenv(p+"SECRET")
		if login == "" || secret == "" {
			continue
		}
		ru := getenv(p + "RETURN_URL")
		if ru == "" {
			ru = "http://merchantsim:9200/return/placetopay-" + id
		}
		out[id] = &driver.Merchant{ID: id, Profile: "placetopay", ReturnURL: ru, Cred: map[string]string{"login": login, "secret": secret}}
	}
	return out
}

// TranKey = Base64(SHA-256(nonce_crudo + seed + secretKey)).
func TranKey(rawNonce []byte, seed, secret string) string {
	h := sha256.New()
	h.Write(rawNonce)
	h.Write([]byte(seed))
	h.Write([]byte(secret))
	return base64.StdEncoding.EncodeToString(h.Sum(nil))
}

// Signature = "sha256:" + hex(SHA-256(requestId + status + date + secretKey)).
func Signature(requestID, status, date, secret string) string {
	s := sha256.Sum256([]byte(requestID + status + date + secret))
	return "sha256:" + hex.EncodeToString(s[:])
}

// authObj genera nonce y seed frescos en cada llamada.
func authObj(m *driver.Merchant, now time.Time) (map[string]string, error) {
	raw := make([]byte, 16)
	if _, err := rand.Read(raw); err != nil {
		return nil, err
	}
	seed := now.Format(time.RFC3339)
	return map[string]string{
		"login":   m.Cred["login"],
		"tranKey": TranKey(raw, seed, m.Cred["secret"]),
		"nonce":   base64.StdEncoding.EncodeToString(raw),
		"seed":    seed,
	}, nil
}

type ptpStatus struct {
	Status  string `json:"status"`
	Reason  string `json:"reason"`
	Message string `json:"message"`
	Date    string `json:"date"`
}

func (*Driver) post(ctx context.Context, env driver.Env, m *driver.Merchant, path string, body map[string]any) (int, []byte, error) {
	a, err := authObj(m, time.Now())
	if err != nil {
		return 0, nil, err
	}
	body["auth"] = a
	raw, _ := json.Marshal(body)
	req, _ := http.NewRequestWithContext(ctx, "POST", strings.TrimRight(env.CoreURL, "/")+path, bytes.NewReader(raw))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	resp, err := env.HTTP.Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	return resp.StatusCode, b, nil
}

// reference: el proveedor limita a 32 caracteres; si la del ejecutor es mas larga se acorta de forma determinista.
func reference(r string) string {
	if len(r) <= 32 {
		return r
	}
	h := sha256.Sum256([]byte(r))
	return r[:19] + "-" + hex.EncodeToString(h[:6])
}

func (d *Driver) Create(ctx context.Context, env driver.Env, m *driver.Merchant, o driver.Order) (*driver.Created, int, error) {
	ip := o.ClientIP
	if ip == "" {
		ip = "203.0.113.10" // el campo ipAddress del cuerpo es obligatorio; no es cabecera de red del comercio
	}
	req := map[string]any{
		"locale": "es_CO",
		"payment": map[string]any{
			"reference":   reference(o.Reference),
			"description": "Pedido " + o.Reference,
			"amount":      map[string]any{"currency": o.Currency, "total": json.Number(totalStr(o.Amount))},
		},
		"expiration": time.Now().Add(30 * time.Minute).Format(time.RFC3339),
		"returnUrl":  o.ReturnURL,
		"ipAddress":  ip,
		"userAgent":  "Mozilla/5.0 (X11; Linux x86_64) PayLabSim/1.0",
	}
	code, b, err := d.post(ctx, env, m, "/placetopay/api/session", req)
	if err != nil {
		return nil, 0, fmt.Errorf("createRequest: %w", err)
	}
	var r struct {
		Status     ptpStatus   `json:"status"`
		RequestID  json.Number `json:"requestId"`
		ProcessURL string      `json:"processUrl"`
	}
	if code != 200 {
		_ = json.Unmarshal(b, &r)
		return nil, code, fmt.Errorf("createRequest: http %d %s %s", code, r.Status.Reason, r.Status.Message)
	}
	if err := json.Unmarshal(b, &r); err != nil || r.RequestID == "" || r.ProcessURL == "" || r.Status.Status != "OK" {
		return nil, code, errors.New("createRequest: respuesta invalida")
	}
	return &driver.Created{Ref: r.RequestID.String(), Entry: driver.Entry{Method: "GET", URL: r.ProcessURL}}, code, nil
}

// totalStr: unidades menores -> total decimal (entero si no hay centavos), como el JSON del proveedor.
func totalStr(minor int64) string {
	if minor%100 == 0 {
		return strconv.FormatInt(minor/100, 10)
	}
	return fmt.Sprintf("%d.%02d", minor/100, minor%100)
}

// Finish: WebCheckout no exige captura; el comercio solo consulta la sesion en el retorno (lo hace Status).
func (*Driver) Finish(context.Context, driver.Env, *driver.Merchant, *driver.Created, string) error {
	return nil
}

func (d *Driver) Status(ctx context.Context, env driver.Env, m *driver.Merchant, c *driver.Created) (string, error) {
	code, b, err := d.post(ctx, env, m, "/placetopay/api/session/"+c.Ref, map[string]any{})
	if err != nil {
		return "", fmt.Errorf("getRequestInformation: %w", err)
	}
	if code != 200 {
		return "", fmt.Errorf("getRequestInformation: http %d", code)
	}
	var r struct {
		Status ptpStatus `json:"status"`
	}
	if err := json.Unmarshal(b, &r); err != nil {
		return "", errors.New("getRequestInformation: respuesta invalida")
	}
	return Canonical(r.Status), nil
}

// Canonical mapea el estado de sesion de WebCheckout a los canonicos.
func Canonical(s ptpStatus) string {
	switch s.Status {
	case "APPROVED", "APPROVED_PARTIAL":
		return driver.StApproved
	case "PENDING", "PENDING_CONFIRMATION":
		return driver.StPendingAuth
	case "PARTIAL_EXPIRED":
		return driver.StExpired
	case "REJECTED":
		switch {
		case s.Reason == "MC" || s.Reason == "?C":
			return driver.StCancelled
		case strings.Contains(strings.ToLower(s.Message), "expired"):
			return driver.StExpired
		}
		return driver.StDeclined
	case "FAILED":
		return driver.StError
	}
	return driver.StError
}

type notif struct {
	Status    ptpStatus   `json:"status"`
	RequestID json.Number `json:"requestId"`
	Reference string      `json:"reference"`
	Signature string      `json:"signature"`
}

func (*Driver) Receive(m *driver.Merchant, in *driver.Inbound, now time.Time) driver.Receipt {
	secret := m.Cred["secret"]
	if secret == "" {
		return reject(404, "unknown_merchant")
	}
	var n notif
	dec := json.NewDecoder(bytes.NewReader(in.Body))
	if err := dec.Decode(&n); err != nil || n.RequestID == "" || n.Status.Status == "" || n.Status.Date == "" || n.Signature == "" {
		return reject(400, "malformed")
	}
	if _, err := strconv.ParseInt(n.RequestID.String(), 10, 64); err != nil {
		return reject(400, "malformed")
	}
	// Firma: solo SHA-256 con prefijo "sha256:" (SHA-1 sin prefijo esta deprecado y se rechaza).
	if !strings.HasPrefix(n.Signature, "sha256:") {
		return reject(401, "invalid_signature")
	}
	want := Signature(n.RequestID.String(), n.Status.Status, n.Status.Date, secret)
	if subtle.ConstantTimeCompare([]byte(want), []byte(strings.ToLower(n.Signature))) != 1 {
		return reject(401, "invalid_signature")
	}
	t, err := time.Parse(time.RFC3339, n.Status.Date)
	if err != nil {
		return reject(400, "malformed_date")
	}
	if dt := now.Sub(t); dt > window || dt < -window {
		return reject(401, "stale")
	}
	return driver.Receipt{Code: 200, DuplicateCode: 200, ContentType: "application/json", Body: []byte(`{"status":"ok"}`),
		Event: &driver.Event{Ref: n.RequestID.String(), Type: "session.status", Status: Canonical(n.Status), ID: n.Signature, Attempt: "1"}}
}

func reject(code int, reason string) driver.Receipt {
	return driver.Receipt{Code: code, Reason: reason, ContentType: "application/json", Body: []byte(`{"status":"` + reason + `"}`)}
}

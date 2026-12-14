// Package paypal implementa el driver del perfil PayPal: OAuth2 client_credentials, Orders v2 (crear, capturar,
// consultar) y recepcion de webhooks con la verificacion real (RSA-SHA256 sobre id|hora|webhook_id|crc32(cuerpo)).
package paypal

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"hash/crc32"
	"io"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"strings"
	"sync"
	"time"

	"paylab/simulator/internal/driver"
)

const (
	window    = 5 * time.Minute
	tokenSkew = 60 * time.Second
	maxReplay = 200000
)

var certPath = regexp.MustCompile(`^/paypal/certs/CERT-[0-9a-f-]+\.pem$`)

type token struct {
	value   string
	expires time.Time
}

type tokenSlot struct {
	mu  sync.Mutex
	tok token
}

type Driver struct {
	mu     sync.Mutex
	tokens map[string]*tokenSlot // por client_id

	rmu  sync.Mutex
	tids map[string]time.Time // transmission-id ya vistos (anti-replay)

	cmu    sync.Mutex
	certs  map[string]*rsa.PublicKey
	certHC *http.Client
}

func New() *Driver {
	return &Driver{
		tokens: map[string]*tokenSlot{},
		tids:   map[string]time.Time{},
		certs:  map[string]*rsa.PublicKey{},
		certHC: &http.Client{Timeout: 3 * time.Second,
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }},
	}
}

func init() { driver.Register(New()) }

func (*Driver) Profile() string { return "paypal" }

func (*Driver) Merchants(getenv func(string) string) map[string]*driver.Merchant {
	if getenv == nil {
		getenv = os.Getenv
	}
	hosts := []string{"edge", "core"}
	if u, err := url.Parse(getenv("PAYPAL_CERT_BASE_URL")); err == nil && u.Hostname() != "" {
		hosts = append(hosts, u.Hostname())
	}
	for _, h := range strings.Split(getenv("PAYPAL_CERT_ALLOWED_HOSTS"), ",") {
		if h = strings.TrimSpace(h); h != "" {
			hosts = append(hosts, h)
		}
	}
	out := map[string]*driver.Merchant{}
	for _, id := range []string{"1", "2"} {
		p := "PAYPAL_MERCHANT_" + id + "_"
		cid, sec, wh := getenv(p+"CLIENT_ID"), getenv(p+"CLIENT_SECRET"), getenv(p+"WEBHOOK_ID")
		if cid == "" && sec == "" && wh == "" {
			continue
		}
		ru := getenv(p + "RETURN_URL")
		if ru == "" {
			ru = "http://merchantsim:9200/return/paypal-" + id
		}
		out[id] = &driver.Merchant{ID: id, Profile: "paypal", ReturnURL: ru, Cred: map[string]string{
			"client_id": cid, "client_secret": sec, "webhook_id": wh, "cert_hosts": strings.Join(hosts, ","),
		}}
	}
	return out
}

func base(env driver.Env) string { return strings.TrimRight(env.CoreURL, "/") + "/paypal" }

type httpErr struct {
	op     string
	code   int
	detail string
}

func (e *httpErr) Error() string { return fmt.Sprintf("%s: http %d %s", e.op, e.code, e.detail) }

// accessToken devuelve el token cacheado del comercio (renovado antes de vencer); force descarta el actual.
func (d *Driver) accessToken(ctx context.Context, env driver.Env, m *driver.Merchant, force bool) (string, error) {
	cid := m.Cred["client_id"]
	d.mu.Lock()
	slot := d.tokens[cid]
	if slot == nil {
		slot = &tokenSlot{}
		d.tokens[cid] = slot
	}
	d.mu.Unlock()
	slot.mu.Lock()
	defer slot.mu.Unlock()
	if force {
		slot.tok = token{}
	}
	if slot.tok.value != "" && time.Now().Before(slot.tok.expires) {
		return slot.tok.value, nil
	}
	req, _ := http.NewRequestWithContext(ctx, "POST", base(env)+"/v1/oauth2/token", strings.NewReader("grant_type=client_credentials"))
	req.SetBasicAuth(cid, m.Cred["client_secret"])
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("Accept", "application/json")
	resp, err := env.HTTP.Do(req)
	if err != nil {
		return "", fmt.Errorf("oauth_token: %w", err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != 200 {
		return "", &httpErr{op: "oauth_token", code: resp.StatusCode, detail: errName(b)}
	}
	var t struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int    `json:"expires_in"`
	}
	if json.Unmarshal(b, &t) != nil || t.AccessToken == "" {
		return "", errors.New("oauth_token: respuesta invalida")
	}
	ttl := time.Duration(t.ExpiresIn)*time.Second - tokenSkew
	if ttl < 5*time.Second {
		ttl = 5 * time.Second
	}
	slot.tok = token{value: t.AccessToken, expires: time.Now().Add(ttl)}
	return slot.tok.value, nil
}

// call hace una llamada autenticada; ante 401 renueva el token y reintenta una vez.
func (d *Driver) call(ctx context.Context, env driver.Env, m *driver.Merchant, op, method, path string, body []byte, reqID string) (int, []byte, error) {
	for attempt := 0; ; attempt++ {
		tok, err := d.accessToken(ctx, env, m, attempt > 0)
		if err != nil {
			code := 0
			var he *httpErr
			if errors.As(err, &he) {
				code = he.code
			}
			return code, nil, err
		}
		var rd io.Reader
		if body != nil {
			rd = bytes.NewReader(body)
		}
		req, _ := http.NewRequestWithContext(ctx, method, base(env)+path, rd)
		req.Header.Set("Authorization", "Bearer "+tok)
		req.Header.Set("Accept", "application/json")
		if body != nil {
			req.Header.Set("Content-Type", "application/json")
		}
		if reqID != "" {
			req.Header.Set("PayPal-Request-Id", reqID)
		}
		resp, err := env.HTTP.Do(req)
		if err != nil {
			return 0, nil, fmt.Errorf("%s: %w", op, err)
		}
		b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
		resp.Body.Close()
		if resp.StatusCode == 401 && attempt == 0 {
			continue
		}
		return resp.StatusCode, b, nil
	}
}

func errName(b []byte) string {
	var e struct {
		Name    string `json:"name"`
		Error   string `json:"error"`
		Details []struct {
			Issue string `json:"issue"`
		} `json:"details"`
	}
	if json.Unmarshal(b, &e) != nil {
		return ""
	}
	s := e.Name + e.Error
	if len(e.Details) > 0 {
		s += "/" + e.Details[0].Issue
	}
	return s
}

// amountString formatea unidades menores como decimal estricto con 2 decimales ("10.05").
func amountString(minor int64) string {
	return fmt.Sprintf("%d.%02d", minor/100, minor%100)
}

type link struct {
	Href string `json:"href"`
	Rel  string `json:"rel"`
}

type orderResp struct {
	ID            string `json:"id"`
	Status        string `json:"status"`
	Links         []link `json:"links"`
	PurchaseUnits []struct {
		Payments struct {
			Captures []struct {
				Status string `json:"status"`
			} `json:"captures"`
		} `json:"payments"`
	} `json:"purchase_units"`
}

func (d *Driver) Create(ctx context.Context, env driver.Env, m *driver.Merchant, o driver.Order) (*driver.Created, int, error) {
	ref := o.Reference
	if len(ref) > 64 {
		ref = ref[:64]
	}
	body, _ := json.Marshal(map[string]any{
		"intent": "CAPTURE",
		"purchase_units": []any{map[string]any{
			"reference_id": ref,
			"amount":       map[string]any{"currency_code": o.Currency, "value": amountString(o.Amount)},
		}},
		"payment_source": map[string]any{"paypal": map[string]any{"experience_context": map[string]any{
			"return_url": o.ReturnURL, "cancel_url": o.ReturnURL,
			"user_action": "PAY_NOW", "shipping_preference": "NO_SHIPPING",
		}}},
	})
	code, b, err := d.call(ctx, env, m, "create_order", "POST", "/v2/checkout/orders", body, o.IdemKey)
	if err != nil {
		return nil, code, err
	}
	if code != 201 && code != 200 {
		return nil, code, fmt.Errorf("create_order: http %d %s", code, errName(b))
	}
	var or orderResp
	if json.Unmarshal(b, &or) != nil || or.ID == "" {
		return nil, code, errors.New("create_order: respuesta invalida")
	}
	var href string
	for _, l := range or.Links {
		if l.Rel == "payer-action" || l.Rel == "approve" {
			href = l.Href
			break
		}
	}
	if href == "" {
		return nil, code, errors.New("create_order: sin enlace approve/payer-action")
	}
	return &driver.Created{Ref: or.ID, Entry: driver.Entry{Method: "GET", URL: href}, Extra: map[string]string{"idem": o.IdemKey}}, code, nil
}

// Finish captura la orden aprobada. Si el retorno trae PayerID (aprobacion del comprador) captura directo; sin
// retorno conocido consulta la orden y captura solo si esta APPROVED; con retorno sin PayerID (cancelada,
// rechazada, desafio sin completar) no hay nada que capturar.
func (d *Driver) Finish(ctx context.Context, env driver.Env, m *driver.Merchant, c *driver.Created, returnLocation string) error {
	if returnLocation != "" {
		u, err := url.Parse(returnLocation)
		if err != nil {
			return nil
		}
		q := u.Query()
		if q.Get("PayerID") == "" {
			return nil
		}
		if t := q.Get("token"); t != "" && t != c.Ref {
			return errors.New("capture_order: token de retorno no coincide con la orden")
		}
	} else {
		code, b, err := d.call(ctx, env, m, "get_order", "GET", "/v2/checkout/orders/"+url.PathEscape(c.Ref), nil, "")
		if err != nil {
			return err
		}
		var or orderResp
		if code != 200 || json.Unmarshal(b, &or) != nil || or.Status != "APPROVED" {
			return nil
		}
	}
	code, b, err := d.call(ctx, env, m, "capture_order", "POST", "/v2/checkout/orders/"+url.PathEscape(c.Ref)+"/capture", []byte("{}"), c.Extra["idem"]+"-cap")
	if err != nil {
		return err
	}
	if code != 201 && code != 200 {
		return fmt.Errorf("capture_order: http %d %s", code, errName(b))
	}
	return nil
}

func (d *Driver) Status(ctx context.Context, env driver.Env, m *driver.Merchant, c *driver.Created) (string, error) {
	code, b, err := d.call(ctx, env, m, "get_order", "GET", "/v2/checkout/orders/"+url.PathEscape(c.Ref), nil, "")
	if err != nil {
		return "", err
	}
	if code != 200 {
		return "", fmt.Errorf("get_order: http %d %s", code, errName(b))
	}
	var or orderResp
	if json.Unmarshal(b, &or) != nil {
		return "", errors.New("get_order: respuesta invalida")
	}
	return mapStatus(or), nil
}

// mapStatus traduce el estado de la orden de PayPal al canonico. VOIDED (rechazo, cancelacion, expiracion,
// 3DS fallido) se mapea a CANCELLED: PayPal no emite webhook en esos casos y asi el ejecutor no espera uno.
func mapStatus(or orderResp) string {
	switch or.Status {
	case "CREATED":
		return driver.StCreated
	case "PAYER_ACTION_REQUIRED":
		return driver.StThreeDS
	case "APPROVED", "SAVED":
		return driver.StPendingAuth
	case "COMPLETED":
		for _, pu := range or.PurchaseUnits {
			for _, cp := range pu.Payments.Captures {
				switch cp.Status {
				case "PENDING":
					return driver.StPendingAuth
				case "DECLINED", "FAILED":
					return driver.StDeclined
				}
			}
		}
		return driver.StApproved
	case "VOIDED":
		return driver.StCancelled
	}
	return driver.StError
}

type notification struct {
	ID        string `json:"id"`
	EventType string `json:"event_type"`
	Resource  struct {
		ID     string `json:"id"`
		Status string `json:"status"`
		Supp   struct {
			Related struct {
				OrderID string `json:"order_id"`
			} `json:"related_ids"`
		} `json:"supplementary_data"`
	} `json:"resource"`
}

func reject(code int, reason string) driver.Receipt {
	return driver.Receipt{Code: code, Reason: reason, ContentType: "application/json", Body: []byte(`{"status":"` + reason + `"}`)}
}

func (d *Driver) Receive(m *driver.Merchant, in *driver.Inbound, now time.Time) driver.Receipt {
	wid := m.Cred["webhook_id"]
	if wid == "" {
		return reject(404, "unknown_merchant")
	}
	h := in.Header
	tid, ts, sig := h.Get("PAYPAL-TRANSMISSION-ID"), h.Get("PAYPAL-TRANSMISSION-TIME"), h.Get("PAYPAL-TRANSMISSION-SIG")
	certURL, algo := h.Get("PAYPAL-CERT-URL"), h.Get("PAYPAL-AUTH-ALGO")
	if tid == "" || ts == "" || sig == "" || certURL == "" || algo == "" {
		return reject(400, "missing_headers")
	}
	if algo != "SHA256withRSA" {
		return reject(401, "auth_algo")
	}
	t, err := time.Parse(time.RFC3339, ts)
	if err != nil {
		return reject(400, "time_format")
	}
	if now.Sub(t) > window || t.Sub(now) > window {
		return reject(401, "stale_timestamp")
	}
	pub, err := d.certKey(certURL, m.Cred["cert_hosts"], now)
	if err != nil {
		return reject(401, "cert_"+err.Error())
	}
	sigb, err := base64.StdEncoding.DecodeString(sig)
	if err != nil {
		return reject(401, "signature_format")
	}
	msg := fmt.Sprintf("%s|%s|%s|%d", tid, ts, wid, crc32.ChecksumIEEE(in.Body))
	sum := sha256.Sum256([]byte(msg))
	if rsa.VerifyPKCS1v15(pub, crypto.SHA256, sum[:], sigb) != nil {
		return reject(401, "invalid_signature")
	}
	// Solo tras verificar la firma se registra el transmission-id (sin firma valida nadie llena la memoria).
	if d.replayed(tid, now) {
		return reject(409, "replay_transmission_id")
	}
	var n notification
	if json.Unmarshal(in.Body, &n) != nil || n.ID == "" || n.EventType == "" {
		return reject(400, "bad_body")
	}
	ref := n.Resource.Supp.Related.OrderID
	if ref == "" {
		ref = n.Resource.ID // CHECKOUT.ORDER.APPROVED: resource.id es la orden
	}
	status := n.Resource.Status
	switch n.EventType {
	case "CHECKOUT.ORDER.APPROVED", "PAYMENT.CAPTURE.COMPLETED":
		status = driver.StApproved
	case "PAYMENT.CAPTURE.PENDING":
		status = driver.StPendingAuth
	}
	return driver.Receipt{Code: 200, DuplicateCode: 200, ContentType: "application/json", Body: []byte(`{"status":"ok"}`),
		Event: &driver.Event{Ref: ref, Type: n.EventType, Status: status, ID: n.ID}}
}

// replayed registra el transmission-id y dice si ya se habia visto.
func (d *Driver) replayed(tid string, now time.Time) bool {
	d.rmu.Lock()
	defer d.rmu.Unlock()
	if _, ok := d.tids[tid]; ok {
		return true
	}
	if len(d.tids) >= maxReplay {
		for k, v := range d.tids {
			if now.Sub(v) > 2*window {
				delete(d.tids, k)
			}
		}
	}
	d.tids[tid] = now
	return false
}

// certKey descarga (y cachea) el certificado de PAYPAL-CERT-URL: host en lista blanca, ruta esperada, sin
// credenciales ni redirecciones; autofirmado verificable y vigente.
func (d *Driver) certKey(raw, hosts string, now time.Time) (*rsa.PublicKey, error) {
	u, err := url.Parse(raw)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.User != nil || !certPath.MatchString(u.Path) || u.RawQuery != "" {
		return nil, errors.New("url")
	}
	ok := false
	for _, h := range strings.Split(hosts, ",") {
		if h != "" && strings.EqualFold(h, u.Hostname()) {
			ok = true
		}
	}
	if !ok {
		return nil, errors.New("host")
	}
	d.cmu.Lock()
	k := d.certs[raw]
	d.cmu.Unlock()
	if k != nil {
		return k, nil
	}
	resp, err := d.certHC.Get(raw)
	if err != nil {
		return nil, errors.New("fetch")
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, errors.New("fetch")
	}
	pb, _ := io.ReadAll(io.LimitReader(resp.Body, 20000))
	blk, _ := pem.Decode(pb)
	if blk == nil || blk.Type != "CERTIFICATE" {
		return nil, errors.New("pem")
	}
	cert, err := x509.ParseCertificate(blk.Bytes)
	if err != nil {
		return nil, errors.New("parse")
	}
	if cert.SignatureAlgorithm != x509.SHA256WithRSA {
		return nil, errors.New("alg")
	}
	if cert.CheckSignature(cert.SignatureAlgorithm, cert.RawTBSCertificate, cert.Signature) != nil {
		return nil, errors.New("self_signature")
	}
	if now.Before(cert.NotBefore) || now.After(cert.NotAfter) {
		return nil, errors.New("validity")
	}
	pub, isRSA := cert.PublicKey.(*rsa.PublicKey)
	if !isRSA {
		return nil, errors.New("key")
	}
	d.cmu.Lock()
	if len(d.certs) > 64 {
		d.certs = map[string]*rsa.PublicKey{}
	}
	d.certs[raw] = pub
	d.cmu.Unlock()
	return pub, nil
}

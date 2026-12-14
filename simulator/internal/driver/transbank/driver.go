// Package transbank implementa el driver de Webpay Plus REST v1.2 para el generador de carga.
//
// Flujo: POST crear (JSON, cabeceras Tbk-Api-Key-Id / Tbk-Api-Key-Secret) -> token + url; el "navegador" entra con
// POST token_ws a la url; tras pagar vuelve a return_url con token_ws; el comercio hace PUT commit (en Finish) y
// consulta GET status. Transbank NO tiene webhook: Receive responde 404 con Reason "no_webhook".
// Los secretos nunca se registran ni se incluyen en los errores.
package transbank

import (
	"bytes"
	"context"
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
	"time"

	"paylab/simulator/internal/driver"
)

const apiPath = "/transbank/rswebpaytransaction/api/webpay/v1.2/transactions"

var tokenRe = regexp.MustCompile(`^[0-9a-f]{64}$`)

// Driver no guarda estado mutable: todo el estado por pago viaja en driver.Created.Extra.
type Driver struct{}

func init() { driver.Register(&Driver{}) }

func (*Driver) Profile() string { return "transbank" }

func (*Driver) Merchants(getenv func(string) string) map[string]*driver.Merchant {
	if getenv == nil {
		getenv = os.Getenv
	}
	out := map[string]*driver.Merchant{}
	for _, id := range []string{"1", "2"} {
		p := "TRANSBANK_" + id + "_"
		code, secret := getenv(p+"COMMERCE_CODE"), getenv(p+"SECRET")
		if code == "" || secret == "" {
			continue
		}
		ru := getenv(p + "RETURN_URL")
		if ru == "" {
			ru = "http://merchantsim:9200/return/transbank-" + id
		}
		out[id] = &driver.Merchant{ID: id, Profile: "transbank", ReturnURL: ru, Cred: map[string]string{
			"commerce_code": code, "secret": secret, "deferred": strings.ToLower(getenv(p + "DEFERRED")),
		}}
	}
	return out
}

// call hace una llamada autenticada de comercio (sin X-Real-IP). Devuelve codigo y cuerpo.
func call(ctx context.Context, env driver.Env, m *driver.Merchant, method, path string, body any) (int, []byte, error) {
	var rd io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	}
	req, err := http.NewRequestWithContext(ctx, method, strings.TrimRight(env.CoreURL, "/")+apiPath+path, rd)
	if err != nil {
		return 0, nil, err
	}
	req.Header.Set("Tbk-Api-Key-Id", m.Cred["commerce_code"])
	req.Header.Set("Tbk-Api-Key-Secret", m.Cred["secret"])
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	req.Header.Set("Accept", "application/json")
	resp, err := env.HTTP.Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	return resp.StatusCode, b, nil
}

func errMsg(b []byte) string {
	var e struct {
		M string `json:"error_message"`
	}
	if json.Unmarshal(b, &e) == nil && e.M != "" {
		if len(e.M) > 120 {
			e.M = e.M[:120]
		}
		return e.M
	}
	return ""
}

// buyOrder respeta el maximo de 26 caracteres conservando la parte final (la que distingue el pago).
func buyOrder(ref string) string {
	if len(ref) > 26 {
		return ref[len(ref)-26:]
	}
	return ref
}

func (*Driver) Create(ctx context.Context, env driver.Env, m *driver.Merchant, o driver.Order) (*driver.Created, int, error) {
	buy := buyOrder(o.Reference)
	sid := o.Reference
	if len(sid) > 61 {
		sid = sid[len(sid)-61:]
	}
	code, b, err := call(ctx, env, m, "POST", "", map[string]any{
		"buy_order": buy, "session_id": sid, "amount": o.Amount, "return_url": o.ReturnURL,
	})
	if err != nil {
		return nil, 0, fmt.Errorf("create_transaction: %w", err)
	}
	if code != 200 && code != 201 {
		return nil, code, fmt.Errorf("create_transaction: http %d %s", code, errMsg(b))
	}
	var r struct{ Token, URL string }
	if err := json.Unmarshal(b, &r); err != nil || !tokenRe.MatchString(r.Token) || r.URL == "" {
		return nil, code, errors.New("create_transaction: respuesta invalida")
	}
	return &driver.Created{
		Ref:   r.Token,
		Entry: driver.Entry{Method: "POST", URL: r.URL, Form: url.Values{"token_ws": {r.Token}}},
		Extra: map[string]string{"token": r.Token, "buy_order": buy, "amount": strconv.FormatInt(o.Amount, 10)},
	}, code, nil
}

// returnToken extrae token_ws del Location final. present=false si el retorno no trae token_ws
// (abandono: TBK_TOKEN; timeout: solo TBK_ID_SESION): en ese caso NO se hace commit.
func returnToken(loc string) (tok string, known bool) {
	if loc == "" {
		return "", false // el ejecutor no entrego Location: se desconoce el tipo de retorno
	}
	u, err := url.Parse(loc)
	if err != nil {
		return "", true
	}
	q := u.Query()
	if t := q.Get("token_ws"); t != "" {
		return t, true
	}
	return "", true
}

func (*Driver) Finish(ctx context.Context, env driver.Env, m *driver.Merchant, c *driver.Created, loc string) error {
	tok := c.Extra["token"]
	t, known := returnToken(loc)
	if known && t == "" {
		return nil // abandono/timeout: sin token_ws no hay commit; la transaccion se reversa/aborta sola
	}
	if t != "" {
		if !tokenRe.MatchString(t) || t != tok {
			return errors.New("commit: token_ws del retorno no coincide con la transaccion")
		}
	}
	code, b, err := call(ctx, env, m, "PUT", "/"+tok, nil)
	if err != nil {
		return fmt.Errorf("commit: %w", err)
	}
	if code == 422 && !known {
		// sin Location no se sabe si fue abandono: el 422 ("aborted"/"while authorizing") es esperable, no es un error del driver
		return nil
	}
	if code != 200 {
		return fmt.Errorf("commit: http %d %s", code, errMsg(b))
	}
	var r struct {
		Status string `json:"status"`
		Auth   string `json:"authorization_code"`
	}
	_ = json.Unmarshal(b, &r)
	if m.Cred["deferred"] == "true" && r.Status == "AUTHORIZED" && r.Auth != "" {
		amt, _ := strconv.ParseInt(c.Extra["amount"], 10, 64)
		code, b, err = call(ctx, env, m, "PUT", "/"+tok+"/capture", map[string]any{
			"buy_order": c.Extra["buy_order"], "authorization_code": r.Auth, "capture_amount": amt,
		})
		if err != nil {
			return fmt.Errorf("capture: %w", err)
		}
		if code != 200 {
			return fmt.Errorf("capture: http %d %s", code, errMsg(b))
		}
	}
	return nil
}

// mapStatus traduce el estado de Transbank al canonico.
func mapStatus(s string) string {
	switch s {
	case "INITIALIZED":
		return driver.StPendingAuth
	case "AUTHORIZED", "CAPTURED":
		return driver.StApproved
	case "FAILED":
		return driver.StDeclined
	case "REVERSED", "NULLIFIED", "PARTIALLY_NULLIFIED":
		return driver.StCancelled
	}
	return driver.StError
}

func (*Driver) Status(ctx context.Context, env driver.Env, m *driver.Merchant, c *driver.Created) (string, error) {
	code, b, err := call(ctx, env, m, "GET", "/"+c.Extra["token"], nil)
	if err != nil {
		return "", fmt.Errorf("get_status: %w", err)
	}
	if code != 200 {
		return "", fmt.Errorf("get_status: http %d %s", code, errMsg(b))
	}
	var r struct{ Status string }
	if err := json.Unmarshal(b, &r); err != nil {
		return "", errors.New("get_status: respuesta invalida")
	}
	return mapStatus(r.Status), nil
}

// Receive: Transbank Webpay Plus no envia webhooks; cualquier entrega se rechaza con 404 (sin evento).
func (*Driver) Receive(_ *driver.Merchant, _ *driver.Inbound, _ time.Time) driver.Receipt {
	return driver.Receipt{Code: 404, Reason: "no_webhook", ContentType: "application/json", Body: []byte(`{"error_message":"Not Found"}`)}
}

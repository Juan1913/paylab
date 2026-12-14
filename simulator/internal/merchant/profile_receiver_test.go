package merchant

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"paylab/simulator/internal/driver"
	"paylab/simulator/internal/logx"
)

// fakeDriver acepta solo cuerpos que empiezan por "ok:" y responde 202 (como un proveedor con su propio codigo).
type fakeDriver struct{}

func (fakeDriver) Profile() string { return "fakeprov" }
func (fakeDriver) Merchants(func(string) string) map[string]*driver.Merchant {
	return map[string]*driver.Merchant{"1": {ID: "1", Profile: "fakeprov"}}
}
func (fakeDriver) Create(context.Context, driver.Env, *driver.Merchant, driver.Order) (*driver.Created, int, error) {
	return nil, 0, driver.ErrNotImplemented
}
func (fakeDriver) Finish(context.Context, driver.Env, *driver.Merchant, *driver.Created, string) error {
	return nil
}
func (fakeDriver) Status(context.Context, driver.Env, *driver.Merchant, *driver.Created) (string, error) {
	return "", nil
}
func (fakeDriver) Receive(_ *driver.Merchant, in *driver.Inbound, _ time.Time) driver.Receipt {
	b := string(in.Body)
	if !strings.HasPrefix(b, "ok:") {
		return driver.Receipt{Code: 401, Reason: "invalid_signature"}
	}
	return driver.Receipt{Code: 202, DuplicateCode: 200, Event: &driver.Event{Ref: "pay_1", Type: "t", Status: "APPROVED", ID: strings.TrimPrefix(b, "ok:")}}
}

func TestProfileReceiver(t *testing.T) {
	driver.Register(fakeDriver{})
	r := NewReceiver(map[string]*Merchant{}, logx.New("test"))
	mux := http.NewServeMux()
	r.Register(mux)
	post := func(path, body string) int {
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, httptest.NewRequest("POST", path, strings.NewReader(body)))
		_, _ = io.Copy(io.Discard, rec.Body)
		return rec.Code
	}
	if c := post("/webhooks/fakeprov/1", "malo"); c != 401 {
		t.Fatalf("firma invalida: %d", c)
	}
	if c := post("/webhooks/fakeprov/1", "ok:e1"); c != 202 {
		t.Fatalf("aceptado: %d", c)
	}
	if c := post("/webhooks/fakeprov/1", "ok:e1"); c != 200 { // repeticion: codigo propio del proveedor
		t.Fatalf("repeticion: %d", c)
	}
	if c := post("/webhooks/fakeprov/9", "ok:e2"); c != 404 {
		t.Fatalf("comercio desconocido: %d", c)
	}
	if c := post("/webhooks/nope/1", "ok:e2"); c != 404 {
		t.Fatalf("perfil desconocido: %d", c)
	}
	if c := post("/webhooks/generic/1", "ok:e2"); c != 404 {
		t.Fatalf("generic va por /webhooks/{merchant}: %d", c)
	}
	if n := len(r.Store.List("fakeprov/1", "pay_1")); n != 1 {
		t.Fatalf("eventos guardados: %d (la repeticion y el rechazo no deben guardarse)", n)
	}
	if n := len(r.Store.List("1", "")); n != 0 {
		t.Fatalf("el id 1 generico no debe ver eventos de otro perfil: %d", n)
	}
}

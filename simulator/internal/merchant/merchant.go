// Package merchant implementa los comercios virtuales y su receptor de webhooks.
package merchant

import (
	"encoding/json"
	"io"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"

	"paylab/simulator/internal/driver"
	"paylab/simulator/internal/logx"
	"paylab/simulator/internal/webhook"
)

// Merchant es un comercio virtual con credenciales del entorno.
type Merchant struct {
	ID        string // "1", "2"
	Key       string // lab_sk_...
	WhSec     string // lab_whsec_...
	ReturnURL string
}

// FromEnv carga MERCHANT_1_* y MERCHANT_2_*. Omite los que no tengan clave.
func FromEnv() map[string]*Merchant {
	out := map[string]*Merchant{}
	for _, id := range []string{"1", "2"} {
		p := "MERCHANT_" + id + "_"
		m := &Merchant{ID: id, Key: os.Getenv(p + "KEY"), WhSec: os.Getenv(p + "WHSEC"), ReturnURL: os.Getenv(p + "RETURN_URL")}
		if m.ReturnURL == "" {
			m.ReturnURL = "http://merchantsim:9200/return/" + id
		}
		if m.Key != "" || m.WhSec != "" {
			out[id] = m
		}
	}
	return out
}

// NormalizeID acepta "1", "m1", "merchant1", "merchant_1", "merchant-1".
func NormalizeID(s string) string {
	s = strings.ToLower(s)
	s = strings.TrimPrefix(s, "merchant")
	s = strings.TrimPrefix(s, "m")
	s = strings.TrimLeft(s, "_-")
	return s
}

// Event es un webhook aceptado.
type Event struct {
	Profile    string          `json:"profile,omitempty"` // vacio = generico
	Merchant   string          `json:"merchant"`
	EventID    string          `json:"event_id"`
	Type       string          `json:"type"`
	SessionID  string          `json:"session_id"`
	Status     string          `json:"status"`
	Attempt    string          `json:"attempt"`
	ReceivedAt time.Time       `json:"received_at"`
	Body       json.RawMessage `json:"body"`
}

// Store guarda eventos en memoria.
type Store struct {
	mu     sync.RWMutex
	events []Event
}

// Add agrega un evento.
func (s *Store) Add(e Event) {
	s.mu.Lock()
	s.events = append(s.events, e)
	s.mu.Unlock()
}

// List devuelve copia filtrada (cadenas vacias = sin filtro).
// List filtra por comercio y sesion. merchant puede ser "1" (generico) o "perfil/1".
func (s *Store) List(merchant, session string) []Event {
	s.mu.RLock()
	defer s.mu.RUnlock()
	prof, id := "", merchant
	if p, i, ok := strings.Cut(merchant, "/"); ok {
		prof, id = p, i
	}
	out := []Event{}
	for _, e := range s.events {
		okM := merchant == "" || (e.Merchant == id && (e.Profile == prof || (prof == "generic" && e.Profile == "")))
		if okM && (session == "" || e.SessionID == session) {
			out = append(out, e)
		}
	}
	return out
}

// Receiver atiende /webhooks/{merchant}, /events, /return/{merchant}.
type Receiver struct {
	Merchants map[string]*Merchant
	Store     *Store
	Log       *logx.Logger
	Now       func() time.Time
	dedupe    map[string]*webhook.Dedupe

	pmu     sync.Mutex
	pMerch  map[string]map[string]*driver.Merchant // perfil -> comercios (se leen del entorno la primera vez)
	pDedupe map[string]*webhook.Dedupe             // "perfil/id" -> eventos vistos
	Getenv  func(string) string
}

// NewReceiver crea el receptor.
func NewReceiver(ms map[string]*Merchant, log *logx.Logger) *Receiver {
	r := &Receiver{Merchants: ms, Store: &Store{}, Log: log, Now: time.Now, dedupe: map[string]*webhook.Dedupe{}, pMerch: map[string]map[string]*driver.Merchant{}, pDedupe: map[string]*webhook.Dedupe{}, Getenv: os.Getenv}
	for id := range ms {
		r.dedupe[id] = webhook.NewDedupe()
	}
	return r
}

// Register monta las rutas en mux.
func (r *Receiver) Register(mux *http.ServeMux) {
	mux.HandleFunc("POST /webhooks/{merchant}", r.receive)
	mux.HandleFunc("POST /webhooks/{profile}/{merchant}", r.receiveProfile)
	mux.HandleFunc("GET /events", r.events)
	mux.HandleFunc("GET /return/{merchant}", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		_, _ = w.Write([]byte("ok\n"))
	})
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"status":"ok","service":"merchantsim"}`))
	})
}

type payload struct {
	ID   string `json:"id"`
	Type string `json:"type"`
	Data struct {
		SessionID string `json:"session_id"`
		Status    string `json:"status"`
	} `json:"data"`
}

func (r *Receiver) receive(w http.ResponseWriter, req *http.Request) {
	id := NormalizeID(req.PathValue("merchant"))
	m, ok := r.Merchants[id]
	if !ok || m.WhSec == "" {
		http.Error(w, `{"error":{"code":"not_found","message":"unknown merchant"}}`, 404)
		return
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, req.Body, 1<<20))
	if err != nil {
		http.Error(w, `{"error":{"code":"invalid_request","message":"body too large"}}`, 413)
		return
	}
	evtID := req.Header.Get("Lab-Event-Id")
	attempt := req.Header.Get("Lab-Delivery-Attempt")
	now := r.Now()
	base := func() map[string]any {
		return map[string]any{"merchant_id": "mer_" + id, "lab_event_id": evtID, "attempt": attempt}
	}
	switch err := webhook.Verify(m.WhSec, req.Header.Get("Lab-Signature"), body, now); err {
	case nil:
	case webhook.ErrStale:
		r.Log.Event("webhook_stale", base())
		reply(w, 401, "stale_timestamp")
		return
	default:
		f := base()
		f["reason"] = err.Error()
		r.Log.Event("webhook_bad_signature", f)
		reply(w, 401, "invalid_signature")
		return
	}
	if evtID == "" {
		reply(w, 400, "missing_event_id")
		return
	}
	if !r.dedupe[id].Add(evtID) {
		r.Log.Event("webhook_replay", base())
		reply(w, 409, "duplicate_event")
		return
	}
	var p payload
	_ = json.Unmarshal(body, &p)
	r.Store.Add(Event{Merchant: id, EventID: evtID, Type: p.Type, SessionID: p.Data.SessionID,
		Status: p.Data.Status, Attempt: attempt, ReceivedAt: now.UTC(), Body: json.RawMessage(validJSON(body))})
	f := base()
	f["type"] = p.Type
	f["session_id"] = p.Data.SessionID
	r.Log.Event("webhook_ok", f)
	reply(w, 200, "ok")
}

func validJSON(b []byte) []byte {
	if json.Valid(b) {
		return b
	}
	return []byte(`null`)
}

func (r *Receiver) events(w http.ResponseWriter, req *http.Request) {
	q := req.URL.Query()
	m := q.Get("merchant")
	if !strings.Contains(m, "/") {
		m = NormalizeID(m) // "perfil/id" ya viene normalizado
	}
	evs := r.Store.List(m, q.Get("session_id"))
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{"count": len(evs), "events": evs})
}

func reply(w http.ResponseWriter, code int, msg string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_, _ = w.Write([]byte(`{"status":"` + msg + `"}`))
}

// receiveProfile atiende POST /webhooks/<perfil>/<comercio>: el driver del perfil verifica con el algoritmo real
// del proveedor y decide la respuesta; aqui solo se deduplica, se registra y se responde.
func (r *Receiver) receiveProfile(w http.ResponseWriter, req *http.Request) {
	prof := req.PathValue("profile")
	id := NormalizeID(req.PathValue("merchant"))
	drv, ok := driver.Get(prof)
	if !ok || prof == "generic" {
		http.Error(w, `{"error":{"code":"not_found","message":"unknown profile"}}`, 404)
		return
	}
	m := r.profileMerchant(drv, id)
	if m == nil {
		http.Error(w, `{"error":{"code":"not_found","message":"unknown merchant"}}`, 404)
		return
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, req.Body, 1<<20))
	if err != nil {
		http.Error(w, `{"error":{"code":"invalid_request","message":"body too large"}}`, 413)
		return
	}
	now := r.Now()
	rc := drv.Receive(m, &driver.Inbound{Header: req.Header, Query: req.URL.Query(), Body: body, RemoteIP: req.RemoteAddr}, now)
	f := map[string]any{"profile": prof, "merchant_id": "mer_" + id}
	if rc.Event == nil {
		f["reason"] = rc.Reason
		r.Log.Event("webhook_rejected", f)
		writeReceipt(w, rc, rc.Code)
		return
	}
	ev := rc.Event
	f["type"], f["session_id"], f["lab_event_id"], f["attempt"] = ev.Type, ev.Ref, ev.ID, ev.Attempt
	if ev.ID != "" && !r.profileDedupe(prof, id).Add(ev.ID) {
		r.Log.Event("webhook_replay", f)
		code := rc.DuplicateCode
		if code == 0 {
			code = rc.Code
		}
		writeReceipt(w, rc, code)
		return
	}
	stored := body
	if !json.Valid(stored) { // p. ej. PayU confirma por formulario: se guarda como texto
		stored, _ = json.Marshal(string(body))
	}
	r.Store.Add(Event{Profile: prof, Merchant: id, EventID: ev.ID, Type: ev.Type, SessionID: ev.Ref, Status: ev.Status,
		Attempt: ev.Attempt, ReceivedAt: now.UTC(), Body: json.RawMessage(stored)})
	r.Log.Event("webhook_ok", f)
	writeReceipt(w, rc, rc.Code)
}

func (r *Receiver) profileMerchant(drv driver.Driver, id string) *driver.Merchant {
	r.pmu.Lock()
	defer r.pmu.Unlock()
	ms, ok := r.pMerch[drv.Profile()]
	if !ok {
		ms = drv.Merchants(r.Getenv)
		r.pMerch[drv.Profile()] = ms
	}
	return ms[id]
}

func (r *Receiver) profileDedupe(prof, id string) *webhook.Dedupe {
	r.pmu.Lock()
	defer r.pmu.Unlock()
	k := prof + "/" + id
	d, ok := r.pDedupe[k]
	if !ok {
		d = webhook.NewDedupe()
		r.pDedupe[k] = d
	}
	return d
}

func writeReceipt(w http.ResponseWriter, rc driver.Receipt, code int) {
	if rc.ContentType != "" {
		w.Header().Set("Content-Type", rc.ContentType)
	}
	w.WriteHeader(code)
	_, _ = w.Write(rc.Body)
}

// Package acquirer implementa el adquirente simulado: expone el contrato HTTP/JSON v1 hacia el nucleo
// (POST /authorize) y habla ISO 8583 con el emisor (docs/contracts/issuer-v1.md).
package acquirer

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"net/http"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"paylab/simulator/internal/cards"
	"paylab/simulator/internal/iso8583"
	"paylab/simulator/internal/logx"
)

// Config del servidor.
type Config struct {
	LatencyMS       int     // procesamiento propio del adquirente (antes de ir al emisor)
	JitterPct       int     // jitter +-% sobre la base
	ErrorRate       float64 // probabilidad 0..1 de responder 96 sin consultar al emisor (inyeccion de fallos)
	IssuerTimeout   time.Duration
	ReversalTimeout time.Duration
	ReversalRetries int    // reintentos (0401) tras el 0400 inicial
	StandIn         string // "off" | "approve"
	StandInLimit    int64  // monto maximo aprobable en stand-in
	MsgType         string // "0200" (defecto) | "0100"
	AcquirerID      string // F32
	TerminalID      string // F41
	Now             func() time.Time
}

// Server atiende /authorize y /health.
type Server struct {
	cfg  Config
	log  *logx.Logger
	tr   Transport
	stan atomic.Uint32

	m metrics
}

type metrics struct {
	mu                                                    sync.Mutex
	requests, approved, declined, timeouts, reversalsSent int64
	reversalsFailed, standins, unavailable, late          int64
	lat                                                   []int64
}

// New crea el servidor.
func New(cfg Config, tr Transport, log *logx.Logger) *Server {
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	if cfg.IssuerTimeout <= 0 {
		cfg.IssuerTimeout = 2 * time.Second
	}
	if cfg.ReversalTimeout <= 0 {
		cfg.ReversalTimeout = 800 * time.Millisecond
	}
	if cfg.MsgType == "" {
		cfg.MsgType = "0200"
	}
	if cfg.StandIn == "" {
		cfg.StandIn = "off"
	}
	if cfg.AcquirerID == "" {
		cfg.AcquirerID = "400001"
	}
	if cfg.TerminalID == "" {
		cfg.TerminalID = "PAYLAB01"
	}
	return &Server{cfg: cfg, log: log, tr: tr}
}

// NextSTAN devuelve un STAN de 6 digitos (1..999999, cicla).
func (s *Server) NextSTAN() string {
	n := s.stan.Add(1)%999999 + 1
	return fmt.Sprintf("%06d", n)
}

// Handler devuelve el mux HTTP.
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /authorize", s.authorize)
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, 200, map[string]any{"status": "ok", "service": "acquirer", "issuer_link": s.tr.Connected()})
	})
	return mux
}

type authRequest struct {
	MerchantID string `json:"merchant_id"`
	PAN        string `json:"pan"`
	ExpMonth   int    `json:"exp_month"`
	ExpYear    int    `json:"exp_year"`
	Amount     int64  `json:"amount"`
	Currency   string `json:"currency"`
	STAN       string `json:"stan"`
	ThreeDS    string `json:"three_ds"`
	Capture    *bool  `json:"capture"` // ampliacion opcional: false => 0100 (solo autorizacion)
}

type authResponse struct {
	ResponseCode string `json:"response_code"`
	AuthCode     string `json:"auth_code,omitempty"`
	RRN          string `json:"rrn,omitempty"`
	Message      string `json:"message"`
	// Ampliaciones compatibles (el nucleo las ignora):
	ISOSTAN string `json:"iso_stan,omitempty"`
	StandIn bool   `json:"standin,omitempty"`
}

var messages = map[string]string{
	"00": "approved", "05": "do_not_honor", "12": "invalid_transaction", "13": "invalid_amount", "14": "invalid_card_number",
	"30": "format_error", "41": "lost_card", "43": "stolen_card", "51": "insufficient_funds", "54": "expired_card",
	"55": "incorrect_pin", "57": "transaction_not_permitted", "58": "terminal_not_permitted", "61": "exceeds_amount_limit",
	"62": "restricted_card", "65": "exceeds_count_limit", "75": "pin_tries_exceeded", "91": "issuer_unavailable",
	"96": "system_error", "1A": "3ds_required",
}

func msgFor(code string) string {
	if m, ok := messages[code]; ok {
		return m
	}
	return "declined"
}

var numericCurrency = map[string]string{"COP": "170", "USD": "840", "CLP": "152", "MXN": "484", "ARS": "032",
	"PEN": "604", "BRL": "986", "EUR": "978", "UYU": "858"}

func currencyCode(c string) string {
	if n, ok := numericCurrency[strings.ToUpper(c)]; ok {
		return n
	}
	if len(c) == 3 && strings.Trim(c, "0123456789") == "" {
		return c
	}
	return "999"
}

func printable(s string, max int) string {
	b := make([]byte, 0, len(s))
	for i := 0; i < len(s) && len(b) < max; i++ {
		if s[i] >= 0x20 && s[i] <= 0x7e {
			b = append(b, s[i])
		} else {
			b = append(b, '?')
		}
	}
	return string(b)
}

func (s *Server) authorize(w http.ResponseWriter, r *http.Request) {
	start := time.Now()
	r.Body = http.MaxBytesReader(w, r.Body, 64<<10)
	var req authRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		s.log.Event("bad_request", map[string]any{"reason": "invalid_json"})
		writeJSON(w, 400, map[string]any{"error": map[string]string{"code": "invalid_request", "message": "invalid json body"}})
		return
	}
	if req.ThreeDS == "" {
		req.ThreeDS = "none"
	}
	if req.ExpMonth < 1 || req.ExpMonth > 12 || req.Amount <= 0 || req.PAN == "" ||
		(req.ThreeDS != "none" && req.ThreeDS != "challenge_ok") {
		s.log.Event("bad_request", map[string]any{"reason": "invalid_fields", "merchant_id": req.MerchantID, "stan": req.STAN})
		writeJSON(w, 400, map[string]any{"error": map[string]string{"code": "invalid_request", "message": "invalid fields"}})
		return
	}
	s.sleep(r.Context())

	var resp authResponse
	path := "issuer"
	reversed := false
	var issuerMS int64
	switch {
	case s.cfg.ErrorRate > 0 && randFloat() < s.cfg.ErrorRate:
		resp = authResponse{ResponseCode: cards.SystemError, Message: "system_error"}
		path = "acquirer_error"
	case !cards.Luhn(req.PAN):
		// El adquirente valida el PAN antes de enrutar (digito de control / longitud): no llega al emisor.
		resp = authResponse{ResponseCode: cards.InvalidCard, Message: msgFor("14")}
		path = "acquirer_reject"
	default:
		resp, path, reversed, issuerMS = s.viaIssuer(r.Context(), req)
	}

	s.record(resp, path, issuerMS)
	bin, last4 := BinLast4(req.PAN)
	s.log.Event("authorize", map[string]any{
		"merchant_id": req.MerchantID, "bin": bin, "last4": last4, "response_code": resp.ResponseCode, "stan": req.STAN,
		"iso_stan": resp.ISOSTAN, "amount": req.Amount, "currency": req.Currency, "three_ds": req.ThreeDS,
		"path": path, "reversal_sent": reversed, "standin": resp.StandIn, "issuer_latency_ms": issuerMS,
		"latency_ms": time.Since(start).Milliseconds(),
	})
	writeJSON(w, 200, resp)
}

// viaIssuer arma 0100/0200, lo envia y gestiona timeout, reverso y stand-in.
func (s *Server) viaIssuer(ctx context.Context, req authRequest) (authResponse, string, bool, int64) {
	now := s.cfg.Now().UTC()
	year := req.ExpYear
	if year < 100 {
		year += 2000
	}
	if year < 2000 {
		return authResponse{ResponseCode: "54", Message: msgFor("54")}, "acquirer_reject", false, 0
	}
	if year > 2099 {
		year = 2099
	}
	mti := s.cfg.MsgType
	if req.Capture != nil {
		if *req.Capture {
			mti = "0200"
		} else {
			mti = "0100"
		}
	}
	stan := s.NextSTAN()
	rrn := fmt.Sprintf("%d%03d%02d%s", now.Year()%10, now.YearDay(), now.Hour(), stan)
	f7 := now.Format("0102150405")
	f48 := "3DS=0"
	if req.ThreeDS == "challenge_ok" {
		f48 = "3DS=1"
	}
	if cs := strings.TrimSpace(req.STAN); cs != "" && strings.Trim(cs, "0123456789") == "" && len(cs) <= 12 {
		f48 += ";CSTAN=" + cs
	}
	cur := currencyCode(req.Currency)
	m := iso8583.New(mti).
		Set(2, req.PAN).Set(3, "000000").Set(4, fmt.Sprintf("%012d", req.Amount)).Set(7, f7).Set(11, stan).
		Set(12, now.Format("150405")).Set(13, now.Format("0102")).Set(14, fmt.Sprintf("%02d%02d", year-2000, req.ExpMonth)).
		Set(18, "5999").Set(22, "812").Set(25, "59").Set(32, s.cfg.AcquirerID).Set(37, rrn).Set(41, s.cfg.TerminalID).
		Set(42, printable(req.MerchantID, 15)).Set(43, fmt.Sprintf("%-25s%-13s%2s", "PAYLAB LAB COMERCIO", "BOGOTA", "CO")).
		Set(48, f48).Set(49, cur)
	if req.MerchantID == "" {
		m.Set(42, "UNKNOWN")
	}
	if req.Amount > 999999999999 {
		return authResponse{ResponseCode: "13", Message: msgFor("13")}, "acquirer_reject", false, 0
	}

	t0 := time.Now()
	r, err := s.tr.RoundTrip(ctx, m, s.cfg.IssuerTimeout)
	issuerMS := time.Since(t0).Milliseconds()
	if err == nil {
		code := r.S(39)
		out := authResponse{ResponseCode: code, Message: msgFor(code), ISOSTAN: stan, RRN: rrn}
		if code == cards.Approved {
			out.AuthCode = r.S(38)
		}
		return out, "issuer", false, issuerMS
	}
	if !errors.Is(err, ErrUnavailable) && !errors.Is(err, ErrLinkLost) && !errors.Is(err, ErrTimeout) && !errors.Is(err, context.Canceled) &&
		!errors.Is(err, context.DeadlineExceeded) {
		// error local al armar/empaquetar el mensaje: nunca llego al emisor
		s.log.Event("iso_pack_error", map[string]any{"detail": err.Error()})
		return authResponse{ResponseCode: cards.SystemError, Message: msgFor("96"), ISOSTAN: stan}, "acquirer_error", false, issuerMS
	}
	if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) && ctx.Err() != nil {
		return authResponse{ResponseCode: cards.IssuerDown, Message: msgFor("91"), ISOSTAN: stan}, "client_cancelled", false, issuerMS
	}

	// Sin respuesta. Si el mensaje pudo llegar (timeout o enlace perdido en vuelo) hay que reversar.
	reversed := false
	path := "unavailable"
	if errors.Is(err, ErrTimeout) || errors.Is(err, ErrLinkLost) {
		s.bump(func(m *metrics) { m.timeouts++ })
		path = "timeout"
		reversed = true
		s.reverse(ctx, m, now)
	}
	if !errors.Is(err, ErrTimeout) && s.cfg.StandIn == "approve" && req.Amount <= s.cfg.StandInLimit {
		// Stand-in del adquirente: emisor inalcanzable (no un simple timeout). Sin conciliacion posterior (limite del lab).
		return authResponse{ResponseCode: cards.Approved, Message: "approved_standin", AuthCode: "SI" + randDigits(4), RRN: rrn,
			ISOSTAN: stan, StandIn: true}, "standin", reversed, issuerMS
	}
	return authResponse{ResponseCode: cards.IssuerDown, Message: msgFor("91"), ISOSTAN: stan}, path, reversed, issuerMS
}

// reverse emite 0400 (y 0401 de repeticion, con el mismo STAN); si nadie contesta deja un 0420 en cola.
func (s *Server) reverse(ctx context.Context, orig *iso8583.Message, now time.Time) {
	stan := s.NextSTAN()
	f7 := s.cfg.Now().UTC().Format("0102150405")
	f90 := orig.MTI + orig.S(11) + orig.S(7) + fmt.Sprintf("%011s", s.cfg.AcquirerID) + "00000000000"
	f90 = strings.ReplaceAll(f90, " ", "0")
	build := func(mti string) *iso8583.Message {
		m := iso8583.New(mti)
		for _, f := range []int{2, 3, 4, 14, 18, 22, 25, 32, 37, 41, 42, 43, 49} {
			if v, ok := orig.Get(f); ok {
				m.Set(f, v)
			}
		}
		return m.Set(7, f7).Set(11, stan).Set(12, now.Format("150405")).Set(13, now.Format("0102")).Set(90, f90)
	}
	bin, last4 := BinLast4(orig.S(2))
	// reverso en ventana propia: el cliente HTTP puede haber vencido, pero el reverso debe intentarse igual
	rctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), time.Duration(s.cfg.ReversalRetries+1)*(s.cfg.ReversalTimeout+50*time.Millisecond))
	defer cancel()
	for i := 0; i <= s.cfg.ReversalRetries; i++ {
		mti := "0400"
		if i > 0 {
			mti = "0401"
		}
		s.bump(func(m *metrics) { m.reversalsSent++ })
		r, err := s.tr.RoundTrip(rctx, build(mti), s.cfg.ReversalTimeout)
		s.log.Event("reversal_sent", map[string]any{"mti": mti, "attempt": i + 1, "orig_stan": orig.S(11), "iso_stan": stan, "bin": bin,
			"last4": last4, "ok": err == nil, "response_code": respCode(r)})
		if err == nil {
			return
		}
		if errors.Is(err, ErrUnavailable) {
			break
		}
	}
	s.bump(func(m *metrics) { m.reversalsFailed++ })
	s.tr.Advise(build("0420"))
	s.log.Event("reversal_queued", map[string]any{"orig_stan": orig.S(11), "iso_stan": stan, "mti": "0420", "bin": bin, "last4": last4})
}

func respCode(r *iso8583.Message) string {
	if r == nil {
		return ""
	}
	return r.S(39)
}

func (s *Server) bump(f func(*metrics)) { s.m.mu.Lock(); f(&s.m); s.m.mu.Unlock() }

func (s *Server) record(r authResponse, path string, issuerMS int64) {
	s.bump(func(m *metrics) {
		m.requests++
		switch {
		case r.ResponseCode == "00":
			m.approved++
		case r.ResponseCode == "91" || r.ResponseCode == "96":
			m.unavailable++
		default:
			m.declined++
		}
		if path == "issuer" || path == "timeout" {
			if len(m.lat) < 5000 {
				m.lat = append(m.lat, issuerMS)
			}
		}
		if r.StandIn {
			m.standins++
		}
	})
}

// LogMetrics escribe un evento "metrics" con contadores y percentiles de la ventana y reinicia la ventana.
func (s *Server) LogMetrics(link *Link) {
	s.m.mu.Lock()
	lat := append([]int64(nil), s.m.lat...)
	s.m.lat = s.m.lat[:0]
	f := map[string]any{"requests": s.m.requests, "approved": s.m.approved, "declined": s.m.declined, "unavailable": s.m.unavailable,
		"timeouts": s.m.timeouts, "reversals_sent": s.m.reversalsSent, "reversals_failed": s.m.reversalsFailed, "standins": s.m.standins}
	s.m.mu.Unlock()
	if len(lat) > 0 {
		sort.Slice(lat, func(i, j int) bool { return lat[i] < lat[j] })
		f["issuer_p50_ms"], f["issuer_p95_ms"] = lat[len(lat)/2], lat[len(lat)*95/100]
	}
	if link != nil {
		f["link_reconnects"], f["late_responses"], f["advices_pending"] = link.Reconnects.Load(), link.LateResps.Load(), link.PendingAdvices()
		f["link_up"] = link.Connected()
	}
	s.log.Event("metrics", f)
}

// BinLast4 devuelve BIN (6) y ultimos 4 solo si el PAN es numerico; nunca el PAN completo.
func BinLast4(pan string) (string, string) {
	if len(pan) < 10 {
		return "", ""
	}
	for i := 0; i < len(pan); i++ {
		if pan[i] < '0' || pan[i] > '9' {
			return "", ""
		}
	}
	return pan[:6], pan[len(pan)-4:]
}

func (s *Server) sleep(ctx context.Context) {
	base := s.cfg.LatencyMS
	if base <= 0 {
		return
	}
	d := time.Duration(base) * time.Millisecond
	if j := s.cfg.JitterPct; j > 0 {
		span := float64(d) * float64(j) / 100
		d += time.Duration((randFloat()*2 - 1) * span)
	}
	if d <= 0 {
		return
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-t.C:
	case <-ctx.Done():
	}
}

func randDigits(n int) string {
	out := make([]byte, n)
	for i := range out {
		v, err := rand.Int(rand.Reader, big.NewInt(10))
		if err != nil {
			out[i] = '0'
			continue
		}
		out[i] = byte('0' + v.Int64())
	}
	return string(out)
}

func randFloat() float64 {
	v, err := rand.Int(rand.Reader, big.NewInt(1<<53))
	if err != nil {
		return 0.5
	}
	return float64(v.Int64()) / float64(1<<53)
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	if err := json.NewEncoder(w).Encode(v); err != nil {
		fmt.Println(`{"event":"write_error"}`)
	}
}

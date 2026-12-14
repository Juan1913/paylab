// Package issuer implementa un EMISOR ficticio que habla ISO 8583:1987 sobre TCP (ver docs/contracts/issuer-v1.md).
package issuer

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"hash/fnv"
	"io"
	"math"
	"math/rand/v2"
	"net"
	"net/http"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"paylab/simulator/internal/cards"
	"paylab/simulator/internal/iso8583"
	"paylab/simulator/internal/logx"
)

// Config del emisor.
type Config struct {
	Down         bool               // proceso "caido": cierra conexiones sin procesar
	Overrides    map[string]Profile // por ID de emisor (completo)
	GlobalSet    *Profile           // si no es nil, base para todos los emisores
	ControlToken string             // token del endpoint de control; vacio = control deshabilitado
	Now          func() time.Time
}

const (
	maxDedup = 20000
	maxAuths = 20000
)

type cardState struct {
	balance   int64
	day       string
	dayAmount int64
	dayCount  int
}

type authRec struct {
	pan      string
	amount   int64
	code     string
	debited  bool
	reversed bool
}

// Server es el emisor.
type Server struct {
	log *logx.Logger
	now func() time.Time

	mu       sync.Mutex
	down     bool
	defs     []IssuerDef
	profiles map[string]Profile
	idx      []binEntry
	state    map[string]*cardState
	auths    map[string]*authRec
	authQ    []string
	dedup    map[string][]byte
	dedupQ   []string
	token    [32]byte
	hasToken bool

	sleep func(time.Duration)
	rnd   func() float64
	norm  func() float64

	conns  atomic.Int64
	open   map[net.Conn]struct{}
	openMu sync.Mutex
}

// New crea el emisor.
func New(cfg Config, log *logx.Logger) *Server {
	s := &Server{log: log, now: cfg.Now, down: cfg.Down, defs: defaultIssuers(), profiles: map[string]Profile{},
		state: map[string]*cardState{}, auths: map[string]*authRec{}, dedup: map[string][]byte{},
		open: map[net.Conn]struct{}{}, sleep: time.Sleep, rnd: rand.Float64, norm: rand.NormFloat64}
	if s.now == nil {
		s.now = time.Now
	}
	s.idx = buildIndex(s.defs)
	for _, d := range s.defs {
		p := d.Profile
		if cfg.GlobalSet != nil {
			p = *cfg.GlobalSet
		}
		if o, ok := cfg.Overrides[d.ID]; ok {
			p = o
		}
		s.profiles[d.ID] = p
	}
	if cfg.ControlToken != "" {
		s.token = hashToken(cfg.ControlToken)
		s.hasToken = true
	}
	return s
}

func hashToken(t string) [32]byte { return sha256Sum([]byte(t)) }

// ---------------------------------------------------------------- decision

type decision struct {
	code    string
	avail   int64
	hasBal  bool
	debited bool
}

func (s *Server) cardFor(c cards.LabCard) *cardState {
	st, ok := s.state[c.PAN]
	if !ok {
		st = &cardState{balance: c.Balance}
		s.state[c.PAN] = st
	}
	if d := s.now().UTC().Format("20060102"); st.day != d {
		st.day, st.dayAmount, st.dayCount = d, 0, 0
	}
	return st
}

// decide aplica las reglas. Debe llamarse con s.mu tomado.
func (s *Server) decide(pan string, month, year int, amount int64, threeDS bool) decision {
	lc, isLab := cards.LabCards[pan]
	if !isLab {
		tds := "none"
		if threeDS {
			tds = "challenge_ok"
		}
		return decision{code: cards.Evaluate(pan, month, year, tds, s.now()).Code}
	}
	if !cards.Luhn(pan) {
		return decision{code: cards.InvalidCard}
	}
	if cards.IsExpired(month, year, s.now()) {
		return decision{code: cards.Expired}
	}
	if lc.Force != "" {
		return decision{code: lc.Force}
	}
	st := s.cardFor(lc)
	d := decision{avail: st.balance, hasBal: true}
	switch {
	case lc.ThreeDS && !threeDS:
		d.code = cards.ThreeDSNeeded
	case lc.PerTxnLimit > 0 && amount > lc.PerTxnLimit:
		d.code = "61"
	case lc.DailyAmount > 0 && st.dayAmount+amount > lc.DailyAmount:
		d.code = "61"
	case lc.DailyCount > 0 && st.dayCount >= lc.DailyCount:
		d.code = "65"
	case amount > st.balance:
		d.code = cards.Insufficient
	default:
		st.balance -= amount
		st.dayAmount += amount
		st.dayCount++
		d.code, d.debited, d.avail = cards.Approved, true, st.balance
	}
	return d
}

func (s *Server) credit(a *authRec) {
	lc, ok := cards.LabCards[a.pan]
	if !ok || !a.debited || a.reversed {
		return
	}
	st := s.cardFor(lc)
	st.balance += a.amount
	st.dayAmount -= a.amount
	st.dayCount--
}

// ---------------------------------------------------------------- latencia

// sample devuelve una latencia lognormal con mediana p50 y percentil 95 p95.
func (s *Server) sample(p Profile) time.Duration {
	if p.P50MS <= 0 {
		return 0
	}
	ms := float64(p.P50MS)
	if p.P95MS > p.P50MS {
		sigma := math.Log(float64(p.P95MS)/ms) / 1.6449
		ms *= math.Exp(sigma * s.norm())
	}
	if max := float64(p.P95MS) * 4; max > 0 && ms > max {
		ms = max
	}
	return time.Duration(ms * float64(time.Millisecond))
}

// ---------------------------------------------------------------- TCP

// Serve acepta conexiones hasta que ctx se cancele.
func (s *Server) Serve(ctx context.Context, l net.Listener) error {
	go func() { <-ctx.Done(); _ = l.Close() }()
	var wg sync.WaitGroup
	defer wg.Wait()
	for {
		c, err := l.Accept()
		if err != nil {
			if ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return nil
			}
			return err
		}
		if s.isDown() {
			_ = c.Close()
			continue
		}
		wg.Add(1)
		go func() { defer wg.Done(); s.conn(ctx, c) }()
	}
}

func (s *Server) isDown() bool { s.mu.Lock(); defer s.mu.Unlock(); return s.down }

func (s *Server) conn(ctx context.Context, c net.Conn) {
	defer c.Close()
	s.openMu.Lock()
	s.open[c] = struct{}{}
	s.openMu.Unlock()
	defer func() { s.openMu.Lock(); delete(s.open, c); s.openMu.Unlock() }()
	s.conns.Add(1)
	defer s.conns.Add(-1)
	cctx, cancel := context.WithCancel(ctx)
	defer cancel()
	go func() { <-cctx.Done(); _ = c.Close() }()
	var wmu sync.Mutex
	sem := make(chan struct{}, 256)
	signed := false
	var wg sync.WaitGroup
	defer wg.Wait()
	for {
		_ = c.SetReadDeadline(time.Now().Add(5 * time.Minute))
		raw, err := iso8583.ReadFrame(c)
		if err != nil {
			if errors.Is(err, iso8583.ErrFrameTooLarge) || errors.Is(err, iso8583.ErrMalformed) {
				s.log.Event("frame_rejected", map[string]any{"reason": err.Error()})
			} else if !errors.Is(err, io.EOF) && !errors.Is(err, net.ErrClosed) {
				_ = err
			}
			return
		}
		if s.isDown() {
			return
		}
		msg, err := iso8583.Unpack(raw)
		if err != nil {
			s.log.Event("message_rejected", map[string]any{"reason": "malformed"})
			return // un mensaje ilegible rompe la sincronia del enlace: se cierra
		}
		if msg.MTI == "0800" {
			if p := msg.S(70); p == "001" {
				signed = true
			} else if p == "002" {
				signed = false
			}
		}
		wasSigned := signed
		sem <- struct{}{}
		wg.Add(1)
		go func() {
			defer wg.Done()
			defer func() { <-sem }()
			resp := s.handle(msg, wasSigned)
			if resp == nil {
				return
			}
			out, err := resp.Pack()
			if err != nil {
				s.log.Event("pack_error", map[string]any{"mti": resp.MTI})
				return
			}
			wmu.Lock()
			defer wmu.Unlock()
			_ = c.SetWriteDeadline(time.Now().Add(5 * time.Second))
			_ = iso8583.WriteFrame(c, out)
		}()
	}
}

// ---------------------------------------------------------------- mensajes

func binLast4(pan string) (string, string) {
	if len(pan) < 10 {
		return "", ""
	}
	return pan[:6], pan[len(pan)-4:]
}

func dedupKey(fam string, m *iso8583.Message) string {
	return fam + "|" + m.S(11) + "|" + m.S(7) + "|" + m.S(41)
}

func authDigits(m *iso8583.Message) string {
	h := fnv.New32a()
	_, _ = h.Write([]byte(m.S(11) + m.S(7) + m.S(37) + m.S(41)))
	return fmt.Sprintf("%06d", h.Sum32()%1000000)
}

func base(m *iso8583.Message, code string) *iso8583.Message {
	r := iso8583.New(iso8583.Response(m.MTI))
	for _, f := range []int{3, 4, 7, 11, 12, 13, 32, 37, 41, 42, 49, 70} {
		if v, ok := m.Get(f); ok {
			r.Set(f, v)
		}
	}
	return r.Set(39, code)
}

func (s *Server) handle(m *iso8583.Message, signedOn bool) *iso8583.Message {
	switch m.MTI {
	case "0800":
		return s.network(m)
	case "0100", "0200":
		if !signedOn {
			return base(m, "96")
		}
		return s.authorization(m)
	case "0400", "0401", "0420", "0421":
		if !signedOn {
			return base(m, "96")
		}
		return s.reversal(m)
	}
	s.log.Event("message_rejected", map[string]any{"reason": "mti_unsupported", "mti": m.MTI})
	return nil
}

func (s *Server) network(m *iso8583.Message) *iso8583.Message {
	code := "00"
	switch m.S(70) {
	case "001", "002", "301":
	default:
		code = "30"
	}
	s.log.Event("network_mgmt", map[string]any{"mti": m.MTI, "code70": m.S(70), "response_code": code})
	return base(m, code)
}

func (s *Server) remember(key string, resp *iso8583.Message) {
	b, err := resp.Pack()
	if err != nil {
		return
	}
	s.dedup[key] = b
	s.dedupQ = append(s.dedupQ, key)
	if len(s.dedupQ) > maxDedup {
		delete(s.dedup, s.dedupQ[0])
		s.dedupQ = s.dedupQ[1:]
	}
}

func (s *Server) cached(keys ...string) *iso8583.Message {
	for _, k := range keys {
		if b, ok := s.dedup[k]; ok {
			if r, err := iso8583.Unpack(b); err == nil {
				return r
			}
		}
	}
	return nil
}

func (s *Server) authorization(m *iso8583.Message) *iso8583.Message {
	start := time.Now()
	pan := m.S(2)
	bin, last4 := binLast4(pan)
	exp := m.S(14)
	amount, aerr := strconv.ParseInt(m.S(4), 10, 64)
	if len(pan) < 12 || len(exp) != 4 || aerr != nil || m.S(11) == "" || m.S(41) == "" {
		s.log.Event("iso_request", map[string]any{"mti": m.MTI, "stan": m.S(11), "response_code": "30", "reason": "format_error"})
		return base(m, "30")
	}
	month, _ := strconv.Atoi(exp[2:])
	year, _ := strconv.Atoi(exp[:2])
	year += 2000
	threeDS := keyVal(m.S(48), "3DS") == "1"

	issID := resolveLocked(s, pan)
	s.mu.Lock()
	prof := s.profiles[issID]
	k1, k2 := dedupKey("auth", m), "rrn|"+m.S(37)+"|"+m.S(41)
	if r := s.cached(k1, k2); r != nil {
		s.mu.Unlock()
		s.log.Event("iso_request", map[string]any{"mti": m.MTI, "stan": m.S(11), "rrn": m.S(37), "issuer": issID, "bin": bin, "last4": last4,
			"response_code": r.S(39), "duplicate": true, "latency_ms": time.Since(start).Milliseconds()})
		return r
	}
	s.mu.Unlock()

	if prof.Down {
		s.log.Event("iso_request", map[string]any{"mti": m.MTI, "stan": m.S(11), "issuer": issID, "bin": bin, "last4": last4,
			"response_code": "91", "reason": "issuer_down"})
		return base(m, "91")
	}
	lat := s.sample(prof)
	if lat > 0 {
		s.sleep(lat)
	}

	var resp *iso8583.Message
	dropped := false
	switch {
	case prof.ErrorRate > 0 && s.rnd() < prof.ErrorRate:
		resp = base(m, "96")
	default:
		s.mu.Lock()
		d := s.decide(pan, month, year, amount, threeDS)
		s.recordAuth(m, pan, amount, d)
		resp = base(m, d.code)
		if d.code == cards.Approved {
			resp.Set(38, authDigits(m))
		}
		if d.hasBal {
			cur := m.S(49)
			if cur == "" {
				cur = "000"
			}
			resp.Set(54, fmt.Sprintf("0002%sC%012d", cur, max64(d.avail, 0)))
		}
		s.remember(k1, resp)
		s.remember(k2, resp)
		s.mu.Unlock()
		if prof.TimeoutRate > 0 && s.rnd() < prof.TimeoutRate {
			dropped = true
		}
	}
	s.log.Event("iso_request", map[string]any{"mti": m.MTI, "stan": m.S(11), "rrn": m.S(37), "issuer": issID, "bin": bin, "last4": last4,
		"amount": amount, "response_code": resp.S(39), "latency_ms": time.Since(start).Milliseconds(), "response_dropped": dropped})
	if dropped {
		return nil // procesado pero sin respuesta: el adquirente vera un timeout y emitira 0400
	}
	return resp
}

func max64(a, b int64) int64 {
	if a > b {
		return a
	}
	return b
}

func resolveLocked(s *Server, pan string) string { return resolve(s.idx, pan) }

func (s *Server) recordAuth(m *iso8583.Message, pan string, amount int64, d decision) {
	key := "auth|" + m.S(11) + "|" + m.S(7) + "|" + m.S(41)
	s.auths[key] = &authRec{pan: pan, amount: amount, code: d.code, debited: d.debited}
	s.authQ = append(s.authQ, key)
	if len(s.authQ) > maxAuths {
		delete(s.auths, s.authQ[0])
		s.authQ = s.authQ[1:]
	}
}

func (s *Server) reversal(m *iso8583.Message) *iso8583.Message {
	o := m.S(90)
	if len(o) != 42 {
		s.log.Event("iso_request", map[string]any{"mti": m.MTI, "stan": m.S(11), "response_code": "30", "reason": "format_error"})
		return base(m, "30")
	}
	origKey := "auth|" + o[4:10] + "|" + o[10:20] + "|" + m.S(41)
	s.mu.Lock()
	k := dedupKey("rev", m)
	if r := s.cached(k); r != nil {
		s.mu.Unlock()
		s.log.Event("reversal", map[string]any{"mti": m.MTI, "stan": m.S(11), "orig_stan": o[4:10], "response_code": r.S(39), "duplicate": true})
		return r
	}
	status := "unknown_original"
	if a, ok := s.auths[origKey]; ok {
		if a.reversed {
			status = "already_reversed"
		} else {
			if a.debited {
				status = "credited"
			} else {
				status = "no_funds_held"
			}
			s.credit(a)
			a.reversed = true
		}
	}
	resp := base(m, "00")
	s.remember(k, resp)
	s.mu.Unlock()
	s.log.Event("reversal", map[string]any{"mti": m.MTI, "stan": m.S(11), "orig_stan": o[4:10], "orig_mti": o[:4], "rrn": m.S(37),
		"status": status, "response_code": "00"})
	return resp
}

func keyVal(s, k string) string {
	for len(s) > 0 {
		part := s
		rest := ""
		for i := 0; i < len(s); i++ {
			if s[i] == ';' {
				part, rest = s[:i], s[i+1:]
				break
			}
		}
		for i := 0; i < len(part); i++ {
			if part[i] == '=' {
				if part[:i] == k {
					return part[i+1:]
				}
				break
			}
		}
		s = rest
	}
	return ""
}

// ---------------------------------------------------------------- control HTTP

type cfgView struct {
	Down    bool               `json:"down"`
	Issuers map[string]Profile `json:"issuers"`
	Meta    []issuerMeta       `json:"issuer_table,omitempty"`
	Cards   []cardView         `json:"lab_card_state,omitempty"`
}

type issuerMeta struct {
	ID       string   `json:"id"`
	Name     string   `json:"name"`
	Country  string   `json:"country"`
	Brand    string   `json:"brand"`
	Product  string   `json:"product"`
	Prefixes []string `json:"bin_prefixes"`
}

type cardView struct {
	Card      string `json:"card"` // BIN6...last4
	Balance   int64  `json:"balance"`
	DayAmount int64  `json:"day_amount"`
	DayCount  int    `json:"day_count"`
}

type patchProfile struct {
	P50MS       *int     `json:"latency_p50_ms"`
	P95MS       *int     `json:"latency_p95_ms"`
	ErrorRate   *float64 `json:"error_rate"`
	TimeoutRate *float64 `json:"timeout_rate"`
	Down        *bool    `json:"down"`
}

type patchBody struct {
	Down       *bool                   `json:"down"`
	Issuers    map[string]patchProfile `json:"issuers"`
	ResetState bool                    `json:"reset_state"`
}

func (s *Server) view() cfgView {
	v := cfgView{Down: s.down, Issuers: map[string]Profile{}}
	for k, p := range s.profiles {
		v.Issuers[k] = p
	}
	for _, d := range s.defs {
		v.Meta = append(v.Meta, issuerMeta{d.ID, d.Name, d.Country, d.Brand, d.Product, d.Prefixes})
	}
	for pan, st := range s.state {
		b, l := binLast4(pan)
		v.Cards = append(v.Cards, cardView{b + "..." + l, st.balance, st.dayAmount, st.dayCount})
	}
	return v
}

// ControlHandler devuelve GET/PATCH /issuer/config autenticado con el token de laboratorio.
func (s *Server) ControlHandler() http.Handler {
	mux := http.NewServeMux()
	h := func(w http.ResponseWriter, r *http.Request) {
		if !s.hasToken {
			writeJSON(w, 503, map[string]string{"error": "control_disabled"})
			return
		}
		const pfx = "Bearer "
		a := r.Header.Get("Authorization")
		given := sha256Sum([]byte(""))
		if len(a) > len(pfx) && a[:len(pfx)] == pfx {
			given = sha256Sum([]byte(a[len(pfx):]))
		}
		if subtle.ConstantTimeCompare(given[:], s.token[:]) != 1 {
			writeJSON(w, 401, map[string]string{"error": "unauthorized"})
			return
		}
		if r.Method == http.MethodGet {
			s.mu.Lock()
			v := s.view()
			s.mu.Unlock()
			writeJSON(w, 200, v)
			return
		}
		r.Body = http.MaxBytesReader(w, r.Body, 16<<10)
		var pb patchBody
		dec := json.NewDecoder(r.Body)
		dec.DisallowUnknownFields()
		if err := dec.Decode(&pb); err != nil {
			writeJSON(w, 400, map[string]string{"error": "invalid_json"})
			return
		}
		s.mu.Lock()
		defer s.mu.Unlock()
		next := map[string]Profile{}
		for k, p := range s.profiles {
			next[k] = p
		}
		for id, pp := range pb.Issuers {
			p, ok := next[id]
			if !ok {
				writeJSON(w, 400, map[string]string{"error": "unknown_issuer", "issuer": id})
				return
			}
			if pp.P50MS != nil {
				p.P50MS = *pp.P50MS
			}
			if pp.P95MS != nil {
				p.P95MS = *pp.P95MS
			}
			if pp.ErrorRate != nil {
				p.ErrorRate = *pp.ErrorRate
			}
			if pp.TimeoutRate != nil {
				p.TimeoutRate = *pp.TimeoutRate
			}
			if pp.Down != nil {
				p.Down = *pp.Down
			}
			if err := validProfile(p); err != nil {
				writeJSON(w, 400, map[string]string{"error": "invalid_value", "issuer": id, "detail": err.Error()})
				return
			}
			next[id] = p
		}
		s.profiles = next
		closeAll := false
		if pb.Down != nil {
			s.down = *pb.Down
			closeAll = s.down
		}
		if closeAll {
			defer s.closeAll()
		}
		if pb.ResetState {
			s.state = map[string]*cardState{}
			s.auths = map[string]*authRec{}
			s.authQ = nil
			s.dedup = map[string][]byte{}
			s.dedupQ = nil
		}
		s.log.Event("config_changed", map[string]any{"down": s.down, "reset_state": pb.ResetState, "issuers_changed": len(pb.Issuers)})
		writeJSON(w, 200, s.view())
	}
	mux.HandleFunc("GET /issuer/config", h)
	mux.HandleFunc("PATCH /issuer/config", h)
	return mux
}

func validProfile(p Profile) error {
	switch {
	case p.P50MS < 0 || p.P50MS > 30000 || p.P95MS < 0 || p.P95MS > 60000:
		return errors.New("latencia fuera de rango (p50 0..30000, p95 0..60000)")
	case p.P95MS != 0 && p.P95MS < p.P50MS:
		return errors.New("p95 debe ser >= p50")
	case p.ErrorRate < 0 || p.ErrorRate > 1 || p.TimeoutRate < 0 || p.TimeoutRate > 1:
		return errors.New("tasas deben estar en 0..1")
	}
	return nil
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

// Conns devuelve el numero de conexiones ISO abiertas (tests).
func (s *Server) Conns() int64 { return s.conns.Load() }

// SetDown cambia el estado caido (tests y control).
func (s *Server) SetDown(v bool) {
	s.mu.Lock()
	s.down = v
	s.mu.Unlock()
	if v {
		s.closeAll()
	}
}

func (s *Server) closeAll() {
	s.openMu.Lock()
	defer s.openMu.Unlock()
	for c := range s.open {
		_ = c.Close()
	}
}

// IDs devuelve los IDs de emisor.
func IDs() []string {
	var ids []string
	for _, d := range defaultIssuers() {
		ids = append(ids, d.ID)
	}
	return ids
}

// Profile devuelve el perfil vigente de un emisor.
func (s *Server) Profile(id string) Profile { s.mu.Lock(); defer s.mu.Unlock(); return s.profiles[id] }

// SetProfile reemplaza el perfil de un emisor (arranque/tests).
func (s *Server) SetProfile(id string, p Profile) { s.mu.Lock(); s.profiles[id] = p; s.mu.Unlock() }

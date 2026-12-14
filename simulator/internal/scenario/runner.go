package scenario

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"math/big"
	mrand "math/rand/v2"
	"net/http"
	"net/http/cookiejar"
	"net/url"
	"os"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"

	"paylab/simulator/internal/cards"
	"paylab/simulator/internal/driver"
	"paylab/simulator/internal/driver/generic"
	"paylab/simulator/internal/logx"
	"paylab/simulator/internal/merchant"
)

// EventSource devuelve los webhooks recibidos de un comercio (nil = no verificable).
type EventSource func(ctx context.Context, merchantID string) ([]merchant.Event, error)

// Runner ejecuta escenarios contra el nucleo del laboratorio.
type Runner struct {
	CoreURL         string
	Merchants       map[string]*merchant.Merchant
	Events          EventSource
	Log             *logx.Logger
	RewriteCheckout bool // reescribe esquema+host de checkout_url al de CoreURL (red interna del lab)
	HTTP            *http.Transport
	Getenv          func(string) string // credenciales de los perfiles no genericos (por defecto os.Getenv)
}

// Summary es el resumen JSON de una ejecucion.
type Summary struct {
	Scenario    string         `json:"scenario"`
	Profile     string         `json:"profile"`
	Type        string         `json:"type"`
	Merchant    string         `json:"merchant"`
	Requested   int            `json:"requested"`
	Completed   int            `json:"completed"`
	ByStatus    map[string]int `json:"by_status"`
	Errors      int            `json:"errors"`
	ErrorSample []string       `json:"error_samples,omitempty"`
	RateLimited int            `json:"rate_limited"`
	Mismatches  int            `json:"expectation_mismatches"`
	ThreeDS     struct {
		Expected int `json:"expected"`
		Seen     int `json:"seen"`
	} `json:"three_ds"`
	LatencyMS struct {
		P50 int64 `json:"p50"`
		P95 int64 `json:"p95"`
		Max int64 `json:"max"`
	} `json:"latency_ms"`
	Webhooks struct {
		Checked  bool `json:"checked"`
		Expected int  `json:"expected"`
		Received int  `json:"received"`
		Missing  int  `json:"missing"`
	} `json:"webhooks"`
	DurationMS int64   `json:"duration_ms"`
	Throughput float64 `json:"payments_per_sec"`
	// Ritmo pedido frente al logrado: si el sistema (o el generador) no aguanta, se ve aqui y no se oculta.
	Load struct {
		Arrival     string  `json:"arrival"`
		TargetTPM   float64 `json:"target_tpm"`
		AchievedTPM float64 `json:"achieved_tpm"` // transacciones despachadas por minuto durante la fase de envio
		MaxLagMS    int64   `json:"max_schedule_lag_ms"`
		Saturated   bool    `json:"saturated"` // el generador no pudo cumplir el ritmo (lag > 1 s o logrado < 90% del objetivo)
		Concurrency int     `json:"concurrency"`
	} `json:"load"`
}

type result struct {
	session  string
	status   string
	ms       int64
	err      string
	limited  bool
	tdsSeen  bool
	tdsWant  bool
	mismatch bool
	last4    string
}

// Run ejecuta el escenario y devuelve el resumen.
func (r *Runner) Run(ctx context.Context, sc *Scenario) (*Summary, error) {
	mid := merchant.NormalizeID(sc.Merchant)
	drv, dm, err := r.resolve(sc.Profile, mid, sc.Merchant)
	if err != nil {
		return nil, err
	}
	if r.CoreURL == "" {
		return nil, errors.New("CORE_URL vacio")
	}
	tr := r.HTTP
	if tr == nil {
		tr = &http.Transport{MaxIdleConnsPerHost: sc.Concurrency + 2, IdleConnTimeout: 30 * time.Second}
		defer tr.CloseIdleConnections()
	}
	runID := randHex(4)
	st := &state{r: r, sc: sc, drv: drv, dm: dm, tr: tr, runID: runID}
	st.pool = ipPool(sc.ClientIPs)
	st.api = &http.Client{Transport: tr, Timeout: 20 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	if r.Log != nil {
		r.Log.Event("scenario_start", map[string]any{"scenario": sc.Name, "type": sc.Type, "merchant_id": "mer_" + mid, "payments": sc.Payments, "concurrency": sc.Concurrency, "run_id": runID})
	}

	start := time.Now()
	jobs := make(chan int)
	var wg sync.WaitGroup
	for w := 0; w < sc.Concurrency; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := range jobs {
				st.one(ctx, i)
			}
		}()
	}
	// Programacion de llegadas con tiempos absolutos: no acumula deriva y mide el retraso real.
	var maxLag time.Duration
	next := start
	dispatched := 0
loop:
	for i := 0; i < sc.Payments; i++ {
		if sc.RatePerSec > 0 {
			iv := 1 / sc.RatePerSec // segundos
			if sc.Arrival == ArrivalPoisson {
				iv = mrand.ExpFloat64() * iv // intervalos exponenciales: rafagas como el trafico real
			}
			next = next.Add(time.Duration(iv * float64(time.Second)))
			if wait := time.Until(next); wait > 0 {
				tm := time.NewTimer(wait)
				select {
				case <-tm.C:
				case <-ctx.Done():
					tm.Stop()
					break loop
				}
			}
		}
		select {
		case jobs <- i:
			dispatched++
			if lag := time.Since(next); lag > maxLag {
				maxLag = lag
			}
		case <-ctx.Done():
			break loop
		}
	}
	sendDur := time.Since(start)
	close(jobs)
	wg.Wait()
	results := st.collect()

	sum := summarize(sc, mid, results)
	sum.Profile = sc.Profile
	sum.Requested = sc.Payments
	sum.Load.Arrival = sc.Arrival
	sum.Load.Concurrency = sc.Concurrency
	sum.Load.MaxLagMS = maxLag.Milliseconds()
	if sc.RatePerSec > 0 {
		sum.Load.TargetTPM = sc.RatePerSec * 60
		if sendDur > 0 {
			sum.Load.AchievedTPM = float64(dispatched) / sendDur.Seconds() * 60
		}
		sum.Load.Saturated = maxLag > time.Second || sum.Load.AchievedTPM < 0.9*sum.Load.TargetTPM
	}
	r.checkWebhooks(ctx, sc, mid, results, sum)
	sum.DurationMS = time.Since(start).Milliseconds()
	if sum.DurationMS > 0 {
		sum.Throughput = float64(sum.Completed) * 1000 / float64(sum.DurationMS)
	}
	if r.Log != nil {
		r.Log.Event("scenario_done", map[string]any{"scenario": sc.Name, "run_id": runID, "completed": sum.Completed, "errors": sum.Errors, "by_status": sum.ByStatus, "duration_ms": sum.DurationMS})
	}
	return sum, ctx.Err()
}

type state struct {
	r     *Runner
	sc    *Scenario
	drv   driver.Driver
	dm    *driver.Merchant
	tr    *http.Transport
	api   *http.Client
	runID string
	pool  []string // pool de IPs de cliente (client_ips > 0)
	mu    sync.Mutex
	done  []result
}

func (s *state) collect() []result {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.done
}

func (s *state) one(ctx context.Context, idx int) {
	res := s.pay(ctx, idx)
	s.mu.Lock()
	s.done = append(s.done, res)
	s.mu.Unlock()
	if s.r.Log != nil {
		f := map[string]any{"run_id": s.runID, "session_id": res.session, "status": res.status, "latency_ms": res.ms, "last4": res.last4}
		if res.err != "" {
			f["error"] = res.err
		}
		s.r.Log.Event("payment_result", f)
	}
}

func (s *state) pay(ctx context.Context, idx int) (res result) {
	begin := time.Now()
	defer func() { res.ms = time.Since(begin).Milliseconds() }()
	card := s.pickCard()
	res.tdsWant = card.ThreeDS
	if len(card.PAN) >= 4 {
		res.last4 = card.PAN[len(card.PAN)-4:]
	}
	amount := s.sc.Amount.Min
	if span := s.sc.Amount.Max - s.sc.Amount.Min; span > 0 {
		amount += mrand.Int64N(span + 1)
	}

	env := driver.Env{HTTP: s.api, CoreURL: s.r.CoreURL}
	ip := s.clientIP()
	cr, code, err := s.drv.Create(ctx, env, s.dm, driver.Order{
		Index: idx, RunID: s.runID, Reference: fmt.Sprintf("SIM-%s-%d", s.runID, idx), Amount: amount, Currency: s.sc.Currency,
		ReturnURL: s.dm.ReturnURL, IdemKey: fmt.Sprintf("sim-%s-%d", s.runID, idx), ClientIP: ip})
	if err != nil {
		res.err = err.Error()
		res.limited = code == 429
		return
	}
	res.session = cr.Ref

	jar, _ := cookiejar.New(nil)
	br := &http.Client{Transport: s.tr, Jar: jar, Timeout: 20 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	sess, err := s.enter(ctx, br, cr, ip)
	var loc string
	if err == nil {
		var seen bool
		seen, loc, code, err = s.browse(ctx, br, sess, card, ip)
		res.tdsSeen = seen
	}
	if err != nil {
		res.err = err.Error()
		res.limited = code == 429
		// aun asi consultamos el estado real
	}
	if ferr := s.drv.Finish(ctx, env, s.dm, cr, loc); ferr != nil && res.err == "" {
		res.err = ferr.Error()
	}
	status, err := s.finalStatus(ctx, env, cr)
	if err != nil && res.err == "" {
		res.err = err.Error()
	}
	res.status = status
	if card.Expect != "" && !strings.EqualFold(card.Expect, status) {
		res.mismatch = true
	}
	return
}

func (s *state) pickCard() Card {
	if s.sc.Type == TypeCardTesting {
		return s.randomCard()
	}
	total := 0.0
	for _, c := range s.sc.Cards {
		total += c.Weight
	}
	x := mrand.Float64() * total
	for _, c := range s.sc.Cards {
		if x < c.Weight {
			return c
		}
		x -= c.Weight
	}
	return s.sc.Cards[len(s.sc.Cards)-1]
}

// randomCard genera un PAN falso distinto en cada intento (patron card testing).
func (s *state) randomCard() Card {
	bin := s.sc.CardTesting.BIN
	b := []byte(bin)
	for len(b) < 15 {
		b = append(b, byte('0'+mrand.IntN(10)))
	}
	d := cards.LuhnCheckDigit(string(b))
	if mrand.Float64() >= s.sc.CardTesting.ValidRatio {
		d = byte('0' + (int(d-'0')+1+mrand.IntN(9))%10)
	}
	pan := string(b) + string(d)
	return Card{PAN: pan, Exp: fmt.Sprintf("%02d/%02d", 1+mrand.IntN(12), 29+mrand.IntN(4)),
		CVV: fmt.Sprintf("%03d", mrand.IntN(1000)), Name: "Lab Tester"}
}

// session es la pagina de pago alojada del nucleo a la que se entra (la misma para todos los perfiles).
type session struct {
	ID          string // id de sesion del nucleo (ses_...), sacado de /checkout/<id>
	CheckoutURL string
}

var pending = driver.Pending

func (s *state) finalStatus(ctx context.Context, env driver.Env, cr *driver.Created) (string, error) {
	deadline := time.Now().Add(5 * time.Second)
	last := ""
	for {
		st, err := s.drv.Status(ctx, env, s.dm, cr)
		if err != nil {
			return last, err
		}
		last = st
		if !pending(last) || time.Now().After(deadline) {
			return last, nil
		}
		select {
		case <-time.After(200 * time.Millisecond):
		case <-ctx.Done():
			return last, ctx.Err()
		}
	}
}

// enter lleva al "navegador" a la pagina de pago del nucleo: sigue la entrada del proveedor (GET o POST con
// formulario, p. ej. Transbank) y las redirecciones hasta /checkout/<id>.
func (s *state) enter(ctx context.Context, cl *http.Client, cr *driver.Created, ip string) (*session, error) {
	method := strings.ToUpper(cr.Entry.Method)
	if method == "" {
		method = "GET"
	}
	u, err := url.Parse(cr.Entry.URL)
	if err != nil || cr.Entry.URL == "" {
		return nil, fmt.Errorf("entrada invalida: %q", cr.Entry.URL)
	}
	s.rewrite(u)
	form := cr.Entry.Form
	for hops := 0; hops < 6; hops++ {
		if strings.HasPrefix(u.Path, "/checkout/") && method == "GET" {
			return &session{ID: pathID(u.Path), CheckoutURL: u.String()}, nil
		}
		pg, err := s.fetch(ctx, cl, ip, method, u, form)
		if err != nil {
			return nil, fmt.Errorf("entrada: %w", err)
		}
		if pg.status < 300 || pg.status >= 400 || pg.loc == "" {
			return nil, fmt.Errorf("entrada: http %d en %s sin redireccion a la pagina de pago", pg.status, u.Path)
		}
		next, perr := u.Parse(pg.loc)
		if perr != nil {
			return nil, errors.New("entrada: redireccion invalida")
		}
		s.rewrite(next)
		u, method, form = next, "GET", nil
	}
	return nil, errors.New("entrada: demasiadas redirecciones")
}

// rewrite apunta esquema+host de las URLs publicas (localhost:8080) al nucleo por la red interna.
func (s *state) rewrite(u *url.URL) {
	if !s.r.RewriteCheckout {
		return
	}
	if core, err := url.Parse(s.r.CoreURL); err == nil {
		u.Scheme, u.Host = core.Scheme, core.Host
	}
}

func pathID(p string) string {
	p = strings.TrimPrefix(p, "/checkout/")
	if i := strings.IndexByte(p, '/'); i >= 0 {
		p = p[:i]
	}
	return p
}

// resolve elige el driver y el comercio virtual. El generico usa los comercios MERCHANT_n_* del Runner.
func (r *Runner) resolve(profile, mid, raw string) (driver.Driver, *driver.Merchant, error) {
	if profile == "" || profile == "generic" {
		m, ok := r.Merchants[mid]
		if !ok || m.Key == "" {
			return nil, nil, fmt.Errorf("comercio %q no configurado (MERCHANT_%s_KEY)", raw, mid)
		}
		return generic.New(), &driver.Merchant{ID: mid, Profile: "generic", ReturnURL: m.ReturnURL,
			Cred: map[string]string{"key": m.Key, "whsec": m.WhSec}}, nil
	}
	drv, ok := driver.Get(profile)
	if !ok {
		return nil, nil, fmt.Errorf("perfil %q sin driver (disponibles: %v)", profile, driver.Profiles())
	}
	getenv := r.Getenv
	if getenv == nil {
		getenv = os.Getenv
	}
	dm, ok := drv.Merchants(getenv)[mid]
	if !ok {
		return nil, nil, fmt.Errorf("comercio %q del perfil %s no configurado en el entorno", raw, profile)
	}
	return drv, dm, nil
}

// ---- navegador simulado ----

type page struct {
	status int
	loc    string
	body   string
	url    *url.URL
}

func (s *state) fetch(ctx context.Context, cl *http.Client, ip, method string, u *url.URL, form url.Values) (*page, error) {
	var rd io.Reader
	if form != nil {
		rd = strings.NewReader(form.Encode())
	}
	req, _ := http.NewRequestWithContext(ctx, method, u.String(), rd)
	if form != nil {
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	}
	req.Header.Set("User-Agent", "paylab-merchantsim/1.0")
	if ip != "" {
		req.Header.Set("X-Real-IP", ip) // solo llamadas del cliente (navegador), nunca las del comercio
	}
	resp, err := cl.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 2<<20))
	return &page{status: resp.StatusCode, loc: resp.Header.Get("Location"), body: string(b), url: u}, nil
}

// browse recorre checkout -> pay -> (3DS) -> redireccion final. Devuelve si hubo desafio 3DS.
func (s *state) browse(ctx context.Context, cl *http.Client, sess *session, card Card, ip string) (bool, string, int, error) {
	cu, err := url.Parse(sess.CheckoutURL)
	if err != nil {
		return false, "", 0, fmt.Errorf("checkout_url invalida: %w", err)
	}
	s.rewrite(cu)
	pg, err := s.fetch(ctx, cl, ip, "GET", cu, nil)
	if err != nil {
		return false, "", 0, fmt.Errorf("checkout_get: %w", err)
	}
	if pg.status != 200 {
		return false, "", pg.status, fmt.Errorf("checkout_get: http %d", pg.status)
	}
	form, action := parseForm(pg.body, pg.url, "/checkout/"+sess.ID+"/pay")
	if form.Get("_csrf") == "" {
		return false, "", 0, errors.New("checkout_get: no se encontro _csrf")
	}
	form.Set("pan", card.PAN)
	form.Set("exp", card.Exp)
	form.Set("cvv", card.CVV)
	form.Set("name", card.Name)

	seen := false
	pg, err = s.fetch(ctx, cl, ip, "POST", action, form)
	for hops := 0; hops < 8; hops++ {
		if err != nil {
			return seen, "", 0, fmt.Errorf("checkout_post: %w", err)
		}
		switch {
		case pg.status >= 300 && pg.status < 400:
			next, perr := pg.url.Parse(pg.loc)
			if perr != nil || pg.loc == "" {
				return seen, "", 0, errors.New("redireccion invalida")
			}
			if next.Host != cu.Host || !strings.HasPrefix(next.Path, "/checkout/") {
				return seen, next.String(), 0, nil // return_url del comercio: fin del recorrido
			}
			pg, err = s.fetch(ctx, cl, ip, "GET", next, nil)
		case pg.status == 200:
			if !strings.Contains(pg.body, `name="otp"`) && !strings.Contains(pg.body, `name='otp'`) {
				return seen, "", 0, nil // pagina final (p. ej. rechazo mostrado en linea)
			}
			seen = true
			f, act := parseForm(pg.body, pg.url, "/checkout/"+sess.ID+"/3ds")
			f.Set("otp", s.sc.ThreeDSOTP)
			pg, err = s.fetch(ctx, cl, ip, "POST", act, f)
		default:
			return seen, "", pg.status, fmt.Errorf("checkout: http %d en %s", pg.status, pg.url.Path)
		}
	}
	return seen, "", 0, errors.New("demasiadas redirecciones")
}

var (
	inputRe  = regexp.MustCompile(`(?is)<input\b[^>]*>`)
	attrRe   = regexp.MustCompile(`(?is)([a-zA-Z_:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')`)
	formRe   = regexp.MustCompile(`(?is)<form\b[^>]*>`)
	unescape = strings.NewReplacer("&amp;", "&", "&quot;", `"`, "&#39;", "'", "&lt;", "<", "&gt;", ">")
)

func attrs(tag string) map[string]string {
	m := map[string]string{}
	for _, a := range attrRe.FindAllStringSubmatch(tag, -1) {
		v := a[2]
		if v == "" {
			v = a[3]
		}
		m[strings.ToLower(a[1])] = unescape.Replace(v)
	}
	return m
}

// parseForm extrae los inputs hidden (incluido _csrf) y la accion del primer formulario.
func parseForm(html string, base *url.URL, defPath string) (url.Values, *url.URL) {
	vals := url.Values{}
	for _, tag := range inputRe.FindAllString(html, -1) {
		a := attrs(tag)
		if strings.EqualFold(a["type"], "hidden") && a["name"] != "" {
			vals.Set(a["name"], a["value"])
		}
	}
	action := &url.URL{Scheme: base.Scheme, Host: base.Host, Path: defPath}
	if f := formRe.FindString(html); f != "" {
		if act := attrs(f)["action"]; act != "" {
			if u, err := base.Parse(act); err == nil && u.Host == base.Host {
				action = u
			}
		}
	}
	return vals, action
}

// ---- resumen ----

func summarize(sc *Scenario, mid string, rs []result) *Summary {
	s := &Summary{Scenario: sc.Name, Type: sc.Type, Merchant: mid, ByStatus: map[string]int{}}
	var lat []int64
	for _, r := range rs {
		if r.session != "" {
			s.Completed++
		}
		if r.status != "" {
			s.ByStatus[r.status]++
		}
		if r.err != "" {
			s.Errors++
			if len(s.ErrorSample) < 5 {
				s.ErrorSample = append(s.ErrorSample, r.err)
			}
		}
		if r.limited {
			s.RateLimited++
		}
		if r.mismatch {
			s.Mismatches++
		}
		if r.tdsWant {
			s.ThreeDS.Expected++
			if !r.tdsSeen {
				s.Mismatches++
			}
		}
		if r.tdsSeen {
			s.ThreeDS.Seen++
		}
		lat = append(lat, r.ms)
	}
	sort.Slice(lat, func(i, j int) bool { return lat[i] < lat[j] })
	s.LatencyMS.P50, s.LatencyMS.P95 = Percentile(lat, 50), Percentile(lat, 95)
	if n := len(lat); n > 0 {
		s.LatencyMS.Max = lat[n-1]
	}
	return s
}

// Percentile (nearest-rank) sobre un slice ordenado.
func Percentile(sorted []int64, p float64) int64 {
	if len(sorted) == 0 {
		return 0
	}
	rank := int(p/100*float64(len(sorted)) + 0.999999)
	if rank < 1 {
		rank = 1
	}
	if rank > len(sorted) {
		rank = len(sorted)
	}
	return sorted[rank-1]
}

// checkWebhooks espera (hasta webhook_wait_seconds) un webhook por cada pago en estado final APPROVED/DECLINED.
func (r *Runner) checkWebhooks(ctx context.Context, sc *Scenario, mid string, rs []result, sum *Summary) {
	if r.Events == nil || !*sc.ExpectWebhooks {
		return
	}
	want := map[string]bool{}
	for _, x := range rs {
		if x.session != "" && (x.status == "APPROVED" || x.status == "DECLINED") {
			want[x.session] = true
		}
	}
	deadline := time.Now().Add(time.Duration(sc.WebhookWaitSeconds) * time.Second)
	for {
		evs, err := r.Events(ctx, eventKey(sc.Profile, mid))
		if err != nil {
			return // sin receptor accesible: Checked=false
		}
		got := map[string]bool{}
		for _, e := range evs {
			if want[e.SessionID] {
				got[e.SessionID] = true
			}
		}
		sum.Webhooks.Checked = true
		sum.Webhooks.Expected = len(want)
		sum.Webhooks.Received = len(got)
		sum.Webhooks.Missing = len(want) - len(got)
		if len(got) >= len(want) || time.Now().After(deadline) || ctx.Err() != nil {
			return
		}
		select {
		case <-time.After(500 * time.Millisecond):
		case <-ctx.Done():
			return
		}
	}
}

// eventKey identifica el origen de eventos: el generico por id ("1"), el resto como "perfil/id".
func eventKey(profile, mid string) string {
	if profile == "" || profile == "generic" {
		return mid
	}
	return profile + "/" + mid
}

func randHex(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		x, _ := rand.Int(rand.Reader, big.NewInt(1<<62))
		return fmt.Sprintf("%x", x)
	}
	return hex.EncodeToString(b)
}

// Rangos de documentacion RFC 5737 para IPs de cliente simuladas.
var docNets = []string{"198.51.100.", "203.0.113."}

func randomIP() string {
	return fmt.Sprintf("%s%d", docNets[mrand.IntN(len(docNets))], 1+mrand.IntN(254))
}

// ipPool devuelve n IPs distintas (n<=0 => nil: una IP por pago).
func ipPool(n int) []string {
	if n <= 0 {
		return nil
	}
	all := make([]string, 0, 508)
	for _, p := range docNets {
		for i := 1; i <= 254; i++ {
			all = append(all, fmt.Sprintf("%s%d", p, i))
		}
	}
	mrand.Shuffle(len(all), func(i, j int) { all[i], all[j] = all[j], all[i] })
	if n > len(all) {
		n = len(all)
	}
	return all[:n]
}

// clientIP elige la IP de cliente de un pago: fija en card_testing, del pool o aleatoria.
func (s *state) clientIP() string {
	switch {
	case s.sc.Type == TypeCardTesting:
		return s.sc.SourceIP
	case len(s.pool) > 0:
		return s.pool[mrand.IntN(len(s.pool))]
	}
	return randomIP()
}

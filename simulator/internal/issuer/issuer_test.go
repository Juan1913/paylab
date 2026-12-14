package issuer

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"paylab/simulator/internal/cards"
	"paylab/simulator/internal/iso8583"
	"paylab/simulator/internal/logx"
)

var fixedNow = time.Date(2026, 12, 14, 10, 0, 0, 0, time.UTC)

type syncBuf struct {
	mu sync.Mutex
	b  bytes.Buffer
}

func (s *syncBuf) Write(p []byte) (int, error) { s.mu.Lock(); defer s.mu.Unlock(); return s.b.Write(p) }
func (s *syncBuf) String() string              { s.mu.Lock(); defer s.mu.Unlock(); return s.b.String() }

func start(t *testing.T, cfg Config) (*Server, string, *syncBuf) {
	t.Helper()
	logs := &syncBuf{}
	cfg.Now = func() time.Time { return fixedNow }
	s := New(cfg, logx.NewWriter("issuer", logs))
	s.sleep = func(time.Duration) {}
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { _ = s.Serve(ctx, l); close(done) }()
	t.Cleanup(func() { cancel(); <-done })
	return s, l.Addr().String(), logs
}

type cl struct {
	t *testing.T
	c net.Conn
}

func dial(t *testing.T, addr string, signon bool) *cl {
	t.Helper()
	c, err := net.Dial("tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	x := &cl{t, c}
	if signon {
		r := x.rt(iso8583.New("0800").Set(7, "1214100000").Set(11, "000001").Set(70, "001"))
		if r.S(39) != "00" || r.MTI != "0810" {
			t.Fatalf("sign-on %+v", r)
		}
	}
	return x
}

func (x *cl) send(m *iso8583.Message) {
	b, err := m.Pack()
	if err != nil {
		x.t.Fatal(err)
	}
	if err := iso8583.WriteFrame(x.c, b); err != nil {
		x.t.Fatal(err)
	}
}

func (x *cl) recv(d time.Duration) (*iso8583.Message, error) {
	_ = x.c.SetReadDeadline(time.Now().Add(d))
	raw, err := iso8583.ReadFrame(x.c)
	if err != nil {
		return nil, err
	}
	return iso8583.Unpack(raw)
}

func (x *cl) rt(m *iso8583.Message) *iso8583.Message {
	x.send(m)
	r, err := x.recv(2 * time.Second)
	if err != nil {
		x.t.Fatalf("sin respuesta a %s: %v", m.MTI, err)
	}
	return r
}

var stanN int
var stanMu sync.Mutex

func authMsg(mti, pan string, amount int64, tds bool) *iso8583.Message {
	stanMu.Lock()
	stanN++
	n := stanN
	stanMu.Unlock()
	f48 := "3DS=0"
	if tds {
		f48 = "3DS=1"
	}
	return iso8583.New(mti).Set(2, pan).Set(3, "000000").Set(4, fmt.Sprintf("%012d", amount)).Set(7, "1214100000").
		Set(11, fmt.Sprintf("%06d", n)).Set(12, "100000").Set(13, "1214").Set(14, "3012").Set(37, fmt.Sprintf("%012d", n)).
		Set(41, "TERM0001").Set(42, "mer_1").Set(48, f48).Set(49, "170")
}

func revMsg(orig *iso8583.Message, stan string) *iso8583.Message {
	f90 := orig.MTI + orig.S(11) + orig.S(7) + "00000400001" + "00000000000"
	return iso8583.New("0400").Set(2, orig.S(2)).Set(3, "000000").Set(4, orig.S(4)).Set(7, "1214100001").Set(11, stan).
		Set(37, orig.S(37)).Set(41, orig.S(41)).Set(49, "170").Set(90, f90)
}

func TestMatrizHistoricaPorISO(t *testing.T) {
	_, addr, logs := start(t, Config{})
	c := dial(t, addr, true)
	cases := []struct {
		pan  string
		tds  bool
		code string
	}{
		{cards.PANApprove, false, "00"}, {cards.PANDecline, false, "05"}, {cards.PANInsufficient, false, "51"},
		{cards.PANExpired, false, "54"}, {cards.PANIssuerDown, false, "91"}, {cards.PANThreeDS, false, "1A"},
		{cards.PANThreeDS, true, "00"}, {"4242424242424241", false, "14"},
		{"4005580000000040", false, "05"}, {"4110760000000065", false, "91"}, {"4110760000000008", false, "1A"},
		{"4110760000000008", true, "00"}, {"5186059559590568", false, "05"}, {"5555555555554444", false, "00"},
	}
	for _, k := range cases {
		r := c.rt(authMsg("0200", k.pan, 25000, k.tds))
		if r.S(39) != k.code || r.MTI != "0210" {
			t.Errorf("%s tds=%v: %s/%s, esperado %s", k.pan[:6]+"..."+k.pan[12:], k.tds, r.MTI, r.S(39), k.code)
		}
		if k.code == "00" && len(r.S(38)) != 6 {
			t.Errorf("sin auth id")
		}
	}
	for _, pan := range []string{cards.PANApprove, cards.PANDecline, cards.PANThreeDS} {
		if strings.Contains(logs.String(), pan) {
			t.Fatalf("PAN completo en logs")
		}
	}
	if strings.Contains(logs.String(), "3012") && strings.Contains(logs.String(), `"exp`) {
		t.Fatal("exp en logs")
	}
}

func TestSignOnObligatorioYEcho(t *testing.T) {
	_, addr, _ := start(t, Config{})
	c := dial(t, addr, false)
	if r := c.rt(authMsg("0100", cards.PANApprove, 100, false)); r.S(39) != "96" || r.MTI != "0110" {
		t.Fatalf("sin sign-on debe dar 96: %+v", r)
	}
	if r := c.rt(iso8583.New("0800").Set(7, "1214100000").Set(11, "000002").Set(70, "001")); r.S(39) != "00" {
		t.Fatal("sign-on")
	}
	if r := c.rt(iso8583.New("0800").Set(7, "1214100000").Set(11, "000003").Set(70, "301")); r.S(39) != "00" || r.S(70) != "301" {
		t.Fatal("echo")
	}
	if r := c.rt(iso8583.New("0800").Set(7, "1214100000").Set(11, "000004").Set(70, "999")); r.S(39) != "30" {
		t.Fatal("codigo de red invalido")
	}
	if r := c.rt(authMsg("0100", cards.PANApprove, 100, false)); r.S(39) != "00" || r.MTI != "0110" {
		t.Fatalf("0100: %+v", r)
	}
}

func TestTarjetasLaboratorio(t *testing.T) {
	_, addr, _ := start(t, Config{})
	c := dial(t, addr, true)
	for pan, code := range map[string]string{cards.PANPin: "55", cards.PANNotPermit: "57", cards.PANRestricted: "62",
		cards.PANLost: "41", cards.PANStolen: "43", cards.PANInvalidTx: "12", cards.PANInvalidAmt: "13",
		cards.PANTermNotOK: "58", cards.PANPinTries: "75"} {
		if r := c.rt(authMsg("0200", pan, 1000, false)); r.S(39) != code {
			t.Errorf("%s: %s != %s", pan, r.S(39), code)
		}
	}
	// 61 por monto, aprueba por debajo
	if r := c.rt(authMsg("0200", cards.PANOverTxn, 100001, false)); r.S(39) != "61" {
		t.Errorf("61: %s", r.S(39))
	}
	if r := c.rt(authMsg("0200", cards.PANOverTxn, 100000, false)); r.S(39) != "00" {
		t.Errorf("limite exacto debe aprobar: %s", r.S(39))
	}
	// 65: 3 aprobadas por dia, la 4a no
	for i := 0; i < 3; i++ {
		if r := c.rt(authMsg("0200", cards.PANCountLimit, 10, false)); r.S(39) != "00" {
			t.Fatalf("aprobacion %d: %s", i, r.S(39))
		}
	}
	if r := c.rt(authMsg("0200", cards.PANCountLimit, 10, false)); r.S(39) != "65" {
		t.Errorf("65: %s", r.S(39))
	}
	// debito: saldo 50000
	r := c.rt(authMsg("0200", cards.PANDebit, 30000, false))
	if r.S(39) != "00" || r.S(54) != "0002170C000000020000" {
		t.Errorf("debito 1: %s %s", r.S(39), r.S(54))
	}
	if r := c.rt(authMsg("0200", cards.PANDebit, 30000, false)); r.S(39) != "51" {
		t.Errorf("51 por saldo: %s", r.S(39))
	}
	// credito: limite diario 150000 -> 61; cupo 200000
	if r := c.rt(authMsg("0200", cards.PANCredit, 100000, false)); r.S(39) != "00" {
		t.Errorf("credito 1")
	}
	if r := c.rt(authMsg("0200", cards.PANCredit, 60000, false)); r.S(39) != "61" {
		t.Errorf("limite diario: %s", r.S(39))
	}
	// 3DS + saldo
	if r := c.rt(authMsg("0200", cards.PANThreeDSBal, 1000, false)); r.S(39) != "1A" {
		t.Errorf("1A: %s", r.S(39))
	}
	if r := c.rt(authMsg("0200", cards.PANThreeDSBal, 1000, true)); r.S(39) != "00" {
		t.Errorf("3ds ok")
	}
	// tarjeta de laboratorio vencida
	m := authMsg("0200", cards.PANDebit, 1, false).Set(14, "2601")
	if r := c.rt(m); r.S(39) != "54" {
		t.Errorf("54: %s", r.S(39))
	}
}

func TestDiaNuevoReiniciaLimites(t *testing.T) {
	s, addr, _ := start(t, Config{})
	c := dial(t, addr, true)
	for i := 0; i < 3; i++ {
		c.rt(authMsg("0200", cards.PANCountLimit, 10, false))
	}
	if r := c.rt(authMsg("0200", cards.PANCountLimit, 10, false)); r.S(39) != "65" {
		t.Fatal("65 esperado")
	}
	s.now = func() time.Time { return fixedNow.Add(24 * time.Hour) }
	if r := c.rt(authMsg("0200", cards.PANCountLimit, 10, false)); r.S(39) != "00" {
		t.Fatalf("al dia siguiente debe aprobar: %s", r.S(39))
	}
}

func TestReversoRestauraSaldoEIdempotente(t *testing.T) {
	_, addr, logs := start(t, Config{})
	c := dial(t, addr, true)
	a := authMsg("0200", cards.PANDebit, 40000, false)
	r := c.rt(a)
	if r.S(39) != "00" {
		t.Fatal(r.S(39))
	}
	// el saldo esta retenido: otra de 20000 -> 51
	if r2 := c.rt(authMsg("0200", cards.PANDebit, 20000, false)); r2.S(39) != "51" {
		t.Fatal("51 esperado")
	}
	rev := revMsg(a, "000777")
	for i := 0; i < 3; i++ { // retransmisiones: 0401 con el mismo STAN
		if i > 0 {
			rev.MTI = "0401"
		}
		rr := c.rt(rev)
		if rr.MTI != "0410" || rr.S(39) != "00" {
			t.Fatalf("reverso %d: %+v", i, rr)
		}
	}
	if r2 := c.rt(authMsg("0200", cards.PANDebit, 50000, false)); r2.S(39) != "00" {
		t.Fatalf("saldo completo restaurado una sola vez: %s", r2.S(39))
	}
	out := logs.String()
	if !strings.Contains(out, `"status":"credited"`) || !strings.Contains(out, `"duplicate":true`) {
		t.Fatalf("log de reverso/duplicado ausente:\n%s", out)
	}
	// reverso de algo desconocido: 00 (no hay nada que devolver)
	unk := revMsg(authMsg("0200", cards.PANDebit, 1, false), "000778")
	if rr := c.rt(unk); rr.S(39) != "00" || !strings.Contains(logs.String(), "unknown_original") {
		t.Fatal("reverso desconocido")
	}
	// 0420 recibe 0430
	adv := revMsg(a, "000779")
	adv.MTI = "0420"
	if rr := c.rt(adv); rr.MTI != "0430" || rr.S(39) != "00" {
		t.Fatalf("0420: %+v", rr)
	}
}

func TestDuplicadoSTANyRRN(t *testing.T) {
	_, addr, logs := start(t, Config{})
	c := dial(t, addr, true)
	a := authMsg("0200", cards.PANDebit, 30000, false)
	r1, r2 := c.rt(a), c.rt(a)
	if r1.S(39) != "00" || r2.S(39) != "00" || r1.S(38) != r2.S(38) {
		t.Fatal("el duplicado debe repetir la respuesta original")
	}
	// mismo RRN y terminal con otro STAN: tambien duplicado (no debita otra vez)
	b := authMsg("0200", cards.PANDebit, 30000, false).Set(37, a.S(37))
	if r3 := c.rt(b); r3.S(39) != "00" || r3.S(38) != r1.S(38) {
		t.Fatal("duplicado por RRN")
	}
	if n := strings.Count(logs.String(), `"duplicate":true`); n != 2 {
		t.Fatalf("duplicados registrados: %d", n)
	}
	if r4 := c.rt(authMsg("0200", cards.PANDebit, 30000, false)); r4.S(39) != "51" {
		t.Fatal("solo se debito una vez: la siguiente debe dar 51")
	}
}

func TestTimeoutProcesaPeroNoResponde(t *testing.T) {
	s, addr, _ := start(t, Config{})
	s.SetProfile(DefaultID, Profile{TimeoutRate: 1})
	s.SetProfile("pacifico", Profile{TimeoutRate: 1})
	c := dial(t, addr, true)
	a := authMsg("0200", cards.PANDebit, 40000, false)
	c.send(a)
	if _, err := c.recv(300 * time.Millisecond); err == nil {
		t.Fatal("no debia haber respuesta")
	}
	// se proceso: el saldo esta retenido
	s.SetProfile("pacifico", Profile{})
	if r := c.rt(authMsg("0200", cards.PANDebit, 20000, false)); r.S(39) != "51" {
		t.Fatalf("el emisor debio debitar aunque no respondio: %s", r.S(39))
	}
	if r := c.rt(revMsg(a, "000888")); r.S(39) != "00" {
		t.Fatal("reverso")
	}
	if r := c.rt(authMsg("0200", cards.PANDebit, 20000, false)); r.S(39) != "00" {
		t.Fatal("tras el reverso hay saldo")
	}
}

func TestEmisorCaidoPorEmisorYGlobal(t *testing.T) {
	s, addr, _ := start(t, Config{})
	s.SetProfile("andino", Profile{Down: true})
	c := dial(t, addr, true)
	if r := c.rt(authMsg("0200", cards.PANApprove, 100, false)); r.S(39) != "91" {
		t.Fatalf("emisor caido: %s", r.S(39))
	}
	if r := c.rt(authMsg("0200", cards.PANDebit, 100, false)); r.S(39) != "00" {
		t.Fatal("otros emisores siguen")
	}
	s.SetDown(true)
	c.send(authMsg("0200", cards.PANDebit, 100, false))
	if _, err := c.recv(500 * time.Millisecond); err == nil {
		t.Fatal("caido: la conexion debe cerrarse")
	}
	c2, err := net.Dial("tcp", addr)
	if err == nil {
		_ = c2.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
		if _, err := c2.Read(make([]byte, 1)); err == nil {
			t.Fatal("debe cerrar")
		}
		c2.Close()
	}
}

func TestErrorInyectado96(t *testing.T) {
	s, addr, _ := start(t, Config{})
	s.SetProfile(DefaultID, Profile{ErrorRate: 1})
	c := dial(t, addr, true)
	if r := c.rt(authMsg("0200", "6011111111111117", 1, false)); r.S(39) != "96" {
		t.Fatalf("%s", r.S(39))
	}
}

func TestLatenciaPercentiles(t *testing.T) {
	s := New(Config{}, logx.NewWriter("issuer", &syncBuf{}))
	p := Profile{P50MS: 100, P95MS: 300}
	var ds []float64
	for i := 0; i < 20000; i++ {
		ds = append(ds, float64(s.sample(p))/float64(time.Millisecond))
	}
	sortFloats(ds)
	p50, p95 := ds[len(ds)/2], ds[len(ds)*95/100]
	if p50 < 90 || p50 > 110 || p95 < 270 || p95 > 330 {
		t.Fatalf("p50=%.1f p95=%.1f (objetivo 100/300)", p50, p95)
	}
	if s.sample(Profile{}) != 0 {
		t.Fatal("sin latencia")
	}
}

func TestTramaGrandeYMalformadaCierran(t *testing.T) {
	_, addr, logs := start(t, Config{})
	c, _ := net.Dial("tcp", addr)
	defer c.Close()
	_, _ = c.Write([]byte{0xff, 0xff}) // declara 65535 bytes
	_ = c.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := c.Read(make([]byte, 1)); err == nil {
		t.Fatal("debe cerrar")
	}
	time.Sleep(50 * time.Millisecond)
	if !strings.Contains(logs.String(), "frame_rejected") {
		t.Fatal("trama grande no registrada")
	}
	c2, _ := net.Dial("tcp", addr)
	defer c2.Close()
	_ = iso8583.WriteFrame(c2, []byte("basura que no es ISO 8583 valido"))
	_ = c2.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := c2.Read(make([]byte, 1)); err == nil {
		t.Fatal("debe cerrar")
	}
}

func TestConcurrenciaRace(t *testing.T) {
	_, addr, _ := start(t, Config{})
	var wg sync.WaitGroup
	for g := 0; g < 20; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			c := dial(t, addr, true)
			for i := 0; i < 30; i++ {
				m := authMsg("0200", cards.PANCredit, 10, false)
				c.send(m)
				r, err := c.recv(2 * time.Second)
				if err != nil || r.S(11) != m.S(11) {
					t.Errorf("respuesta: %v", err)
					return
				}
				if i%5 == 0 && r.S(39) == "00" {
					c.rt(revMsg(m, fmt.Sprintf("9%05d", i)))
				}
			}
		}()
	}
	wg.Wait()
}

func TestControl(t *testing.T) {
	s, _, logs := start(t, Config{ControlToken: "lab_issuer_secreto_prueba"})
	ts := httptest.NewServer(s.ControlHandler())
	defer ts.Close()
	do := func(method, tok, body string) (int, map[string]any) {
		req, _ := http.NewRequest(method, ts.URL+"/issuer/config", strings.NewReader(body))
		if tok != "" {
			req.Header.Set("Authorization", "Bearer "+tok)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var m map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&m)
		return resp.StatusCode, m
	}
	if c, _ := do("GET", "", ""); c != 401 {
		t.Fatalf("sin token: %d", c)
	}
	if c, _ := do("GET", "otro", ""); c != 401 {
		t.Fatal("token malo")
	}
	c, m := do("GET", "lab_issuer_secreto_prueba", "")
	if c != 200 || m["issuers"] == nil {
		t.Fatalf("get: %d %v", c, m)
	}
	if c, _ := do("PATCH", "lab_issuer_secreto_prueba", `{"issuers":{"andino":{"latency_p50_ms":500,"latency_p95_ms":900,"timeout_rate":0.5}}}`); c != 200 {
		t.Fatalf("patch %d", c)
	}
	if p := s.Profile("andino"); p.P50MS != 500 || p.TimeoutRate != 0.5 {
		t.Fatalf("no aplicado %+v", p)
	}
	for _, bad := range []string{`{"issuers":{"nadie":{"down":true}}}`, `{"issuers":{"andino":{"error_rate":2}}}`,
		`{"issuers":{"andino":{"latency_p50_ms":500,"latency_p95_ms":100}}}`, `{"desconocido":1}`, `no json`} {
		if c, _ := do("PATCH", "lab_issuer_secreto_prueba", bad); c != 400 {
			t.Errorf("%s -> %d", bad, c)
		}
	}
	if p := s.Profile("andino"); p.P50MS != 500 {
		t.Fatal("un PATCH invalido no debe cambiar nada")
	}
	if strings.Contains(logs.String(), "lab_issuer_secreto_prueba") {
		t.Fatal("token en logs")
	}
	// control deshabilitado sin token
	s2 := New(Config{}, logx.NewWriter("issuer", &syncBuf{}))
	ts2 := httptest.NewServer(s2.ControlHandler())
	defer ts2.Close()
	resp, _ := http.Get(ts2.URL + "/issuer/config")
	if resp.StatusCode != 503 {
		t.Fatalf("sin token configurado: %d", resp.StatusCode)
	}
	resp.Body.Close()
}

func TestResolveBIN(t *testing.T) {
	idx := buildIndex(defaultIssuers())
	for pan, id := range map[string]string{"4599000000000108": "andino", "5186000000000104": "pacifico", "378282246310005": "caribe",
		"4999000000000000": "caribe", "6011111111111117": DefaultID, "4242424242424242": "andino", "4111111111111111": "generico"} {
		if got := resolve(idx, pan); got != id {
			t.Errorf("%s -> %s, esperado %s", pan[:6], got, id)
		}
	}
}

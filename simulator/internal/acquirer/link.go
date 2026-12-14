package acquirer

import (
	"context"
	"errors"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"paylab/simulator/internal/iso8583"
	"paylab/simulator/internal/logx"
)

var (
	// ErrUnavailable: sin enlace con el emisor o fallo al escribir (el mensaje no llego al emisor).
	ErrUnavailable = errors.New("issuer link unavailable")
	// ErrLinkLost: el enlace se cayo con la solicitud en vuelo (puede haberse procesado).
	ErrLinkLost = errors.New("issuer link lost")
	// ErrTimeout: se envio y no hubo respuesta a tiempo.
	ErrTimeout = errors.New("issuer timeout")
)

// Transport es lo que el adquirente necesita del enlace con el emisor.
type Transport interface {
	RoundTrip(ctx context.Context, m *iso8583.Message, timeout time.Duration) (*iso8583.Message, error)
	Advise(m *iso8583.Message) // cola store-and-forward de 0420
	Connected() bool
}

// LinkConfig configura el enlace TCP persistente.
type LinkConfig struct {
	Addr         string
	DialTimeout  time.Duration
	EchoInterval time.Duration // 0 = 30 s
	SignOnTO     time.Duration
	MaxAdvices   int // 0 = 1000
	Dial         func(ctx context.Context, addr string) (net.Conn, error)
	NextSTAN     func() string
	Now          func() time.Time
}

type lconn struct {
	c    net.Conn
	wmu  sync.Mutex
	dead atomic.Bool
}

// Link mantiene UNA conexion TCP con reconexion, sign-on 0800/001 y echo 0800/301; multiplexa por STAN.
type Link struct {
	cfg LinkConfig
	log *logx.Logger

	mu      sync.Mutex
	cur     *lconn // solo si esta firmada (ready)
	pending map[string]chan *iso8583.Message
	advices []*iso8583.Message

	Reconnects atomic.Int64
	LateResps  atomic.Int64
}

// NewLink crea el enlace; Run debe ejecutarse en una goroutine.
func NewLink(cfg LinkConfig, log *logx.Logger) *Link {
	if cfg.DialTimeout <= 0 {
		cfg.DialTimeout = 2 * time.Second
	}
	if cfg.EchoInterval <= 0 {
		cfg.EchoInterval = 30 * time.Second
	}
	if cfg.SignOnTO <= 0 {
		cfg.SignOnTO = 2 * time.Second
	}
	if cfg.MaxAdvices <= 0 {
		cfg.MaxAdvices = 1000
	}
	if cfg.Dial == nil {
		cfg.Dial = func(ctx context.Context, addr string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", addr)
		}
	}
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	return &Link{cfg: cfg, log: log, pending: map[string]chan *iso8583.Message{}}
}

func (l *Link) Connected() bool { l.mu.Lock(); defer l.mu.Unlock(); return l.cur != nil }

// Run conecta, firma y supervisa hasta que ctx termine.
func (l *Link) Run(ctx context.Context) {
	backoff := 100 * time.Millisecond
	for ctx.Err() == nil {
		lc, err := l.connect(ctx)
		if err != nil {
			l.log.Event("link_down", map[string]any{"reason": "connect_failed"})
			if !sleepCtx(ctx, backoff) {
				return
			}
			if backoff < 2*time.Second {
				backoff *= 2
			}
			continue
		}
		backoff = 100 * time.Millisecond
		l.Reconnects.Add(1)
		l.log.Event("link_up", map[string]any{"addr": l.cfg.Addr})
		l.supervise(ctx, lc)
		l.drop(lc)
	}
}

func sleepCtx(ctx context.Context, d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-t.C:
		return true
	case <-ctx.Done():
		return false
	}
}

func (l *Link) connect(ctx context.Context) (*lconn, error) {
	dctx, cancel := context.WithTimeout(ctx, l.cfg.DialTimeout)
	defer cancel()
	c, err := l.cfg.Dial(dctx, l.cfg.Addr)
	if err != nil {
		return nil, err
	}
	lc := &lconn{c: c}
	go l.reader(lc)
	m := iso8583.New("0800").Set(7, mmddhhmmss(l.cfg.Now())).Set(11, l.cfg.NextSTAN()).Set(70, "001")
	r, err := l.roundTrip(ctx, lc, m, l.cfg.SignOnTO)
	if err != nil || r.S(39) != "00" {
		l.kill(lc)
		return nil, errors.New("sign-on failed")
	}
	l.mu.Lock()
	l.cur = lc
	l.mu.Unlock()
	return lc, nil
}

func (l *Link) supervise(ctx context.Context, lc *lconn) {
	echo := time.NewTicker(l.cfg.EchoInterval)
	flush := time.NewTicker(500 * time.Millisecond)
	defer echo.Stop()
	defer flush.Stop()
	for {
		if lc.dead.Load() {
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-flush.C:
			l.flushAdvices(ctx)
		case <-echo.C:
			m := iso8583.New("0800").Set(7, mmddhhmmss(l.cfg.Now())).Set(11, l.cfg.NextSTAN()).Set(70, "301")
			if r, err := l.roundTrip(ctx, lc, m, 2*time.Second); err != nil || r.S(39) != "00" {
				l.log.Event("link_down", map[string]any{"reason": "echo_failed"})
				return
			}
		case <-time.After(250 * time.Millisecond):
		}
	}
}

func (l *Link) kill(lc *lconn) {
	if lc.dead.CompareAndSwap(false, true) {
		_ = lc.c.Close()
	}
}

// drop retira la conexion y falla las solicitudes en vuelo.
func (l *Link) drop(lc *lconn) {
	l.kill(lc)
	l.mu.Lock()
	if l.cur == lc {
		l.cur = nil
	}
	l.mu.Unlock()
}

func pkey(mti, stan string) string { return mti + "|" + stan }

func (l *Link) reader(lc *lconn) {
	for {
		raw, err := iso8583.ReadFrame(lc.c)
		if err == nil {
			var m *iso8583.Message
			if m, err = iso8583.Unpack(raw); err == nil {
				l.mu.Lock()
				ch, ok := l.pending[pkey(m.MTI, m.S(11))]
				if ok {
					delete(l.pending, pkey(m.MTI, m.S(11)))
				}
				l.mu.Unlock()
				if ok {
					ch <- m
				} else {
					l.LateResps.Add(1)
					l.log.Event("late_response", map[string]any{"mti": m.MTI, "stan": m.S(11), "response_code": m.S(39)})
				}
				continue
			}
		}
		// error de lectura o trama ilegible: el enlace se da por perdido
		l.kill(lc)
		l.mu.Lock()
		if l.cur == lc {
			l.cur = nil
		}
		for k, ch := range l.pending {
			delete(l.pending, k)
			close(ch)
		}
		l.mu.Unlock()
		return
	}
}

func (l *Link) roundTrip(ctx context.Context, lc *lconn, m *iso8583.Message, timeout time.Duration) (*iso8583.Message, error) {
	b, err := m.Pack()
	if err != nil {
		return nil, err
	}
	k := pkey(iso8583.Response(m.MTI), m.S(11))
	ch := make(chan *iso8583.Message, 1)
	l.mu.Lock()
	l.pending[k] = ch
	l.mu.Unlock()
	lc.wmu.Lock()
	_ = lc.c.SetWriteDeadline(time.Now().Add(2 * time.Second))
	err = iso8583.WriteFrame(lc.c, b)
	lc.wmu.Unlock()
	if err != nil {
		l.unpend(k, ch)
		l.kill(lc)
		return nil, ErrUnavailable
	}
	t := time.NewTimer(timeout)
	defer t.Stop()
	select {
	case r, ok := <-ch:
		if !ok {
			return nil, ErrLinkLost
		}
		return r, nil
	case <-t.C:
		l.unpend(k, ch)
		return nil, ErrTimeout
	case <-ctx.Done():
		l.unpend(k, ch)
		return nil, ctx.Err()
	}
}

func (l *Link) unpend(k string, ch chan *iso8583.Message) {
	l.mu.Lock()
	if l.pending[k] == ch {
		delete(l.pending, k)
	}
	l.mu.Unlock()
}

// RoundTrip envia m por el enlace firmado.
func (l *Link) RoundTrip(ctx context.Context, m *iso8583.Message, timeout time.Duration) (*iso8583.Message, error) {
	l.mu.Lock()
	lc := l.cur
	l.mu.Unlock()
	if lc == nil || lc.dead.Load() {
		return nil, ErrUnavailable
	}
	return l.roundTrip(ctx, lc, m, timeout)
}

// Advise encola un 0420 (acotado: descarta el mas antiguo) para reenviarlo al volver el emisor.
func (l *Link) Advise(m *iso8583.Message) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if len(l.advices) >= l.cfg.MaxAdvices {
		l.advices = l.advices[1:]
		l.log.Event("advice_dropped", map[string]any{"reason": "queue_full"})
	}
	l.advices = append(l.advices, m)
}

// PendingAdvices devuelve cuantos 0420 esperan.
func (l *Link) PendingAdvices() int { l.mu.Lock(); defer l.mu.Unlock(); return len(l.advices) }

func (l *Link) flushAdvices(ctx context.Context) {
	for {
		l.mu.Lock()
		if len(l.advices) == 0 || l.cur == nil {
			l.mu.Unlock()
			return
		}
		m := l.advices[0]
		lc := l.cur
		l.mu.Unlock()
		r, err := l.roundTrip(ctx, lc, m, 1500*time.Millisecond)
		if err != nil || r.S(39) != "00" {
			return
		}
		l.mu.Lock()
		if len(l.advices) > 0 && l.advices[0] == m {
			l.advices = l.advices[1:]
		}
		l.mu.Unlock()
		l.log.Event("advice_delivered", map[string]any{"mti": m.MTI, "stan": m.S(11)})
	}
}

func mmddhhmmss(t time.Time) string { return t.UTC().Format("0102150405") }

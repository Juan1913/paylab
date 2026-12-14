package api

import (
	"sync"
	"time"
)

type bucket struct {
	tokens float64
	last   time.Time
}

// limiter es un token bucket por clave (IP).
type limiter struct {
	mu    sync.Mutex
	m     map[string]*bucket
	rate  float64 // tokens por segundo
	burst float64
	max   int
	now   func() time.Time
}

func newLimiter(ratePerSec, burst float64) *limiter {
	return &limiter{m: map[string]*bucket{}, rate: ratePerSec, burst: burst, max: 10000, now: time.Now}
}

func (l *limiter) get(k string) *bucket {
	now := l.now()
	b := l.m[k]
	if b == nil {
		if len(l.m) >= l.max {
			for key, v := range l.m {
				if now.Sub(v.last) > 10*time.Minute {
					delete(l.m, key)
				}
			}
			if len(l.m) >= l.max {
				l.m = map[string]*bucket{}
			}
		}
		b = &bucket{tokens: l.burst, last: now}
		l.m[k] = b
	}
	b.tokens += now.Sub(b.last).Seconds() * l.rate
	if b.tokens > l.burst {
		b.tokens = l.burst
	}
	b.last = now
	return b
}

// allow consume un token; false si no quedan.
func (l *limiter) allow(k string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	b := l.get(k)
	if b.tokens < 1 {
		return false
	}
	b.tokens--
	return true
}

// peek indica si quedan tokens sin consumir.
func (l *limiter) peek(k string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.get(k).tokens >= 1
}

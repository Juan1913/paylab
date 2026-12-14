package webhook

import (
	"errors"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestVerify(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	body := []byte(`{"id":"evt_1"}`)
	good := Sign("whsec", now.Unix(), body)
	old := Sign("whsec", now.Add(-301*time.Second).Unix(), body)
	edge := Sign("whsec", now.Add(-300*time.Second).Unix(), body)
	future := Sign("whsec", now.Add(301*time.Second).Unix(), body)
	cases := []struct {
		name   string
		secret string
		hdr    string
		body   []byte
		want   error
	}{
		{"ok", "whsec", good, body, nil},
		{"edge ok", "whsec", edge, body, nil},
		{"stale", "whsec", old, body, ErrStale},
		{"future", "whsec", future, body, ErrStale},
		{"wrong secret", "other", good, body, ErrMismatch},
		{"tampered body", "whsec", good, []byte(`{"id":"evt_2"}`), ErrMismatch},
		{"rotation second sig", "whsec", good + ",v1=00", body, nil},
		{"empty", "whsec", "", body, ErrMalformed},
		{"no v1", "whsec", "t=1", body, ErrMalformed},
		{"bad hex", "whsec", "t=1,v1=zz", body, ErrMalformed},
		{"bad t", "whsec", "t=x,v1=00", body, ErrMalformed},
		{"stale but forged", "other", old, body, ErrMismatch},
	}
	for _, c := range cases {
		err := Verify(c.secret, c.hdr, c.body, now)
		if !errors.Is(err, c.want) && !(err == nil && c.want == nil) {
			t.Errorf("%s: got %v want %v", c.name, err, c.want)
		}
	}
}

func TestSignFormat(t *testing.T) {
	s := Sign("k", 10, []byte("x"))
	if !strings.HasPrefix(s, "t=10,v1=") || len(s) != len("t=10,v1=")+64 {
		t.Fatal(s)
	}
}

func TestDedupe(t *testing.T) {
	d := NewDedupe()
	if !d.Add("a") || d.Add("a") || !d.Add("b") {
		t.Fatal("dedupe basics")
	}
	var wg sync.WaitGroup
	n := 0
	var mu sync.Mutex
	for i := 0; i < 50; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if d.Add("race") {
				mu.Lock()
				n++
				mu.Unlock()
			}
		}()
	}
	wg.Wait()
	if n != 1 {
		t.Fatalf("race winners=%d", n)
	}
}

// Package webhook verifica Lab-Signature y deduplica eventos.
package webhook

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Tolerance es la ventana maxima entre t y la hora actual.
const Tolerance = 300 * time.Second

var (
	ErrMalformed = errors.New("malformed signature header")
	ErrMismatch  = errors.New("signature mismatch")
	ErrStale     = errors.New("timestamp outside tolerance")
)

// Sign calcula la cabecera Lab-Signature para un cuerpo (usado por tests y herramientas).
func Sign(secret string, t int64, body []byte) string {
	return "t=" + strconv.FormatInt(t, 10) + ",v1=" + hex.EncodeToString(mac(secret, t, body))
}

func mac(secret string, t int64, body []byte) []byte {
	h := hmac.New(sha256.New, []byte(secret))
	h.Write([]byte(strconv.FormatInt(t, 10)))
	h.Write([]byte("."))
	h.Write(body)
	return h.Sum(nil)
}

// Verify valida "t=<unix>,v1=<hex>" sobre el cuerpo crudo. Compara en tiempo constante
// y acepta varios v1 (rotacion de secretos). La firma se comprueba antes que la antiguedad,
// de modo que ErrStale solo aparece para peticiones firmadas correctamente.
func Verify(secret, header string, body []byte, now time.Time) error {
	var t int64
	var haveT bool
	var sigs [][]byte
	for _, part := range strings.Split(header, ",") {
		k, v, ok := strings.Cut(strings.TrimSpace(part), "=")
		if !ok {
			return ErrMalformed
		}
		switch k {
		case "t":
			n, err := strconv.ParseInt(v, 10, 64)
			if err != nil || n <= 0 {
				return ErrMalformed
			}
			t, haveT = n, true
		case "v1":
			b, err := hex.DecodeString(v)
			if err != nil {
				return ErrMalformed
			}
			sigs = append(sigs, b)
		}
	}
	if !haveT || len(sigs) == 0 || secret == "" {
		return ErrMalformed
	}
	want := mac(secret, t, body)
	match := false
	for _, s := range sigs {
		if hmac.Equal(s, want) {
			match = true
		}
	}
	if !match {
		return ErrMismatch
	}
	d := now.Unix() - t
	if d < 0 {
		d = -d
	}
	if time.Duration(d)*time.Second > Tolerance {
		return ErrStale
	}
	return nil
}

// Dedupe recuerda ids de evento vistos.
type Dedupe struct {
	mu   sync.Mutex
	seen map[string]struct{}
}

// NewDedupe crea un Dedupe vacio.
func NewDedupe() *Dedupe { return &Dedupe{seen: map[string]struct{}{}} }

// Add devuelve true si el id es nuevo y false si ya se habia visto.
func (d *Dedupe) Add(id string) bool {
	d.mu.Lock()
	defer d.mu.Unlock()
	if _, ok := d.seen[id]; ok {
		return false
	}
	d.seen[id] = struct{}{}
	return true
}

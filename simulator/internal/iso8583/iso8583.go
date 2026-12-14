// Package iso8583 codifica y decodifica mensajes ISO 8583:1987 en ASCII.
//
// DECISION DE LABORATORIO (no es el formato exacto de ninguna red de tarjetas): encuadre de 2 bytes de longitud
// big-endian (sin contarse a si mismos) + MTI de 4 digitos ASCII + bitmap primario de 16 caracteres hexadecimales
// (mas 16 del secundario si hay campos 65-128) + campos en ASCII. Es parecido al paquetizador "ISO87A" de jPOS.
package iso8583

import (
	"errors"
	"fmt"
	"io"
	"sort"
	"strconv"
)

// MaxFrame es el tope de la parte util de una trama; las mayores se rechazan sin reservar memoria.
const MaxFrame = 4096

var (
	ErrFrameTooLarge = errors.New("iso8583: trama excede el tope")
	ErrMalformed     = errors.New("iso8583: mensaje mal formado")
)

type kind int

const (
	fixed kind = iota
	llvar
	lllvar
)

type charset int

const (
	num charset = iota // solo digitos
	an                 // alfanumerico
	ans                // ASCII imprimible
)

type spec struct {
	k   kind
	max int
	cs  charset
}

// Campos soportados por el laboratorio.
var specs = map[int]spec{
	2: {llvar, 19, num}, 3: {fixed, 6, num}, 4: {fixed, 12, num}, 7: {fixed, 10, num}, 11: {fixed, 6, num},
	12: {fixed, 6, num}, 13: {fixed, 4, num}, 14: {fixed, 4, num}, 18: {fixed, 4, num}, 22: {fixed, 3, num},
	25: {fixed, 2, num}, 32: {llvar, 11, num}, 37: {fixed, 12, an}, 38: {fixed, 6, an}, 39: {fixed, 2, an},
	41: {fixed, 8, ans}, 42: {fixed, 15, ans}, 43: {fixed, 40, ans}, 48: {lllvar, 999, ans}, 49: {fixed, 3, num},
	54: {lllvar, 120, an}, 70: {fixed, 3, num}, 90: {fixed, 42, num},
}

// Supported indica si el campo esta definido.
func Supported(f int) bool { _, ok := specs[f]; return ok }

// Message es un mensaje ISO 8583.
type Message struct {
	MTI    string
	Fields map[int]string
}

// New crea un mensaje vacio.
func New(mti string) *Message { return &Message{MTI: mti, Fields: map[int]string{}} }

// Set asigna un campo (no valida hasta Pack).
func (m *Message) Set(f int, v string) *Message { m.Fields[f] = v; return m }

// Get devuelve el valor de un campo y si existe.
func (m *Message) Get(f int) (string, bool) { v, ok := m.Fields[f]; return v, ok }

// S devuelve el campo o "".
func (m *Message) S(f int) string { return m.Fields[f] }

func valid(cs charset, s string) bool {
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch cs {
		case num:
			if c < '0' || c > '9' {
				return false
			}
		case an:
			if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z') {
				return false
			}
		default:
			if c < 0x20 || c > 0x7e {
				return false
			}
		}
	}
	return true
}

func validMTI(s string) bool { return len(s) == 4 && valid(num, s) }

// Pack serializa el mensaje sin el encuadre de longitud.
func (m *Message) Pack() ([]byte, error) {
	if !validMTI(m.MTI) {
		return nil, fmt.Errorf("iso8583: MTI invalido %q", m.MTI)
	}
	ids := make([]int, 0, len(m.Fields))
	secondary := false
	for f := range m.Fields {
		sp, ok := specs[f]
		if !ok {
			return nil, fmt.Errorf("iso8583: campo %d no soportado", f)
		}
		_ = sp
		if f > 64 {
			secondary = true
		}
		ids = append(ids, f)
	}
	sort.Ints(ids)
	var bm [16]byte
	if secondary {
		bm[0] |= 0x80
	}
	body := make([]byte, 0, 256)
	for _, f := range ids {
		bm[(f-1)/8] |= 0x80 >> uint((f-1)%8)
		sp := specs[f]
		v := m.Fields[f]
		if !valid(sp.cs, v) {
			return nil, fmt.Errorf("iso8583: campo %d con caracteres invalidos", f)
		}
		switch sp.k {
		case fixed:
			if len(v) > sp.max || (sp.cs == num && len(v) != sp.max) {
				return nil, fmt.Errorf("iso8583: campo %d longitud %d (fija %d)", f, len(v), sp.max)
			}
			for len(v) < sp.max { // alfanumericos: relleno a la derecha con espacios
				v += " "
			}
			body = append(body, v...)
		case llvar, lllvar:
			if len(v) > sp.max || len(v) == 0 {
				return nil, fmt.Errorf("iso8583: campo %d longitud %d (max %d)", f, len(v), sp.max)
			}
			w := 2
			if sp.k == lllvar {
				w = 3
			}
			body = append(body, fmt.Sprintf("%0*d", w, len(v))...)
			body = append(body, v...)
		}
	}
	nb := 8
	if secondary {
		nb = 16
	}
	out := make([]byte, 0, 4+nb*2+len(body))
	out = append(out, m.MTI...)
	const hex = "0123456789ABCDEF"
	for _, b := range bm[:nb] {
		out = append(out, hex[b>>4], hex[b&15])
	}
	out = append(out, body...)
	if len(out) > MaxFrame {
		return nil, ErrFrameTooLarge
	}
	return out, nil
}

func hexVal(c byte) (byte, bool) {
	switch {
	case c >= '0' && c <= '9':
		return c - '0', true
	case c >= 'A' && c <= 'F':
		return c - 'A' + 10, true
	}
	return 0, false
}

// Unpack decodifica la parte util de una trama. Nunca entra en panico ante entrada malformada.
func Unpack(b []byte) (*Message, error) {
	if len(b) > MaxFrame {
		return nil, ErrFrameTooLarge
	}
	if len(b) < 20 || !validMTI(string(b[:4])) {
		return nil, ErrMalformed
	}
	m := New(string(b[:4]))
	pos := 4
	readBM := func(n int) ([]byte, bool) {
		if len(b) < pos+n*2 {
			return nil, false
		}
		out := make([]byte, n)
		for i := 0; i < n; i++ {
			h, ok1 := hexVal(b[pos+i*2])
			l, ok2 := hexVal(b[pos+i*2+1])
			if !ok1 || !ok2 {
				return nil, false
			}
			out[i] = h<<4 | l
		}
		pos += n * 2
		return out, true
	}
	bm, ok := readBM(8)
	if !ok {
		return nil, ErrMalformed
	}
	if bm[0]&0x80 != 0 {
		b2, ok := readBM(8)
		if !ok {
			return nil, ErrMalformed
		}
		bm = append(bm, b2...)
	}
	for f := 2; f <= len(bm)*8; f++ {
		if bm[(f-1)/8]&(0x80>>uint((f-1)%8)) == 0 {
			continue
		}
		if f == 65 { // bit 65 reservado (terciario): no soportado
			return nil, ErrMalformed
		}
		sp, ok := specs[f]
		if !ok {
			return nil, fmt.Errorf("%w: campo %d no soportado", ErrMalformed, f)
		}
		n := sp.max
		if sp.k != fixed {
			w := 2
			if sp.k == lllvar {
				w = 3
			}
			if len(b) < pos+w {
				return nil, ErrMalformed
			}
			l, err := strconv.Atoi(string(b[pos : pos+w]))
			if err != nil || l <= 0 || l > sp.max || !valid(num, string(b[pos:pos+w])) {
				return nil, ErrMalformed
			}
			n = l
			pos += w
		}
		if len(b) < pos+n {
			return nil, ErrMalformed
		}
		v := string(b[pos : pos+n])
		pos += n
		if !valid(sp.cs, v) {
			return nil, ErrMalformed
		}
		if sp.k == fixed && sp.cs != num {
			for len(v) > 0 && v[len(v)-1] == ' ' {
				v = v[:len(v)-1]
			}
		}
		m.Fields[f] = v
	}
	if pos != len(b) {
		return nil, fmt.Errorf("%w: bytes sobrantes", ErrMalformed)
	}
	return m, nil
}

// WriteFrame escribe longitud (2 bytes) + payload.
func WriteFrame(w io.Writer, payload []byte) error {
	if len(payload) > MaxFrame {
		return ErrFrameTooLarge
	}
	buf := make([]byte, 2+len(payload))
	buf[0], buf[1] = byte(len(payload)>>8), byte(len(payload))
	copy(buf[2:], payload)
	_, err := w.Write(buf)
	return err
}

// ReadFrame lee una trama; rechaza longitudes > MaxFrame ANTES de reservar memoria.
func ReadFrame(r io.Reader) ([]byte, error) {
	var h [2]byte
	if _, err := io.ReadFull(r, h[:]); err != nil {
		return nil, err
	}
	n := int(h[0])<<8 | int(h[1])
	if n > MaxFrame {
		return nil, ErrFrameTooLarge
	}
	if n == 0 {
		return nil, ErrMalformed
	}
	buf := make([]byte, n)
	if _, err := io.ReadFull(r, buf); err != nil {
		return nil, err
	}
	return buf, nil
}

// Response devuelve el MTI de respuesta (0100->0110, 0200->0210, 0400/0401->0410, 0420/0421->0430, 0800->0810).
func Response(mti string) string {
	if len(mti) != 4 {
		return ""
	}
	switch mti {
	case "0401":
		return "0410"
	case "0421":
		return "0430"
	}
	b := []byte(mti)
	b[2]++
	return string(b)
}

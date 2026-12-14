package iso8583

import (
	"bytes"
	"errors"
	"strings"
	"testing"
)

func TestVectorFijoPrimario(t *testing.T) {
	m := New("0200").Set(2, "4242424242424242").Set(3, "000000").Set(4, "000000025000").Set(11, "000123").
		Set(41, "TERM0001")
	got, err := m.Pack()
	if err != nil {
		t.Fatal(err)
	}
	// bits 2,3,4,11,41 -> 70 20 00 00 00 20 00 00 ... bit 41 = byte 5 (idx 5) 0x80>>0
	want := "0200" + "7020000000800000" + "16" + "4242424242424242" + "000000" + "000000025000" + "000123" + "TERM0001"
	if string(got) != want {
		t.Fatalf("\n got %s\nwant %s", got, want)
	}
	back, err := Unpack(got)
	if err != nil || back.MTI != "0200" || back.S(2) != "4242424242424242" || back.S(41) != "TERM0001" {
		t.Fatalf("%v %+v", err, back)
	}
}

func TestBitmapSecundarioYRoundTrip(t *testing.T) {
	m := New("0400").Set(11, "000001").Set(37, "123456789012").Set(48, "3DS=1;CSTAN=000999").
		Set(54, "0002840C000000001000").Set(70, "001").Set(90, "0200"+strings.Repeat("1", 38)).Set(43, "COMERCIO LAB   BOGOTA")
	b, err := m.Pack()
	if err != nil {
		t.Fatal(err)
	}
	if b[4] != '8' { // bit 1 activo -> primer nibble >= 8
		t.Fatalf("bitmap secundario no anunciado: %s", b[:36])
	}
	back, err := Unpack(b)
	if err != nil {
		t.Fatal(err)
	}
	for f, v := range m.Fields {
		if back.Fields[f] != strings.TrimRight(v, " ") {
			t.Errorf("campo %d: %q != %q", f, back.Fields[f], v)
		}
	}
	if len(back.Fields) != len(m.Fields) {
		t.Errorf("campos %d != %d", len(back.Fields), len(m.Fields))
	}
}

func TestPackErrores(t *testing.T) {
	cases := []*Message{
		New("02").Set(3, "000000"),
		New("0200").Set(3, "00"),
		New("0200").Set(3, "00000a"),
		New("0200").Set(2, ""),
		New("0200").Set(2, strings.Repeat("1", 20)),
		New("0200").Set(99, "x"),
		New("0200").Set(48, strings.Repeat("a", 1000)),
	}
	for i, m := range cases {
		if _, err := m.Pack(); err == nil {
			t.Errorf("caso %d debio fallar", i)
		}
	}
}

func TestUnpackMalformados(t *testing.T) {
	good, _ := New("0200").Set(3, "000000").Pack()
	bad := [][]byte{nil, []byte("0200"), good[:len(good)-1], append(append([]byte{}, good...), 'x'),
		[]byte("02X07020000000000000"), []byte("0200ZZ20000000000000"), []byte(strings.Repeat("9", MaxFrame+1))}
	for i, b := range bad {
		if _, err := Unpack(b); err == nil {
			t.Errorf("caso %d debio fallar", i)
		}
	}
}

func TestFrameTope(t *testing.T) {
	var buf bytes.Buffer
	if err := WriteFrame(&buf, make([]byte, MaxFrame+1)); !errors.Is(err, ErrFrameTooLarge) {
		t.Fatal(err)
	}
	// longitud declarada 65535: debe rechazarse sin leer ni reservar.
	if _, err := ReadFrame(bytes.NewReader([]byte{0xff, 0xff, 1, 2})); !errors.Is(err, ErrFrameTooLarge) {
		t.Fatal(err)
	}
	p, _ := New("0800").Set(70, "001").Pack()
	buf.Reset()
	_ = WriteFrame(&buf, p)
	got, err := ReadFrame(&buf)
	if err != nil || !bytes.Equal(got, p) {
		t.Fatal(err)
	}
}

func TestResponse(t *testing.T) {
	for in, out := range map[string]string{"0100": "0110", "0200": "0210", "0400": "0410", "0401": "0410", "0420": "0430", "0800": "0810"} {
		if Response(in) != out {
			t.Errorf("%s -> %s", in, Response(in))
		}
	}
}

func FuzzUnpack(f *testing.F) {
	g1, _ := New("0200").Set(2, "4242424242424242").Set(3, "000000").Set(4, "000000025000").Set(41, "TERM0001").Pack()
	g2, _ := New("0400").Set(48, "x").Set(70, "001").Set(90, strings.Repeat("0", 42)).Pack()
	f.Add(g1)
	f.Add(g2)
	f.Add([]byte("0800822000000000000004000000000000000001"))
	f.Fuzz(func(t *testing.T, b []byte) {
		m, err := Unpack(b)
		if err != nil {
			return
		}
		// Lo decodificado debe poder re-empaquetarse y dar el mismo contenido.
		p, err := m.Pack()
		if err != nil {
			t.Fatalf("repack: %v", err)
		}
		m2, err := Unpack(p)
		if err != nil || len(m2.Fields) != len(m.Fields) {
			t.Fatalf("roundtrip: %v", err)
		}
	})
}

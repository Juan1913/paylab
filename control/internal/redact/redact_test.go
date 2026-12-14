package redact

import (
	"strings"
	"testing"
)

func TestLine(t *testing.T) {
	r := New("supersecretvalue")
	cases := []string{
		`key lab_sk_abcdef123456 used`,
		`Authorization: Bearer abcdefghijkl123`,
		`{"token":"abcdef123456"}`,
		`password=hunter2xx rest`,
		`value supersecretvalue here`,
		`sig t=1,v1=` + strings.Repeat("a", 64),
	}
	for _, c := range cases {
		out := r.Line(c)
		if !strings.Contains(out, mask) {
			t.Errorf("no redactado: %q -> %q", c, out)
		}
		for _, leak := range []string{"lab_sk_abcdef", "abcdefghijkl123", "abcdef123456", "hunter2xx", "supersecretvalue"} {
			if strings.Contains(out, leak) {
				t.Errorf("fuga %q en %q", leak, out)
			}
		}
	}
	if got := r.Line("hello world"); got != "hello world" {
		t.Errorf("cambio inesperado: %q", got)
	}
}

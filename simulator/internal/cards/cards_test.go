package cards

import (
	"testing"
	"time"
)

func TestLuhn(t *testing.T) {
	good := []string{PANApprove, PANDecline, PANInsufficient, PANExpired, PANIssuerDown, PANThreeDS, "5555555555554444"}
	for _, p := range good {
		if !Luhn(p) {
			t.Errorf("%s deberia ser valida", p)
		}
	}
	bad := []string{"", "4242424242424241", "abcd", "4242 4242 4242 4242", "1234", "42424242424242424242"}
	for _, p := range bad {
		if Luhn(p) {
			t.Errorf("%q no deberia ser valida", p)
		}
	}
}

func TestCheckDigit(t *testing.T) {
	body := "424242424242424"
	if d := LuhnCheckDigit(body); d != '2' || !Luhn(body+string(d)) {
		t.Fatalf("got %c", d)
	}
}

func TestIsExpired(t *testing.T) {
	now := time.Date(2026, 12, 14, 0, 0, 0, 0, time.UTC)
	cases := []struct {
		m, y int
		want bool
	}{{12, 2026, false}, {11, 2026, true}, {1, 2027, false}, {12, 2025, true}, {12, 30, false}, {1, 20, true}}
	for _, c := range cases {
		if got := IsExpired(c.m, c.y, now); got != c.want {
			t.Errorf("%d/%d: %v", c.m, c.y, got)
		}
	}
}

func TestEvaluate(t *testing.T) {
	now := time.Date(2026, 12, 14, 0, 0, 0, 0, time.UTC)
	cases := []struct {
		name, pan, tds string
		m, y           int
		code           string
	}{
		{"aprueba", PANApprove, "none", 12, 2030, "00"},
		{"cualquier luhn", "5555555555554444", "none", 12, 2030, "00"},
		{"no luhn", "4242424242424241", "none", 12, 2030, "14"},
		{"rechazo", PANDecline, "none", 12, 2030, "05"},
		{"fondos", PANInsufficient, "none", 12, 2030, "51"},
		{"tarjeta vencida 0069", PANExpired, "none", 12, 2030, "54"},
		{"emisor", PANIssuerDown, "none", 12, 2030, "91"},
		{"3ds sin desafio", PANThreeDS, "none", 12, 2030, "1A"},
		{"3ds con desafio", PANThreeDS, "challenge_ok", 12, 2030, "00"},
		{"fecha vencida", PANApprove, "none", 1, 2026, "54"},
		{"no luhn gana a vencida", "4242424242424241", "none", 1, 2020, "14"},
		{"otra tarjeta ignora 3ds", PANApprove, "challenge_ok", 12, 2030, "00"},
	}
	for _, c := range cases {
		if o := Evaluate(c.pan, c.m, c.y, c.tds, now); o.Code != c.code {
			t.Errorf("%s: %s want %s", c.name, o.Code, c.code)
		}
	}
}

func TestPublishedProviderCards(t *testing.T) {
	now := time.Date(2026, 6, 1, 0, 0, 0, 0, time.UTC)
	for pan, want := range map[string]string{
		"5186059559590568": Declined, "5186008541233829": Declined, "5186174110629480": Declined,
		"4110760000000016": Declined, "4110760000000065": IssuerDown, "4110760000000008": ThreeDSNeeded,
	} {
		if got := Evaluate(pan, 12, 2030, "none", now).Code; got != want {
			t.Errorf("%s: %s, esperaba %s", pan, got, want)
		}
	}
	if Evaluate("4110760000000008", 12, 2030, "challenge_ok", now).Code != Approved {
		t.Error("el desafio 3DS superado debe aprobar")
	}
	if Evaluate("4111111111111111", 12, 2030, "none", now).Code != Approved {
		t.Error("4111... es ambigua entre proveedores y debe seguir aprobando")
	}
}

func TestLabCardsLuhnYNoColision(t *testing.T) {
	for pan := range LabCards {
		if !Luhn(pan) {
			t.Errorf("%s no cumple Luhn", pan)
		}
		if publishedDecline[pan] || publishedIssuerDown[pan] || publishedThreeDS[pan] {
			t.Errorf("%s colisiona con un PAN publicado", pan)
		}
		switch pan {
		case PANApprove, PANDecline, PANInsufficient, PANExpired, PANIssuerDown, PANThreeDS:
			t.Errorf("%s colisiona con un PAN clasico", pan)
		}
	}
}

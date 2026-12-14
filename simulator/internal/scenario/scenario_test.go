package scenario

import "testing"

func TestParseYAMLAndJSON(t *testing.T) {
	y := "name: x\nmerchant: \"2\"\npayments: 5\ncards:\n  - {pan: \"4242424242424242\", weight: 8}\n  - {pan: \"4000000000000002\", weight: 2, expect: DECLINED}\n"
	s, err := Parse([]byte(y))
	if err != nil || s.Payments != 5 || len(s.Cards) != 2 || s.Cards[0].Exp != "12/30" || s.Concurrency != 1 {
		t.Fatalf("%+v %v", s, err)
	}
	j := `{"name":"j","type":"card_testing","payments":3,"amount":{"min":100,"max":200}}`
	s, err = Parse([]byte(j))
	if err != nil || s.Type != TypeCardTesting || s.Amount.Max != 200 {
		t.Fatalf("%+v %v", s, err)
	}
}

func TestParseRejects(t *testing.T) {
	for _, in := range []string{
		"bogus: 1",
		"type: nope",
		"payments: 999999",
		"concurrency: 5000",
		"amount: {min: 5, max: 1}",
		"cards: [{pan: \"abc\"}]",
	} {
		if _, err := Parse([]byte(in)); err == nil {
			t.Errorf("deberia fallar: %s", in)
		}
	}
}

func TestRatePerMinAndDuration(t *testing.T) {
	s, err := Parse([]byte("rate_per_min: 600\nduration_seconds: 30\n"))
	if err != nil {
		t.Fatal(err)
	}
	if s.RatePerSec != 10 || s.Payments != 300 {
		t.Fatalf("600 tpm x 30 s debe dar 10/s y 300 pagos, dio %v/s y %d", s.RatePerSec, s.Payments)
	}
	if s.Concurrency < 20 || s.Concurrency > 200 {
		t.Fatalf("concurrencia automatica fuera de rango: %d", s.Concurrency)
	}
	if s.Arrival != ArrivalConstant {
		t.Fatalf("arrival por defecto: %s", s.Arrival)
	}
}

func TestRateValidation(t *testing.T) {
	for _, y := range []string{
		"rate_per_min: 60\nrate_per_sec: 1\n",                   // ambos
		"duration_seconds: 10\n",                                // duracion sin ritmo
		"rate_per_min: 60\nduration_seconds: 10\npayments: 5\n", // payments con duracion
		"rate_per_min: 700000\n",
		"rate_per_min: 60\narrival: raro\n",
		"rate_per_min: 600000\nduration_seconds: 3600\n", // 10 M pagos > limite
	} {
		if _, err := Parse([]byte(y)); err == nil {
			t.Errorf("debia rechazar: %q", y)
		}
	}
}

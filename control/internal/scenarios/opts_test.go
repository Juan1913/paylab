package scenarios

import (
	"errors"
	"testing"
)

func TestOptsQueryAndValidate(t *testing.T) {
	o := Opts{TPM: 120, DurationSeconds: 30, Arrival: "poisson", Profile: "stripe", Merchant: "2"}
	if err := o.Validate(); err != nil {
		t.Fatal(err)
	}
	if q := o.Query(); q != "?arrival=poisson&duration_seconds=30&merchant=2&profile=stripe&tpm=120" {
		t.Fatalf("query inesperada: %s", q)
	}
	if (Opts{}).Query() != "" {
		t.Fatal("sin opciones no debe haber query")
	}
	for _, bad := range []Opts{
		{TPM: -1, DurationSeconds: 10},
		{TPM: 700000, DurationSeconds: 10},
		{TPM: 60, DurationSeconds: 4000},
		{TPM: 60, Arrival: "raro", DurationSeconds: 10},
		{TPM: 60}, // tpm sin duracion
		{Profile: "Stripe!"},
		{Merchant: "3"},
	} {
		if err := bad.Validate(); !errors.Is(err, ErrInvalid) {
			t.Errorf("debia rechazar %+v", bad)
		}
	}
}

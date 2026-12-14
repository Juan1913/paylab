package scenario

import (
	"math"
	"math/rand/v2"
	"testing"
)

// Los intervalos Poisson deben tener media 1/ritmo y mas dispersion que los constantes (CV ~ 1).
func TestPoissonIntervalsAreBursty(t *testing.T) {
	const rate, n = 10.0, 20000
	var sum, sq float64
	for i := 0; i < n; i++ {
		x := rand.ExpFloat64() / rate
		sum += x
		sq += x * x
	}
	mean := sum / n
	cv := math.Sqrt(sq/n-mean*mean) / mean
	if math.Abs(mean-1/rate) > 0.005 {
		t.Fatalf("media %.4f, esperada %.4f", mean, 1/rate)
	}
	if cv < 0.9 || cv > 1.1 {
		t.Fatalf("coeficiente de variacion %.2f, esperado ~1 (Poisson)", cv)
	}
}

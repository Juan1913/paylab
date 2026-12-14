// Package scenario define los escenarios declarativos y su validacion.
package scenario

import (
	"bytes"
	"errors"
	"fmt"
	"math"
	"net"
	"regexp"

	"gopkg.in/yaml.v3"

	"paylab/simulator/internal/cards"
)

// Tipos de escenario.
const (
	TypePayments    = "payments"
	TypeCardTesting = "card_testing"
)

// Card es una entrada de la mezcla de tarjetas.
type Card struct {
	PAN     string  `yaml:"pan" json:"pan"`
	Exp     string  `yaml:"exp" json:"exp"`
	CVV     string  `yaml:"cvv" json:"cvv"`
	Name    string  `yaml:"name" json:"name"`
	Weight  float64 `yaml:"weight" json:"weight"`
	ThreeDS bool    `yaml:"three_ds" json:"three_ds"` // se espera desafio 3DS
	Expect  string  `yaml:"expect" json:"expect"`     // estado final esperado (opcional)
}

// Amount es el rango de importes en unidades menores.
type Amount struct {
	Min int64 `yaml:"min" json:"min"`
	Max int64 `yaml:"max" json:"max"`
}

// CardTesting configura el patron de abuso card_testing.
type CardTesting struct {
	BIN        string  `yaml:"bin" json:"bin"`
	ValidRatio float64 `yaml:"luhn_valid_ratio" json:"luhn_valid_ratio"`
}

// Scenario es la definicion completa.
type Scenario struct {
	Name               string      `yaml:"name" json:"name"`
	Type               string      `yaml:"type" json:"type"`
	Profile            string      `yaml:"profile" json:"profile"` // perfil de proveedor (generic por defecto): el trafico usa SU API
	Merchant           string      `yaml:"merchant" json:"merchant"`
	Payments           int         `yaml:"payments" json:"payments"`
	Concurrency        int         `yaml:"concurrency" json:"concurrency"`
	RatePerSec         float64     `yaml:"rate_per_sec" json:"rate_per_sec"`
	RatePerMin         float64     `yaml:"rate_per_min" json:"rate_per_min"`         // transacciones por minuto (alternativa a rate_per_sec)
	DurationSeconds    int         `yaml:"duration_seconds" json:"duration_seconds"` // con un ritmo, fija payments = ritmo x duracion
	Arrival            string      `yaml:"arrival" json:"arrival"`                   // constant (def.) | poisson (rafagas, como trafico real)
	Currency           string      `yaml:"currency" json:"currency"`
	Amount             Amount      `yaml:"amount" json:"amount"`
	Cards              []Card      `yaml:"cards" json:"cards"`
	ThreeDSOTP         string      `yaml:"three_ds_otp" json:"three_ds_otp"`
	CardTesting        CardTesting `yaml:"card_testing" json:"card_testing"`
	WebhookWaitSeconds int         `yaml:"webhook_wait_seconds" json:"webhook_wait_seconds"`
	ExpectWebhooks     *bool       `yaml:"expect_webhooks" json:"expect_webhooks"`
	ClientIPs          int         `yaml:"client_ips" json:"client_ips"` // IPs distintas a rotar (0 = una por pago)
	SourceIP           string      `yaml:"source_ip" json:"source_ip"`   // card_testing: IP fija (def. 203.0.113.77)
}

// Parse lee YAML o JSON (JSON es un subconjunto de YAML), rechaza campos desconocidos,
// aplica valores por defecto y valida.
func Parse(data []byte) (*Scenario, error) {
	var s Scenario
	dec := yaml.NewDecoder(bytes.NewReader(data))
	dec.KnownFields(true)
	if err := dec.Decode(&s); err != nil {
		return nil, fmt.Errorf("escenario invalido: %w", err)
	}
	if err := s.resolveRate(); err != nil {
		return nil, err
	}
	s.applyDefaults()
	if err := s.Validate(); err != nil {
		return nil, err
	}
	return &s, nil
}

// Llegadas admitidas.
const (
	ArrivalConstant = "constant"
	ArrivalPoisson  = "poisson"
)

// resolveRate traduce rate_per_min/duration_seconds a rate_per_sec/payments y fija la concurrencia
// por defecto segun el ritmo. Se ejecuta antes de applyDefaults para distinguir "no indicado" de un valor.
// Overrides son valores elegidos en el panel que sustituyen a los del escenario.
type Overrides struct {
	TPM             *float64 // transacciones por minuto
	DurationSeconds *int
	Arrival         string
	Profile         string // perfil de proveedor cuyo driver genera el trafico
	Merchant        string // comercio virtual "1" o "2"
}

// ParseWith es Parse con sustituciones. Si se fija TPM se descartan el ritmo, la concurrencia y (si hay
// duracion) los pagos del YAML, para que se recalculen a partir de lo elegido.
func ParseWith(data []byte, o Overrides) (*Scenario, error) {
	var s Scenario
	dec := yaml.NewDecoder(bytes.NewReader(data))
	dec.KnownFields(true)
	if err := dec.Decode(&s); err != nil {
		return nil, fmt.Errorf("escenario invalido: %w", err)
	}
	if o.TPM != nil {
		s.RatePerMin, s.RatePerSec, s.Concurrency = *o.TPM, 0, 0
	}
	if o.DurationSeconds != nil {
		s.DurationSeconds, s.Payments = *o.DurationSeconds, 0
	}
	if o.Arrival != "" {
		s.Arrival = o.Arrival
	}
	if o.Profile != "" {
		s.Profile = o.Profile
	}
	if o.Merchant != "" {
		s.Merchant = o.Merchant
	}
	if err := s.resolveRate(); err != nil {
		return nil, err
	}
	s.applyDefaults()
	if err := s.Validate(); err != nil {
		return nil, err
	}
	return &s, nil
}

func (s *Scenario) resolveRate() error {
	if s.RatePerMin < 0 || s.RatePerMin > 600000 {
		return errors.New("rate_per_min debe estar entre 0 y 600000")
	}
	if s.DurationSeconds < 0 || s.DurationSeconds > 3600 {
		return errors.New("duration_seconds debe estar entre 0 y 3600")
	}
	if s.RatePerMin > 0 {
		if s.RatePerSec > 0 {
			return errors.New("indica rate_per_min o rate_per_sec, no ambos")
		}
		s.RatePerSec = s.RatePerMin / 60
	}
	if s.DurationSeconds > 0 {
		if s.RatePerSec <= 0 {
			return errors.New("duration_seconds requiere rate_per_min o rate_per_sec")
		}
		if s.Payments != 0 {
			return errors.New("con duration_seconds no indiques payments (se calcula: ritmo x duracion)")
		}
		s.Payments = int(math.Ceil(s.RatePerSec * float64(s.DurationSeconds)))
	}
	if s.Concurrency == 0 && s.RatePerSec > 0 {
		// Ley de Little con margen: con ~1 s de latencia por pago, el ritmo necesita ritmo x 2 trabajadores.
		c := int(math.Ceil(s.RatePerSec*2)) + 4
		if c > 200 {
			c = 200
		}
		s.Concurrency = c
	}
	return nil
}

func (s *Scenario) applyDefaults() {
	if s.Arrival == "" {
		s.Arrival = ArrivalConstant
	}
	if s.Type == "" {
		s.Type = TypePayments
	}
	if s.Name == "" {
		s.Name = s.Type
	}
	if s.Merchant == "" {
		s.Merchant = "1"
	}
	if s.Profile == "" {
		s.Profile = "generic"
	}
	if s.Payments == 0 {
		s.Payments = 1
	}
	if s.Concurrency == 0 {
		s.Concurrency = 1
	}
	if s.Currency == "" {
		s.Currency = "COP"
	}
	if s.Amount.Min == 0 && s.Amount.Max == 0 {
		if s.Type == TypeCardTesting {
			s.Amount = Amount{Min: 100, Max: 500}
		} else {
			s.Amount = Amount{Min: 10000, Max: 10000}
		}
	}
	if s.Amount.Max == 0 {
		s.Amount.Max = s.Amount.Min
	}
	if s.ThreeDSOTP == "" {
		s.ThreeDSOTP = "123456"
	}
	if s.WebhookWaitSeconds == 0 {
		s.WebhookWaitSeconds = 10
	}
	if s.Type == TypePayments && len(s.Cards) == 0 {
		s.Cards = []Card{{PAN: cards.PANApprove, Weight: 1}}
	}
	for i := range s.Cards {
		c := &s.Cards[i]
		if c.Weight == 0 {
			c.Weight = 1
		}
		if c.Exp == "" {
			c.Exp = "12/30"
		}
		if c.CVV == "" {
			c.CVV = "123"
		}
		if c.Name == "" {
			c.Name = "Lab Tester"
		}
	}
	if s.CardTesting.BIN == "" {
		s.CardTesting.BIN = "400000"
	}
	if s.CardTesting.ValidRatio == 0 {
		s.CardTesting.ValidRatio = 0.9
	}
	if s.Type == TypeCardTesting && s.SourceIP == "" {
		s.SourceIP = "203.0.113.77"
	}
	if s.ExpectWebhooks == nil {
		t := true
		s.ExpectWebhooks = &t
	}
}

// Validate comprueba rangos para evitar escenarios abusivos o absurdos.
func (s *Scenario) Validate() error {
	switch s.Type {
	case TypePayments, TypeCardTesting:
	default:
		return fmt.Errorf("type desconocido %q (payments|card_testing)", s.Type)
	}
	if s.Payments < 1 || s.Payments > 100000 {
		return errors.New("payments debe estar entre 1 y 100000")
	}
	if s.Concurrency < 1 || s.Concurrency > 200 {
		return errors.New("concurrency debe estar entre 1 y 200")
	}
	if !profileRe.MatchString(s.Profile) {
		return errors.New("profile invalido (letras minusculas, 3 a 20)")
	}
	if s.Arrival != ArrivalConstant && s.Arrival != ArrivalPoisson {
		return errors.New("arrival debe ser constant o poisson")
	}
	if s.RatePerSec < 0 || s.RatePerSec > 10000 {
		return errors.New("rate_per_sec debe estar entre 0 y 10000")
	}
	if s.Amount.Min < 1 || s.Amount.Max < s.Amount.Min {
		return errors.New("amount: min>=1 y max>=min")
	}
	if len(s.Currency) != 3 {
		return errors.New("currency debe ser ISO 4217 de 3 letras")
	}
	if s.WebhookWaitSeconds < 0 || s.WebhookWaitSeconds > 120 {
		return errors.New("webhook_wait_seconds debe estar entre 0 y 120")
	}
	if s.ClientIPs < 0 || s.ClientIPs > 500 {
		return errors.New("client_ips debe estar entre 0 y 500")
	}
	if s.SourceIP != "" && net.ParseIP(s.SourceIP) == nil {
		return errors.New("source_ip no es una IP valida")
	}
	if s.CardTesting.ValidRatio < 0 || s.CardTesting.ValidRatio > 1 {
		return errors.New("card_testing.luhn_valid_ratio debe estar entre 0 y 1")
	}
	if b := s.CardTesting.BIN; len(b) < 4 || len(b) > 8 || !digits(b) {
		return errors.New("card_testing.bin debe tener 4 a 8 digitos")
	}
	for _, c := range s.Cards {
		if !digits(c.PAN) || len(c.PAN) < 12 || len(c.PAN) > 19 {
			return fmt.Errorf("pan invalido en cards (%d digitos)", len(c.PAN))
		}
		if c.Weight < 0 {
			return errors.New("weight no puede ser negativo")
		}
	}
	return nil
}

var profileRe = regexp.MustCompile(`^[a-z]{3,20}$`)

func digits(s string) bool {
	if s == "" {
		return false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

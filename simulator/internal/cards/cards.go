// Package cards contiene la validacion Luhn y las reglas de tarjetas de prueba.
package cards

import "time"

// Codigos de respuesta ISO 8583 simplificados.
const (
	Approved      = "00"
	Declined      = "05"
	InvalidCard   = "14"
	Insufficient  = "51"
	Expired       = "54"
	IssuerDown    = "91"
	SystemError   = "96"
	ThreeDSNeeded = "1A"
	msgApproved   = "approved"
	msgThreeDS    = "3ds_required"
)

// Tarjetas de prueba del laboratorio (datos falsos).
const (
	PANApprove      = "4242424242424242"
	PANDecline      = "4000000000000002"
	PANInsufficient = "4000000000009995"
	PANExpired      = "4000000000000069"
	PANIssuerDown   = "4000000000000119"
	PANThreeDS      = "4000002500003155"
)

// Tarjetas PUBLICADAS por los proveedores (sus ambientes de prueba) que el adquirente reproduce. Solo se cargan los PAN
// sin conflicto entre proveedores (p. ej. 4111111111111111 aprueba en PlacetoPay y se rechaza en Wompi: no se carga).
// En PayU y Mercado Pago el resultado depende del titular, no del PAN, y lo resuelve el nucleo.
var (
	publishedDecline = map[string]bool{
		"4005580000000040": true, "4110760000000016": true, "4381080000000011": true, "4716375184092180": true, "5367680000000013": true, // PlacetoPay
		"5186059559590568": true, "5186008541233829": true, "5186174110629480": true, // Transbank (Rechazada)
	}
	publishedIssuerDown = map[string]bool{"4110760000000065": true} // PlacetoPay
	publishedThreeDS    = map[string]bool{
		"4110760000000008": true, "4110760000000032": true, "5180300000000047": true, "5292594382060745": true, // PlacetoPay (desafio)
	}
)

// Outcome es el resultado de evaluar una autorizacion.
type Outcome struct {
	Code    string
	Message string
}

// Luhn valida el digito de control. Rechaza vacios, no digitos y longitudes fuera de 12..19.
func Luhn(pan string) bool {
	if len(pan) < 12 || len(pan) > 19 {
		return false
	}
	sum := 0
	double := false
	for i := len(pan) - 1; i >= 0; i-- {
		c := pan[i]
		if c < '0' || c > '9' {
			return false
		}
		d := int(c - '0')
		if double {
			d *= 2
			if d > 9 {
				d -= 9
			}
		}
		sum += d
		double = !double
	}
	return sum%10 == 0
}

// LuhnCheckDigit devuelve el digito que completa body para que sea Luhn-valido.
func LuhnCheckDigit(body string) byte {
	sum := 0
	double := true
	for i := len(body) - 1; i >= 0; i-- {
		d := int(body[i] - '0')
		if double {
			d *= 2
			if d > 9 {
				d -= 9
			}
		}
		sum += d
		double = !double
	}
	return byte('0' + (10-sum%10)%10)
}

// IsExpired indica si la tarjeta vence antes del mes actual (vale hasta el fin del mes de vencimiento).
func IsExpired(month, year int, now time.Time) bool {
	if year < 100 {
		year += 2000
	}
	y, m, _ := now.UTC().Date()
	return year < y || (year == y && month < int(m))
}

// Evaluate aplica las reglas. threeDS es "none" o "challenge_ok".
// El mes debe estar validado (1..12) por quien llama.
func Evaluate(pan string, month, year int, threeDS string, now time.Time) Outcome {
	if !Luhn(pan) {
		return Outcome{InvalidCard, "invalid_card_number"}
	}
	if IsExpired(month, year, now) {
		return Outcome{Expired, "expired_card"}
	}
	switch {
	case publishedDecline[pan]:
		return Outcome{Declined, "do_not_honor"}
	case publishedIssuerDown[pan]:
		return Outcome{IssuerDown, "issuer_unavailable"}
	case publishedThreeDS[pan]:
		if threeDS != "challenge_ok" {
			return Outcome{ThreeDSNeeded, msgThreeDS}
		}
		return Outcome{Approved, msgApproved}
	}
	switch pan {
	case PANDecline:
		return Outcome{Declined, "do_not_honor"}
	case PANInsufficient:
		return Outcome{Insufficient, "insufficient_funds"}
	case PANExpired:
		return Outcome{Expired, "expired_card"}
	case PANIssuerDown:
		return Outcome{IssuerDown, "issuer_unavailable"}
	case PANThreeDS:
		if threeDS != "challenge_ok" {
			return Outcome{ThreeDSNeeded, msgThreeDS}
		}
	}
	return Outcome{Approved, msgApproved}
}

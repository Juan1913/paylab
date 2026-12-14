package issuer

import (
	"sort"
	"strings"
)

// IssuerDef es un emisor FICTICIO con su rango de BIN y parametros de comportamiento.
type IssuerDef struct {
	ID       string
	Name     string
	Country  string // ISO 3166 alfa-2
	Brand    string
	Product  string // debit | credit | mixed
	Prefixes []string
	Profile  Profile
}

// Profile son los parametros ajustables en caliente (env o PATCH /issuer/config).
type Profile struct {
	P50MS       int     `json:"latency_p50_ms"`
	P95MS       int     `json:"latency_p95_ms"`
	ErrorRate   float64 `json:"error_rate"`   // prob. de responder 96
	TimeoutRate float64 `json:"timeout_rate"` // prob. de procesar y NO responder
	Down        bool    `json:"down"`         // la red responde 91 sin procesar
}

// DefaultID atiende todo BIN sin entrada propia (conserva el comportamiento historico: aprueba Luhn valido).
const DefaultID = "generico"

// Issuers es la tabla de laboratorio. Los prefijos usan coincidencia por el prefijo MAS LARGO.
func defaultIssuers() []IssuerDef {
	return []IssuerDef{
		{ID: "andino", Name: "Banco Andino (ficticio)", Country: "CO", Brand: "VISA", Product: "credit",
			Prefixes: []string{"4599", "4242", "4000", "4005", "4110", "4381", "4716"}, Profile: Profile{P50MS: 60, P95MS: 180}},
		{ID: "pacifico", Name: "Banco del Pacifico Sur (ficticio)", Country: "CL", Brand: "MASTERCARD", Product: "debit",
			Prefixes: []string{"5186", "5367", "5180", "5292", "5555"}, Profile: Profile{P50MS: 90, P95MS: 260}},
		{ID: "caribe", Name: "Caribe Financiera (ficticio)", Country: "MX", Brand: "AMEX", Product: "credit",
			Prefixes: []string{"34", "37", "4999"}, Profile: Profile{P50MS: 140, P95MS: 450}},
		{ID: DefaultID, Name: "Emisor generico de laboratorio (ficticio)", Country: "ZZ", Brand: "ANY", Product: "mixed",
			Profile: Profile{P50MS: 80, P95MS: 250}},
	}
}

type binEntry struct {
	prefix string
	id     string
}

func buildIndex(defs []IssuerDef) []binEntry {
	var idx []binEntry
	for _, d := range defs {
		for _, p := range d.Prefixes {
			idx = append(idx, binEntry{p, d.ID})
		}
	}
	sort.Slice(idx, func(i, j int) bool { return len(idx[i].prefix) > len(idx[j].prefix) })
	return idx
}

func resolve(idx []binEntry, pan string) string {
	for _, e := range idx {
		if strings.HasPrefix(pan, e.prefix) {
			return e.id
		}
	}
	return DefaultID
}

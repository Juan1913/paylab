package cards

// Tarjetas de laboratorio del EMISOR (docs/providers/issuer-cards.yaml). Son ficticias y se anaden sin cambiar
// ninguno de los PAN anteriores. Solo estas tarjetas tienen estado (saldo, limites diarios); los PAN de prueba
// clasicos y los publicados por proveedores NO tienen saldo ni limites: su resultado es fijo.

// LabCard describe el comportamiento determinista de una tarjeta de laboratorio del emisor.
type LabCard struct {
	PAN         string
	Note        string
	Force       string // codigo ISO fijo (vacio = decide por saldo/limites)
	Balance     int64  // saldo/cupo inicial en unidades de la moneda (0 con Force = no aplica)
	PerTxnLimit int64  // monto maximo por transaccion (0 = sin limite) -> 61
	DailyAmount int64  // monto diario acumulado maximo (0 = sin limite) -> 61
	DailyCount  int    // transacciones aprobadas por dia UTC (0 = sin limite) -> 65
	ThreeDS     bool   // exige 3DS (1A hasta challenge_ok)
}

const (
	PANPin        = "4599000000000108" // 55
	PANNotPermit  = "4599000000000207" // 57
	PANOverTxn    = "4599000000000306" // 61 si monto > 100000
	PANRestricted = "4599000000000405" // 62
	PANCountLimit = "4599000000000504" // 65 a la 4a aprobada del dia
	PANLost       = "4599000000000603" // 41
	PANStolen     = "4599000000000702" // 43
	PANInvalidTx  = "4599000000000801" // 12
	PANInvalidAmt = "4599000000000900" // 13
	PANTermNotOK  = "4599000000001007" // 58
	PANPinTries   = "4599000000001106" // 75
	PANCredit     = "5186000000000104" // cupo 200000, diario 150000
	PANDebit      = "5186000000000203" // saldo 50000
	PANThreeDSBal = "4599000000001205" // 3DS + saldo 100000
)

// LabCards es la tabla completa, indexada por PAN.
var LabCards = func() map[string]LabCard {
	l := []LabCard{
		{PAN: PANPin, Force: "55", Note: "PIN/credencial incorrecta"},
		{PAN: PANNotPermit, Force: "57", Note: "transaccion no permitida al titular (ecommerce deshabilitado)"},
		{PAN: PANOverTxn, Balance: 10_000_000, PerTxnLimit: 100000, Note: "61 si el monto supera 100000"},
		{PAN: PANRestricted, Force: "62", Note: "tarjeta restringida"},
		{PAN: PANCountLimit, Balance: 10_000_000, DailyCount: 3, Note: "65 a partir de la 4a aprobacion del dia UTC"},
		{PAN: PANLost, Force: "41", Note: "tarjeta perdida"},
		{PAN: PANStolen, Force: "43", Note: "tarjeta robada"},
		{PAN: PANInvalidTx, Force: "12", Note: "transaccion invalida"},
		{PAN: PANInvalidAmt, Force: "13", Note: "monto invalido"},
		{PAN: PANTermNotOK, Force: "58", Note: "transaccion no permitida a la terminal"},
		{PAN: PANPinTries, Force: "75", Note: "intentos de PIN excedidos"},
		{PAN: PANCredit, Balance: 200000, DailyAmount: 150000, Note: "credito: cupo 200000, limite diario 150000 (61); sin cupo 51"},
		{PAN: PANDebit, Balance: 50000, Note: "debito: saldo 50000; monto mayor al saldo disponible -> 51"},
		{PAN: PANThreeDSBal, Balance: 100000, ThreeDS: true, Note: "exige 3DS (OTP 123456) y luego usa saldo 100000"},
	}
	m := make(map[string]LabCard, len(l))
	for _, c := range l {
		m[c.PAN] = c
	}
	return m
}()

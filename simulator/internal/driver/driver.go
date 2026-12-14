// Package driver define como un comercio virtual habla con CADA perfil de proveedor: crea el pago con la API
// de ese proveedor, recorre su pagina alojada, consulta el estado y recibe/verifica sus webhooks. Asi la carga
// que ven tus herramientas (WAF, SIEM, scanners) tiene la forma del trafico real de ese proveedor.
//
// Cada perfil vive en su paquete (driver/<perfil>) y se registra en init() con Register. Los paquetes se enlazan
// con un import en blanco desde driver/all.
package driver

import (
	"context"
	"errors"
	"net/http"
	"net/url"
	"sort"
	"sync"
	"time"
)

// ErrNotImplemented lo devuelven los drivers aun no escritos.
var ErrNotImplemented = errors.New("driver no implementado")

// Estados canonicos que devuelve Status (los mismos del nucleo). Los tres primeros son "pendientes": el
// ejecutor sigue consultando hasta que cambien o venza el plazo.
const (
	StCreated     = "CREATED"
	StPendingAuth = "PENDING_AUTH"
	StThreeDS     = "THREEDS_REQUIRED"
	StApproved    = "APPROVED"
	StDeclined    = "DECLINED"
	StExpired     = "EXPIRED"
	StCancelled   = "CANCELLED"
	StError       = "ERROR"
)

// Pending dice si un estado canonico aun puede cambiar.
func Pending(s string) bool { return s == StCreated || s == StPendingAuth || s == StThreeDS }

// Env es lo que un driver necesita para llamar al nucleo como lo haria un comercio.
type Env struct {
	// HTTP no sigue redirecciones. Lo comparte todo el ejecutor (reutiliza conexiones): no cambies su Transport.
	HTTP *http.Client
	// CoreURL es la base interna del nucleo (p. ej. http://core:8080). Las rutas de cada perfil cuelgan de aqui:
	// <CoreURL>/stripe/v1/..., <CoreURL>/v1/... (generico).
	CoreURL string
}

// Merchant es un comercio virtual de UN perfil. Cred guarda las credenciales leidas del entorno (nunca se registran).
type Merchant struct {
	ID        string            // "1", "2"
	Profile   string            // nombre del perfil
	ReturnURL string            // URL de retorno registrada en el comercio (la atiende merchantsim)
	Cred      map[string]string // credenciales y secretos de webhook del perfil
}

// Order es un pago que el escenario quiere crear.
type Order struct {
	Index     int    // numero de pago dentro de la ejecucion
	RunID     string // identifica la ejecucion (unico por corrida)
	Reference string // referencia del comercio, unica por pago ("SIM-<run>-<n>")
	Amount    int64  // unidades menores (centavos) de la moneda
	Currency  string // ISO 4217
	ReturnURL string // donde vuelve el cliente
	IdemKey   string // clave de idempotencia estable por pago, para los perfiles que la usan
	ClientIP  string // IP del cliente final (solo para llamadas del navegador, NUNCA de las del comercio)
}

// Entry es como el "navegador" entra a la pagina de pago alojada.
type Entry struct {
	Method string     // GET (por defecto) o POST
	URL    string     // pagina alojada o endpoint de entrada; puede traer host publico: el ejecutor lo reescribe al del nucleo
	Form   url.Values // campos del POST (p. ej. token_ws de Transbank)
}

// Created es el resultado de crear el pago.
type Created struct {
	// Ref identifica el pago hacia fuera y DEBE coincidir con lo que Receive devuelve en Event.Ref para el
	// webhook de ese pago (es como se cuentan los webhooks recibidos). Usa el id que el proveedor ve en sus
	// notificaciones (id del recurso, o la referencia del comercio si asi lo envia el proveedor).
	Ref   string
	Entry Entry
	Extra map[string]string // estado privado del driver entre Create, Finish y Status (tokens, ids secundarios)
}

// Inbound es una notificacion HTTP entrante, tal cual llego.
type Inbound struct {
	Header   http.Header
	Query    url.Values
	Body     []byte // cuerpo CRUDO (las firmas se calculan sobre estos bytes)
	RemoteIP string
}

// Event es lo que se registra de un webhook aceptado.
type Event struct {
	Ref     string // pago al que pertenece (ver Created.Ref)
	Type    string
	Status  string // estado canonico si se puede deducir; si no, el del proveedor
	ID      string // id unico del evento: sirve para detectar repeticiones. Vacio = no deduplicar
	Attempt string
}

// Receipt es la respuesta del receptor a una notificacion, segun las reglas del proveedor.
type Receipt struct {
	Code          int    // HTTP a devolver (200/201/204... lo que el proveedor considere "entregado")
	Body          []byte // cuerpo de la respuesta (puede ser vacio)
	ContentType   string
	Event         *Event // nil = rechazada (firma invalida, antigua, mal formada...): no se registra
	Reason        string // motivo del rechazo para el log, sin datos sensibles (p. ej. "invalid_signature", "stale")
	DuplicateCode int    // HTTP a devolver si el evento ya se recibio (0 = el mismo Code)
}

// Driver habla con un perfil de proveedor.
type Driver interface {
	Profile() string

	// Merchants lee del entorno los comercios virtuales del perfil (clave "1", "2"). Sin credenciales: vacio.
	Merchants(getenv func(string) string) map[string]*Merchant

	// Create crea el pago con la API del proveedor, como lo hace un comercio real (autenticacion, cabeceras,
	// cuerpo, idempotencia). Devuelve ademas el codigo HTTP de la llamada (429 se cuenta como "rate limited").
	Create(ctx context.Context, env Env, m *Merchant, o Order) (*Created, int, error)

	// Finish se llama tras recorrer la pagina de pago, con el Location de la redireccion final al comercio
	// ("" si no hubo). Aqui va lo que el comercio debe hacer despues (p. ej. el commit de Transbank o la
	// captura de PayPal). Sin trabajo: return nil.
	Finish(ctx context.Context, env Env, m *Merchant, c *Created, returnLocation string) error

	// Status consulta el pago con la API del proveedor y lo devuelve como estado canonico (constantes de este paquete).
	Status(ctx context.Context, env Env, m *Merchant, c *Created) (string, error)

	// Receive verifica una notificacion con el algoritmo REAL del proveedor (firma, ventana, formato) y decide la
	// respuesta. Es el receptor de referencia que tus propias pruebas de falsificacion y replay atacan.
	Receive(m *Merchant, in *Inbound, now time.Time) Receipt
}

var (
	mu       sync.RWMutex
	registry = map[string]Driver{}
)

// Register da de alta un driver (se llama desde init() de cada paquete de perfil).
func Register(d Driver) {
	mu.Lock()
	defer mu.Unlock()
	registry[d.Profile()] = d
}

// Get devuelve el driver de un perfil.
func Get(profile string) (Driver, bool) {
	mu.RLock()
	defer mu.RUnlock()
	d, ok := registry[profile]
	return d, ok
}

// Profiles lista los perfiles registrados, ordenados.
func Profiles() []string {
	mu.RLock()
	defer mu.RUnlock()
	out := make([]string, 0, len(registry))
	for k := range registry {
		out = append(out, k)
	}
	sort.Strings(out)
	return out
}

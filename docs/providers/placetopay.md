# Ficha de contrato: PlacetoPay (Evertec) WebCheckout / Redirection

Fuente de todo el documento: documentacion oficial publica en https://docs.placetopay.dev (consultada 2026-12-14). Las URLs entre parentesis indican de donde sale cada dato. Lo no confirmado en fuente oficial se marca **NO VERIFICADO**. Uso: emular el CONTRATO en un laboratorio local con datos falsos (sin marca).

Bases (https://docs.placetopay.dev/en/checkout/test-your-integration/):
- Global test `https://checkout-test.placetopay.com`, produccion `https://checkout.placetopay.com`
- Ecuador test `https://checkout-test.placetopay.ec`, prod `https://checkout.placetopay.ec`
- Chile test `https://checkout.test.getnet.cl`, prod `https://checkout.getnet.cl`

Descargas oficiales: OpenAPI https://docs.placetopay.dev/downloads/apis/checkout/en.yaml y Postman https://docs.placetopay.dev/downloads/apis/checkout/en.postman_collection.json (referenciadas en https://docs.placetopay.dev/en/checkout/api/reference/session/). Recomendado usar el YAML como fuente canonica de esquemas.

## 1. Flujo paso a paso
(https://docs.placetopay.dev/en/checkout/how-checkout-works/)
1. El backend del comercio llama Create Session; responde `requestId` y `processUrl`.
2. El comercio guarda el pago ligado a `requestId` con estado inicial PENDING.
3. Redirige al usuario a `processUrl` (Checkout recoge los datos).
4. Checkout procesa pago/suscripcion.
5. El usuario vuelve a `returnUrl`. La redireccion sola NO confirma el pago.
6. El comercio confirma esperando la notificacion asincrona o consultando la sesion.
7. Aplica reglas de negocio segun estado final.
- Al volver el usuario se debe consultar la sesion (getRequestInformation): "Sessions must be queried in order to complete the lifecycle".
- Tras terminar la sesion, reversos, reembolsos, cancelacion de suscripciones y autopay NO aparecen en la consulta; se gestionan con APIs de Payments/Tokens/Autopay (misma URL).
- Seguridad: los endpoints NO deben llamarse desde el navegador (JS/AJAX); solo desde servidor (misma URL).

## 2. Endpoints
(https://docs.placetopay.dev/en/checkout/api/reference/session/)
| Metodo | Ruta | Funcion |
|---|---|---|
| POST | /api/session | Crear sesion |
| POST | /api/session/{requestId} | Consultar sesion |
| POST | /api/session/{requestId}/cancel | Cancelar sesion |
Todos con body JSON que incluye `auth`; `Content-Type: application/json` obligatorio (sin el: "Malformed authentication"; https://docs.placetopay.dev/en/checkout/authentication/).

Otros endpoints mencionados (token, collect/cobro con token, gateway) existen en https://docs.placetopay.dev/en/checkout/api/reference/token/ ; detalle **NO VERIFICADO** en esta ficha.

### Crear sesion - request
Campos (misma URL de session): `auth` (req), `ipAddress` (req, max 46), `userAgent` (req, max 255), `returnUrl` (req, URI max 255), `payment`, `expiration` (date-time, >=5 min tras creacion), `locale` (`^\w{2}\_[A-Z]{2}`, ej. es_CO), `buyer`, `payer`, `subscription`, `fields`, `paymentMethod` (lista separada por comas, ej. `visa,master,pse`), `cancelUrl`, `skipResult` (def. false), `noBuyerFill` (def. false), `type` (`checkin` | `autopay`), `metadata`, `autopay`.
Ejemplo oficial abreviado:
```json
{
  "locale": "es_CO",
  "auth": {"login": "...", "tranKey": "...", "nonce": "...", "seed": "..."},
  "payment": {"reference": "1122334455", "description": "Prueba",
              "amount": {"currency": "USD", "total": 100}},
  "expiration": "2021-12-30T00:00:00-05:00",
  "returnUrl": "https://dnetix.co/p2p/client",
  "ipAddress": "127.0.0.1",
  "userAgent": "Placetopay Sandbox"
}
```
Respuesta 200:
```json
{
  "status": {"status": "OK", "reason": "PC",
             "message": "The request has been processed successfully",
             "date": "2021-11-30T15:08:27-05:00"},
  "requestId": 1,
  "processUrl": "https://checkout-co.placetopay.com/session/1/..."
}
```
Codigos HTTP: 200, 401 (fallo de auth, status FAILED, reason `401` segun OpenAPI https://docs.placetopay.dev/downloads/apis/checkout/en.yaml).
Notas de modalidades (https://docs.placetopay.dev/en/checkout/create-session): pagos parciales `payment.allowPartial=true` (sin impuestos; estados APPROVED_PARTIAL/PARTIAL_EXPIRED); preautorizacion `type: checkin` (total 0 libera el monto); recurrencia (`periodicity`, `interval`, `maxPeriods`, `dueDate`, `notificationUrl` dentro de `recurring`; reintento diario 3 dias solo por fondos); dispersion (montos deben sumar el total); suscripcion requiere opt-in del usuario.

### Consultar sesion
POST /api/session/{requestId} con `{"auth": {...}}`. Respuesta: `requestId`, `status`, `request`, `payment[]` (Transaction), `subscription`, `autopay`. Ejemplo oficial APPROVED (resumido; https://docs.placetopay.dev/downloads/apis/checkout/en.yaml):
```json
{"requestId":1,
 "status":{"status":"APPROVED","reason":"00","message":"The petition has been successfully approved","date":"2021-11-30T15:49:47-05:00"},
 "request":{"locale":"es_CO","payment":{"reference":"1122334455","description":"Test","amount":{"currency":"USD","total":1000},"allowPartial":false,"subscribe":false},
   "returnUrl":"https://redirection.test/home","ipAddress":"127.0.0.1","userAgent":"Placetopay Sandbox","expiration":"2021-12-30T00:00:00-05:00"},
 "payment":[{"status":{"status":"APPROVED","reason":"00","message":"Approved","date":"2021-11-30T15:49:36-05:00"},
   "internalReference":1,"paymentMethod":"visa","paymentMethodName":"Visa","issuerName":"...",
   "amount":{"from":{"currency":"USD","total":1000},"to":{"currency":"USD","total":1000},"factor":1},
   "authorization":"000000","reference":"1122334455","receipt":"241516","franchise":"DF_VS","refunded":false,
   "processorFields":[{"keyword":"bin","value":"411111","displayOn":"none"},{"keyword":"lastDigits","value":"1111","displayOn":"none"}]}],
 "subscription":null}
```
Campos de Transaction: status, internalReference, reference, paymentMethod, paymentMethodName, issuerName, amount, receipt, franchise, refunded, authorization, processorFields, dispersion, agreement, agreementType, discount (OpenAPI yaml).

### Cancelar sesion
POST /api/session/{requestId}/cancel con `auth`. 200 APPROVED; 400 FAILED "ACTION NOT ALLOWED"; 404 FAILED "SESSION NOT FOUND" (session reference). Solo si no hay pagos aprobados ni pendientes de procesamiento. Resultado: sesion REJECTED con reason `MC`, irreversible, la URL deja de estar disponible (https://docs.placetopay.dev/en/checkout/cancel-session). Respuesta: `status` top-level OK/`00`.

## 3. Autenticacion
(https://docs.placetopay.dev/en/checkout/authentication/) - basada en WS-Security UsernameToken Profile 1.1.
- `auth` en TODA peticion: `login` (id publico), `tranKey`, `nonce`, `seed`.
- `seed`: fecha-hora ISO 8601 actual, p.ej. `2023-06-21T09:56:06-05:00`.
- `nonce`: valor aleatorio unico por peticion; se ENVIA en Base64.
- **`tranKey = Base64( SHA-256( nonce_crudo + seed + secretKey ) )`**; el SHA-256 debe ser binario crudo antes de Base64; el hash usa el nonce SIN codificar, y se envia el nonce codificado.
- Vigencia: `seed` dentro de +-5 minutos de la hora del servidor (error 103 si no; la doc dice "within 5 minutes", sin precisar simetria: simetria NO VERIFICADO).
- Errores: 100 UsernameToken ausente; 101 login inexistente; 102 tranKey no coincide; 103 seed fuera de 5 min; 104 sitio inactivo; 105 sitio expirado; 106 credenciales expiradas; 107 UsernameToken mal definido; 200 omitir header SOAP; 10001 contactar soporte.
- Que el servidor rechace nonces repetidos (anti-replay): **NO VERIFICADO** (la doc no lo afirma).
- TLS 1.2 requerido.

## 4. Notificacion (webhook)
(https://docs.placetopay.dev/en/checkout/notification/)
- Placetopay hace HTTP POST a la URL de notificacion cuando la sesion llega a estado final. Como se configura la URL para sesiones normales (campo en sitio vs en request): **NO VERIFICADO** (en el OpenAPI `notificationUrl` solo aparece dentro de `recurring`).
- Body:
```json
{"status": {"status": "APPROVED", "reason": "00", "message": "Transaction approved", "date": "2019-01-01T12:00:00-05:00"},
 "requestId": 1234, "reference": "TEST_123424",
 "signature": "sha256:a1b2c3..."}
```
- Notificaciones de pagos recurrentes: sin `requestId`, con `internalReference` y objeto `recurring` {`tries`, `enabled`}.
- **Firma**: `SHA-256(requestId + status.status + status.date + secretKey)` (concatenacion directa). Si `signature` empieza por `sha256:` se quita el prefijo y se usa SHA-256; sin prefijo es SHA-1 (`SHA-1(requestId + status.status + status.date + secretKey)`), deprecado. Codificacion de salida (hex en minusculas) **NO VERIFICADO** explicitamente en la pagina (el ejemplo parece hex); confirmar contra dnetix/redirection antes de fijarlo.
- Reintentos: NINGUNO. Una sola llamada por notificacion, aunque no haya respuesta, error o timeout.
- Debe: endpoint HTTPS TLS 1.2/1.3; ubicar sesion por `requestId`/`reference`; recalcular y comparar firma; detectar duplicados (estado ya igual o guardar firmas procesadas); responder 2xx rapido y procesar asincrono; migrar a SHA-256.
- El OpenAPI muestra una respuesta FAILED reason `0` "invalid signature" para un endpoint notify (yaml); su funcion exacta: NO VERIFICADO.

## 5. Estados y codigos de razon
Estados de sesion (https://docs.placetopay.dev/en/checkout/how-checkout-works/): PENDING (inicial, reintentos, validacion manual, esperando confirmacion), APPROVED (final), REJECTED (final: cancelada por usuario/comercio o expirada sin pago aprobado), APPROVED_PARTIAL, PARTIAL_EXPIRED (final).
Enum del esquema Status (https://docs.placetopay.dev/downloads/apis/checkout/en.yaml): APPROVED, PENDING, PENDING_CONFIRMATION, REJECTED, APPROVED_PARTIAL, PARTIAL_EXPIRED, FAILED. Ademas `OK` en respuestas de crear/cancelar.
Razones vistas en ejemplos oficiales (no hay tabla/enum oficial; `reason` es libre; fuente yaml): `00` aprobado; `PC` sesion creada; `PT` pendiente; `XN` rechazada (sesion); `65` rechazado (pago); `?C` cancelada por comercio/usuario aborto; `61` monto excede limite del emisor; `P0` aprobacion parcial; `PX` parcial expirado; `0` firma invalida; `401` auth fallida; `request_not_valid`, `transaction_request_error`. `MC` = cancelacion del comercio (https://docs.placetopay.dev/en/checkout/cancel-session). Tabla completa de reason codes: **NO VERIFICADO / no publicada**.
Contraste (repo no oficial de docs, dnetix/redirection Status.php, https://github.com/dnetix/redirection/blob/master/src/Entities/Status.php): constantes OK, FAILED, APPROVED, APPROVED_PARTIAL, REJECTED, PENDING, PENDING_VALIDATION, REFUNDED, ERROR, UNKNOWN (el cliente PHP incluye valores que el yaml no).

## 6. Tarjetas de prueba (solo ambiente test)
(https://docs.placetopay.dev/en/gateway/testing-card/)
Visa: 4110760000000081 aprueba; 4111111111111111 aprueba 3DS-Y; 4110760000000008 aprueba 3DS-C; 4110760000000016 / 4005580000000040 / 4716375184092180 / 4381080000000011 rechazan; 4110760000000032 pendiente -> aprobado (3DS-C); 4110760000000040 pendiente -> rechazado (3DS-A); 4110760000000073 pendiente -> aprobado; 4381080000000003 pendiente -> rechazado; 4110760000000065 lanza excepcion (3DS-N); 4110760000000024 y 4666666666666669 tardan 180 s y aprueban; 4110760000000115 tarda 180 s y rechaza; 4110760000000057 aprueba si monto < 200 USD, si no rechaza; 4556737586899855 aprueba si < 200 USD, si no queda pendiente; 4012888888881881 aprueba solo con venc. 11/28 y CVV 917; 4532034637206853 proceso manual -> rechazado; 4212121212121214 proceso manual -> aprobado.
Mastercard: 5367680000000005 aprueba; 5180300000000005 aprueba 3DS-Y; 5292594382060745 aprueba 3DS-C; 5367680000000013 rechaza; 5180300000000039 rechaza 3DS-N; 5180300000000047 pendiente -> aprobado (3DS-C); 5180300000000054 pendiente -> rechazado (3DS-A).
Amex: 376651001281274 aprueba solo con 06/34 y CVV 4637.
AVS ZIP: 55555 aprobado AVS ok; 44444 aprobado AVS fallido y se reversa; 33333 AVS fallido, reverso rechazado.
OTP: 123456 o 000000 exitosos; en desafio 3DS el codigo aceptado es 12345 (misma URL). Existen mas tarjetas (Visa 30+, otras redes) en la pagina. 3DS Y/C/A/N: Y sin friccion, C desafio, A intento, N no autenticado. Tarjetas ACS adicionales: https://docs.placetopay.dev/en/acs/test-cards/.
Nota: el flujo de Checkout con interfaz de pago hospedada en el ambiente test usa estas mismas tarjetas segun https://docs.placetopay.dev/en/checkout/test-your-integration/.

## 7. Impacto de seguridad
- Expiracion (https://docs.placetopay.dev/en/checkout/expiration): ISO 8601, minimo 5 min tras la creacion; si se omite, 30 min por defecto. Estado al expirar: REJECTED sin pago aprobado / PARTIAL_EXPIRED en parciales (how-checkout-works).
- `returnUrl` no prueba pago: siempre consultar sesion server-side (how-checkout-works).
- Validar notificacion: firma con secretKey, comparacion (recomendado tiempo constante; **no lo indica la doc**), `requestId`/`reference` conocidos, deduplicar; sin reintentos, por tanto el comercio debe conciliar consultando la sesion (la doc exige consultar en el retorno). Validar tambien monto/moneda contra el pedido local (practica recomendada; la doc no lo detalla: **NO VERIFICADO** como requisito oficial).
- Firma de notificacion NO incluye `reference`, monto ni `message`; cubre solo requestId+status+date (derivado de la formula oficial).
- Idempotencia: la unica garantia documentada es en cobro con token (collect): mismos `payment.reference`, total y moneda en 24 h generan un solo cargo (https://docs.placetopay.dev/en/checkout/create-session). Unicidad de `payment.reference` en crear sesion: **NO VERIFICADO**.
- secretKey nunca en cliente/repos; llamadas solo desde servidor; riesgo XSS/intercepcion (how-checkout-works, authentication).
- Cancelacion irreversible; no permitida con pagos aprobados/pendientes (usar reembolso).
- Reloj sincronizado (NTP) por ventana de 5 min del seed.
- Sin mecanismo documentado de firma HMAC con clave distinta: se usa hash con secretKey concatenada.

## Pendiente de confirmar
Formato de salida de la firma (hex/base64), configuracion de notificationUrl de sesion, tabla de reason codes, anti-replay de nonce, unicidad de reference, rutas de refund/reverse en la API de Payments, contenido de las paginas de estados que respondieron 403 al fetch.

## Cierre de puntos abiertos
Consultado 2026-12-14. Fuentes primarias: repo dnetix/redirection (SDK PHP del propio proveedor, `https://github.com/dnetix/redirection`, rama master), OpenAPI oficial `https://docs.placetopay.dev/downloads/apis/checkout/en.yaml`, Postman oficial `https://docs.placetopay.dev/downloads/apis/checkout/en.postman_collection.json` y paginas de docs.placetopay.dev. Version emulada: WebCheckout `/api/session` segun el OpenAPI descargado en esa fecha (la doc no publica numero de version de API).

| Punto | Resultado | Fuente |
|---|---|---|
| Codificacion de la firma de notificacion | CONFIRMADO PARCIAL. Con SHA-1 (sin prefijo) es **hex minuscula de 40 caracteres**: `sha1(requestId . status.status . status.date . tranKey)` (PHP `sha1()` sin `true`) y comparada con `==`. Vectores oficiales: tranKey `024h1IlD`, requestId 83, APPROVED, `2016-10-10T16:39:57-05:00` -> `8fb4beea130ab3e75a1de956bd0213892e0f6839`; requestId 126, REJECTED, `2016-10-12T01:44:37-05:00` -> `554fa6c36bd5d1376b192b8bc3a1e3dd9a01e448`. El SDK NO implementa SHA-256 ni el prefijo `sha256:`; la doc oficial define la formula SHA-256 y el prefijo pero no dice hex/base64. **Decision de laboratorio (inferencia):** `sha256:` + hex minuscula, por analogia con SHA-1 (mismo formato) y porque el ejemplo de la doc usa solo caracteres hex. Se concatenan `requestId` (entero en decimal), `status.status`, `status.date` (cadena EXACTA enviada) y la secretKey, sin separadores. | `src/Message/Notification.php`, `tests/Messages/NotificationTest.php`; https://docs.placetopay.dev/en/checkout/notification/ |
| Autenticacion: hash y formato | CONFIRMADO. `tranKey = Base64(hash_crudo(nonce_crudo + seed + secretKey))`, nonce enviado en Base64, seed = `date('c')`. La doc oficial usa SHA-256; el SDK usa SHA-1 por defecto (`algorithm`, configurable). Vector oficial del SDK (SHA-1): nonce `ifYEPnAcJbpDVR1t` (Base64 `aWZZRVBuQWNKYnBEVlIxdA==`), seed `2016-10-26T21:37:00+00:00`, secreto `ABCD1234` -> `Xi5xrRwrqPU21WE2JI4hyMaCvQ8=`; la misma entrada con SHA-256 da `NDlpEEAIe8sbKZ6mGWQrZwbyBB62J1LcyP/a/o7LRqY=` (calculado independiente con Python). **El lab acepta solo SHA-256** (decision: el SDK historico con SHA-1 es rechazado con 102; si el servidor real acepta SHA-1: NO VERIFICADO). | `src/Carrier/Authentication.php`, `tests/Functionality/AuthenticationTest.php`; https://docs.placetopay.dev/en/checkout/authentication/ |
| Tipo de `requestId` | CONFIRMADO: **entero** (`type: integer`) en la respuesta de crear, en la notificacion (`requestId: integer`), en la ruta de cancel (`type: integer`), y el SDK lo trata como numerico (`i:83`). Los ejemplos oficiales muestran valores pequenos (1, 28, 83, 126), lo que apunta a numeracion secuencial (enumerable). **Decision de laboratorio:** entero aleatorio criptografico en [10^12, 2^53-1] (seguro para JSON/JavaScript), NO secuencial, mapeado a la sesion canonica con `ProviderRefs(profile=placetopay, kind=request)`; toda lectura exige el comercio dueno (otro comercio = inexistente, misma respuesta 404 y evento `session_not_found` scope `other_merchant`). `internalReference` de pagos sigue el mismo criterio. | OpenAPI `en.yaml` (lineas 285, 887-896, 4451) |
| Configuracion de `notificationUrl` en sesiones normales | CONFIRMADO que NO es un campo de createRequest: en el OpenAPI `notificationUrl` solo existe dentro de `payment.recurring`; el SDK (`RedirectRequest.php`) tampoco lo tiene. Se configura fuera del request (sitio). **Decision de laboratorio:** la URL es siempre la registrada del comercio (`PLACETOPAY_n_WEBHOOK_URL`); si un cliente envia `notificationUrl` en el nivel raiz, debe tener el mismo host que la registrada (si no: 400 `request_not_valid`) y de todos modos se ignora su valor. `recurring` no se soporta. | OpenAPI `en.yaml` (lineas 2017-2029); `src/Message/RedirectRequest.php` |
| Funcion de `/api/notify` (respuesta "invalid signature" reason 0) | CONFIRMADO: NO es la notificacion saliente. Es un endpoint interno (`x-internal: true`) con `auth`, `internalReference`, `reference`, `signature` que "permite solicitar el cambio de estado de una transaccion en estado pendiente". Fuera de alcance del lab. | OpenAPI `en.yaml` (lineas 913-985) |
| Formato exacto del cuerpo de notificacion | CONFIRMADO: `{status{status,reason,message,date}, requestId (entero), reference (string), signature}` y el esquema marca los 4 campos como requeridos; `signature` "must be validated on the merchant's server". | OpenAPI `en.yaml` (lineas 4440-4462); `Notification.php` |
| Error de autenticacion: HTTP y cuerpo | CONFIRMADO en ejemplo: HTTP 401 `{"status":{"status":"FAILED","reason":401,"message":"Authentication failed 102","date":...}}`. El SDK confirma `reason` 401. En el lab `reason` va como cadena `"401"`. Sin `Content-Type: application/json`: "Malformed authentication" (doc). | OpenAPI `en.yaml` (299-316); `AuthenticationTest.php` |
| Cancelar: errores 400/404 | CONFIRMADO solo las etiquetas: 400 "FAILED ACTION NOT ALLOWED", 404 "FAILED SESSION NOT FOUND" (la doc no publica el cuerpo ni `reason`). Lab: 400 `request_not_valid` / mensaje `ACTION NOT ALLOWED`; 404 reason `404` / mensaje `SESSION NOT FOUND` (los mismos para consultar). Exito: HTTP 200 `{status{OK,00}, session{... status{REJECTED,MC}}}` (esquema `CancelSessionResponse`). | OpenAPI `en.yaml` (2927-2975); https://docs.placetopay.dev/en/checkout/api/reference/session/ |
| Errores de validacion | CONFIRMADO el formato en otros endpoints: HTTP 400, `status: FAILED`, `reason: request_not_valid`, mensaje descriptivo; ej. `Invalid reference: must be a string between 1 and 32 characters`. `payment.reference`: string 1-32, descrita como "Unique payment reference". | OpenAPI `en.yaml` (1383-1450, 1644-1651) |
| Limites de campos | CONFIRMADO: login max 32, tranKey max 64, nonce max 255, seed max 35 (date-time), ipAddress max 46, userAgent max 255, returnUrl/cancelUrl URI max 255, locale `^\w{2}\_[A-Z]{2}`, expiration max 35 y >= 5 min, description max 255, `amount.total` numero. | OpenAPI `en.yaml` |
| Estados y `reason` | CONFIRMADOS en ejemplos oficiales: APPROVED/`00`, PENDING/`PT`, REJECTED/`XN`, APPROVED_PARTIAL/`P0`, PARTIAL_EXPIRED/`PX`, PENDING_CONFIRMATION/`PT` (nivel pago), cancelacion del comercio REJECTED/`MC`, OK/`PC` al crear, OK/`00` al cancelar. Tabla completa: sigue NO PUBLICADA. SDK: `Status` incluye ademas PENDING_VALIDATION, REFUNDED, ERROR, UNKNOWN. | OpenAPI `en.yaml`; `src/Entities/Status.php` |
| Reintentos | CONFIRMADO (doc): ninguno; una sola llamada aunque no haya respuesta, error o timeout. | https://docs.placetopay.dev/en/checkout/notification/ |
| Simetria de la ventana de 5 min | SIGUE NO VERIFICADO (la doc: "We only allow 5 minutes difference"). Decision: simetrica +-5 min, codigo 103. | authentication |
| Anti-replay de nonce | SIGUE NO VERIFICADO (la doc solo dice "unique per request"). Decision: nonce repetido dentro de la ventana -> rechazado con **102** (codigo no definido para replay; se reutiliza 102 para no inventar uno); solo se registra el nonce tras validar tranKey y seed. Cache en memoria, un nodo. | authentication |
| Unicidad de `payment.reference` | SIGUE NO VERIFICADO el comportamiento. Decision: se rechaza (400) reutilizar una referencia con sesion APPROVED o con pago en curso (PENDING_AUTH/THREEDS_REQUIRED) del mismo comercio; las abiertas sin intento se permiten. | OpenAPI (descripcion) |
| URL de retorno y estado | La doc no define parametros en `returnUrl`; el SDK tampoco los usa. Lab: redireccion a `returnUrl` (o `cancelUrl` si el usuario cancela y existe) SIN parametros; el estado se consulta por API. | how-checkout-works |
| Rutas de refund/reverse, tokens, collect | NO CERRADO: fuera de alcance de este perfil (la API `/api/transaction`, `/api/collect` existen en el OpenAPI y no se emulan). | OpenAPI |
| Paginas que respondieron 403 | NO CERRADO (no hay fuente adicional necesaria para este perfil). | |

### Decisiones de laboratorio y limites del perfil
- Rutas: `POST /placetopay/api/session`, `/placetopay/api/session/{requestId}`, `/placetopay/api/session/{requestId}/cancel`. Solo JSON; `ipAddress`, `userAgent`, `returnUrl` requeridos.
- Variables: `PLACETOPAY_n_LOGIN`, `PLACETOPAY_n_SECRET`, `PLACETOPAY_n_RETURN_HOSTS`, `PLACETOPAY_n_WEBHOOK_URL` o `PLACETOPAY_WEBHOOK_URL` (+`/n`), `PLACETOPAY_n_ACTIVE=false` (sitio inactivo -> 104). Los codigos 105/106 (sitio/credenciales expirados) y 200/10001 no se emulan.
- Montos: `total` decimal con hasta 2 decimales -> unidades menores del nucleo (x100). Monedas: las del nucleo (COP, USD, CLP, MXN, BRL, ARS, PEN).
- Expiracion: por defecto 30 min, minimo 5, maximo 30 dias (maximo = decision del lab). Se fija en `payment_sessions.expires_at` tras crear (UPDATE en la misma transaccion; ver "cambios compartidos" del informe).
- Estados alcanzables: PENDING, APPROVED, REJECTED (XN rechazo/expirada, `?C` cancelada por el usuario, `MC` por el comercio). APPROVED_PARTIAL, PARTIAL_EXPIRED, PENDING_CONFIRMATION y FAILED (respuestas) estan modelados pero el nucleo no genera pagos parciales ni preautorizaciones: `allowPartial`, `type`, `subscription`, `autopay`, `recurring`, `dispersion` se rechazan con 400.
- Razon de expiracion (`XN`) y de rechazo de pago (`XN`) son decision de laboratorio (no hay tabla oficial).
- Notificacion de cancelacion por el comercio: se envia (decision; la doc no lo define).
- 429 con `status.reason` `429` (no definido por el proveedor): IP 300/min, bloqueo por 10 fallos de auth/min por IP, y limite por comercio.
- Receptor de notificaciones debe verificar la firma, `requestId`/`reference` conocidos, deduplicar por firma, y reconciliar consultando la sesion (no hay reintentos).

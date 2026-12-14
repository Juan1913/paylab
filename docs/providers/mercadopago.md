# Ficha de contrato: Mercado Pago (Checkout Pro, Pagos API, Webhooks)

Fecha de investigacion: 2026-12-14. Fuentes: solo documentacion publica de developers de Mercado Pago.
Convencion: **[V]** verificado en pagina oficial leida directamente; **[V-sec]** reportado por busqueda/SDK oficial pero no leido literalmente en la pagina de docs; **NO VERIFICADO** = sin fuente oficial.
Uso: laboratorio local con datos falsos que emula el CONTRATO (no marca).

Abreviaturas de URL base (CO): `DOC=https://www.mercadopago.com.co/developers/es/docs`, `REF=https://www.mercadopago.com.co/developers`.

---

## 1. Flujo completo Checkout Pro (paso a paso)

Fuente: https://www.mercadopago.com.co/developers/es/docs/checkout-pro/overview [V]

Etapas de integracion (backend): crear aplicacion -> ambiente de desarrollo -> crear preferencia -> configurar back_urls -> SDK frontend -> notificaciones -> compras de prueba -> produccion. Paginas: `/developers/es/docs/checkout-pro-preferences/{create-application, create-payment-preference, configure-back-urls, payment-notifications, integration-test/test-purchases, go-to-production}`.

Flujo de runtime:
1. Comercio (backend, access token) `POST https://api.mercadopago.com/checkout/preferences` con items, back_urls, notification_url, external_reference. Recibe `id` (preference_id) e `init_point`. [V] https://www.mercadopago.com.co/developers/en/reference/online-payments/checkout-pro/preferences/create-preference/post
2. Comercio redirige al comprador a `init_point` (o inicializa el SDK frontend con el `id`). [V] (overview)
3. Comprador en el checkout de MP: continua con cuenta o como invitado, elige medio de pago guardado o nuevo, paga. [V] (overview)
4. MP redirige al comprador a `back_urls.success|pending|failure` con query GET (ver seccion 2.3). Con `auto_return` la redireccion es automatica (hasta 40 s) y hay boton "Volver al sitio". [V] https://www.mercadopago.com.co/developers/es/docs/checkout-pro-preferences/configure-back-urls
5. En paralelo/asincrono MP envia POST de webhook a `notification_url` (seccion 4). [V]
6. Comercio responde 200/201 en <22 s y consulta `GET /v1/payments/{data.id}` para obtener el estado real. [V] https://www.mercadopago.com.co/developers/es/docs/your-integrations/notifications/webhooks
7. Pagos offline (p. ej. PSE/Efecty en CO): el comprador vuelve a la URL `pending` y el estado final llega solo por notificacion. [V] (configure-back-urls; test-purchases)

---

## 2. Endpoints y ejemplos

### 2.1 Crear preferencia
`POST https://api.mercadopago.com/checkout/preferences`
Headers: `Authorization: Bearer <ACCESS_TOKEN>`, `Content-Type: application/json`.
Fuente: https://www.mercadopago.com.co/developers/en/reference/online-payments/checkout-pro/preferences/create-preference/post [V]

Campos documentados:
- `items[]` (requerido): `id`, `title`, `quantity`, `unit_price` requeridos; `description`, `picture_url`, `category_id`, `currency_id`, `fiscal_data`, `dimensions` opcionales.
- `back_urls.{success,pending,failure}`: HTTPS obligatorio, URLs http se descartan.
- `auto_return`: `approved` | `all` (con `approved`, redireccion solo para pagos aprobados con tarjeta de credito segun la referencia; la pagina de back-urls dice que `approved` es el valor por defecto).
- `notification_url`: max 248 caracteres, HTTPS; la doc advierte que la URL **no es validada** por MP.
- `external_reference`: max 64, solo letras, numeros, `-` y `_`.
- `expires` (bool), `expiration_date_from/to` (formato `yyyy-MM-dd'T'HH:mm:ssz`).
- `payer`: name, surname, email, phone{area_code,number}, identification{type,number}, address{zip_code,street_name,street_number}, date_created.
- `binary_mode`: aparece solo en la respuesta (aprobado/rechazado unicamente).
- Errores 400 de ejemplo: `invalid_back_urls`, `invalid_payment_methods`, `invalid_expiration_date_to`; 200 ok; 500.

Request (ejemplo de la doc, abreviado):
```json
{
  "items": [{"id":"Sound system","title":"Dummy Title","description":"Dummy description",
             "category_id":"car_electronics","quantity":1,"currency_id":"COP","unit_price":"24.50"}],
  "payer": {"name":"Sofia","surname":"Rodriguez","email":"test@testuser.com","date_created":"2024-04-01T00:00:00Z"},
  "back_urls": {"success":"https://test.com/success","pending":"https://test.com/pending","failure":"https://test.com/failure"},
  "auto_return": "approved",
  "notification_url": "https://notificationurl.com",
  "external_reference": "1643827245",
  "expires": true,
  "expiration_date_from": "2022-11-17T09:37:52.000-04:00",
  "expiration_date_to": "2022-11-17T10:37:52.000-05:00"
}
```
Response (ejemplo de la doc, abreviado):
```json
{
  "collector_id": 202809963,
  "items": [{"title":"Dummy Item","currency_id":"COP","quantity":1,"unit_price":"24.50"}],
  "back_urls": {"success":"https://test.com/success","pending":"https://test.com/pending","failure":"https://test.com/failure"},
  "auto_return": "approved",
  "binary_mode": false,
  "notification_url": "https://notificationurl.com",
  "expires": false,
  "preference_expired": true,
  "id": "202809963-920c288b-4ebb-40be-966f-700250fa5370",
  "init_point": "https://www.mercadopago.com/mla/checkout/start?pref_id=202809963-920c288b-4ebb-40be-966f-700250fa5370",
  "sandbox_init_point": "https://sandbox.mercadopago.com/mla/checkout/pay?pref_id=202809963-920c288b-4ebb-40be-966f-700250fa5370"
}
```
Nota [V]: la doc dice de `sandbox_init_point`: "No uses este parametro; para pruebas usa init_point". El formato real del `id` es `<collector_id>-<uuid>` (ver tambien https://www.mercadopago.com.co/developers/es/docs/checkout-pro-preferences/create-payment-preference, ejemplo `787997534-6dad21a1-...`).

Otros endpoints de preferencia (existencia segun busqueda): `GET/PUT /checkout/preferences/{id}` [V-sec] https://www.mercadopago.com/developers/es/reference/preferences/_checkout_preferences_id/put . Campos exactos: NO VERIFICADO.
Nota: la URL antigua `/developers/es/reference/preferences/_checkout_preferences/post` devuelve 404 (la ruta actual es `/reference/online-payments/checkout-pro/preferences/create-preference/post`).

### 2.2 Obtener pago
`GET https://api.mercadopago.com/v1/payments/{id}` con `Authorization: Bearer <ACCESS_TOKEN>`; `id` numerico.
Fuente: https://www.mercadopago.com.co/developers/es/reference/payments/_payments_id/get [V]

Response 200 (ejemplo de la doc, recortado):
```json
{
  "id": 1, "date_created": "2017-08-31T11:26:38.000Z", "date_approved": "2017-08-31T11:26:38.000Z",
  "date_last_updated": "2017-08-31T11:26:38.000Z", "money_release_date": "2017-09-14T11:26:38.000Z",
  "payment_method": {"data": {"threeds": "NOT_AUTHENTICATED"}, "id": "master", "issuer_id": "12518", "type": "credit_card"},
  "payment_method_id": "master", "payment_type_id": "credit_card",
  "status": "approved", "status_detail": "accredited",
  "currency_id": "COP", "description": "Pago Pizza", "live_mode": false,
  "collector_id": 2,
  "payer": {"id": 123, "email": "test_payer@example.com", "identification": {"type": "NIT", "number": "123456789-0"}, "type": "customer"},
  "metadata": {}, "additional_info": {}, "external_reference": "MP0001",
  "transaction_amount": "24.50", "transaction_amount_refunded": 0, "coupon_amount": 0,
  "transaction_details": {"net_received_amount": 250, "total_paid_amount": "50.00", "overpaid_amount": 0, "installment_amount": 250},
  "captured": false, "binary_mode": false, "installments": 1, "card": {}, "notification_url": ""
}
```
(El ejemplo oficial tiene inconsistencias internas de montos; no tomarlas como regla.)

Errores [V]: 400 code 1 Params Error; 400 code 5 "Must provide your access_token"; 400 code 2001 "misma solicitud en el ultimo minuto"; 400 codes 3000-3030 (tarjeta/accion no valida para el estado); 403 code 4 (sin autorizacion al recurso); 403 code 3002; 404 code 2000 "Payment not found"; 500. 401 por token sin scope `payment` (en create-payment).

### 2.3 Parametros de retorno en back_urls (GET)
Fuente: https://www.mercadopago.com.co/developers/es/docs/checkout-pro-preferences/configure-back-urls [V]
`collection_id`, `collection_status`, `payment_id`, `status`, `external_reference`, `payment_type`, `merchant_order_id`, `preference_id`, `site_id`, `processing_mode`, `merchant_account_id`. La doc solo describe payment_id, status, external_reference, merchant_order_id; el resto aparece solo en el ejemplo. No usar localhost/127.0.0.1 en back_urls (error "Algo ha salido mal").

### 2.4 Crear pago directo (Checkout API, referencia para idempotencia)
`POST https://api.mercadopago.com/v1/payments`. Headers: `X-Idempotency-Key` (obligatorio), `Authorization: Bearer`, `Content-Type: application/json`.
Fuente: https://www.mercadopago.com.ar/developers/es/reference/online-payments/checkout-api-payments/create-payment/post.md [V]
Body requerido: `transaction_amount`, `installments`, `payer.email`, `token` (tarjeta; se descarta tras una compra). Opcionales: `payment_method_id`, `description`, `external_reference` (max 64), `capture`, `binary_mode`, `notification_url`, `additional_info`, `metadata`, `date_of_expiration`, etc.
```json
{"transaction_amount":"24.50","installments":1,"token":"<TOKEN>","description":"Payment for product",
 "external_reference":"MP0001","capture":false,"payer":{"email":"test_payer@example.com","type":"customer","identification":{"type":"DNI","number":"12345678"}}}
```
Respuesta de ejemplo: `{"id":20359978,"status":"approved","status_detail":"accredited","payment_method_id":"master","payment_type_id":"credit_card","currency_id":"ARS","transaction_amount":"24.50","external_reference":"MP0001","installments":1,"collector_id":448876418}`.
(Checkout Pro no requiere crearlo; lo hace MP. Se documenta por su contrato de estados/idempotencia.)

---

## 3. Autenticacion y credenciales

Fuente: https://www.mercadopago.com.co/developers/es/docs/checkout-pro-preferences/additional-content/credentials [V]
- **Public Key**: frontend (consultar medios de pago, cifrar tarjeta). Unica clave admisible en el lado publico.
- **Access Token**: privada, solo backend. "Nunca debera ser expuesta en un parametro o del lado publico". Enviar por header `Authorization: Bearer`, no por query param.
- **Client ID / Client Secret**: otro par de credenciales (uso no detallado en esa pagina; OAuth para terceros / marketplace).
- Credenciales de **prueba** (se generan al crear la aplicacion) y de **produccion**. Renovar credenciales de produccion afecta integraciones activas. Se pueden compartir credenciales hasta 10 veces y revocar el acceso.
- Prefijos (`APP_USR-`, `TEST-`): la pagina de credenciales NO los documenta. En test-accounts se dice que el access token de pruebas de Checkout Pro "empieza con APP_USR" [V] https://www.mercadopago.com.co/developers/es/docs/checkout-pro-preferences/test-accounts. Formato completo del token: NO VERIFICADO.
- Clave secreta de webhook: distinta del access token; se genera por aplicacion en Tus integraciones > Webhooks > Configurar notificacion; "no tiene plazo de caducidad", renovacion recomendada (boton Restablecer). [V] https://www.mercadopago.com.co/developers/es/docs/your-integrations/notifications/webhooks

---

## 4. Webhooks / IPN

### 4.1 Formato
Fuente: https://www.mercadopago.com.co/developers/es/docs/your-integrations/notifications/webhooks [V]
`HTTP POST` JSON a `notification_url` (o URL de Tus integraciones; la de la preferencia/pago tiene prioridad). Ejemplo oficial:
```json
{"id":12345,"live_mode":true,"type":"payment","date_created":"2015-03-25T10:04:58.396-04:00",
 "user_id":44444,"api_version":"v1","action":"payment.created","data":{"id":"999999999"}}
```
Query params de ejemplo: `?data.id=123456&type=payment`. Headers: `x-signature: ts=1704908010,v1=<hex64>` y `x-request-id`. Tras recibir, se consulta el recurso (`GET https://api.mercadopago.com/v1/payments/[ID]`). El body es solo un aviso, no confiar en el estado que traiga. Para identificar vendedores: agregar `?cliente=<nombre>` a la URL. IPs de origen para allowlist: no publicadas en esa pagina -> NO VERIFICADO.

### 4.2 Verificacion de x-signature (manifest)
- La pagina oficial de docs, leida directamente, describe la clave, el header y los validadores de SDK (`WebhookSignatureValidator.validate({xSignature, xRequestId, dataId: req.query['data.id'], secret})`) pero el texto de la pestana "Sin SDKs" no se obtuvo en las lecturas. Por tanto el manifest se marca **[V-sec]**: confirmado por (a) busqueda que cita las docs oficiales y (b) el codigo del SDK oficial Go `mercadopago/sdk-go` v1.14.0 `pkg/webhook/webhook.go` (https://raw.githubusercontent.com/mercadopago/sdk-go/v1.14.0/pkg/webhook/webhook.go ; doc https://pkg.go.dev/github.com/mercadopago/sdk-go/pkg/webhook).
- Algoritmo [V-sec]:
  1. Parsear `x-signature`: separar por `,`, cada parte por el primer `=`: `ts` y `v1`.
  2. `data.id` se toma del **query string** (`data.id`), no del body (las firmas de SDK reciben `req.query['data.id']`).
  3. Manifest: `id:<data.id>;request-id:<x-request-id>;ts:<ts>;` (orden id, request-id, ts; separador `;`; punto y coma final incluido).
  4. Si `data.id` o `x-request-id` no estan presentes, se omite ese par del manifest (SDK Go: si vacios se omiten; la nota oficial segun busqueda dice lo mismo).
  5. Si `data.id` es alfanumerico se envia en minusculas (nota de las docs segun busqueda). El SDK Go documenta el lowercase pero su codigo NO lo aplica (discrepancia comentario/codigo) -> normalizar a minusculas es la lectura de la doc; comportamiento exacto: NO VERIFICADO.
  6. `HMAC-SHA256(key = clave secreta del webhook, message = manifest)`, digest en hex minuscula; comparar con `v1` (SDK Go: comparacion en tiempo constante, `hmac.Equal`).
  7. Tolerancia de timestamp: el SDK Go la tiene desactivada por defecto (opcional `WithTolerance`). Unidad de `ts`: el ejemplo oficial `ts=1742505638683` (13 digitos) sugiere milisegundos; otro ejemplo `ts=1704908010` es de segundos. Unidad canonica y ventana recomendada: NO VERIFICADO.
- Empty `x-request-id`: fuentes terceras discrepan (omitir par vs. dejar vacio); seguir el SDK oficial (omitir). Calidad: NO VERIFICADO oficialmente en doc.
- Pseudocodigo del laboratorio (derivado, no copia de formula oficial):
```
manifest = ""
if data_id:    manifest += f"id:{data_id.lower()};"
if request_id: manifest += f"request-id:{request_id};"
manifest += f"ts:{ts};"
expected = hmac_sha256_hex(secret, manifest); valid = constant_time_eq(expected, v1)
```

### 4.3 Reintentos y respuesta
Fuente: webhooks (CO) y https://www.mercadopago.com.co/developers/es/docs/checkout-pro-preferences/payment-notifications [V]
- Responder `200` o `201`; espera maxima **22 segundos**.
- Reintento cada 15 minutos hasta recibir respuesta; "despues del tercer intento el plazo sera prorrogado, pero los envios continuaran". El diagrama de la pagina muestra demoras crecientes: 0 min, 15 min, 30 min, 6 h, 48 h, luego 96 h. (El detalle del diagrama proviene del resumen del extractor; limite total de reintentos: NO VERIFICADO.)
- Validador SDK ejemplo responde 401 si la firma es invalida.

### 4.4 IPN (legado)
Fuente: https://www.mercadopago.com.co/developers/es/docs/your-integrations/notifications/ipn [V]
POST con query params `topic` (`payment`, `chargebacks`, `merchant_order`, `point_integration_ipn`) e `id`. Se consulta `GET /v1/payments/[ID]` o `GET /merchant_orders/[ID]`. Mismo 200/201, 22 s, reintento 15 min. IPN **no permite validar origen con la clave secreta** (aunque incluya `x-signature`); "van a ser descontinuadas"; se recomienda migrar a webhooks. Webhooks ya envian merchant_order y chargebacks.

---

## 5. Estados y status_detail

Fuente: https://www.mercadopago.com.co/developers/es/reference/payments/_payments_id/get [V]

`status`: `pending`, `approved`, `authorized` (pendiente de captura), `in_process`, `in_mediation`, `rejected` (puede reintentar), `cancelled`, `refunded`, `charged_back`.

`status_detail` (agrupado):
- Aprobado: `accredited`, `pending_capture`.
- Reembolso/mediacion: `partially_refunded`, `refunded`, `bpp_refunded`, `bpp_covered`, `partially_bpp_refunded`, `partially_bpp_covered`.
- Cancelacion: `by_collector`, `by_payer`, `by_admin`, `expired`.
- Pendiente: `pending_challenge`, `pending_review_manual`, `pending_waiting_transfer`, `pending_waiting_payment`, `pending_waiting_for_remedy`, `pending_contingency`, `pending_provider_response`, `offline_process`, `deferred_retry`.
- Contracargo: `in_process`, `settled`, `reimbursed`.
- Rechazo tarjeta: familia `cc_rejected_*` (datos incorrectos, tarjeta inhabilitada, fondos insuficientes, falla 3DS, riesgo alto, limite de intentos, etc.; el listado exacto de sufijos no se obtuvo -> NO VERIFICADO).
- Otros rechazos: `rejected_high_risk`, `rejected_insufficient_data`, `rejected_by_bank`, `rejected_by_regulations`, `rejected_by_biz_rule`, `payer_unavailable`, `rejected_other_reason`, `insufficient_amount`, `bank_rejected`, `bank_error`.

Matriz de transiciones permitidas entre estados: NO VERIFICADO (no publicada en las paginas leidas).

---

## 6. Datos de prueba publicados

Fuente: https://www.mercadopago.com.co/developers/es/docs/checkout-pro-preferences/integration-test/test-purchases [V]
Tarjetas (CVV `123`, vencimiento `11/30`):
| Tipo | Marca | Numero |
|---|---|---|
| Credito | Mastercard | 5254 1336 7440 3564 |
| Credito | Visa | 4013 5406 8274 6260 |
| Debito | Visa | 4912 6840 6309 1904 |

Nombre del titular que fuerza el resultado: `APRO` aprobado (doc `123456789`); `OTHE` rechazo error general (doc `123456789`); `CONT` pendiente; `CALL` rechazo validar para autorizar; `FUND` importe insuficiente; `SECU` CVV invalido; `EXPI` fecha de vencimiento; `FORM` error de formulario; `CARD` falta card_number; `INST` cuotas invalidas; `DUPL` pago duplicado; `LOCK` tarjeta deshabilitada; `CTNA` tipo de tarjeta no permitido; `ATTE` intentos de PIN excedidos; `BLAC` lista negra; `UNSU` no soportado; `TEST` aplica regla de montos (rangos: NO VERIFICADO).
La pagina no publica la columna status/status_detail por codigo (mapeo exacto: NO VERIFICADO; inferirlo es hipotesis del lab). Para otros documentos por tipo (CC/NIT en CO): NO VERIFICADO. PSE/Efecty de prueba terminan en `pending`.

Usuarios de prueba: https://www.mercadopago.com.co/developers/es/docs/checkout-pro-preferences/test-accounts [V]
- Vendedor (se crea al crear la app de Checkout Pro), Comprador, Integrador (marketplace). Creacion manual en Tus integraciones > Cuentas de prueba.
- Max 15 cuentas a la vez, no se pueden eliminar, pais no editable, comprador y vendedor del mismo pais; saldo ficticio editable; codigo de 6 digitos para verificacion por e-mail; compras en ventana de incognito.

---

## 7. Detalles con impacto de seguridad

1. **Idempotencia**: `X-Idempotency-Key` obligatorio en Payments y Refunds (anuncio 2023-01-04; obligatorio en sandbox para integraciones nuevas desde 2024-01-09 segun la nota). Valor unico, p. ej. UUID v4; reenviar la misma clave en un reintento devuelve el pago ya creado sin duplicar. Fuentes: https://www.mercadopago.com.co/developers/en/docs/wallet-connect/payment-flow/idempotency [V: formato y proposito]; https://www.mercadopago.com.co/developers/en/news/2023/01/04/Idempotency-key-usage-will-be-mandatory [V-sec]. **NO VERIFICADO**: ventana de validez de la clave, comportamiento con misma clave y cuerpo distinto, codigos de error propios (la doc solo menciona el error 2001 "misma solicitud en el ultimo minuto" en GET payments).
2. **Que debe validar el comercio**: (a) firma x-signature con la clave secreta (solo webhooks, no IPN); (b) consultar `GET /v1/payments/{id}` con su access token y decidir sobre `status`/`status_detail` de esa respuesta, no sobre el body del webhook ni sobre los query params de back_urls (`status`, `payment_id` los controla el navegador del comprador); (c) comparar `external_reference`, `transaction_amount`, `currency_id` con el pedido propio (la doc no impone esta comprobacion; es buena practica del lab); (d) manejar duplicados/reordenamiento (reintentos y estados multiples por pago).
3. `notification_url` no es validada por MP; debe ser HTTPS y <=248 caracteres. back_urls HTTPS; la URL de la preferencia/pago prevalece sobre la de Tus integraciones.
4. El access token nunca en frontend ni query string; clave secreta del webhook separada y rotable.
5. Replay: el SDK no verifica `ts` por defecto; ventana de tolerancia recomendada por MP: NO VERIFICADO.
6. `live_mode` en el body distingue produccion/prueba; los pagos de prueba usan credenciales de prueba (`live_mode:false` en ejemplo de GET).
7. Pendiente `sandbox_init_point`: la doc indica no usarlo.

## 8. Pendiente / NO VERIFICADO (resumen)
Texto literal de la pestana "Sin SDKs" del manifest (se uso SDK Go + busqueda), unidad de `ts`, tolerancia, lowercase real, request-id vacio, IPs de MP, limite total de reintentos, ventana y semantica de errores de idempotencia, mapeo codigo de titular -> status_detail, rangos de `TEST`, sufijos `cc_rejected_*`, formato exacto del access token, campos de GET/PUT de preferencia, matriz de transiciones de estado.

---

## Cierre de puntos abiertos

Fecha: 2026-12-14. Perfil implementado: `mercadopago` (prefijo `/mercadopago`, variables `MERCADOPAGO_*`, API emulada: cuerpo de webhook `api_version: "v1"`, Payments `/v1/payments`, Preferences `/checkout/preferences`). Leyenda: **CERRADO** = fuente primaria; **DECISION DE LAB** = no hay fuente primaria, decision explicita.

| Punto | Resultado | Fuente / decision |
|---|---|---|
| Plantilla literal del manifest | CERRADO: `id:[data.id_url];request-id:[x-request-id_header];ts:[ts_header];` (`_url` = query param, `_header` = cabecera; `ts` sale de `x-signature`). Coincide con el SDK Go (`id`, `request-id`, `ts`, separador `;`, `;` final). | Docs oficiales (pagina de notificaciones/opcional, EN) https://www.mercadopago.com.br/developers/en/docs/checkout-pro-preferences/additional-settings/optional-notifications.md ; SDK https://raw.githubusercontent.com/mercadopago/sdk-go/v1.14.0/pkg/webhook/webhook.go . La pestana "Sin SDKs" de la pagina `.../notifications/webhooks` no se entrega en el texto (se leyo vacia) |
| Unidad de `ts` | CERRADO: milisegundos ("the notification timestamp (in milliseconds)"). El SDK Go lo parsea como int64 en ms. El ejemplo `ts=1704908010` de la pagina CO es solo ilustrativo. | Docs EN (URL anterior) y SDK Go |
| Tolerancia de `ts` | El SDK Go la tiene desactivada por defecto (opcional `WithTolerance`, compara |now-ts| en ms **despues** de validar la firma). La doc no fija ventana. **DECISION DE LAB**: el receptor de referencia rechaza |now-ts| > 300 000 ms (5 min), y detecta replays por (x-request-id, x-signature). | SDK Go; ventana = decision de lab |
| Minusculas de `data.id` | CERRADO (lectura de la doc): si `data.id` es alfanumerico en mayusculas se convierte a minusculas antes del manifest; los ejemplos de codigo de la doc lo aplican (`strtolower`). El SDK Go **documenta** pero **no aplica** el lowercase (discrepancia comentario/codigo): se sigue la doc oficial. Los ids de pago del lab son numericos, asi que no cambia el resultado en la practica; la funcion lo aplica y esta probada. | Docs EN (URL anterior); SDK Go (discrepancia) |
| `x-request-id` ausente | CERRADO: si `data.id` o `x-request-id` no estan presentes se eliminan del manifest antes del HMAC; `ts` siempre va. | Docs EN; SDK Go (`xRequestID` vacio omite el par) |
| Algoritmo | HMAC-SHA256, clave = clave secreta del webhook, hex minuscula, comparacion en tiempo constante. | Docs; SDK Go (`hmac.Equal`) |
| Vector oficial | No hay vector oficial publicado con clave conocida (el `v1` de la doc no trae su secreto). **DECISION DE LAB**: vectores calculados con un HMAC independiente (Python `hmac`) sobre el manifest literal, en `MercadoPagoUnitTests`; ademas el humo verifica con un receptor Python que no comparte codigo con el Java. | tests + `scripts/profile-smoke/mercadopago_receiver.py` |
| Calendario de reintentos | Texto oficial: 22 s de espera, 200/201 = recibido, "cada 15 minutos... despues del tercer intento el plazo sera prorrogado pero los envios continuaran". El diagrama 0/15 min/30 min/6 h/48 h/96 h no esta en el texto leido (viene de la ficha). **DECISION DE LAB**: intentos a +0, +15 min, +30 min, +6 h, +48 h, +96 h desde el primer envio (esperas entre intentos 900, 900, 19 800, 151 200, 172 800 s; 6 intentos en total) y despues `FAILED`. Es coherente con "cada 15 min hasta el tercero". | https://www.mercadopago.com.co/developers/es/docs/your-integrations/notifications/webhooks |
| Entregado | CERRADO: solo 200 o 201 (otro 2xx, p. ej. 202, cuenta como no recibido y reintenta; el 409 que el nucleo acepta por defecto NO cuenta). Timeout 22 s: el `RestClient` compartido del nucleo usa 5 s (mas estricto; ver cambios compartidos). | docs webhooks |
| Ventana de idempotencia de `X-Idempotency-Key` | No publicada (las paginas de idempotencia y la noticia de 2023 no la dicen). **DECISION DE LAB**: 24 h por comercio. | https://www.mercadopago.com.co/developers/en/docs/wallet-connect/payment-flow/idempotency ; https://www.mercadopago.com.co/developers/en/news/2023/01/04/Idempotency-key-usage-will-be-mandatory |
| Misma clave, mismo cuerpo | CERRADO: "If the payment has already been created, your information is returned without creating a new payment". Lab: devuelve el pago existente (estado actual) con 201, sin duplicar. | https://www.mercadopago.com.ar/developers/en/docs/wallet-connect-legacy/payment-flow/idempotency/introduction |
| Misma clave, cuerpo distinto | No documentado. **DECISION DE LAB**: 422 `{"message":"Idempotency key already used.","error":"unprocessable_entity","status":422}` (el mensaje aparece citado en una pagina de respuestas de idempotencia de MP Brasil, no leida literalmente). | decision de lab |
| Falta de `X-Idempotency-Key` | CERRADO: 400, codigo 4292 "Header X-Idempotency-Key can't be null". | https://www.mercadopago.com.ar/developers/es/reference/online-payments/checkout-api-payments/create-payment/post.md |
| Codigo de exito de crear pago | La tabla de la referencia dice 200 pero su introduccion dice "estado 201"; el lab devuelve 201 (tambien en preferencias, por simetria). **DECISION DE LAB** | misma referencia |
| `status_detail` `cc_rejected_*` | CERRADO (lista): 3ds_mandatory, bad_filled_card_number, bad_filled_date, bad_filled_other, bad_filled_security_code, blacklist, call_for_authorize, card_disabled, duplicated_payment, high_risk, insufficient_amount, invalid_installments, max_attempts, other_reason, time_out; ademas `pending_challenge`, `pending_contingency`, `pending_waiting_payment`, `by_collector`, `by_payer`, `expired`, `accredited`. No hay `cc_rejected_3ds_challenge` verificado: el OTP 3DS fallido se mapea a `cc_rejected_other_reason` (**DECISION DE LAB**). | referencia create-payment (enumeraciones); https://www.mercadopago.com.ar/developers/en/docs/additional-content/how-tos/payment-rejections |
| Mapeo titular -> status/status_detail | NO publicado por MP. **DECISION DE LAB**: el resultado lo decide el PAN del adquirente simulado (codigo 05 -> other_reason, 51 -> insufficient_amount, 54 -> bad_filled_date, FR -> high_risk, 91/96 -> in_process/pending_contingency, 3DS -> pending_challenge); `mercadopago-cards.yaml` asocia cada titular publicado con la tarjeta del simulador que reproduce su efecto mas cercano. | `docs/providers/mercadopago-cards.yaml` |
| Formato del access token | NO VERIFICADO oficialmente. **DECISION DE LAB**: `LAB-<collector_id numerico 6..12>-<32 hex>`; el collector_id localiza al comercio y se compara el SHA-256 del token completo en tiempo constante. Llave publica `LAB-PUB-<collector_id>-<32 hex>`. | decision de lab |
| Cuerpo del 401 por token invalido | No documentado para `/v1/payments`. **DECISION DE LAB**: `{"message":"Invalid access token","error":"unauthorized","status":401,"cause":[]}` (forma message/error/status/cause usada por MP). Sin cabecera `Authorization`: 403 (la referencia documenta 403 "blocked_by PolicyAgent" por falta de la cabecera). | referencia create-payment (403) |
| Formato de errores 4xx | message/error/status/cause[{code,description}] con los codigos numericos de la ficha (2000 not found, 4292, 4037 monto, 4033 cuotas, 4050 email, 4000 token, 2006 token no encontrado, 2077 captura diferida, 4020 notification_url, 3000 accion no valida). El mapeo exacto de mensajes es aproximado. | referencia create-payment (codigos `errorKey`) |
| `notification_url` | La doc: max 248, HTTPS, no validada por MP. **DECISION DE LAB**: el origen (esquema+host+puerto) debe ser el del webhook registrado del comercio (se admite http porque el receptor del lab es interno); la entrega va SIEMPRE a la URL registrada (+`?data.id=<id>&type=payment`), nunca a la del request. | guia sec. 4 |
| `back_urls` | HTTPS obligatorio en el real (las http se descartan). Lab: solo hosts registrados del comercio (mismo criterio que `SessionService`), http/https; con `auto_return` se exige `back_urls.success`. | docs configure-back-urls |
| `sandbox_init_point` | La doc dice no usarlo. Lab: igual que `init_point` (pagina alojada del nucleo). | ficha 2.1 |
| Tokens de tarjeta | `POST /mercadopago/v1/card_tokens?public_key=` es una **adicion de laboratorio** (la API real tiene un endpoint equivalente que no se verifico aqui): el PAN va directo a `CardVault.tokenize`, el CVV se valida y se descarta; token firmado `<tok>.<exp>.<titular>.<mac>`, ligado al comercio, 30 min, un solo uso. | decision de lab |
| IPs de origen de MP | NO VERIFICADO; no aplica al lab. | - |
| Matriz de transiciones, rangos de `TEST`, campos de GET/PUT de preferencia | Siguen NO VERIFICADO (el lab devuelve lo que guardo al crear; PUT de preferencia no implementado; `TEST` aprueba). | - |

### Alcance implementado y limites conocidos
- Rutas: `POST/GET /mercadopago/checkout/preferences[/{id}]`, `POST /mercadopago/v1/payments`, `GET|PUT /mercadopago/v1/payments/{id}` (PUT solo `status=cancelled`), `POST /mercadopago/v1/card_tokens`.
- Id de pago numerico de 11 digitos, aleatorio (no secuencial), asignado al pagar (Checkout Pro) o al crear (API), un pago por sesion.
- Webhook: cuerpo `{action, api_version, data:{id}, date_created, id, live_mode, type, user_id}`, query `data.id` y `type`, cabeceras `x-signature` y `x-request-id` (UUID nuevo por intento, firma con `ts` fresco). `payment.created` en el primer evento de pago, `payment.updated` despues. Cancelar/expirar una preferencia sin pago no notifica (no existe pago).
- El nucleo no soporta reembolsos, captura diferida, varios intentos sobre la misma preferencia tras un rechazo (un rechazo cierra la sesion), ni `expiration_date_to` por preferencia (TTL fijo de 30 min): el lab acepta y valida esos campos pero no los aplica.
- Importe maximo 999 999,99 (limite del nucleo: 99 999 999 unidades menores); montos en unidades mayores con 2 decimales.
- Las paginas de pago y 3DS son las del nucleo; el retorno a `back_urls` lleva `payment_id`, `status`, etc. como datos informativos: confirmar siempre con `GET /v1/payments/{id}`.

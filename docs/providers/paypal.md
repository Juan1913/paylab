# Ficha de proveedor: PayPal (REST, Orders v2 + Webhooks)

Fecha de investigacion: 2026-12-14. Fuente unica: documentacion publica oficial de PayPal.
Uso: referencia del CONTRATO de API para un laboratorio local con datos falsos (seguridad defensiva). No se copia marca.

Convencion: cada dato lleva su URL de origen. Lo no confirmado se marca **NO VERIFICADO**. Los ejemplos JSON son ilustrativos y construidos a partir de los esquemas oficiales (con valores falsos); los nombres de campo, enums y limites salen del schema oficial salvo indicacion.

Fuentes principales:
- [S1] https://developer.paypal.com/api/rest/authentication/
- [S2] https://developer.paypal.com/docs/api/orders/v2/ (indice) y esquema OpenAPI 3.2 v2.36: https://developer.paypal.com/api/orders/v2/schema.json
- [S3] https://developer.paypal.com/api/rest/webhooks/
- [S4] https://developer.paypal.com/api/rest/webhooks/rest/ (guia de integracion)
- [S5] https://developer.paypal.com/api/webhooks/v1/schema.json (esquema OpenAPI de Webhooks v1)
- [S6] https://developer.paypal.com/api/rest/webhooks/event-names/
- [S7] https://developer.paypal.com/api/rest/requests/ (cabeceras, idempotencia, URLs base)
- [S8] https://developer.paypal.com/tools/sandbox/

## 1. URLs base

| Entorno | URL | Fuente |
|---|---|---|
| Sandbox | `https://api-m.sandbox.paypal.com` | [S7], [S2] (servers) |
| Live | `https://api-m.paypal.com` | [S7] |

Nota: la pagina de autenticacion [S1] solo muestra el endpoint sandbox; el live sale de [S7].

## 2. Autenticacion: OAuth2 client_credentials

Fuente: [S1].

- `POST {base}/v1/oauth2/token`
- Autenticacion HTTP Basic con `CLIENT_ID:CLIENT_SECRET` en Base64.
- `Content-Type: application/x-www-form-urlencoded`
- Cuerpo: `grant_type=client_credentials`
- Respuesta con campos: `scope`, `access_token`, `token_type` (`Bearer`), `app_id`, `expires_in` (el ejemplo oficial muestra 31668 s), `nonce`.
- Llamadas posteriores: `Authorization: Bearer ACCESS-TOKEN`.
- Cuando expira, se vuelve a llamar a `/v1/oauth2/token`; la pagina no describe refresh token. [S1]

Ejemplo (valores falsos):

```http
POST /v1/oauth2/token HTTP/1.1
Host: api-m.sandbox.paypal.com
Authorization: Basic <base64(FAKE_CLIENT_ID:FAKE_SECRET)>
Content-Type: application/x-www-form-urlencoded

grant_type=client_credentials
```
```json
{
  "scope": "https://uri.paypal.com/services/payments/payment ...",
  "access_token": "A21AA_FAKE_TOKEN",
  "token_type": "Bearer",
  "app_id": "APP-FAKE0000000",
  "expires_in": 32400,
  "nonce": "2026-12-14T10:00:00Z_fake"
}
```
(El valor de `expires_in` del ejemplo propio es inventado para el laboratorio; el oficial muestra 31668.)

NO VERIFICADO: formato de error exacto del endpoint token (p. ej. `invalid_client`), lista concreta de scopes, limites de tasa del endpoint.

## 3. Cabeceras relevantes (Orders)

Fuente: [S2] (components.parameters), [S7].

| Cabecera | Detalle |
|---|---|
| `Authorization` | `Bearer <token>` |
| `PayPal-Request-Id` | Opcional; string 1 a 10000 caracteres; ID unico generado por el cliente; el ejemplo oficial es un UUID. |
| `Prefer` | `return=minimal` (por defecto: `id`, `status` y links HATEOAS) o `return=representation` (recurso completo). |
| `PayPal-Auth-Assertion` | JWT del comerciante, para actuar en su nombre (plataformas/marketplaces). |
| `PayPal-Client-Metadata-Id` | GUID de FraudNet para decisiones de riesgo. |
| `PayPal-Partner-Attribution-Id` | Codigo BN de partner (max 36 caracteres). |

### Idempotencia (PayPal-Request-Id)

Fuente [S7]: el servidor guarda el ID "por un periodo de tiempo"; permite reintentar llamadas POST tras timeouts o HTTP 500 sin duplicar la accion. Ejemplo oficial: reembolso de una captura, reintentable con el mismo ID hasta 45 dias.
NO VERIFICADO: el periodo de retencion especifico para `POST /v2/checkout/orders`, `/capture` y `/authorize` (la pagina solo da 45 dias para el ejemplo de reembolso); que respuesta exacta devuelve el servidor al repetir un ID con cuerpo distinto.

## 4. Orders API v2: endpoints

Fuente: indice [S2] y esquema JSON [S2-schema].

| Metodo | Ruta | Funcion |
|---|---|---|
| POST | `/v2/checkout/orders` | Crear orden |
| GET | `/v2/checkout/orders/{id}` | Consultar orden |
| PATCH | `/v2/checkout/orders/{id}` | Modificar orden en estado `CREATED` o `APPROVED` |
| POST | `/v2/checkout/orders/{id}/confirm-payment-source` | Confirmar con un payment source |
| POST | `/v2/checkout/orders/{id}/authorize` | Autorizar |
| POST | `/v2/checkout/orders/{id}/capture` | Capturar |
| POST | `/v2/checkout/orders/{id}/track` | Agregar seguimiento |
| PATCH | `/v2/checkout/orders/{id}/trackers/{tracker_id}` | Actualizar/cancelar seguimiento |
| POST | `/v2/checkout/orders/order-update-callback` | Callback de actualizacion (documentado aparte) |
| GET | `/v2/checkout/callback/certs/{cert_id}` | Certificado PEM X.509 para verificar callbacks |

### 4.1 Crear orden

Campos requeridos del cuerpo: `intent` y `purchase_units` (1 a 10 elementos). [S2-schema, order_request]
`intent`: `CAPTURE` (cobro inmediato tras la aprobacion) o `AUTHORIZE` (retiene fondos; no soportado con mas de un `purchase_unit`). Las autorizaciones se recomienda capturarlas en 3 dias y estan disponibles hasta 29 dias; tras los 3 dias hay que re-autorizar. [S2-schema, checkout_payment_intent]
`payment_source.paypal.experience_context` (esquema `paypal_wallet_experience_context`): `brand_name` (1-127), `locale`, `shipping_preference` (`GET_FROM_FILE` por defecto, `NO_SHIPPING`, `SET_PROVIDED_ADDRESS`), `contact_preference`, `user_action` (`CONTINUE` por defecto, `PAY_NOW`), `landing_page` (`LOGIN`, `GUEST_CHECKOUT`, `NO_PREFERENCE` por defecto, `BILLING`), `return_url` (redireccion tras aprobar), `cancel_url` (redireccion tras cancelar). [S2-schema]
El campo `application_context` (con `return_url`/`cancel_url`) existe en `order_request`. [S2-schema]

Ejemplo de solicitud (valores falsos; estructura basada en el esquema):

```http
POST /v2/checkout/orders
Authorization: Bearer A21AA_FAKE_TOKEN
Content-Type: application/json
PayPal-Request-Id: 7b92603e-77ed-4896-8e78-5dea2050476a
Prefer: return=representation
```
```json
{
  "intent": "CAPTURE",
  "purchase_units": [
    { "reference_id": "pedido-0001",
      "amount": { "currency_code": "USD", "value": "10.00" } }
  ],
  "payment_source": {
    "paypal": {
      "experience_context": {
        "return_url": "https://tienda.local/return",
        "cancel_url": "https://tienda.local/cancel",
        "user_action": "PAY_NOW",
        "shipping_preference": "NO_SHIPPING"
      }
    }
  }
}
```

Respuesta ilustrativa (NO VERIFICADO el literal exacto de la respuesta real; los nombres `id`, `status`, `links[].href/rel/method` son del esquema):

```json
{
  "id": "5O190127TN364715T",
  "status": "PAYER_ACTION_REQUIRED",
  "links": [
    { "href": "https://api-m.sandbox.paypal.com/v2/checkout/orders/5O190127TN364715T", "rel": "self", "method": "GET" },
    { "href": "https://www.sandbox.paypal.com/checkoutnow?token=5O190127TN364715T", "rel": "payer-action", "method": "GET" }
  ]
}
```
Sobre el `rel` del enlace de aprobacion: la doc de captura dice textualmente "redirected to the rel:approve URL that was returned in the HATEOAS links" y el estado `PAYER_ACTION_REQUIRED` indica redirigir al enlace `rel: payer-action`. [S2-schema, order_status y descripcion de capture]. NO VERIFICADO: cuando exactamente se devuelve `approve` frente a `payer-action` segun el payment source. El ejemplo de error de captura en el esquema muestra un link `payer-action` con forma `https://www.paypal.com/checkoutnow?token=...` [S2-schema].

### 4.2 Aprobacion (redireccion del comprador)

El comprador es redirigido al enlace de aprobacion, inicia sesion/paga en PayPal y vuelve a `return_url` (o `cancel_url`). Para capturar, el comprador debe haber aprobado la orden o se debe enviar un `payment_source` valido. [S2-schema, descripcion de capture]
NO VERIFICADO: los parametros que PayPal agrega a `return_url` (p. ej. `token`, `PayerID`) — no confirmados en las paginas consultadas.

### 4.3 Capturar

`POST /v2/checkout/orders/{id}/capture`, cuerpo opcional (`payment_source`). Respuestas documentadas: 200, 201, 202, 207, 400, 401, 403, 404, 409, 422, 500. [S2-schema]
Error 422 documentado: `UNPROCESSABLE_ENTITY` con `details[].issue = "PAYER_ACTION_REQUIRED"` (requisito PSD2 SCA), y otro 422 al capturar una orden con `intent=AUTHORIZE` (accion no coincide con la intencion). [S2-schema, ejemplos]

Estructura de error ilustrada (tomada del ejemplo oficial):
```json
{
  "name": "UNPROCESSABLE_ENTITY",
  "details": [{ "issue": "PAYER_ACTION_REQUIRED",
    "description": "Transaction cannot complete successfully, instruct the buyer to return to PayPal." }],
  "message": "The requested action could not be performed, semantically incorrect, or failed business validation.",
  "debug_id": "f63fbc340a6ce",
  "links": [{ "href": "https://developer.paypal.com/api/orders/v2/#error-PAYER_ACTION_REQUIRED", "rel": "information_link", "method": "GET" }]
}
```

Respuesta de captura exitosa (forma conocida: `purchase_units[].payments.captures[]` con `status` segun la doc de `COMPLETED`). NO VERIFICADO el literal completo; el laboratorio debe modelarlo con `id`, `status`, `amount`, `final_capture`, `links`.

### 4.4 Autorizar

`POST /v2/checkout/orders/{id}/authorize` para ordenes con `intent=AUTHORIZE`. Luego la captura de la autorizacion se hace via Payments API (`/v2/payments/authorizations/{id}/capture`). NO VERIFICADO en esta investigacion: ruta, cuerpo y respuesta de la Payments API v2 (no se consulto https://developer.paypal.com/docs/api/payments/v2/).
El evento `PAYMENT.AUTHORIZATION.VOIDED` indica autorizacion anulada por vencer los 30 dias o manualmente [S6]. Nota de discrepancia: el esquema de Orders habla de 3 dias de honor y hasta 29 dias capturable; el listado de eventos habla de periodo de 30 dias. Se documentan ambas tal cual.

## 5. Estados

### Orden (`order_status`) [S2-schema]
- `CREATED`: orden creada con el contexto indicado.
- `SAVED`: guardada; sigue en progreso hasta una captura con `final_capture=true` para todas las purchase units.
- `APPROVED`: el cliente aprobo el pago (wallet PayPal u otra forma).
- `VOIDED`: todas las purchase units anuladas.
- `COMPLETED`: se cumplio la intencion y se creo un recurso `payments`. Advertencia oficial: verificar `purchase_units[].payments.captures[].status` antes de entregar el pedido, porque un COMPLETED puede indicar autorizado, capturado o rechazado.
- `PAYER_ACTION_REQUIRED`: requiere accion del pagador (p. ej. 3DS); redirigir al link `payer-action`.

Transiciones (inferencia de laboratorio, no tabla oficial): CREATED -> (PAYER_ACTION_REQUIRED) -> APPROVED -> COMPLETED; VOIDED; SAVED. NO VERIFICADO: diagrama oficial de transiciones.

### Captura (`capture_status`) [S2-schema]
`COMPLETED`, `DECLINED`, `PARTIALLY_REFUNDED`, `PENDING` (ver `status.details`), `REFUNDED`, `FAILED`.

### Autorizacion (`authorization_status`) [S2-schema]
`CREATED`, `CAPTURED`, `DENIED`, `PARTIALLY_CAPTURED`, `VOIDED`, `PENDING`.

## 6. Webhooks

Fuentes: [S3], [S4], [S5], [S6].

### 6.1 Configuracion y entrega
- Hasta 10 URLs de webhook por app; suscripcion por tipo de evento o `*`. [S3]
- El listener debe ser HTTPS en el puerto 443 y responder 2xx. Cualquier no-2xx provoca reintento: hasta 25 veces durante 3 dias; luego se marca Failed y se puede reenviar manualmente desde el panel. [S3], [S4]
- NO VERIFICADO: timeout de respuesta, rangos de IP de origen (la guia dice expresamente que no los especifica).

### 6.2 Cabeceras de entrega
`PAYPAL-TRANSMISSION-ID`, `PAYPAL-TRANSMISSION-TIME` (RFC 3339), `PAYPAL-TRANSMISSION-SIG`, `PAYPAL-CERT-URL`, `PAYPAL-AUTH-ALGO` (ej. `SHA256withRSA`). [S5, descripciones de los campos del request de verificacion; esquema Orders, components.parameters]. Nota: la guia [S4] nombra solo cuatro de ellas y pone `auth_algo: SHA256withRSA` en el cuerpo del postback; la cabecera AUTH-ALGO aparece en la descripcion del esquema [S5].
Ejemplo de URL de certificado en el esquema: `https://api-m.paypal.com/v1/notifications/certs/CERT-1234567890`. [S2-schema]

### 6.3 Verificacion por postback
`POST /v1/notifications/verify-webhook-signature` [S5]. Campos requeridos: `auth_algo`, `cert_url`, `transmission_id`, `transmission_sig`, `transmission_time`, `webhook_id`, `webhook_event`. Respuesta: `{"verification_status": "SUCCESS" | "FAILURE"}`. [S5]
Limites del esquema: `transmission_id` max 50; `transmission_sig` max 500; `cert_url` max 500; `webhook_id` max 50, alfanumerico. [S5]
Advertencia oficial: `webhook_event` debe reenviarse "exactamente como se recibio". [S4]

```json
{
  "auth_algo": "SHA256withRSA",
  "cert_url": "https://api-m.sandbox.paypal.com/v1/notifications/certs/CERT-FAKE",
  "transmission_id": "69cd13f0-d67a-11e5-baa3-778b53f4ae55",
  "transmission_sig": "FAKE_BASE64_SIG==",
  "transmission_time": "2016-02-18T20:01:35Z",
  "webhook_id": "FAKEWEBHOOKID123",
  "webhook_event": { "id": "WH-FAKE", "event_type": "PAYMENT.CAPTURE.COMPLETED", "resource": {} }
}
```
Respuesta: `{"verification_status":"SUCCESS"}`.

### 6.4 Verificacion offline [S4]
- Cadena firmada: `transmissionId|timeStamp|webhookId|crc32`.
- `crc32` = CRC32 del cuerpo HTTP crudo, en decimal (obligatorio usar el cuerpo crudo original).
- `webhookId` no viene en cabeceras ni cuerpo: sale de la configuracion de la suscripcion.
- La clave publica sale del certificado en `PAYPAL-CERT-URL` (descargar y cachear); se valida la firma de `PAYPAL-TRANSMISSION-SIG` contra la cadena.
- La pagina NO describe validacion de cadena de certificados. NO VERIFICADO: validacion de cadena/CA, lista blanca de dominio de `cert_url`. Recomendacion defensiva propia (no oficial): aceptar solo `cert_url` HTTPS cuyo host pertenezca a dominios de PayPal.
- NO VERIFICADO: formato de la firma (se asume Base64 de SHA256withRSA por `auth_algo`; el ejemplo de [S2-schema] luce Base64).

### 6.5 Eventos relevantes [S6]
- `CHECKOUT.ORDER.APPROVED`: el comprador aprobo la orden.
- `CHECKOUT.ORDER.COMPLETED`: orden procesada (solo marketplaces/plataformas).
- `CHECKOUT.PAYMENT-APPROVAL.REVERSED`: problema tras la aprobacion y antes de la captura.
- `PAYMENT.AUTHORIZATION.CREATED`, `PAYMENT.AUTHORIZATION.VOIDED`.
- `PAYMENT.CAPTURE.COMPLETED`, `PAYMENT.CAPTURE.PENDING`, `PAYMENT.CAPTURE.REFUNDED`.
- `PAYMENT.CAPTURE.DENIED` figura en la tabla v1; el equivalente v2 es `PAYMENT.CAPTURE.DECLINED`. [S6]
- NO VERIFICADO: `PAYMENT.CAPTURE.REVERSED` (no aparecio en el extracto obtenido).

Estructura del evento (campos del esquema `event`) [S5]: `id`, `create_time`, `resource_type`, `event_version`, `event_type`, `summary`, `resource_version`, `resource`, `links`.

```json
{
  "id": "WH-FAKE-0001",
  "create_time": "2026-12-14T10:00:00Z",
  "resource_type": "capture",
  "event_version": "1.0",
  "event_type": "PAYMENT.CAPTURE.COMPLETED",
  "summary": "Payment completed for $ 10.00 USD",
  "resource_version": "2.0",
  "resource": { "id": "FAKECAPTURE1", "status": "COMPLETED",
                "amount": { "currency_code": "USD", "value": "10.00" } },
  "links": []
}
```
(Los valores de `resource_type`, `summary` y contenido de `resource` son ilustrativos: NO VERIFICADO el literal real.)

## 7. Sandbox y pruebas

- Sandbox: entorno virtual con la misma funcionalidad de API que live; cuentas personal/business creadas en https://developer.paypal.com/developer/accounts; sitio de prueba https://www.sandbox.paypal.com/. Limitaciones: cierre de cuenta, estados de cuenta mensuales, preferencias de envio guardadas, PayPal Shops. [S8]
- Simulador de webhooks: genera eventos mock que no pertenecen a ninguna app; para verificar firma de eventos mock el webhook ID es la cadena `WEBHOOK_ID`; el postback de verificacion NO esta soportado para eventos mock. [S4]
- `POST /v1/notifications/simulate-event`: campos `event_type` (requerido, max 50), `webhook_id` o `url` (uno de los dos), `resource_version`. [S5]
- Eventos reales de sandbox: suscribir la URL a una app sandbox y disparar el evento desde una integracion. [S4]
- Cabecera `PayPal-Mock-Response` para simular errores: aparece listada en la pagina de requests [S7], pero NO VERIFICADO su formato ni valores (no se obtuvo el detalle).
- NO VERIFICADO: tarjetas de prueba y datos de cuentas de prueba (la pagina no las cubre).

## 8. Escenarios de prueba para el laboratorio

1. Flujo feliz CAPTURE: token -> crear orden -> redirigir -> aprobar -> capturar -> webhook `PAYMENT.CAPTURE.COMPLETED`.
2. Flujo AUTHORIZE: crear -> aprobar -> authorize -> (captura posterior) ; probar `capture` sobre orden AUTHORIZE y esperar 422 por intencion incorrecta. [S2-schema]
3. Idempotencia: repetir POST crear orden con mismo `PayPal-Request-Id` (espera: mismo resultado, sin orden duplicada); mismo ID con cuerpo distinto (comportamiento NO VERIFICADO, parametrizar).
4. Capturar sin aprobacion -> error; capturar dos veces -> comportamiento de segunda captura NO VERIFICADO (modelar 422/409 como hipotesis).
5. 422 `PAYER_ACTION_REQUIRED` (3DS/SCA). [S2-schema]
6. Orden `COMPLETED` con captura `DECLINED`/`PENDING`: el sistema NO debe entregar. [S2-schema]
7. Webhook: firma valida, firma alterada, cuerpo re-serializado (CRC32 distinto), `transmission_id` repetido (replay), `cert_url` ajeno a PayPal, `webhook_id` incorrecto, entrega duplicada por reintentos, respuesta no-2xx que dispara reintentos.
8. Token expirado -> 401 (codigo 401 listado en las respuestas del esquema) y renovacion. [S2-schema]
9. Eventos fuera de orden (p. ej. `CAPTURE.REFUNDED` antes de `COMPLETED`).

## 9. Impacto de seguridad

- Verificar siempre la firma del webhook; sin ella no se puede validar que el emisor sea PayPal. [S3]
- Usar el cuerpo crudo para CRC32 y para el postback; re-serializar el JSON rompe la verificacion. [S4]
- Entrega at-least-once con hasta 25 reintentos en 3 dias [S3]: manejar deduplicacion por `id` del evento (practica recomendada; la deduplicacion no esta descrita en las fuentes).
- Riesgo SSRF/descarga de certificado: `cert_url` viene en una cabecera controlable por un atacante; validar host/esquema antes de descargar (recomendacion propia; las fuentes no describen validacion de cadena).
- Replay: la firma cubre `transmissionId` y `timeStamp`; una ventana de tolerancia temporal y registro de IDs vistos es practica defensiva propia, NO descrita oficialmente.
- No fiarse del retorno del navegador (`return_url`): confirmar el estado en servidor via GET de la orden o por webhook; verificar `captures[].status` antes de entregar. [S2-schema]
- Comprobar importe, moneda y `purchase_units` del lado servidor para evitar manipulacion de montos.
- Proteger `client_secret` y tokens (Basic auth sobre HTTPS; Bearer nunca en URL/logs). [S1]
- Usar `PayPal-Request-Id` estable por intento de negocio para evitar doble cobro en reintentos. [S7]
- Mantener mock de datos falsos; no usar credenciales reales en el laboratorio.

## 10. Resumen (verificado / pendiente)

1. Verificado: OAuth2 `POST /v1/oauth2/token`, Basic, `grant_type=client_credentials`, respuesta con access_token/expires_in/app_id/nonce.
2. Verificado: URLs base sandbox `api-m.sandbox.paypal.com` y live `api-m.paypal.com`.
3. Verificado: Orders v2 (create/get/patch/confirm-payment-source/authorize/capture/track) con rutas del indice oficial.
4. Verificado: enums de estado de orden, captura y autorizacion, e `intent` CAPTURE/AUTHORIZE (esquema OpenAPI 2.36).
5. Verificado: `PayPal-Request-Id` (1-10000 chars; reintentos tras timeout/500; 45 dias en el ejemplo de reembolso) y `Prefer`.
6. Verificado: verify-webhook-signature (7 campos, `SUCCESS`/`FAILURE`), cadena offline `id|time|webhookId|crc32` con CRC32 decimal del cuerpo crudo.
7. Verificado: reintentos 25 veces/3 dias, HTTPS 443, 10 URLs por app, simulador y `WEBHOOK_ID` (sin postback para mocks).
8. Verificado: eventos CHECKOUT.ORDER.APPROVED, PAYMENT.CAPTURE.COMPLETED/PENDING/REFUNDED, AUTHORIZATION.CREATED/VOIDED.
9. Pendiente (NO VERIFICADO): rel `approve` vs `payer-action` exacto, parametros de `return_url`, Payments API de capturas/autorizaciones, validacion de cadena de certificado, retencion de idempotencia en Orders, `PayPal-Mock-Response`, tarjetas de prueba, timeouts/IP de webhooks, respuesta literal de capture.
10. Los ejemplos JSON de respuesta son ilustrativos con datos falsos; los campos y enums se tomaron del esquema oficial.

## Cierre de puntos abiertos

Fecha: 2026-12-14. Perfil implementado: `paypal` (prefijo `/paypal`, variables `PAYPAL_*`). Version emulada: Orders v2 (esquema OpenAPI 2.36), Payments v2 y Webhooks v1. Cada fila indica si el cierre es por fuente primaria o decision de laboratorio (DL).

| Punto | Resultado | Fuente / decision |
|---|---|---|
| `rel` del enlace de aprobacion (`approve` vs `payer-action`) | CON `payment_source` en la creacion: estado `PAYER_ACTION_REQUIRED` y enlace `payer-action` (flujo de un paso). SIN `payment_source`: estado `CREATED` y enlaces `approve`, `update` (PATCH) y `capture`/`authorize` (flujo de dos pasos). La guia dice "no fijar un rel concreto": el cliente debe buscar el que exista. En el lab ambos apuntan a la pagina alojada del nucleo (`/checkout/{sesion}?t=...`), no a `checkoutnow`. | https://developer.paypal.com/api/rest/integration/orders-api/v1-v2-migration ; https://developer.paypal.com/api/rest/integration/orders-api/api-use-cases/standard.md ; https://developer.paypal.com/api/orders/v2/schema.json (ejemplos con `payer-action` y `approve`) |
| Parametros anadidos a `return_url` | Orders v2: NO documentados en las paginas consultadas. Confirmados `token` (id de la orden) y `PayerID` solo para el flujo archivado Express Checkout. DL: aprobada -> `return_url?token=<ORDER_ID>&PayerID=<13 car. [0-9A-Z]>`; cancelada/rechazada/expirada -> `cancel_url` (o `return_url`) con solo `token`. `PayerID` es estable por sesion (derivado) y coincide con `payer.payer_id` del GET. El estado en la redireccion es informativo. | https://developer.paypal.com/docs/archive/express-checkout/ec-initiate-payment/ (legacy); DL para Orders v2 |
| Retencion de `PayPal-Request-Id` | No documentada para Orders; el unico dato oficial es 45 dias (ejemplo de reembolso). DL: 45 dias para crear/capturar/autorizar/capturar-autorizacion/void/reembolso; se limpia cada 10 s tras vencer. Se guarda solo la respuesta 2xx; el alcance es (comercio, metodo+ruta, Request-Id). Longitud 1..10000 (esquema; en la practica manda el limite de cabeceras del servidor). | https://developer.paypal.com/api/rest/requests/ ; DL |
| Mismo `PayPal-Request-Id` con cuerpo distinto | No documentado. DL: `422 UNPROCESSABLE_ENTITY` con `details[0].issue = DUPLICATE_REQUEST_ID` (evento `paypal_idempotency_conflict`). El cuerpo se compara en forma canonica (orden de claves y espacios no cuentan). Mismo id y mismo cuerpo: devuelve la respuesta original (mismo status y mismo recurso, sin duplicar). | DL |
| Discrepancia 3 / 29 / 30 dias de la autorizacion | Orders: honor de 3 dias (fondos garantizados), capturable hasta 29 dias; la lista de eventos habla de 30 dias para `PAYMENT.AUTHORIZATION.VOIDED`. DL que las concilia: `[0,3d)` honrada; `[3d,29d)` capturable sin garantia; `expiration_time` = creacion + 29 d y desde ahi capturar da `422 AUTHORIZATION_EXPIRED`; a los 30 d un barrido la anula (`VOIDED`) y emite `PAYMENT.AUTHORIZATION.VOIDED`. | https://developer.paypal.com/api/orders/v2/schema.json (checkout_payment_intent) ; https://developer.paypal.com/api/rest/webhooks/event-names/ ; DL |
| Calendario de reintentos de webhook (25 en 3 dias) | Oficial: no 2xx -> hasta 25 reintentos durante 3 dias, luego Failed; el intervalo NO esta publicado. DL: 25 reintentos tras el primer intento: +1 min, +5, +10, +15, +30, +60, +60 min y 18 reintentos repartidos en el resto, sumando exactamente 259200 s (3 d). Solo 2xx cuenta como entregado (409, 3xx y 5xx reintentan). Cada intento se vuelve a firmar (`PAYPAL-TRANSMISSION-ID` y hora nuevos) con el mismo cuerpo y el mismo `id` de evento `WH-...`. | https://developer.paypal.com/api/rest/webhooks/ ; https://developer.paypal.com/api/rest/webhooks/rest/ ; DL |
| `PayPal-Mock-Response` | Formato confirmado: JSON `{"mock_application_codes":"<NOMBRE_DEL_ERROR>"}`; soportado en Orders (crear, actualizar, mostrar, autorizar, capturar) y Payments (mostrar/capturar/anular autorizacion, mostrar captura, reembolsar, mostrar reembolso); sin valor devuelve la respuesta real. Lista de codigos: DL (sin efectos sobre el estado): `INSTRUMENT_DECLINED`, `TRANSACTION_REFUSED`, `PAYER_ACTION_REQUIRED`, `ORDER_NOT_APPROVED`, `ORDER_ALREADY_CAPTURED`, `ORDER_ALREADY_AUTHORIZED`, `DUPLICATE_INVOICE_ID`, `AUTHORIZATION_VOIDED`, `CAPTURE_FULLY_REFUNDED` -> 422 con ese `issue`; `INTERNAL_SERVER_ERROR` -> 500; `PENDING_CAPTURE` (extension del lab) -> la captura queda `PENDING` y pasa a `COMPLETED` a los `PAYPAL_PENDING_CAPTURE_SECONDS` (30) emitiendo `PAYMENT.CAPTURE.PENDING` y luego `PAYMENT.CAPTURE.COMPLETED`. Cabecera mal formada o codigo desconocido -> 400. Se desactiva con `PAYPAL_MOCK_ENABLED=false`. | https://developer.paypal.com/tools/sandbox/negative-testing/request-headers/ ; DL |
| Respuesta de captura | `purchase_units[].payments.captures[]` con `id`, `status`, `amount`, `final_capture`, `seller_protection`, `create_time`, `update_time`, `links` (`self`, `refund`, `up`); en PENDING `status_details.reason = PENDING_REVIEW`. Por defecto capture/authorize devuelven la representacion y crear la forma minima (`id`,`status`,`links`); `Prefer` la cambia. | https://developer.paypal.com/api/payments/v2/schema.json (ejemplos de capture/authorization/refund) ; DL (valores por defecto de `Prefer`) |
| Payments API v2 | Rutas: `GET /v2/payments/authorizations/{id}`, `POST .../capture` (cuerpo opcional: `amount`, `final_capture`, `invoice_id`, `note_to_payer`), `POST .../void` (204; 200 con `Prefer: return=representation`), `GET /v2/payments/captures/{id}`, `POST .../refund` (201), `GET /v2/payments/refunds/{id}`. Los nombres de `issue` propios de estas rutas (`AUTHORIZATION_VOIDED`, `AUTHORIZATION_ALREADY_CAPTURED`, `PREVIOUSLY_VOIDED`, `AUTHORIZATION_AMOUNT_EXCEEDED`, `AUTHORIZATION_EXPIRED`, `REFUND_AMOUNT_EXCEEDED`, `CAPTURE_FULLY_REFUNDED`, `INVALID_CAPTURE_STATUS`) son DL. No se implementa `reauthorize`. | https://developer.paypal.com/docs/api/payments/v2/ ; DL |
| Codigos de error de Orders | Confirmados en la guia oficial de troubleshooting: `ORDER_ALREADY_CAPTURED`, `ORDER_NOT_APPROVED`, `INVALID_RESOURCE_ID`; en el esquema: `PAYER_ACTION_REQUIRED`, `INVALID_ARRAY_MIN_ITEMS`, `MISSING_REQUIRED_PARAMETER`, `INVALID_PARAMETER_SYNTAX`. DL (nombres plausibles, no verificados): `ACTION_DOES_NOT_MATCH_INTENT` (captura sobre orden AUTHORIZE y viceversa; el esquema documenta el 422 pero el ejemplo no se leyo entero), `ORDER_ALREADY_AUTHORIZED`, `DUPLICATE_REQUEST_ID`, `DECIMAL_PRECISION`, `CURRENCY_NOT_SUPPORTED`, `AMOUNT_MISMATCH`, `PAYMENT_SOURCE_NOT_SUPPORTED`. Formato de error `{name, message, debug_id, details[{field,location,issue,description}], links}`. | https://developer.paypal.com/api/rest/integration/orders-api/troubleshooting ; https://developer.paypal.com/api/orders/v2/schema.json |
| Error del endpoint token | No documentado. DL: `401 {"error":"invalid_client","error_description":"Client Authentication failed"}`, `400 unsupported_grant_type`, `429 rate_limited`. Token opaco `A21AA...` con `expires_in` 900 s (DL; el oficial muestra 31668/32400), vida limitada en memoria (hash SHA-256 como clave), limpieza cada 60 s, maximo 50 tokens activos por comercio. Autenticacion de la API: Bearer en cabecera (nunca en la URL). | https://developer.paypal.com/api/rest/authentication/ ; DL |
| Validacion de cadena de certificados / `cert_url` | La guia oficial no describe validacion de cadena. DL: certificado X.509 AUTOFIRMADO de laboratorio (RSA-2048, SHA256withRSA, 825 dias), generado al arrancar y solo en memoria; se sirve en `GET /paypal/certs/CERT-xxxxxxxx-xxxxxxxx-xxxxxxxx.pem` y esa es la `PAYPAL-CERT-URL` (base configurable `PAYPAL_CERT_BASE_URL`, en el lab `http://edge:8080`; HTTP porque el lab no usa TLS). Cada reinicio genera un par nuevo (las entregas se firman con el vigente). El receptor independiente (Python) descarga el PEM, comprueba que el host este en su lista blanca (anti-SSRF, analogo a los dominios de PayPal), vigencia y autofirma, y verifica RSA PKCS#1 v1.5 con aritmetica entera. | https://developer.paypal.com/api/rest/webhooks/rest/ ; DL |
| Formula de firma | Confirmada: `transmissionId|timeStamp|webhookId|crc32`, CRC32 decimal sin signo del cuerpo crudo, firma en Base64 (la guia decodifica `PAYPAL-TRANSMISSION-SIG` de Base64) con SHA256 sobre la clave publica del certificado; `PAYPAL-AUTH-ALGO` = `SHA256withRSA`. El `webhookId` sale de la suscripcion (`PAYPAL_MERCHANT_n_WEBHOOK_ID`). Vector verificado en test: CRC32("123456789") = 3421780262 (0xCBF43926, valor de comprobacion estandar). No existe vector RSA oficial: la firma se prueba firmando con el lab y verificando con el certificado descargado, tanto en Java como en el receptor Python independiente. | https://developer.paypal.com/api/rest/webhooks/rest/ |
| Postback `verify-webhook-signature` | Siete campos requeridos y respuesta `SUCCESS`/`FAILURE`. DL: requiere Bearer; no descarga `cert_url` (solo acepta la URL de su propio certificado, que lee de memoria); comprueba `webhook_id` del comercio autenticado en tiempo constante, ventana de 15 min y limites de longitud del esquema; `webhook_event` se verifica sobre sus bytes EXACTOS (se extraen del cuerpo crudo con el parser en streaming); se tolera ademas la re-serializacion compacta equivalente. | https://developer.paypal.com/api/webhooks/v1/schema.json |
| Eventos emitidos | `CHECKOUT.ORDER.APPROVED` (al aprobar en la pagina alojada), `PAYMENT.CAPTURE.COMPLETED` / `PENDING` / `REFUNDED`, `PAYMENT.AUTHORIZATION.CREATED` / `VOIDED`. Rechazo, cancelacion y expiracion de la aprobacion no generan evento (PayPal tampoco documenta uno). No se emiten `CHECKOUT.ORDER.COMPLETED`, `PAYMENT.CAPTURE.DECLINED/REVERSED`. `event_version` 1.0, `resource_version` 2.0 (ilustrativo). | https://developer.paypal.com/api/rest/webhooks/event-names/ |
| Tarjetas de prueba | PayPal publica numeros pero no mapea ninguno a rechazo ni a 3DS; los rechazos se provocan con disparadores en el nombre (`CCREJECT-REFUSED`, `-IF`, `-EC`...). Ver `docs/providers/paypal-cards.yaml`: los PAN oficiales aprueban y cada disparador se mapea a un PAN equivalente del simulador (DL). | https://developer.paypal.com/api/rest/sandbox/card-testing |
| Timeouts / IP de origen de webhooks | No publicados. DL: el nucleo usa timeout de 5 s y no ofrece rangos de IP. | https://developer.paypal.com/api/rest/webhooks/ |

### Otras decisiones de laboratorio

- Una orden = una sesion canonica = un `purchase_unit` (varios -> `422 MULTIPLE_PURCHASE_UNITS_NOT_SUPPORTED`). Monedas: USD, MXN, BRL (interseccion de PayPal con el nucleo), 2 decimales, maximo 999999.99. `amount.value` debe ser string decimal (`"10.00"`); `breakdown` si viene debe cuadrar (`AMOUNT_MISMATCH`). `reference_id` 1..64 caracteres (limite del nucleo; PayPal admite mas).
- `return_url` es obligatorio (el nucleo lo exige) y, igual que `cancel_url`, solo puede apuntar a hosts registrados del comercio (`PAYPAL_MERCHANT_n_RETURN_HOSTS`, mismo criterio que `SessionService`); si no -> `400 INVALID_REQUEST / INVALID_PARAMETER_VALUE`. Se aceptan `payment_source.paypal.experience_context` y el legado `application_context`. Cualquier otro `payment_source` (tarjeta) se rechaza con 422: los datos de tarjeta solo entran por la pagina alojada.
- La URL de destino de los webhooks es SIEMPRE la registrada del comercio (`PAYPAL_MERCHANT_n_WEBHOOK_URL`); la API no acepta ninguna por peticion (en PayPal real la URL se configura por app, tampoco por peticion).
- Estados de la orden: sesion abierta -> `CREATED` (o `PAYER_ACTION_REQUIRED` si hubo `payment_source` o hay desafio 3DS pendiente); aprobada -> `APPROVED`; tras capture/authorize -> `COMPLETED`; captura parcial no final de una autorizacion -> `SAVED`; sesion cancelada/expirada/rechazada/error o autorizacion anulada sin capturas -> `VOIDED`. La sesion del nucleo vive 30 min (PayPal real: 3 h, ampliable): una orden no aprobada en ese plazo pasa a `VOIDED`.
- Capturar una orden `CAPTURE` ya capturada -> `ORDER_ALREADY_CAPTURED`; capturar sin aprobar -> `ORDER_NOT_APPROVED`; con `payer-action` pendiente -> `PAYER_ACTION_REQUIRED`. Una orden `COMPLETED` puede traer una captura `PENDING`: el comercio debe mirar `captures[].status` antes de entregar.
- No implementados: `PATCH` de orden, `confirm-payment-source`, `track`, `reauthorize`, `simulate-event`, callbacks de orden. Aislamiento: objeto de otro comercio, inexistente o de formato invalido responden con el mismo 404 `RESOURCE_NOT_FOUND / INVALID_RESOURCE_ID`; el log distingue `session_not_found` con `scope` `other_merchant` o `unknown`.
- Seguridad: Bearer en tiempo constante (via SHA-256 del token), limites por IP (300/min), por comercio (`paylab.api-per-min`) y de intentos fallidos (10/min por IP -> 429); `Events.log("auth_failed","profile","paypal",...)`; nunca se registran secretos, tokens, firmas ni cuerpos de tarjeta; la clave privada de firma vive solo en memoria.

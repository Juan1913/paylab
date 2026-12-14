# Wompi Colombia - Ficha de contrato de API

Fuente base: documentacion oficial publica https://docs.wompi.co/en/docs/colombia/ (consultada 2026-12-14).
Uso: referencia para un laboratorio local con datos falsos que emula el CONTRATO (sin marca). Todo dato lleva su URL. Lo no confirmado se marca **NO VERIFICADO**. Ante conflicto con terceros prevalece la fuente oficial.

Abreviaturas de URL:
- [AMB] https://docs.wompi.co/en/docs/colombia/ambientes-y-llaves/
- [WID] https://docs.wompi.co/en/docs/colombia/widget-checkout-web/
- [EVT] https://docs.wompi.co/en/docs/colombia/eventos/
- [ACC] https://docs.wompi.co/en/docs/colombia/tokens-de-aceptacion/
- [TRX] https://docs.wompi.co/en/docs/colombia/transacciones/
- [MP] https://docs.wompi.co/en/docs/colombia/metodos-de-pago/
- [FP] https://docs.wompi.co/en/docs/colombia/fuentes-de-pago/
- [TEST] https://docs.wompi.co/en/docs/colombia/datos-de-prueba-en-sandbox/
- [REF] https://docs.wompi.co/en/docs/colombia/referencia/ (solo enlaza a SwaggerHub; no se pudo leer el Swagger)

## 1. Ambientes y llaves [AMB]

| Ambiente | Base URL | Llaves |
|---|---|---|
| Sandbox | `https://sandbox.wompi.co/v1` | `pub_test_`, `prv_test_`, secreto eventos `test_events_`, secreto integridad `test_integrity_` |
| Produccion | `https://production.wompi.co/v1` | `pub_prod_`, `prv_prod_`, `prod_events_`, `prod_integrity_` |

- Cada base URL debe usarse con sus llaves correspondientes [AMB].
- Llaves publica/privada identifican la cuenta; los "secretos de integracion tecnica" (events, integrity) NO son llaves de autenticacion [AMB]. Se obtienen en el dashboard (comercios.wompi.co, Developers > Secrets for technical integration) [WID][EVT].
- Los tres secretos (privada, integridad, eventos) son distintos entre si [EVT][WID].
- Cabecera de auth: no esta en [AMB]; aparece en [MP] y [TRX] (ver seccion 3).

## 2. Flujo paso a paso

### A. Widget / Web Checkout (sin API server-to-server) [WID]
1. Backend genera `reference` unica (alfanumerica, admite `-` `_`; no reutilizable) [WID].
2. Backend calcula firma de integridad (seccion 4) con el secreto de integridad.
3. Frontend carga `https://checkout.wompi.co/widget.js` y abre el widget, o redirige por GET a `https://checkout.wompi.co/p/` [WID].
4. Wompi redirige al usuario a `redirect-url` (debe pertenecer al sitio del comercio) agregando `?id=<transaction_id>` [WID].
5. La redireccion es solo informativa: "Do not use the redirection as a validation method". La confirmacion se hace con el webhook `transaction.updated`; las consultas desde frontend "are no longer supported" [WID].

Widget HTML (atributos) [WID]:
```html
<form>
  <script src="https://checkout.wompi.co/widget.js"
    data-render="button"
    data-public-key="pub_test_XXXX"
    data-currency="COP"
    data-amount-in-cents="4950000"
    data-reference="REF-0001"
    data-signature:integrity="<sha256 hex>"
    data-redirect-url="https://tienda.example/resultado"
    data-expiration-time="2023-06-09T20:28:50.000Z"
    data-tax-in-cents:vat="..." data-customer-data:email="..."></script>
</form>
```
Opcionales: `data-tax-in-cents:vat|consumption`, `data-customer-data:email|full-name|phone-number|phone-number-prefix|legal-id|legal-id-type`, `data-shipping-address:address-line-1|address-line-2|country|city|phone-number|region|name|postal-code`. Se usa dos puntos `:` para subcampos [WID].

JS API [WID]:
```js
var checkout = new WidgetCheckout({ currency:'COP', amountInCents:2490000, reference:'AD002901221',
  publicKey:'pub_test_...', signature:{integrity:'...'} /* NO VERIFICADO: ubicacion exacta del campo en el objeto JS */ });
checkout.open(function (result) { var transaction = result.transaction; });
```
Web Checkout GET `https://checkout.wompi.co/p/`: requeridos `public-key`, `currency`, `amount-in-cents`, `reference`, `signature:integrity`; opcionales `redirect-url`, `expiration-time`, `tax-in-cents:*`, `customer-data:*`, `shipping-address:*` [WID].

### B. API directa (backend) [FP][TRX][ACC][MP]
1. `GET /merchants/info` con llave publica -> tokens de aceptacion (seccion 3.1).
2. Mostrar ambos `permalink` al usuario y obtener aceptacion explicita [ACC].
3. Tokenizar metodo de pago con llave publica (tarjeta: `POST /v1/tokens/cards`; Nequi/DaviPlata/Bancolombia: `/v1/tokens/...`) [MP][FP].
4. (Opcional, recurrente) `POST /v1/payment_sources` con llave privada [FP].
5. `POST /v1/transactions` con llave privada, `signature` de integridad y `acceptance_token` [TRX].
6. Respuesta 201 `PENDING`; ningun metodo responde de forma sincrona: esperar webhook o hacer long polling a `GET /v1/transactions/{id}` hasta estado final [MP][TRX].

## 3. Endpoints

### 3.1 Tokens de aceptacion [ACC]
`GET /merchants/info`, cabecera `x-merchant-public-key: {pub_key}`.
```json
{
  "data": {
    "presigned_acceptance": {
      "acceptance_token": "eyJhbGciOiJIUzI1NiJ9...",
      "permalink": "https://wompi.co/wp-content/uploads/2019/09/TERMINOS-Y-CONDICIONES-DE-USO-USUARIOS-WOMPI.pdf",
      "type": "END_USER_POLICY"
    },
    "presigned_personal_data_auth": {
      "acceptance_token": "eyJhbGciOiJIUzI1NiJ9...",
      "permalink": "https://wompi.com/assets/downloadble/autorizacion-administracion-datos-personales.pdf",
      "type": "PERSONAL_DATA_AUTH"
    }
  }
}
```
- `presigned_acceptance.acceptance_token` -> campo `acceptance_token`; `presigned_personal_data_auth.acceptance_token` -> campo `accept_personal_auth` [ACC].
- Es un JWT (HS256 segun cabecera `eyJhbGciOiJIUzI1NiJ9`) con claim `exp`; la vigencia NO esta documentada: pedir uno fresco [ACC]. Error documentado: `400 Invalid acceptance token` -> generar uno nuevo [TRX].
- `GET /merchants/:merchant_public_key` deja de estar disponible tras 31-oct-2026; migrar a `/merchants/info` [ACC].
- Datos del comercio en respuestas publicas (`legal_id`, `email`, `phone_number`) vienen enmascarados [ACC].
- Obligatorio para crear transacciones y payment sources por API [FP][TRX]. Nota: [FP] exige `accept_personal_auth` en payment_sources; para `POST /transactions` [TRX] solo lista `acceptance_token` como requerido (uso de `accept_personal_auth` ahi: NO VERIFICADO).

### 3.2 Tokenizar tarjeta [MP]
`POST /v1/tokens/cards`, `Authorization: Bearer <llave publica>`.
Cifrado (recomendado): clave RSA de `GET /v1/tokens/keys/tokenization` (`data.publicKey`), JWE RSA-OAEP-256 + AES-GCM-256:
```json
{ "payload": "<JWE>" }
```
Texto plano (solo si no se puede cifrar):
```json
{ "number":"4242424242424242", "cvc":"123", "exp_month":"08", "exp_year":"28", "card_holder":"Jose Perez" }
```
Respuesta:
```json
{ "status":"CREATED",
  "data": { "id":"tok_prod_1_BBb749EAB32e97a2D058Dd538a608301", "created_at":"2020-01-02T18:52:35.850+00:00",
    "brand":"VISA", "name":"VISA-4242", "last_four":"4242", "bin":"424242",
    "exp_year":"28", "exp_month":"08", "card_holder":"Jose Perez", "expires_at":"2020-06-30T18:52:35.000Z" } }
```
Token de un solo uso: "Don't use a token more than once!" [MP].

Otros tokens (llave publica como Bearer) [FP]: `POST /v1/tokens/nequi` (`phone_number`), `GET /v1/tokens/nequi/:token`; `POST /v1/tokens/daviplata` (`type_document`, `number_document`, `product_number`); `POST /v1/tokens/bancolombia_transfer` (`redirect_url`, `type_auth` = `TOKEN`|`TRANSACTION`), `GET v1/tokens/bancolombia_transfer/<id>`. Estados de token: `PENDING` -> `APPROVED` (o `AVAILABLE` Bancolombia); DaviPlata `DECLINED` al agotar intentos OTP [FP].

### 3.3 Fuente de pago [FP]
`POST /v1/payment_sources`, Bearer llave PRIVADA, solo desde backend. Requeridos: `type`, `token`, `customer_email`, `acceptance_token`, `accept_personal_auth` (Bancolombia: `payment_description`). Estados: `AVAILABLE`, `VOIDED`. Tipos `type`: `CARD`, `NEQUI`, `DAVIPLATA`, `BANCOLOMBIA_TRANSFER`. Esquema exacto de respuesta: NO VERIFICADO.

### 3.4 Crear transaccion [TRX][FP]
`POST /v1/transactions`, `Authorization: Bearer <llave privada>`.
Requeridos: `acceptance_token`, `amount_in_cents` (entero), `currency` (solo `COP`), `customer_email`, `payment_method`, `reference` (unica, max 255), `signature`. Opcionales: `customer_data`, `redirect_url`, `ip`, `payment_source_id`; COF (Visa/MC, procesador RBM): `recurrent` boolean y `payment_source_id` obligatorio [FP].
```json
{
  "amount_in_cents": 50000,
  "currency": "COP",
  "customer_email": "juan@example.com",
  "payment_method": { "type": "CARD", "token": "tok_prod_1_BBb749EAB32e97a2D058Dd538a608301", "installments": 1 },
  "signature": "37c8407747e595535433ef8f6a811d853cd943046624a0ec04662b17bbf33bf5",
  "reference": "ORDER-2024-001",
  "acceptance_token": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...",
  "ip": "192.168.1.100"
}
```
(El ejemplo de [TRX] incluye ademas `payment_method_type`; el valor de `signature` ahi es el de ejemplo del widget, no corresponde a ese cuerpo.)
- Respuesta: `201` con `status: "PENDING"` y `id`, `reference`, `created_at`, `merchant`, `payment_method` [TRX].
- Referencia duplicada: `422 Duplicate reference` (segun [TRX]; forma del cuerpo de error NO VERIFICADO; la pagina de errores devolvio 403 al fetch).
- PSE [MP]: `payment_method` = `{type:"PSE", user_type:0|1, user_legal_id_type:"CC|CE|NIT", user_legal_id, financial_institution_code, payment_description (<=64)}` + `customer_data{phone_number, full_name}`; bancos en `GET /v1/pse/financial_institutions`; hacer polling hasta que aparezca `payment_method.extra.async_payment_url` y redirigir.
- Idempotencia (cabecera tipo Idempotency-Key) y rate limits: NO VERIFICADO (no documentado en las paginas leidas; SwaggerHub no consultado).

### 3.5 Consultar transaccion [MP][TRX]
`GET /v1/transactions/{id}`. [TRX] afirma que requiere llave privada y que sin auth o con `pub_*` devuelve `404`; el mismo [TRX] tiene un ejemplo con `Bearer ${PUBLIC_KEY}` (contradiccion interna) y [WID] dice que consultas desde frontend ya no estan soportadas. Tratar la llave privada como obligatoria; comportamiento exacto con llave publica: NO VERIFICADO.
```json
{
  "data": {
    "id": "0101010-0101010101-10101",
    "created_at": "2023-01-17T18:16:06.287Z",
    "amount_in_cents": 1000000,
    "reference": "Prime_102305887219213_108224918",
    "currency": "COP",
    "payment_method_type": "CARD",
    "payment_method": { "type":"CARD", "extra": { "name":"MASTERCARD-0110", "brand":"MASTERCARD", "last_four":"0110", "processor_response_code":"51" }, "installments": 2 },
    "redirect_url": null,
    "status": "DECLINED",
    "status_message": "Fondos Insuficientes",
    "merchant": { "name":"HULU PRIME", "legal_name":" HULU S.A.S.", "contact_name":"John Doe", "phone_number":"+573001111111", "logo_url":null, "legal_id_type":"NIT", "email":"payins+01codiprime@hulu.com", "legal_id":"100111111-01" },
    "taxes": []
  },
  "meta": {}
}
```
`GET /transactions?reference=`: NO VERIFICADO (no mencionado).

## 4. Formulas de firma

### 4.1 Firma de integridad (Widget, Web Checkout y campo `signature` de la API) [WID]
SHA-256 (hex) de la concatenacion sin separadores:
```
<Reference><AmountInCents><Currency><IntegritySecret>
con expiracion:
<Reference><AmountInCents><Currency><ExpirationTime><IntegritySecret>
```
Es un hash simple (NO HMAC). Vector oficial [WID]:
- Entrada: `sk8-438k4-xmxm392-sn2m2490000COPprod_integrity_Z5mMke9x0k8gpErbDqwrJXMqsI6SFli6`
- SHA-256: `37c8407747e595535433ef8f6a811d853cd943046624a0ec04662b17bbf33bf5`
- Nota: el limite entre reference y amount no esta indicado en la pagina (NO VERIFICADO); el hash SHA-256 de la cadena completa fue recalculado localmente y COINCIDE con el vector oficial.

Para la API, [TRX] solo remite a esta misma seccion; que la formula del campo `signature` de `POST /transactions` sea identica: inferido por remision oficial, sin formula propia en [TRX]. Formato de `expiration-time`: ISO 8601 UTC con milisegundos como en el ejemplo `2023-06-09T20:28:50.000Z` [WID].

### 4.2 Checksum de eventos (webhooks) [EVT]
Evento:
```json
{
  "event": "transaction.updated",
  "data": { "transaction": { "id":"1234-1610641025-49201", "amount_in_cents":4490000, "reference":"MZQ3X2DE2SMX", "status":"APPROVED", "payment_method_type":"NEQUI" } },
  "signature": { "properties": ["transaction.id","transaction.status","transaction.amount_in_cents"], "checksum": "3476DDA50F64CD7CBD160689640506FEBEA93239BC524FC0469B2C68A3CC119E" },
  "timestamp": 1530291411,
  "sent_at": "2018-07-20T16:45:05.000Z"
}
```
(Estructura base oficial: `event`, `data`, `sent_at`; `signature.properties`, `timestamp` y `checksum` descritos en texto. Ubicacion exacta de `timestamp` (raiz vs `signature`): la pagina es ambigua. El checksum de ejemplo mostrado aqui es ilustrativo, NO VERIFICADO como literal oficial; los valores de `data` se reconstruyen a partir de la cadena de ejemplo oficial.)

Formula oficial: SHA-256 (hex) de concatenar, en orden:
1. Valores de los campos listados en `signature.properties` (rutas dentro de `data`), en el orden del array.
2. `timestamp` (UNIX, entero).
3. Secreto de eventos (`*_events_*`).

Ejemplo oficial de cadena: `1234-1610641025-49201APPROVED44900001530291411prod_events_...` -> id + status + amount_in_cents + timestamp + secreto.
Se entrega en la cabecera `X-Event-Checksum` y en `signature.checksum`; vale cualquiera de los dos. Las `properties` "pueden variar": leerlas de cada evento, no fijarlas [EVT]. Comparacion (mayusculas/minusculas del hex, tiempo constante): NO VERIFICADO.

Conflicto con terceros: una guia no oficial describe el checksum con HMAC-SHA256 y el secreto de integridad (resultado de busqueda a https://www.mintlify.com/Crittan01/kaiu-natural-living/api/payments/webhooks). Prevalece lo oficial: SHA-256 simple con secreto de EVENTOS, distinto del de integridad [EVT].

### 4.3 Entrega de eventos [EVT]
- Cualquier HTTP distinto de 200 = fallo. Reintentos: maximo 3 en 24 h (a 30 min, 3 h y 24 h).
- URL de eventos distinta por ambiente (Sandbox/Produccion) configurada en comercios.wompi.co; se recomienda HTTPS.

## 5. Estados [MP][TRX]
`PENDING` (inicial) -> finales: `APPROVED`, `DECLINED`, `VOIDED` (solo tarjeta), `ERROR` (error de autorizacion externa). Widget PSE sandbox tambien muestra `REJECTED` [TEST] (no listado en [MP]; tratar como NO VERIFICADO en el modelo de API). Usar `processor_response_code` para el detalle del procesador [MP].

## 6. Datos de prueba oficiales (sandbox) [TEST]
| Medio | Dato | Resultado |
|---|---|---|
| Tarjeta | 4242 4242 4242 4242 (cualquier vencimiento futuro, CVC 3 digitos) | APPROVED |
| Tarjeta | 4111 1111 1111 1111 | DECLINED |
| Tarjeta | cualquier otra | ERROR |
| Nequi | 3991111111 / 3992222222 / otro | APPROVED / DECLINED / ERROR |
| PSE (API) | `financial_institution_code` `1` / `2` | APPROVED / DECLINED |
| Bancolombia QR (API) | `sandbox_status` APPROVED/DECLINED/ERROR | segun valor |
| Puntos Colombia | `sandbox_status` APPROVED_ONLY_POINTS, APPROVED_HALF_POINTS, DECLINED, ERROR | segun valor |
| DaviPlata pago unico (OTP) | 574829 / 932015 / 186743 / 999999 / otro 6 digitos | APPROVED / DECLINED / DECLINED (saldo insuf.) / ERROR / queda PENDING (reintentos) |
| DaviPlata recurrente (telefono) | 3991111111 / 3992222222 / 3993333333 | token APPROVED / DECLINED / DECLINED (wallet invalida) |
| DaviPlata recurrente (OTP) | 574829 / 932016 | token APPROVED / DECLINED |
Bancolombia boton, BNPL y Su+ Pay: pagina de redireccion donde se elige el estado final [TEST].

## 7. Detalles con impacto de seguridad
1. Secreto de integridad en backend: exponerlo en el cliente permite forjar firmas ("could expose the integrity secret to a potential hacker") [WID]. Lab: probar manipulacion de `amount-in-cents` con firma invalida.
2. La firma cubre reference, monto, moneda (y expiracion): no cubre `redirect-url`, `customer-data`, etc. segun la formula [WID] (inferencia de la formula; consecuencias NO VERIFICADO).
3. El redirect con `?id=` es manipulable por el usuario; no confirma pago. Confirmar via webhook y/o `GET /transactions/{id}` con llave privada [WID][TRX].
4. Verificar siempre el checksum del evento con el secreto de eventos, usando las `properties` del evento y comparando contra el monto/estado esperados de TU orden (no solo el checksum). Sin verificacion de `timestamp` documentada: proteccion anti-replay NO VERIFICADO; el lab debe agregar ventana de tolerancia y dedupe por `transaction.id`+estado como practica propia.
5. Reintentos (3 en 24 h) implican entregas duplicadas: el handler debe ser idempotente y responder 200 solo tras procesar [EVT].
6. Llave privada solo backend; llave publica en frontend/tokenizacion [FP]. Mezclar ambientes/llaves esta prohibido por doc [AMB]; URLs de eventos separadas por ambiente [EVT].
7. Tokenizacion de tarjeta: preferir cifrado JWE; texto plano solo excepcionalmente; token de un solo uso [MP].
8. `reference` unica (duplicada -> 422) sirve de control anti-doble cobro [WID][TRX].
9. Tokens de aceptacion son JWT firmados con `exp`; no cachear y registrar la aceptacion del usuario [ACC].
10. Contradiccion documental sobre llave publica vs privada en GET transactions: el lab debe exigir privada [TRX].
11. Enmascaramiento de datos del comercio en respuestas publicas [ACC].

## 8. Resumen (10 lineas)
1. VERIFICADO: bases sandbox/production y prefijos de llaves y secretos (events/integrity) [AMB].
2. VERIFICADO: firma de integridad = SHA-256 de Reference+Amount+Currency[+Expiration]+IntegritySecret, con vector oficial [WID].
3. VERIFICADO: checksum de eventos = SHA-256 de valores de `signature.properties` + timestamp + secreto de eventos; header `X-Event-Checksum` o `signature.checksum` [EVT].
4. VERIFICADO: `GET /merchants/info` (header `x-merchant-public-key`) entrega `acceptance_token` y `accept_personal_auth` (como `presigned_personal_data_auth`) [ACC].
5. VERIFICADO: POST /v1/transactions (Bearer privada), campos requeridos, estados PENDING/APPROVED/DECLINED/VOIDED/ERROR [TRX][MP].
6. VERIFICADO: tarjetas de prueba 4242... APPROVED, 4111... DECLINED, otras ERROR; Nequi, PSE, DaviPlata [TEST].
7. VERIFICADO: webhook: 200 = exito, 3 reintentos en 24 h; redirect no es validacion [EVT][WID].
8. NO VERIFICADO: ubicacion exacta de `timestamp` en el JSON del evento, checksum literal de ejemplo, y campo JS `signature` del WidgetCheckout.
9. NO VERIFICADO: idempotency key, rate limits, cuerpo de errores, vigencia del acceptance_token, formula propia de `signature` en la API (solo remision a la de widget), llave publica en GET transactions. SwaggerHub y pagina de errores (403) no leidos.
10. Conflicto resuelto: terceros hablan de HMAC/secreto de integridad en eventos; prevalece oficial (SHA-256 simple, secreto de eventos).

## Cierre de puntos abiertos

Perfil implementado: `wompi`, prefijo `/wompi`, base `/wompi/v1` (emula Wompi Colombia API v1, docs consultadas 2026-12-14). Pagina de pago: la alojada generica del nucleo.

| Punto | Resultado | Fuente |
|---|---|---|
| Ubicacion de `timestamp` | **Raiz del evento, hermano de `signature`** (que solo tiene `properties` y `checksum`). Cerrado por la estructura de ejemplo oficial de la pagina hermana de eventos BRE-B; la pagina de eventos de Colombia lo describe como "campo `timestamp` (entero)" sin mostrarlo en el JSON. | https://docs.wompi.co/en/docs/colombia/eventos-breb/ y https://docs.wompi.co/en/docs/colombia/eventos/ |
| Formula del checksum | Confirmada: SHA-256 de valores de `signature.properties` (en orden, rutas bajo `data`) + `timestamp` + secreto de eventos; mismo valor en `X-Event-Checksum` y `signature.checksum`; `properties` no fijas. | https://docs.wompi.co/en/docs/colombia/eventos/ |
| Vigencia del `acceptance_token` | **NO documentada** (la pagina no da plazo; el token es un JWT con `exp`). Decision de laboratorio: JWT HS256 con `exp` = 30 min, ligado al comercio y al tipo (`END_USER_POLICY` / `PERSONAL_DATA_AUTH`), emitido fresco en cada `GET /merchants/info`, no de un solo uso (no documentado). | https://docs.wompi.co/en/docs/colombia/tokens-de-aceptacion/ |
| `accept_personal_auth` en `POST /transactions` | Cerrado: la doc de aceptacion dice que ambos tokens van en el cuerpo (`acceptance_token` desde `presigned_acceptance`, `accept_personal_auth` desde `presigned_personal_data_auth`). El lab exige los dos. | https://docs.wompi.co/en/docs/colombia/tokens-de-aceptacion/ |
| Llave en `GET /transactions/{id}` | **Cerrado: solo llave privada.** La nota "Transaction query change" de la pagina de transacciones dice que desde esa version las consultas solo van por `prv_*`; sin autenticacion o con `pub_*` => 404. El ejemplo con `Bearer ${PUBLIC_KEY}` (en errores/buenas practicas) es el que se contradice. El lab: sin auth o `pub_` => 404; `prv_` invalida => 401. | https://docs.wompi.co/en/docs/colombia/transacciones/ |
| Fuente de `POST /transactions` y errores | Confirmados: 201 PENDING; errores 422 Duplicate reference, 422 Invalid amount, 400 Invalid acceptance token, 401 Invalid authentication key, 400 Incomplete payment method. El **cuerpo** de los errores no esta en lo legible: el lab usa `{"error":{"type":"INPUT_VALIDATION_ERROR","messages":{campo:[...]}}}`, `INVALID_ACCESS_TOKEN` (401), `NOT_FOUND_ERROR` (404), `RATE_LIMITED` (429): convencion de laboratorio, NO VERIFICADO. | https://docs.wompi.co/en/docs/colombia/transacciones/ |
| Formula de `signature` en la API | Misma de la integridad del widget (la pagina de transacciones remite a ella); vector oficial reproducido en los tests (`37c84077...`). Formato `expiration-time`: ISO 8601 UTC (`2023-06-09T20:28:50.000Z`). | https://docs.wompi.co/en/docs/colombia/widget-checkout-web/ |
| Redireccion del web checkout | Confirmado: vuelve a `redirect-url` con `?id=<id de transaccion>`; es solo informativa. | https://docs.wompi.co/en/docs/colombia/widget-checkout-web/ |
| Reintentos | Confirmado: solo HTTP 200 cuenta como entregado; maximo 3 reintentos en 24 h (~30 min, 3 h y 24 h tras el primero). Lab: esperas entre intentos 30 min, 2,5 h, 21 h (acumulado 0:30, 3:00, 24:00). | https://docs.wompi.co/en/docs/colombia/eventos/ |
| `/merchants/:key` | Retirado el 2026-10-31: NO implementado (404). | https://docs.wompi.co/en/docs/colombia/tokens-de-aceptacion/ |
| Formato pub_/prv_ para SDKs | La doc solo fija prefijos `pub_test_/pub_prod_`, `prv_test_/prv_prod_`, `test_events_`, `test_integrity_` y que cada ambiente usa sus llaves; no publica una regex ni reglas de los SDKs (no verificado). Decision: se conserva la forma `pub_<ambiente>_<32 alfanumericos>` con ambiente `lab` (`pub_lab_`, `prv_lab_`, `lab_events_`, `lab_integrity_`); el id de comercio son los 8 primeros hex de la llave. | https://docs.wompi.co/en/docs/colombia/ambientes-y-llaves/ |

### Decisiones de laboratorio (explicitas)
1. Ids de transaccion opacos con la forma `NNNNN-NNNNNNNNNN-NNNNN`, aleatorios (ProviderRefs, kind `tx`); otro comercio responde igual que inexistente (404) y se registra `session_not_found` scope `other_merchant`.
2. `reference` unica POR COMERCIO (alfanumerica, `-`, `_`, 1..255) garantizada de forma atomica con la clave de idempotencia del nucleo (hash de la referencia); la sesion canonica guarda los primeros 64 caracteres. Referencia duplicada => 422 (tambien con otro monto).
3. Monto entero 1..99.999.999 centavos (limite del nucleo); solo `COP`. `customer_email` requerido en la API.
4. Firma de integridad: SHA-256 hex, comparada en tiempo constante sin distinguir mayusculas. `expiration_time` opcional en el cuerpo de la API (incluido en el hash si va) y debe ser futuro.
5. Checksum de eventos emitido en MAYUSCULAS (como el ejemplo oficial); el receptor debe comparar sin distinguir mayusculas. `timestamp` = segundos UNIX de creacion del evento y se mantiene igual en los reintentos; `sent_at` = ese mismo instante (primera notificacion). Por eso la ventana anti-replay NO puede ser corta (reintento a 24 h): el receptor de referencia deduplica por `transaction.id`+`status`+`timestamp` y no por ventana.
6. Eventos solo a la "url de eventos" registrada (`WOMPI_WEBHOOK_URL` / `WOMPI_n_WEBHOOK_URL`), nunca a una URL de la peticion.
7. Estados: APPROVED/DECLINED directos; sesion CANCELLED (el cliente abandona) => `VOIDED`; EXPIRED y ERROR => `ERROR`; abiertos => `PENDING`. No hay `POST /transactions/{id}/void` ni reembolsos.
8. Pago con tarjeta SOLO en la pagina alojada: `payment_method.type=CARD` sin `token` (con `token` => 422); no existe `/tokens/cards` (el PAN nunca entra por esta API). La URL de pago se devuelve en `payment_method.extra.async_payment_url` (extension del lab, analoga a PSE). Sin `redirect_url`, el retorno va a `http://<primer host registrado>/` con `?id=`.
9. Metodos simulados por el adaptador (NEQUI 3991111111/3992222222/otro, PSE codigo 1/2/otro, DAVIPLATA por OTP en `payment_method.otp`): nacen PENDING y se resuelven ~2 s despues (programado y de forma perezosa en la consulta), disparan el evento. Resto de codigos PSE => ERROR (la doc solo publica 1 y 2).
10. Limites: 300 peticiones/min por IP, `PAYLAB_API_PER_MIN` por comercio, 10 fallos de autenticacion/min por IP => 429.
11. Web checkout en `GET /wompi/p/` (equivale a checkout.wompi.co/p/); `widget.js` no se emula.
12. Los secretos de eventos e integridad son distintos entre si y de las llaves; la llave privada solo se guarda como SHA-256.

### Limites conocidos
- La tarjeta "cualquier otra => ERROR" no es reproducible: el adquirente simulado aprueba toda tarjeta Luhn-valida no listada, y 91/96 dejan la sesion abierta y reintentable en la pagina alojada.
- Valores `null` se omiten del JSON (configuracion del nucleo `non_null`), p. ej. `redirect_url` ausente en vez de `null`.
- No hay `GET /transactions?reference=`, payment_sources, tokens, Bancolombia/Puntos/BNPL.
- DaviPlata/PSE: sin sondeo de `async_payment_url` real; se resuelven solos.

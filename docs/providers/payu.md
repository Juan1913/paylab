# Ficha de proveedor: PayU Latam (Colombia)

Fecha de investigacion: 2026-12-14. Proposito: referencia del CONTRATO de API para un laboratorio local con datos falsos (seguridad defensiva). No se copia marca.

## Fuentes y advertencia de origen

- Todas las URLs `developers.payulatam.com` devolvieron 404 al intentar leerlas con la herramienta. El contenido se tomo del sitio de documentacion publicado por la organizacion `developers-payu-latam` en GitHub Pages (`https://developers-payu-latam.github.io/latam/en/docs/...`), que replica la estructura oficial de rutas. NO VERIFICADO que ese host sea el canonico actual; las rutas coinciden con las que cita un commit publico de Odoo hacia developers.payulatam.com (`confirmation-page.html#signature-validation`).
- Se leyo la version en ingles. Las paginas pueden diferir de la version en espanol (NO VERIFICADO).
- Las paginas se leyeron con una herramienta que resume; los textos citados son parafrasis salvo donde se indica formula/valor.
- Abreviatura de base: `DOC = https://developers-payu-latam.github.io/latam/en/docs`.

## 1. Flujo WebCheckout paso a paso

Fuente: DOC/integrations/webcheckout-integration.html

1. El sistema del comercio envia por HTTP POST un formulario con los datos de compra y la `signature`.
2. El cliente es redirigido al Checkout de PayU y elige medio de pago.
3. PayU procesa la transaccion y muestra el resultado.
4. El cliente vuelve a la Pagina de respuesta (`responseUrl`) por HTTP GET.
5. PayU notifica el estado a la Pagina de confirmacion (`confirmationUrl`) por HTTP POST (server to server) y envia un correo.

Consideraciones: pagina en UTF-8; el WebCheckout no puede ir en iframe; no enmascarar la URL; no usar certificados de curva eliptica ni la suite `TLS_ECDHE_ECDSA_WITH_RC4_128_SHA` en la confirmacion.

## 2. Formulario de pago

Fuente: DOC/integrations/webcheckout-integration/payment-form.html (ultima modificacion indicada: 2 mar 2022)

Endpoints (POST):
- Sandbox: `https://sandbox.checkout.payulatam.com/ppp-web-gateway-payu/`
- Produccion: `https://checkout.payulatam.com/ppp-web-gateway-payu/` (confirmado tambien en DOC/getting-started/deploy-to-production.html)

Obligatorios: `merchantId`, `referenceCode`, `accountId`, `description`, `currency`, `amount`, `tax`, `taxReturnBase`, `signature`, `buyerEmail`, `telephone`, `buyerFullName`. Obligatorios solo si hay envio: `shippingAddress`, `shippingCity`, `shippingCountry`.
Opcionales relevantes: `algorithmSignature` (`MD5`, `SHA`, `SHA256`), `test` (1 prueba / 0 produccion), `responseUrl`, `confirmationUrl`, `extra1..3`, `paymentMethods`, `iin`, `pseBanks`, `expirationDate` (`YYYY-MM-DD HH:mm:ss`, pagos en efectivo), `payerFullName/payerDocument/payerDocumentType`, `lng`, `template`, `discount`, `additionalValue`.
Reglas: `referenceCode` unico por pago y sin caracteres especiales; sin espacios en valores; maximo 2 decimales; `tax` + `taxReturnBase` no pueden exceder el valor del item; en Colombia si se omite `tax` se aplica IVA 19% automaticamente (regimen comun), `0` si exento.
Tamanos: merchantId num(12), referenceCode alfanum(255), accountId num(6), amount num(10), signature (255).

Ejemplo (valores de ejemplo de la doc: amount 20000, tax 3193, taxReturnBase 16806, COP):
```html
<form method="post" action="https://sandbox.checkout.payulatam.com/ppp-web-gateway-payu/">
  <input name="merchantId" type="hidden" value="508029">
  <input name="accountId" type="hidden" value="512321">
  <input name="description" type="hidden" value="Test PAYU">
  <input name="referenceCode" type="hidden" value="TestPayU">
  <input name="amount" type="hidden" value="20000">
  <input name="tax" type="hidden" value="3193">
  <input name="taxReturnBase" type="hidden" value="16806">
  <input name="currency" type="hidden" value="COP">
  <input name="signature" type="hidden" value="<md5>">
  <input name="test" type="hidden" value="1">
  <input name="buyerEmail" type="hidden" value="test@test.com">
  <input name="responseUrl" type="hidden" value="http://localhost/response">
  <input name="confirmationUrl" type="hidden" value="http://localhost/confirmation">
  <input type="submit" value="Enviar">
</form>
```
(Reconstruido a partir de la descripcion de la doc; los nombres de campo son los documentados, los valores de merchantId/accountId son los de sandbox de la seccion 7. La doc original pone `test=0` apuntando a sandbox: inconsistencia indicada en la propia pagina.)

## 3. Firma (signature) del formulario

Fuentes: DOC/integrations/webcheckout-integration/payment-form.html y DOC/integrations.html

```
ApiKey~merchantId~referenceCode~amount~currency
```
Con `paymentMethods`, `iin` o `pseBanks` presentes se anexan en este orden:
```
ApiKey~merchantId~referenceCode~amount~currency~paymentMethods~iin~pseBanks
```
Algoritmos: MD5, SHA1 (`SHA`), SHA256 (via `algorithmSignature`). La pagina general de integraciones dice solo "MD5 o SHA" sin precisar variante.
Ejemplo oficial (verificado localmente con md5sum): `4Vj8eK4rloUd272L48hsrarnUA~508029~TestPayU~3~USD` -> `ba9ffa71559580175585e45ce70b6c37`.
NO VERIFICADO: formato exacto de `amount` en la firma del formulario (p. ej. si "20000" vs "20000.00" debe coincidir con el campo enviado). La doc usa el valor tal cual se envia en el ejemplo (`3`).

## 4. Pagina de respuesta (responseUrl, GET)

Fuente: DOC/integrations/webcheckout-integration/response-page.html

- Se invoca en todos los estados; no usarla para actualizar BD (el usuario puede no volver); usar la confirmacion. Cuentas de Brasil no redirigen.
- Parametros clave: `merchantId`, `transactionState`, `polTransactionState`, `polResponseCode`, `lapResponseCode`, `lapTransactionState`, `message`, `referenceCode`, `reference_pol`, `transactionId`, `signature`, `authorizationCode`, `TX_VALUE`, `TX_TAX`, `currency`, `buyerEmail`, `processingDate`, `lapPaymentMethod`, `lapPaymentMethodType`, `installmentsNumber`, `risk`, `extra1..3`, `trazabilityCode`, campos PSE (`cus`, `pseBank`, `pseCycle`, `pseReference1..3`).
- Firma de validacion (MD5):
```
ApiKey~merchantId~referenceCode~new_value~currency~transactionState
```
  usando `merchantId`, `referenceCode`, `TX_VALUE`, `currency`, `transactionState` recibidos en la pagina (no los de la BD).
- Redondeo de `TX_VALUE` -> `new_value` (a UN decimal, "round half to even"): si el primer decimal es par y el segundo es 5, se redondea hacia abajo; si el primer decimal es impar y el segundo es 5, hacia arriba; en otro caso al decimal mas cercano.
- Ejemplos oficiales (ApiKey `4Vj8eK4rloUd272L48hsrarnUA`, merchantId 508029, ref `TestPayU04`, USD, estado 6), verificados localmente con md5sum:
  - 150.25 -> 150.2 -> `00286dc735bd9eaa8ae3a3a4cbb40688` (coincide)
  - 150.35 -> 150.4 -> `9df2bb60e2838170009040982967923f` (coincide)
  - 150.34 -> 150.3 -> `779f163be...` (no recomputado)
- Aviso de la doc: el ejemplo PHP usa `number_format($TX_VALUE, 1, '.', '')`, que no implementa half-even; puede diferir en casos limite.

## 5. Pagina de confirmacion (confirmationUrl, POST)

Fuente: DOC/integrations/webcheckout-integration/confirmation-page.html

- POST `application/x-www-form-urlencoded`. Campos: `merchant_id`, `state_pol`, `risk`, `response_code_pol`, `reference_sale`, `reference_pol`, `sign`, `payment_method`, `payment_method_type`, `installments_number`, `value`, `tax`, `additional_value`, `transaction_date`, `currency`, `email_buyer`, `cus`, `pse_bank`, `test`, `description`, `ip`, `transaction_id`, `authorization_code`, `response_message_pol`, `attempts`, `exchange_rate`, `commision_pol`, `extra1/2`, etc.
- Firma (MD5; la calculadora menciona SHA1/SHA256):
```
ApiKey~merchant_id~reference_sale~new_value~currency~state_pol
```
  con los valores recibidos en el POST, no de la BD.
- Redondeo de `value` -> `new_value` (regla distinta a la de la respuesta): si el segundo decimal es cero se usa un decimal (150.00 -> 150.0); si no es cero se mantienen dos decimales (150.26 -> 150.26).
- Ejemplos oficiales: `...~TestPayU05~150.26~USD~4` -> `1d95778a651e11a0ab93c2169a519cd6` (coincide). Ejemplo `...~TestPayU04~150.0~USD~6`: la doc publica `b607a2c2fa100e0947b206d41864fb86` pero al recomputarlo con md5sum obtuve `df67936f918887b2aa31688a77a10fe1`. DISCREPANCIA en la doc (posible ApiKey/ref distinto en el ejemplo original); no usar ese vector sin comprobarlo.
- Reglas: sin autenticacion basica en la URL; IP publica (no localhost/intranet); HTTPS con certificado valido; sin HTML; solo se notifica en estado final (aprobada, rechazada, expirada); pendientes no se notifican hasta cerrar.
- Reintentos: una llamada por intento, con mismo `reference_sale` y `reference_pol` pero distinto `transaction_id`; tras una aprobada no hay mas reportes de esa referencia.
- NO VERIFICADO: politica de reintentos de entrega HTTP ante fallo de tu servidor, e IPs de origen de PayU (no aparecen en lo leido).

## 6. Payments API (JSON) y Queries (Reports) API

Fuente: DOC/integrations/api-integration/payments-api-colombia.html y queries-api.html

Endpoints:
- Pagos sandbox: `https://sandbox.api.payulatam.com/payments-api/4.0/service.cgi`
- Pagos produccion: `https://api.payulatam.com/payments-api/4.0/service.cgi`
- Consultas sandbox: `https://sandbox.api.payulatam.com/reports-api/4.0/service.cgi`
- Consultas produccion: `https://api.payulatam.com/reports-api/4.0/service.cgi`

Autenticacion: objeto `merchant` en el cuerpo con `apiLogin` (12-32 alfanum) y `apiKey` (6-32 alfanum). Se obtienen en el portal de comercios (Configuracion > Configuracion tecnica), https://merchants.payulatam.com/ (DOC/integrations.html). La peticion de pago exige ademas `transaction.order.signature`. Formula de esa firma, segun DOC/integrations.html: `ApiKey~merchantId~referenceCode~tx_value~currency` (MD5 o SHA). NO VERIFICADO si la pagina de Payments API repite la formula con formato de decimales especifico. NO VERIFICADO: soporte de Basic Auth u otros headers (no aparece).

Ejemplo SUBMIT_TRANSACTION tarjeta (campos documentados; valores ficticios):
```json
{
  "language": "es",
  "command": "SUBMIT_TRANSACTION",
  "merchant": { "apiLogin": "pRRXKOl8ikMmt9u", "apiKey": "4Vj8eK4rloUd272L48hsrarnUA" },
  "transaction": {
    "order": {
      "accountId": "512321",
      "referenceCode": "ref-001",
      "description": "pago de prueba",
      "language": "es",
      "signature": "<md5(ApiKey~merchantId~referenceCode~65000~COP)>",
      "additionalValues": { "TX_VALUE": { "value": 65000, "currency": "COP" } },
      "buyer": { "fullName": "...", "emailAddress": "...", "dniNumber": "..." }
    },
    "payer": { "fullName": "...", "emailAddress": "...", "dniNumber": "..." },
    "creditCard": { "number": "4111111111111111", "securityCode": "777", "expirationDate": "2030/12", "name": "APPROVED" },
    "extraParameters": { "INSTALLMENTS_NUMBER": 1 },
    "type": "AUTHORIZATION_AND_CAPTURE",
    "paymentMethod": "VISA",
    "paymentCountry": "CO",
    "deviceSessionId": "<id>",
    "ipAddress": "127.0.0.1",
    "cookie": "<cookie>",
    "userAgent": "<ua>"
  },
  "test": true
}
```
Respuesta: `code` (`SUCCESS`/`ERROR`) y `transactionResponse` con `orderId`, `transactionId`, `state`, `responseCode`, `authorizationCode`, `trazabilityCode`. Tambien: `creditCardTokenId` en lugar de datos de tarjeta, `threeDomainSecure` opcional, `deviceSessionId` obligatorio en tarjeta y PSE. Dos pasos (autorizar/capturar) requiere contactar a PayU.
Efectivo (`EFECTY`, `OTHERS_CASH`/`BANK_REFERENCED`): estado `PENDING`, `responseCode` `PENDING_TRANSACTION_CONFIRMATION`, recibo en `extraParameters.URL_PAYMENT_RECEIPT_HTML`; limites EFECTY 20.000-6.000.000 COP, OTHERS_CASH 1.000-4.000.000 COP; expiracion por defecto 7 dias.
PSE: `extraParameters` con `RESPONSE_URL`, `FINANCIAL_INSTITUTION_CODE`, `USER_TYPE` (N/J), `PSE_REFERENCE1..3`; respuesta `PENDING` con redireccion a `extraParameters.BANK_URL`. `GET_BANKS_LIST` con `bankListInformation {paymentMethod: PSE, paymentCountry: CO}`. Tambien existen `PING` y consulta de medios de pago.

Consultas (Reports API), mismo `merchant` + `test` + `language` + `command`:
- `ORDER_DETAIL` con `details.orderId`
- `ORDER_DETAIL_BY_REFERENCE_CODE` con `details.referenceCode`
- `TRANSACTION_RESPONSE_DETAIL` con `details.transactionId` (UUID)
- `PING`
```json
{ "test": false, "language": "en", "command": "ORDER_DETAIL",
  "merchant": { "apiLogin": "<login>", "apiKey": "<key>" },
  "details": { "orderId": 123456 } }
```
Respuesta: `{ "code": "SUCCESS", "error": null, "result": { "payload": {...} } }`. El pedido incluye `status` (ejemplo `CAPTURED`), `transactions[]` con `transactionResponse` (`state`, `responseCode`, `pendingReason`, `trazabilityCode`, `authorizationCode`, `operationDate`...). Fechas JSON en epoch ms.
Recomendacion (DOC/services/queries.html): primera consulta ~7 minutos tras crear la transaccion; transferencias bancarias solo cada 10 minutos; no reintentar si PayU indica que no existe.
NO VERIFICADO: lista completa de valores de `status` de la orden (la doc leida solo muestra `CAPTURED`).

## 7. Estados y codigos de respuesta

Fuente: DOC/getting-started/response-codes-and-variables.html

| Estado | Respuesta lap | Respuesta pol | Confirmacion state_pol |
|---|---|---|---|
| APPROVED | 4 | 4 | 4 |
| DECLINED | 6 | 6 | 6 |
| ERROR | 104 | 6 | n/a |
| EXPIRED | 5 | 5 | 5 |
| PENDING | 7 | 7 | n/a |
| PENDING sub-estados pol | n/a | 10, 12, 14, 15, 18 | n/a |
| SUBMITTED | sin codigo en la doc | | |

Codigos de respuesta (lapResponseCode -> polResponseCode / response_code_pol): APPROVED 1; PAYMENT_NETWORK_REJECTED 4; ENTITY_DECLINED 5; INSUFFICIENT_FUNDS 6; INVALID_CARD 7; CONTACT_THE_ENTITY 8; EXPIRED_CARD 9; RESTRICTED_CARD 10; INVALID_EXPIRATION_DATE_OR_SECURITY_CODE 12; REPEAT_TRANSACTION 13; INVALID_TRANSACTION 14; EXCEEDED_AMOUNT 17; ABANDONED_TRANSACTION 19; EXPIRED_TRANSACTION 20; CREDIT_CARD_NOT_AUTHORIZED_FOR_INTERNET_TRANSACTIONS 22; ANTIFRAUD_REJECTED y BANK_FRAUD_REJECTED 23; DIGITAL_CERTIFICATE_NOT_FOUND 9995; BANK_UNREACHABLE / PAYMENT_NETWORK_NO_CONNECTION / NO_RESPONSE 9996; ENTITY_MESSAGING_ERROR 9997; NOT_ACCEPTED_TRANSACTION 9998; ERROR y variantes internas 9999. Pendientes: PENDING_TRANSACTION_REVIEW 15; PENDING_TRANSACTION_CONFIRMATION y PENDING_PAYMENT_IN_ENTITY y PENDING_NOTIFYING_ENTITY 25; PENDING_PAYMENT_IN_BANK 26; PENDING_SENT_TO_FINANCIAL_ENTITY 29; PENDING_AWAITING_PSE_CONFIRMATION 9994; PENDING_TRANSACTION_TRANSMISSION 9998.
Tipos de medio de pago: 2 CREDIT_CARD, 4 PSE, 5 ACH, 6 DEBIT_CARD, 7 CASH, 8 REFERENCED, 10 BANK_REFERENCED, 14 SPEI.
Mapeo PSE en respuesta (payments-api-colombia): pol 4 / resp 1 aprobada; 6 / 5 fallida; 6 / 4 rechazada; 12 o 14 con 9994 o 25 pendiente.
Nota de la doc: BANK_ACCOUNT_ACTIVATION_ERROR aparece como 8 y como 9999 segun la seccion.

## 8. Sandbox y tarjetas de prueba

Fuente: DOC/getting-started/test-your-solution.html (aclaracion: "el ambiente de pruebas no replica datos de produccion").

Credenciales de sandbox publicadas (compartidas, publicas): apiLogin `pRRXKOl8ikMmt9u`, apiKey `4Vj8eK4rloUd272L48hsrarnUA`, Public Key `PKaC6H4cEDJD919n705L544kSU`. `merchantId` 508029 aparece en los ejemplos de firma de la doc (en la pagina de sandbox leida NO se confirmo el merchantId; verificar). accountId Colombia 512321 (otros: AR 512322, BR 512327, CL 512325, MX 512324, PA 512326, PE 512323).
Tarjetas Colombia (publicadas): AMEX 377813000000001, 377847626810864, 376402004977124, 376414000000009; CODENSA 5907120000000009; CRM 5282096712463427; DAVIVIENDA 5247081012761500; DINERS 36032400000007, 36032404150519, 36032440201896; MASTERCARD 5471300000000003, 5120697176068275; NEQUI 4093551018099251; VISA 4097440000000004, 4037997623271984, 4111111111111111; VISA debito 4509420000000008.
Reglas de resultado: aprobada -> titular `APPROVED`, CVV `777` (AMEX `7777`), mes de vencimiento < 6, anio >= 2023 (ej. 05/2025). Rechazada -> titular `REJECTED`, CVV `666` (AMEX `6666`), mes > 6 (ej. 07/2027). Mes 6 no especificado. El numero debe ser valido para la franquicia. Si falla con `test=false`, usar `test=true`. PSE se prueba con una guia PDF separada (NO VERIFICADO su contenido). NO VERIFICADO: como simular PENDING y 3DS en sandbox.

## 9. Impacto de seguridad (analisis para el laboratorio)

Derivado de lo documentado; son observaciones, no afirmaciones de la doc salvo donde se indique.
1. Firma basada en hash MD5/SHA1 con ApiKey como secreto compartido (concatenacion con `~`): no es HMAC; MD5/SHA1 debiles para integridad moderna. SHA256 es opcional via `algorithmSignature`.
2. Verificar con valores recibidos: la doc manda usar los valores del POST/GET, pero el comercio DEBE comparar ademas `reference_sale`, `value` y moneda contra su propia orden; si no, un pago legitimo de monto menor valida la firma (ataque de monto/referencia sustituida).
3. Comparar firmas en tiempo constante y normalizar el redondeo: hay dos reglas distintas (respuesta: half-even a 1 decimal; confirmacion: 1 decimal si el segundo es 0, si no 2). Implementar mal produce falsos negativos o permite discrepancias de centavos. El ejemplo PHP de la doc no cumple half-even en casos limite.
4. La pagina de respuesta llega por GET desde el navegador: es manipulable y se puede reproducir; la doc indica no actualizar BD ahi. Usar confirmacion y/o consulta Reports API para conciliar.
5. Confirmacion: idempotencia (reintentos con mismo `reference_sale` y distinto `transaction_id`); proteger contra replay; la doc exige URL publica y sin autenticacion basica, por lo que la firma es la unica defensa (no hay IPs de origen documentadas: NO VERIFICADO).
6. En el formulario, `amount`, `tax`, `referenceCode` se firman parcialmente: `tax`, `taxReturnBase`, `description`, `buyerEmail` NO entran en la firma, podrian alterarse en el cliente si el formulario no se genera en servidor. Calcular siempre la firma en el servidor; nunca exponer ApiKey en el frontend.
7. Payments API envia apiLogin/apiKey en el cuerpo JSON y numero de tarjeta/CVV en claro (alcance PCI): cuidado con logs y proxies. Los datos del titular `deviceSessionId`, `cookie`, `userAgent` alimentan antifraude.
8. Credenciales de sandbox publicas y compartidas: no sirven de secreto; en el laboratorio usar claves propias ficticias.
9. Mensaje de la doc: la `test` flag (0/1, true/false) conmuta entorno; riesgo de dejar `test` o URL de sandbox en produccion (la propia doc tiene un ejemplo con `test=0` y URL sandbox).
10. Reports API: consultar el estado antes de liberar bienes en estados PENDING; respetar el limite de frecuencia (7 min / 10 min) para evitar bloqueos.

## 10. Resumen (verificado y pendiente)

1. VERIFICADO: URLs sandbox/produccion de WebCheckout, Payments API y Reports API 4.0.
2. VERIFICADO: formula del formulario `ApiKey~merchantId~referenceCode~amount~currency` (+ paymentMethods~iin~pseBanks); vector MD5 recomputado OK.
3. VERIFICADO: firma de respuesta con `transactionState` y half-even a 1 decimal; 2 vectores recomputados OK.
4. VERIFICADO: firma de confirmacion con `state_pol`; regla 1 decimal si segundo es 0; vector 150.26 OK; vector 150.0 de la doc NO coincide al recomputar (discrepancia).
5. VERIFICADO: estados (4/6/104/5/7) y tabla de codigos lap/pol; tipos de medio de pago.
6. VERIFICADO: Payments API JSON (SUBMIT_TRANSACTION, efectivo, PSE, GET_BANKS_LIST) y comandos Reports (ORDER_DETAIL, ORDER_DETAIL_BY_REFERENCE_CODE, TRANSACTION_RESPONSE_DETAIL, PING).
7. VERIFICADO: credenciales y tarjetas de sandbox publicadas, y reglas APPROVED/REJECTED con CVV 777/666.
8. NO VERIFICADO: host canonico (developers.payulatam.com daba 404; se uso mirror GitHub Pages), version en espanol.
9. NO VERIFICADO: formula de firma en Payments API con formato de decimales exacto, auth alternativa, valores completos de `status`, IPs de origen y politica de reintentos de confirmacion, merchantId de sandbox en la pagina de pruebas, simulacion de PENDING/3DS, guia PSE.
10. Pendiente: contrastar con la doc en espanol y probar vectores de firma con un modulo de laboratorio.

## Cierre de puntos abiertos

Fecha: 2026-12-14. Perfil `payu`, prefijo `/payu`, variables `PAYU_*`. Abreviaturas: `CANON = https://developers.payulatam.com/latam` y `MIRROR = https://developers-payu-latam.github.io/latam` (repo `developers-payu-latam/developers-payu-latam.github.io`, ultimo commit 2023-12-26, contenido heredado de 2022-2023). Las secciones 1 a 10 de arriba son la investigacion previa (sobre el espejo); donde esta seccion contradice a una anterior, MANDA esta.

| Punto | Resultado | Fuente |
|---|---|---|
| Host canonico | CERRADO. `developers.payulatam.com` SI esta vivo: `/` -> 302 `/latam/` -> `/latam/en/` (200). Los 404 previos venian de rutas HEREDADAS: la documentacion se reorganizo y `.../webcheckout-integration/confirmation-page.html` y `response-page.html` ya no existen en el host canonico. Rutas vigentes: `CANON/{en,es}/docs/integrations/confirmation-url.html`, `.../response-url.html`, `.../integrations/webcheckout-integration/payment-form.html`, `.../integrations/api-integration/payments-api-colombia.html`, `.../queries-api.html`, `.../getting-started/response-codes-and-variables.html`, `.../services/queries.html`. El espejo es una copia anterior; el canonico manda. | `curl -I https://developers.payulatam.com/` y `https://developers.payulatam.com/latam/en/docs.html` (indice con todas las rutas) |
| Version en espanol | CERRADO. `CANON/es/docs/integrations/confirmation-url.html` y `response-url.html` leidas: mismas formulas, mismas reglas de redondeo, mismo texto de reintentos y misma lista de IP que EN (ultima modificacion 2026-02-01). `getting-started/test-your-solution.html` (EN y ES) respondio 503 "site under maintenance" el 2026-12-14: las tarjetas de prueba se tomaron del espejo (repo oficial de la documentacion). | `CANON/es/docs/integrations/confirmation-url.html`, `CANON/es/docs/integrations/response-url.html` |
| Version de API emulada | Payments API 4.0 (`payments-api-colombia`, modificada 2026-05-22), Reports/Queries API 4.0 (`queries-api`, 2022-06-24), WebCheckout (formulario 2025-05-08; respuesta y confirmacion 2026-02-01). | pie de cada pagina |
| Vector oficial de confirmacion con MD5 erroneo | CERRADO. La pagina heredada publicaba `MD5(...~TestPayU04~150.0~USD~6) = b607a2c2fa100e0947b206d41864fb86`; el MD5 real es `df67936f918887b2aa31688a77a10fe1` (recomputado). La pagina canonica vigente (2026-02-01) YA NO contiene ese vector: lo sustituyo por vectores HMAC-SHA256 (`PayUTest01`, secreto `test123`), que SI reproduzco: `...~150.0~USD~4` -> `65fb2b34...b66f`, `...~150.25~USD~4` -> `7770a793...8024`. El vector erroneo NO se usa (queda como test que documenta el hallazgo). El vector `150.26 -> 1d95778a...` (heredado) si coincide. | `CANON/en/docs/integrations/confirmation-url.html` (seccion Signature Examples); `PayuSignTest` |
| Regla de redondeo de la pagina de RESPUESTA | CERRADO, confirmada en EN y ES: half-even a 1 decimal sobre `TX_VALUE`. Vectores HMAC-SHA256 con `test123` reproducidos: 150.25->150.2 `5ac639cc...57d1`; 150.35->150.4 `7bbb5dd2...4905`; 150.34->150.3 `50c8aae3...3e8a` (el 150.34 era "no recomputado" en la ficha; ahora recomputado; el MD5 `779f163be9347a691bcdb25064644795` tambien). Implementado con `BigDecimal` exacto y `RoundingMode.HALF_EVEN` (no `double`). El ejemplo PHP de la doc heredada (`number_format`) NO es half-even; no se usa. | `CANON/en/docs/integrations/response-url.html` |
| Regla de redondeo de la CONFIRMACION | CERRADO, distinta de la anterior: 1 decimal si el segundo decimal es 0 (150.00 -> 150.0), si no 2 (150.25 -> 150.25, la respuesta daria 150.2). Confirmado en EN y ES. | `CANON/en/docs/integrations/confirmation-url.html` |
| Algoritmos | NUEVO respecto a la ficha: la doc vigente admite `MD5`, `SHA` (SHA-1), `SHA256` y `HMAC-SHA256` en `algorithmSignature`; con HMAC se puede usar la `apiKey` como clave secreta o una clave propia, y la `apiKey` va siempre primera en la cadena. Vectores del formulario reproducidos (`apiKey~508029~TestPayU~20000~COP`): MD5 `7ee7cf80...`, SHA-1 `fa890d3f...`, SHA-256 `af3899a2...`, HMAC(apiKey) `eaf61598...`, HMAC(`secret123`) `9b269405...`. | `CANON/en/docs/integrations/webcheckout-integration/payment-form.html` |
| Politica de reintentos de la confirmacion | NO DOCUMENTADA por fuente primaria. Lo unico que existe: el campo `attempts` ("numero de intentos que PayU realizo para enviar la confirmacion"), el requisito de responder HTTP 200 sin HTML, y que el comercio recibe una confirmacion por cada intento de pago (mismo `reference_sale`/`reference_pol`, distinto `transaction_id`). -> DECISION DE LABORATORIO (abajo). | `CANON/en/docs/integrations/confirmation-url.html` |
| IP de origen de PayU | CERRADO (antes NO VERIFICADO): produccion `34.233.144.154`, `184.73.94.138`, `52.73.124.136`; sandbox `54.158.171.129` ("todas las peticiones webhook provienen de estas IP"). En el laboratorio el nucleo origina la peticion dentro de la red docker; la lista no se aplica (el comercio de laboratorio puede usarla en su receptor). | misma pagina, seccion Whitelist of IP Addresses |
| Firma de la transaccion en Payments API (`transaction.order.signature`) | CERRADO con vector oficial reproducido: `MD5(apiKey~merchantId~referenceCode~TX_VALUE~currency)`. Ejemplo oficial de SUBMIT_TRANSACTION (ApiKey `4Vj8eK4rloUd272L48hsrarnUA`, merchantId 508029, `referenceCode` `PRODUCT_TEST_2021-06-23T19:59:43.229Z`, TX_VALUE 65000 COP) -> `1d6c33aed575c4974ad5c0be7c6a1c87` (recomputado; con `65000.0` o `65000.00` NO coincide). Formato del valor: la doc firma el entero sin decimales; el SDK PHP oficial redondea half-even a 0 decimales; el SDK Java oficial usa el patron `###.00` (discrepan entre si). El laboratorio acepta las representaciones EXACTAS del mismo valor (`65000`, `65000.0`, `65000.00`); con centavos solo `x.y`/`x.yz` (nunca redondeado). Algoritmo MD5 (SDK) y, por decision de lab, SHA-1/SHA-256 segun la longitud hex. | `CANON/en/docs/integrations/api-integration/payments-api-colombia.html` (ejemplo de request); `SignatureUtil.php` (`developers-payu-latam/payu-latam-php-payments-sdk`, commit 39e59b5) y `SignatureHelper.java` (`developers-payu-latam/payu-latam-java-payments-sdk`, commit 6370385) |
| Formato de `amount` en la firma del formulario | CERRADO: se firma el valor TAL COMO SE ENVIA (`20000` -> `7ee7cf80...`; `3` -> `ba9ffa71...`); no se normaliza. | payment-form.html (ejemplo con `TestPayU`) |
| `paymentMethods`/`iin`/`pseBanks` en la firma | Doc: "anexalos en este orden `~paymentMethods~iin~pseBanks`" (ambiguo: solo los presentes o los tres). Decision de lab: se acepta cualquiera de las dos variantes. | payment-form.html |
| Valores de `status` de la orden (Reports) | NO CERRADO: la doc solo muestra `CAPTURED`. Decision de lab: `NEW`, `IN_PROGRESS`, `CAPTURED`, `DECLINED`, `EXPIRED`, `CANCELLED`, `ERROR`. | queries-api.html |
| Respuesta Reports para orden inexistente | NO DOCUMENTADO. Decision de lab: `{"code":"SUCCESS","error":null,"result":{"payload":null}}` (igual para orden de otro comercio). | - |
| Auth alternativa, simular PENDING/3DS, guia PSE | NO CERRADO (la doc no los describe en lo leido). El laboratorio solo usa `merchant.apiLogin/apiKey` en el cuerpo, no emula PENDING ni 3DS por API (una tarjeta que exige 3DS se declina con `CREDIT_CARD_NOT_AUTHORIZED_FOR_INTERNET_TRANSACTIONS`) y no implementa PSE/efectivo. | - |

### Decisiones de laboratorio (NO son comportamiento documentado de PayU)

1. **Reintentos de confirmacion**: 1 intento + 5 reintentos a +1 min, +5 min, +30 min, +2 h, +12 h (backoff por defecto del nucleo); el campo `attempts` lleva el numero de intento. **Entregado = HTTP 200 exacto** (la doc pide "200 OK"); 201/204/409 y cualquier otro codigo cuentan como fallo y se reintentan. Confirmaciones solo en estado final: aprobada (4), rechazada (6), expirada (5); la cancelacion del pagador se notifica como rechazada (`state_pol=6`, `ABANDONED_TRANSACTION` 19). ERROR (104) y pendientes no se confirman.
2. **Destino de la confirmacion**: siempre la URL registrada del comercio (`PAYU_n_WEBHOOK_URL`). `confirmationUrl` (formulario) y `notifyUrl` (Payments API) se aceptan solo si su HOST coincide con el registrado; el resto de la URL se ignora (PayU real usa la de la peticion; endurecimiento de lab contra SSRF/desvio).
3. **Algoritmo de las firmas de respuesta y confirmacion**: el declarado en `algorithmSignature` del formulario (MD5 por defecto; Payments API: MD5). HMAC-SHA256 usa como clave `PAYU_n_HMAC_SECRET` si existe, si no la `apiKey`.
4. **Estados/codigos**: tabla de la seccion 7. Mapeo adquirente->PayU (lab): `05` ENTITY_DECLINED(5), `51` INSUFFICIENT_FUNDS(6), `54` EXPIRED_CARD(9), `14` INVALID_CARD(7), antifraude ANTIFRAUD_REJECTED(23), otros PAYMENT_NETWORK_REJECTED(4); `91/96` -> estado ERROR (104).
5. **Regla de sandbox por titular/CVV** (APPROVED/777, REJECTED/666): solo la Payments API con `test=true`, como decision de pasarela ANTES de autorizar (titular `REJECTED` o CVV `666/6666` -> DECLINED `PAYMENT_NETWORK_REJECTED`); lo demas pasa por el autorizador del nucleo (decide por PAN). El mes de vencimiento no se usa (mes 6 sin especificar y el anio 2023 de la doc esta vencido). La pagina alojada del nucleo no aplica la regla.
6. **Referencias**: una orden por sesion; una referencia con orden APPROVED se rechaza (409 / ERROR); abierta con mismo monto se reanuda (solo WebCheckout); con orden en 3DS se rechaza; si todas terminaron sin aprobar se crea una orden nueva con el mismo `reference_sale` (varias confirmaciones). `referenceCode` 1..64 caracteres `[A-Za-z0-9_.:-]` (PayU: 255; el nucleo guarda 64).
7. **Montos**: unidades de moneda con hasta 2 decimales; internamente unidades menores (x100); maximo 999999.99 por limite del nucleo (`amount <= 99999999` menores). `tax`/`taxReturnBase`/`buyerEmail`/`telephone`/`buyerFullName` son opcionales en el lab (en PayU son obligatorios); si llegan `tax + taxReturnBase <= amount`.
8. **Autenticacion**: WebCheckout = firma del formulario con la apiKey (comercio inexistente y firma invalida dan la misma pagina 400); APIs JSON = `merchant.apiLogin/apiKey` en el cuerpo, comparacion en tiempo constante (el tiempo no depende de que el login exista), mismo error `Invalid credentials`. Limites: 30 formularios/min/IP, 300 llamadas API/min/IP, `PAYLAB_API_PER_MIN`/min/comercio, 10 fallos de auth/min/IP. HTTP: errores de negocio 200 con `code=ERROR`; 400 cuerpo no analizable; 415 tipo de contenido; 429 limites. Solo JSON (sin XML). Sin cabecera de idempotencia (PayU no la tiene): la proteccion de duplicados es la regla de referencias.
9. **Credenciales**: se generan `lab_login_*`/`lab_key_*`, no las publicas de sandbox de PayU. `merchantId` 7100101/7100102, `accountId` 710011/710012.
10. **Ids**: `orderId` 9 digitos aleatorios (no secuenciales), `transactionId` UUID v4, `reference_pol` = `orderId`.

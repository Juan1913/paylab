# Transbank Webpay Plus (REST v1.2) - Ficha de contrato de API

Fuentes (documentacion publica oficial, consultadas 2026-12-14):
- [REF] https://www.transbankdevelopers.cl/referencia/webpay
- [DOC] https://www.transbankdevelopers.cl/documentacion/webpay-plus
- [PROD] https://www.transbankdevelopers.cl/producto/webpay
- [EMP] https://www.transbankdevelopers.cl/documentacion/como_empezar

Alcance: laboratorio local con datos falsos que emula el CONTRATO, sin marca. Lo no confirmado se marca NO VERIFICADO.

## 1. Hosts y rutas

| Entorno | Host | Fuente |
|---|---|---|
| Integracion | https://webpay3gint.transbank.cl | [REF], [EMP] |
| Produccion | https://webpay3g.transbank.cl | [REF], [EMP] |

Base de ruta: `/rswebpaytransaction/api/webpay/v1.2` [REF]. TLS 1.2 o superior [REF].

| Operacion | Metodo y ruta (relativa a `/transactions`) | Fuente |
|---|---|---|
| Crear | POST `/transactions` | [REF] |
| Confirmar (commit) | PUT `/transactions/{token}` | [REF] |
| Estado | GET `/transactions/{token}` | [REF] |
| Reversa/anulacion | POST `/transactions/{token}/refunds` | [REF] |
| Captura diferida | PUT `/transactions/{token}/capture` | [REF] |

El token va en la URL, no en el body [REF].

## 2. Autenticacion [REF]

Cabeceras en cada llamada:
```
Tbk-Api-Key-Id: <codigo de comercio>
Tbk-Api-Key-Secret: <llave secreta>
Content-Type: application/json
```
Codigos de comercio de produccion e integracion son distintos. La llave secreta de produccion se entrega por correo tras un proceso de validacion; "no debes compartirla" [EMP]. La doc recomienda guardar credenciales en variables de entorno, no en codigo [REF].

## 3. Flujo paso a paso

1. Comercio: `POST /transactions` con buy_order, session_id, amount, return_url -> recibe `token` y `url` [REF].
2. Comercio redirige al navegador del cliente a `url` enviando el token como `token_ws` (formulario POST). Detalle del metodo de envio: NO VERIFICADO en lo leido (no aparecio en el texto extraido).
3. Cliente elige medio de pago, se autentica con el emisor, se autoriza [PROD].
4. Webpay redirige el navegador a `return_url` con parametros segun el caso (seccion 5).
5. Comercio: `PUT /transactions/{token}` (commit) -> resultado final [REF]. "Se llama cuando el comercio recupera el control por return_url" [REF].
6. Opcional: `GET /transactions/{token}` para consultar estado; disponible "en los 7 dias desde su creacion" [DOC].
7. Opcional: refund o capture.

## 4. Endpoints con ejemplos

### Crear [REF]
```json
POST /rswebpaytransaction/api/webpay/v1.2/transactions
{
  "buy_order": "ordenCompra12345678",
  "session_id": "sesion1234557545",
  "amount": 10000,
  "return_url": "http://www.comercio.cl/webpay/retorno"
}
```
Respuesta 200 (forma; valores del token son ejemplo del lab):
```json
{ "token": "<64 caracteres>", "url": "https://webpay3gint.transbank.cl/webpayserver/initTransaction" }
```
Limites: buy_order max 26 (letras, numeros y `|_=&%.,~:/?[+!@()>-`, sin acentos); session_id max 61; amount max 17 de largo, USD hasta 2 decimales; return_url max 256; token largo 64; url max 255 [REF].

### Commit / Status (misma estructura) [REF]
```json
{
  "vci": "TSY", "amount": 10000, "status": "AUTHORIZED",
  "buy_order": "ordenCompra12345678", "session_id": "sesion1234557545",
  "card_detail": { "card_number": "6623" },
  "accounting_date": "0522", "transaction_date": "2019-05-22T16:41:21.063Z",
  "authorization_code": "1213", "payment_type_code": "VN",
  "response_code": 0, "installments_number": 0
}
```
accounting_date MMDD; transaction_date ISO 8601; authorization_code max 6; card_number ultimos 4 (max 19); tambien `installments_amount` y `balance` [REF]. `response_code` 0 = aprobada.

### Refund [REF]
```json
POST /transactions/{token}/refunds
{ "amount": 1000 }
```
(La ref. tambien menciona `commerce_code` y `buy_order` en el body para Mall.)
Respuesta NULLIFIED:
```json
{ "type": "NULLIFIED", "authorization_code": "123456",
  "authorization_date": "2019-03-20T20:18:20Z",
  "nullified_amount": 1000.00, "balance": 0.00, "response_code": 0 }
```
Si es REVERSED solo se devuelve `type`. CLP entero; USD 2 decimales.

### Captura diferida (solo credito) [REF]
```json
PUT /transactions/{token}/capture
{ "buy_order": "415034240", "authorization_code": "12345", "capture_amount": 1000 }
```
Respuesta: token, authorization_code, authorization_date, captured_amount, response_code.

### Mall [REF]
Create lleva `details[]` con `amount`, `commerce_code` (12), `buy_order` (max 26). Commit/status devuelve `details[]` con resultado por tienda.

### Errores HTTP [REF]
200, 204, 400 (campo mal formado/inesperado), 401 (api key/secret invalidos), 404 (transaccion no encontrada), 405, 406, 415, 422 (validacion/negocio), 500. Cuerpo: `{"error_message": "..."}`.

## 5. Flujos de retorno [DOC]

| Caso | Parametros que llegan a return_url |
|---|---|
| Normal (aprobado o rechazado) | solo `token_ws` |
| Timeout | `TBK_ID_SESION`, `TBK_ORDEN_COMPRA`; NO llega token |
| Abandono (cliente pulsa anular) | `TBK_TOKEN`, `TBK_ID_SESION`, `TBK_ORDEN_COMPRA` (no `token_ws`) |
| Error en formulario y "volver al sitio" | `token_ws`, `TBK_TOKEN`, `TBK_ID_SESION`, `TBK_ORDEN_COMPRA` (replicable solo en produccion) |

Regla practica: confirmar solo si llega `token_ws` sin `TBK_TOKEN` (inferencia del lab; la doc indica que en abandono no se debe confirmar segun una fuente secundaria, no oficial). Emular en el lab: GET y POST al return_url NO VERIFICADO (la doc leida no precisa metodo HTTP del retorno).

## 6. Plazos [DOC] [PROD]

- Vigencia del token: 5 minutos para usarse en un pago [DOC].
- Timeout del formulario: produccion 4 min, integracion 10 min; luego se aborta automaticamente [DOC].
- Consulta de estado: 7 dias desde creacion [DOC].
- Reversa: antes de 3 horas de la confirmacion, monto total; despues, anulacion. Plazo de anulacion: 90 dias desde la venta [PROD].
- Captura diferida: maximo 7 dias calendario; si no, se libera la retencion [PROD].
- Plazo maximo entre retorno y commit: NO VERIFICADO (la doc no lo explicita en lo leido; la vigencia de 5 min del token sugiere un limite pero no esta confirmado para commit). Comportamiento si no se hace commit: NO VERIFICADO (la doc leida no lo describe).

## 7. Estados y codigos

Estados [REF]: INITIALIZED, AUTHORIZED, REVERSED, FAILED, NULLIFIED, PARTIALLY_NULLIFIED, CAPTURED.

payment_type_code [REF]: VD debito, VN normal, VC cuotas, SI 3 cuotas sin interes, S2 2 cuotas sin interes, NC N cuotas sin interes, VP prepago.

response_code: 0 = aprobada [REF]. Rechazos nivel 1 [PROD]: -1 error en datos, -2 falla de procesamiento (parametros tarjeta/cuenta), -3 error de transaccion, -4 rechazo emisor, -5 posible riesgo de fraude. Nivel 2 (desde 2021-03-01, se activa por correo a soporte) [PROD]: -1 tarjeta invalida, -2 error de conexion, -3 excede monto maximo, -4 fecha expiracion invalida, -5 problema de autenticacion, -6 rechazo general, -7 tarjeta bloqueada, -8 tarjeta vencida, -9 transaccion no soportada, -10 problema en la transaccion, -11 excede reintentos de rechazos.

vci [REF]: ej. TSY (autenticacion exitosa), TSN, NP, U3, INV, A, CNP1, EOP, BNA, ENA (y variantes foraneas TSYS, TSAS, etc.). La doc dice que el comercio NO debe validar este campo (aparecen valores nuevos sin documentar).

Codigos de error refund [REF]: 304 campos nulos; 245 comercio no existe; 22 comercio no activo; 316 comercio no coincide con certificado/hijo de Mall; 308 operacion no permitida; 274 transaccion no encontrada; 16 no permite reversa; 292 no autorizada; 284 periodo de anulacion excedido; 310 ya anulada; 311 monto excede saldo; 312 error generico; 315 error autorizador; 53 anulacion parcial no permitida en cuotas.

Codigos de error capture [REF]: 304, 245, 22, 316, 308, 274, 16 (no es captura diferida), 292, 284 (periodo de captura excedido), 310 (previamente reversada), 309 (previamente capturada), 311 (excede monto autorizado), 315.

## 8. Credenciales y tarjetas de integracion publicadas [EMP]

Estos valores son publicos en la documentacion oficial y validos solo para el entorno de integracion.

| Producto | Codigo de comercio |
|---|---|
| Webpay Plus | 597055555532 |
| Webpay Plus Captura Diferida | 597055555540 |
| Webpay Plus Mall / Tienda 1 / Tienda 2 | 597055555535 / 597055555536 / 597055555537 |
| Oneclick Mall / T1 / T2 | 597055555541 / 597055555542 / 597055555543 |
| Transaccion Completa | 597055555530 |

Llave secreta de integracion (todos los Webpay): `579B532A7440BB0C9079DED94D31EA1615BACEB56610332264630D42D0A36B1C` [EMP][REF]. (Patpass tiene otra; fuera de alcance.)

Tarjetas [EMP] (cualquier fecha de expiracion):
| Tipo | Numero | CVV | Resultado |
|---|---|---|---|
| VISA | 4051 8856 0044 6623 | 123 | Aprobada |
| AMEX | 3700 0000 0002 032 | 1234 | Aprobada |
| MASTERCARD | 5186 0595 5959 0568 | 123 | Rechazada |
| Redcompra | 4051 8842 3993 7763 | n/a | Aprobada |
| Redcompra | 4511 3466 6003 7060 | n/a | Aprobada |
| Redcompra | 5186 0085 4123 3829 | n/a | Rechazada |
| Prepago VISA | 4051 8860 0005 6590 | 123 | Aprobada |
| Prepago MASTERCARD | 5186 1741 1062 9480 | 123 | Rechazada |

Formulario de autenticacion: RUT 11.111.111-1, clave 123 [EMP].

## 9. Impacto de seguridad (analisis para el lab)

Hechos documentados:
- El resultado del pago solo se consolida cuando el comercio llama commit; el retorno por navegador solo trae `token_ws` [DOC][REF].
- Autenticacion server-to-server con par Id/Secret en cabeceras; el secreto identifica al comercio [EMP].

Inferencias (no afirmadas por la doc):
- Redireccion del navegador no es prueba de pago: un atacante puede forzar/replicar la URL de retorno con un token propio u otro. El comercio debe hacer commit/status server-side y comparar `buy_order`, `amount`, `session_id` y `status == AUTHORIZED` con `response_code == 0` contra su pedido.
- Tokens de otro pedido: validar que el token pertenezca a la orden en sesion (el token no esta ligado al usuario por la API).
- No se encontro mecanismo de webhook firmado en la doc leida (NO VERIFICADO que no exista; solo no aparece). Por tanto no hay notificacion asincrona: si el cliente cierra el navegador tras pagar, el comercio no se entera salvo que consulte status (ventana 7 dias).
- Abandono/timeout traen TBK_ORDEN_COMPRA y TBK_ID_SESION controlables por el cliente: no confiar en ellos para marcar pedidos.
- Secreto de integracion publico: nunca reutilizar patrones donde produccion acepte llaves de integracion; separar hosts.
- No validar `vci` (doc lo advierte). Montos CLP enteros: validar tipo.
- Idempotencia de commit (doble commit) y comportamiento ante commit tardio: NO VERIFICADO.
- Rate limits, firma de respuestas, IPs de origen: NO VERIFICADO.

## 10. Resumen (verificado / pendiente)

1. VERIFICADO: hosts int/prod, base `/rswebpaytransaction/api/webpay/v1.2`, 5 endpoints.
2. VERIFICADO: cabeceras Tbk-Api-Key-Id / Tbk-Api-Key-Secret, TLS 1.2+.
3. VERIFICADO: body y respuesta de create y commit, limites de campos.
4. VERIFICADO: 4 flujos de retorno y sus parametros (token_ws, TBK_TOKEN, TBK_ORDEN_COMPRA, TBK_ID_SESION).
5. VERIFICADO: token 5 min; formulario 4 min prod / 10 min int; status 7 dias.
6. VERIFICADO: estados, payment_type_code, rechazos nivel 1/2, errores refund/capture, errores HTTP.
7. VERIFICADO: reversa <3 h, anulacion hasta 90 dias, captura diferida 7 dias.
8. VERIFICADO: credenciales y tarjetas de integracion publicas, RUT/clave de prueba.
9. NO VERIFICADO: metodo exacto de redireccion al formulario y metodo HTTP del retorno; plazo de commit; doble commit; webhooks (no hallados); rate limits.
10. Pendiente: ejemplo literal de errores 422 y respuesta de status de transaccion en estado INITIALIZED/FAILED; el analisis de seccion 9 es inferencia propia.

## Cierre de puntos abiertos

Fecha de cierre: 2026-12-14. Version de API emulada: **Webpay Plus REST v1.2** (`/rswebpaytransaction/api/webpay/v1.2`). Fuentes consultadas: la pagina de referencia completa (se leyo el tramo restante, caracteres 100.000 en adelante), la documentacion de Webpay Plus, el codigo del SDK oficial Java (`TransbankDevelopers/transbank-sdk-java`) y issues de los repositorios oficiales de la organizacion `TransbankDevelopers` donde personal de Transbank responde (marcados "issue oficial"). Un issue NO es documentacion normativa: lo que solo se apoya en ellos se marca como observado/decision de laboratorio.

Leyenda: [P] fuente primaria (doc o codigo oficial); [O] observado en issue oficial con respuesta de Transbank; [L] decision de laboratorio explicita.

| Punto | Resultado | Fuente |
|---|---|---|
| Rutas y metodos | Confirmados en el SDK Java: POST `/transactions`; PUT `/transactions/{token}` (commit, sin cuerpo); GET `/transactions/{token}`; POST `/transactions/{token}/refunds` `{amount}`; PUT `/transactions/{token}/capture`. Base `rswebpaytransaction/api/webpay/v1.2`. [P] | https://github.com/TransbankDevelopers/transbank-sdk-java (WebpayTransaction.java, ApiConstants.java) |
| Metodo de redireccion al formulario | **POST** con un `input` llamado `token_ws`, accion = la `url` devuelta por create. No se recomienda iframe. [P] | https://www.transbankdevelopers.cl/documentacion/webpay-plus |
| Metodo de retorno a `return_url` (normal) | La doc dice que en versiones de API 1.1 y superiores el retorno tras el pago es por **GET** (antes POST). Logs de plugins oficiales en produccion lo muestran como GET con `token_ws`. [P][O] Lab: `Redirect.get` con solo `token_ws`; configurable con `TRANSBANK_RETURN_METHOD=POST` para probar comerciantes que esperan POST. | doc anterior; https://github.com/TransbankDevelopers/transbank-plugin-woocommerce-webpay-rest/issues/248 |
| Metodo de retorno en abandono | La doc indica **GET** con `TBK_TOKEN` en produccion y POST en integracion. [P] Lab: GET por defecto; `TRANSBANK_ABORT_METHOD=POST` emula integracion (el nucleo lo sirve como formulario POST). Timeout y error de formulario usan el mismo metodo que el abandono. Observado: el timeout en produccion llega por GET con `TBK_ORDEN_COMPRA` y `TBK_ID_SESION`. [O] | doc anterior; issue woocommerce #248 |
| Parametros de cada flujo | Normal: solo `token_ws` (aprobado o rechazado). Timeout: `TBK_ID_SESION` (y `TBK_ORDEN_COMPRA`), sin token. Abandono: `TBK_TOKEN`, `TBK_ID_SESION`, `TBK_ORDEN_COMPRA`, sin `token_ws`. Error de formulario ("volver al sitio"): los cuatro. Los ejemplos oficiales NO llaman a commit cuando llega `TBK_TOKEN`; Transbank: "Solo se debe hacer commit para un caso de retorno por flujo normal. Nunca en otro caso". [P][O] | doc; https://github.com/TransbankDevelopers/transbank-sdk-python/issues/161 (respuesta de `mastudillot`) |
| Timeout del formulario | 4 min produccion, 10 min integracion; luego se aborta. [P] Lab: `TRANSBANK_FORM_TIMEOUT_SECONDS`, defecto 600 (integracion). | doc |
| Vigencia del token | 5 minutos para usarse en un pago. [P] Lab: la sesion canonica expira a los 5 min si no se abre el formulario; al abrirlo (POST `token_ws`) pasa al timeout del formulario. Token usable de nuevo (refresco) mientras la sesion siga abierta. | doc |
| Plazo maximo para commit | **La documentacion no lo indica** (se leyo la pagina completa). Un responsable oficial dice que el commit falla con 422 "invalid finished state: aborted" "cuando pasa el tiempo que tiene la transaccion para ser confirmada". [O] **[L]** `TRANSBANK_COMMIT_WINDOW_SECONDS`, defecto **300 s** desde que el cliente termino de pagar. | https://github.com/TransbankDevelopers/transbank-sdk-nodejs/issues/94 |
| Que pasa si no hay commit | No documentado. **[L]** Pasada la ventana la transaccion se aborta: commit => 422 aborted; una autorizacion APPROVED sin commit se reversa sola (estado REVERSED, sesion canonica REFUNDED, asientos inversos en el libro; barrido cada 60 s y perezoso al consultar). Un rechazo sin commit solo queda abortado. Un plugin oficial menciona reversa a las 48 h, pero sin respaldo en la doc: no se adopto. | doc; issue prestashop #100 (https://github.com/TransbankDevelopers/transbank-plugin-prestashop-webpay-rest/issues/100) |
| Doble commit | No documentado. Observado: en logs de un issue oficial, varios commit seguidos al mismo token devolvieron el mismo JSON AUTHORIZED, y en algun punto un 422 sin mensaje visible. [O] **[L]** Commit repetido => 200 con el MISMO resultado mientras el estado no haya cambiado (nunca re-autoriza ni mueve dinero); tras reversa/anulacion/captura => 422 `Transaction has an invalid finished state: <estado>`. El commit se serializa con un bloqueo por token (advisory lock) para evitar carreras. | issue prestashop #100 |
| Formato de error | HTTP 4xx/5xx con cuerpo `{"error_message": "..."}` (ej. `token is required`). 400 mal formado, 401 credenciales, 404 no encontrada, 422 validacion o logica de negocio, 500. [P] Los codigos numericos de refund/capture de la tabla de la ficha (304, 311...) **ya no se devuelven**; staff oficial: la salida es `{"error_message": "Amount to refund is bigger than authorized"}`. [O] | https://www.transbankdevelopers.cl/referencia/webpay ; https://github.com/TransbankDevelopers/transbank-sdk-php/issues/228 |
| Mensajes 422 observados (textos literales) | `Transaction has an invalid finished state: aborted` (commit sobre transaccion abortada; status de esa transaccion sigue en INITIALIZED); `Invalid status '10' for transaction while authorizing. Commerce will be notified by webpay to authorize` (commit mientras no hay autorizacion, p. ej. con `TBK_TOKEN`); `Amount to refund is bigger than authorized`; `Debit or prepaid transactions only allow reverses, not nullifications.`. [O] El resto de mensajes del lab (`Invalid value for amount`, `Transaction not found`, etc.) son **[L]**. 401 observado: `Not Authorized`. | issues sdk-python #161, sdk-nodejs #94/#37, sdk-java #129, plugin-woocommerce #49 |
| Status en INITIALIZED | Existe y funciona (el SDK Python lo corrigio en 1.4.0); el JSON no esta documentado. `transaction_date` es la fecha de creacion (observado). **[L]** `{amount, status:"INITIALIZED", buy_order, session_id, transaction_date}` sin campos de autorizacion; es lo que ve el comercio hasta el commit aunque el cliente ya haya pagado. | issues sdk-python #75, plugin-woocommerce #248 |
| Status en FAILED | No hay ejemplo en la doc. **[L]** Mismo JSON que commit con `status:"FAILED"`, `response_code` negativo (nivel 1: -4 rechazo emisor, -5 posible fraude, -2 tarjeta invalida, -3 emisor/sistema, -1 otros), sin `authorization_code`. | referencia (codigos de rechazo) |
| Verificacion de aprobacion | `status == "AUTHORIZED"` Y `response_code == 0` exactamente; no validar `vci`. [P] | doc |
| Webhook | No hay webhook documentado en ninguna de las fuentes leidas (referencia completa, documentacion, SDK). `buildNotification` devuelve **null**, sin reintentos; el nucleo marca los eventos SKIPPED. El comercio debe hacer commit y/o consultar status (7 dias). | doc/ref/SDK |
| Reversa vs anulacion | Producto: reversa antes de 3 h desde la confirmacion (monto total); luego anulacion hasta 90 dias. Debito/prepago solo admiten reversa; con cuotas no hay anulacion parcial. [P][O] Lab: `TRANSBANK_REVERSE_WINDOW_MINUTES` (180). Un comentario de staff dice 30 minutos para la reversa; la ficha de producto dice 3 h y es la que se sigue. | ficha [PROD]; issue plugin-woocommerce #49 |
| Respuesta de refund | REVERSED: solo `{"type":"REVERSED"}`. NULLIFIED: `type, authorization_code, authorization_date, nullified_amount, balance, response_code`. [P] | referencia |
| Captura diferida | PUT `/capture` `{buy_order, authorization_code, capture_amount}` -> `{token, authorization_code, authorization_date, captured_amount, response_code}`. Una sola captura, monto <= autorizado. Plazo 7 dias; vencido se libera la retencion. [P] Lab: solo en comercios con `TRANSBANK_n_DEFERRED=true` (comercio 2). | referencia/producto |
| Mall | Fuera de alcance (no se acepta `details[]`; los campos `commerce_code`/`buy_order` del refund solo se admiten si coinciden con los del comercio). | |

### Decisiones de laboratorio (resumen)
1. **Modelo autorizar/commit**: la autorizacion ocurre en el pago alojado (sesion canonica APPROVED/DECLINED + asiento contable); hacia el comercio la transaccion es INITIALIZED hasta el commit, que fija AUTHORIZED o FAILED.
2. Ventana de commit 300 s, reversa automatica sin commit, replay idempotente del commit (ver tabla).
3. `token` = 32 bytes aleatorios en hex (64 caracteres opacos), mapeado a la sesion en `ProviderRefs` (kind `token`, con el estado de Transbank en `data`).
4. Montos: CLP entero 1..99.999.999 (limite del nucleo); decimales o texto => 422. Cuerpos JSON estrictos: claves duplicadas, campos inesperados o JSON roto => 400; falta/valor invalido => 422; Content-Type distinto de JSON => 415.
5. `url` del formulario = `<PUBLIC_BASE_URL>/transbank/webpayserver/initTransaction`: solo POST `token_ws` (GET => 405: el token no viaja en query), valida el token y responde 303 a la pagina de pago alojada generica.
6. Autenticacion: `Tbk-Api-Key-Id` (codigo de 12 digitos) + `Tbk-Api-Key-Secret` (`lab_tbk_...`, guardada como SHA-256, comparacion en tiempo constante); 401 identico para comercio desconocido y secreto falso. Se rechazan al arrancar el codigo `59705555xxxx` y la llave de integracion publicada. Limites por IP, por comercio y por fallos de autenticacion (429).
7. Aislamiento: token de otro comercio responde 404 `Transaction not found` identico a uno inexistente y emite `session_not_found` con `scope: other_merchant`.
8. `return_url` solo a hosts registrados del comercio (criterio de `SessionService`), max 256 caracteres.
9. `payment_type_code` por BIN+ultimos 4 de las tarjetas publicadas (Redcompra VD, prepago VP, resto VN, siempre sin cuotas); `vci`: TSY con desafio OK, TSN con desafio fallido, NP sin 3DS; `accounting_date` en hora de Chile; `response_code` nivel 1 (el nivel 2 no se emula).
10. El token en la ruta implica que el log de acceso compartido (`http_request` de `LabRequestFilter` y el log de nginx) lo registra: ver informe (cambio compartido sugerido).

### Variables de entorno
`TRANSBANK_n_COMMERCE_CODE`, `TRANSBANK_n_SECRET`, `TRANSBANK_n_NAME`, `TRANSBANK_n_DEFERRED`, `TRANSBANK_n_RETURN_HOSTS` (defecto `localhost,merchantsim`), `TRANSBANK_n_WEBHOOK_URL` (no se usa; la columna es obligatoria), y globales `TRANSBANK_RETURN_METHOD`, `TRANSBANK_ABORT_METHOD`, `TRANSBANK_COMMIT_WINDOW_SECONDS`, `TRANSBANK_REVERSE_WINDOW_MINUTES`, `TRANSBANK_FORM_TIMEOUT_SECONDS`. Las credenciales de la seccion 8 (codigo 597055555532 y su llave) son solo de referencia: el lab usa `lab_tbk_` propias.

### Pendiente / no verificado tras el cierre
Rate limits y IPs de origen de Transbank; firma de respuestas (no hay); plazo real de commit y comportamiento real sin commit; texto exacto de la mayoria de errores 422; JSON real de status en INITIALIZED/FAILED; response_code nivel 2.

# Ficha de proveedor: Stripe (contrato de API publico)

Fecha de consulta: 2026-12-14. Fuente unica: documentacion oficial publica en https://docs.stripe.com.
Proposito: referencia para un laboratorio local con datos falsos que emula el CONTRATO de API (sin marca) para practicar seguridad defensiva.

Convenciones:
- Cada dato lleva `[fuente: URL]`.
- `NO VERIFICADO` = no confirmado en las paginas consultadas; no usar como contrato sin comprobarlo.
- Los valores de ejemplo (ids, claves, firmas) son ficticios o los de la propia documentacion; no son credenciales reales.

Paginas consultadas:
- https://docs.stripe.com/webhooks
- https://docs.stripe.com/api/checkout/sessions/create
- https://docs.stripe.com/api/checkout/sessions/object
- https://docs.stripe.com/checkout/fulfillment.md?ui=full-page
- https://docs.stripe.com/api/payment_intents/object
- https://docs.stripe.com/payments/paymentintents/lifecycle
- https://docs.stripe.com/api/events/object
- https://docs.stripe.com/api/idempotent_requests
- https://docs.stripe.com/api/authentication
- https://docs.stripe.com/keys
- https://docs.stripe.com/testing
- https://docs.stripe.com/payments/3d-secure y https://docs.stripe.com/payments/3d-secure/authentication-flow

---

## 1. Flujo paso a paso (Checkout alojado, modo `payment`)

1. El servidor del comercio crea una Checkout Session: `POST https://api.stripe.com/v1/checkout/sessions` con `mode`, `line_items`, `success_url` (y opcional `cancel_url`). [fuente: https://docs.stripe.com/api/checkout/sessions/create]
2. La respuesta incluye `id` (`cs_test_...`), `status: "open"`, `payment_status: "unpaid"` y `url`. [fuente: https://docs.stripe.com/api/checkout/sessions/create]
3. El servidor redirige al cliente a `url`. `url` solo aplica a `ui_mode: hosted_page` y solo esta presente mientras la sesion esta activa. [fuente: https://docs.stripe.com/api/checkout/sessions/object]
4. El cliente paga en la pagina alojada. Si hay webhook `checkout.session.completed` y `success_url`, Checkout espera hasta 10 s a que el servidor responda al webhook antes de redirigir (con Stripe CLI redirige de inmediato). [fuente: https://docs.stripe.com/checkout/fulfillment.md?ui=full-page]
5. Redireccion a `success_url`; si se incluye el literal `{CHECKOUT_SESSION_ID}` se sustituye por el id de la sesion. Si el cliente pulsa "volver" se le envia a `cancel_url`. [fuente: https://docs.stripe.com/checkout/fulfillment.md?ui=full-page ; https://docs.stripe.com/api/checkout/sessions/create]
6. Stripe envia webhooks (`checkout.session.completed`; para metodos diferidos `checkout.session.async_payment_succeeded` / `async_payment_failed`). El servidor verifica `Stripe-Signature`, responde 2xx rapido y cumple el pedido. [fuente: https://docs.stripe.com/checkout/fulfillment.md?ui=full-page ; https://docs.stripe.com/webhooks]
7. `fulfill_checkout` debe: ser idempotente (puede ejecutarse varias veces, incluso concurrentes), recuperar la sesion con `line_items` expandido, comprobar `payment_status`, cumplir y registrar el estado. [fuente: https://docs.stripe.com/checkout/fulfillment.md?ui=full-page]
8. Los webhooks son obligatorios: no se puede depender solo de la pagina de aterrizaje porque el cliente puede no llegar a ella. [fuente: https://docs.stripe.com/checkout/fulfillment.md?ui=full-page]

Nota de la documentacion: para la mayoria de integraciones Stripe recomienda Checkout Sessions frente a PaymentIntents directos. [fuente: https://docs.stripe.com/payments/paymentintents/lifecycle]

---

## 2. Endpoints y ejemplos

Base: `https://api.stripe.com`. Las llamadas deben ser HTTPS; por HTTP plano fallan. [fuente: https://docs.stripe.com/api/authentication]

Formato de peticion: los ejemplos oficiales usan cuerpo form-urlencoded (`-d "line_items[0][price]=..."`) con claves anidadas por corchetes. [fuente: https://docs.stripe.com/api/checkout/sessions/create] (Un cuerpo JSON en v1: NO VERIFICADO.)

### 2.1 Crear Checkout Session

`POST /v1/checkout/sessions` [fuente: https://docs.stripe.com/api/checkout/sessions/create]

```
curl https://api.stripe.com/v1/checkout/sessions \
  -u "sk_test_XXXX:" \
  --data-urlencode "success_url=https://example.com/success" \
  -d "line_items[0][price]=price_XXXX" \
  -d "line_items[0][quantity]=2" \
  -d mode=payment
```

Parametros relevantes (todos de la misma fuente):
- `mode` (obligatorio): `payment` | `setup` | `subscription`.
- `line_items`: obligatorio en `payment` y `subscription`; maximo 100 en `payment`.
- `success_url`: requerido condicionalmente; no permitido si `ui_mode` es `embedded_page` o `elements`.
- `cancel_url`: opcional; si se define, Checkout muestra boton "volver"; no permitido con `embedded_page`/`elements`.
- `ui_mode`: `hosted_page` (defecto), `embedded_page`, `elements`, `form`.
- `return_url`: para `embedded_page`/`elements`.
- `client_reference_id`: hasta 200 caracteres, para conciliar con sistemas internos.
- `expires_at`: entre 30 min y 24 h tras la creacion; por defecto 24 h.
- `metadata`: mapa clave-valor.
- `customer_email` (max 800 caracteres), `customer`, `currency`, `locale`, etc.
- `payment_method_options[card][request_three_d_secure]`: fuerza 3DS (ver 3DS abajo). [fuente: https://docs.stripe.com/payments/3d-secure/authentication-flow]

Respuesta (recortada del ejemplo oficial) [fuente: https://docs.stripe.com/api/checkout/sessions/create]:

```json
{
  "id": "cs_test_a11YYufWQzNY63zpQ6QSNRQhkUpVph4WRmzW0zWJO2znZKdVujZ0N0S22u",
  "object": "checkout.session",
  "amount_subtotal": 2198,
  "amount_total": 2198,
  "cancel_url": null,
  "client_reference_id": null,
  "created": 1679600215,
  "currency": "usd",
  "expires_at": 1679686615,
  "livemode": false,
  "metadata": {},
  "mode": "payment",
  "payment_intent": null,
  "payment_status": "unpaid",
  "status": "open",
  "success_url": "https://example.com/success",
  "ui_mode": "hosted_page",
  "url": "https://checkout.stripe.com/c/pay/cs_test_a11YYuf...#fid..."
}
```

Observacion: en el ejemplo `payment_intent` es `null` al crear la sesion. Cuando se crea el PaymentIntent (campo no nulo) se documenta como "ID del PaymentIntent para sesiones en modo payment"; el momento exacto de su creacion: NO VERIFICADO. [fuente: https://docs.stripe.com/api/checkout/sessions/object]

Enumeraciones del objeto Checkout Session [fuente: https://docs.stripe.com/api/checkout/sessions/object]:
- `status`: `open` (en curso, el pago no ha empezado), `complete` (completa; el procesamiento del pago puede seguir en curso), `expired` (sin mas procesamiento).
- `payment_status`: `paid` (fondos disponibles), `unpaid` (fondos aun no disponibles), `no_payment_required` (modo `setup` o similar).
- No se puede confirmar ni cancelar el PaymentIntent de una Checkout Session; para cancelar se expira la sesion (`/v1/checkout/sessions/:id/expire`). [fuente: https://docs.stripe.com/api/checkout/sessions/object]

Recomendacion oficial: proteger el endpoint propio de creacion de sesiones con control de acceso y limites de repeticion. [fuente: https://docs.stripe.com/api/checkout/sessions/create]

### 2.2 Recuperar Checkout Session (para cumplimiento)

Se recupera la sesion "con la propiedad `line_items` expandida" (SDK: `sessions.retrieve(id, {expand: ['line_items']})`). [fuente: https://docs.stripe.com/checkout/fulfillment.md?ui=full-page]
Ruta HTTP exacta `GET /v1/checkout/sessions/{id}`: NO VERIFICADO en las paginas leidas (deducida del patron de SDK).

### 2.3 Crear PaymentIntent

`POST /v1/payment_intents` con `amount`, `currency` (ejemplo oficial con `-d amount=1000 -d currency=usd`). [fuente: https://docs.stripe.com/payments/3d-secure/authentication-flow]
Confirmar: `POST /v1/payment_intents/{id}/confirm` con `return_url` desde servidor. [fuente: https://docs.stripe.com/payments/3d-secure/authentication-flow]

Objeto PaymentIntent (recortado del ejemplo oficial) [fuente: https://docs.stripe.com/api/payment_intents/object]:

```json
{
  "id": "pi_3MtwBwLkdIwHu7ix28a3tqPa",
  "object": "payment_intent",
  "amount": 2000,
  "amount_received": 0,
  "capture_method": "automatic",
  "client_secret": "pi_3MtwBwLkdIwHu7ix28a3tqPa_secret_YrKJUKribcBjcG8HVhfZluoGH",
  "confirmation_method": "automatic",
  "currency": "usd",
  "latest_charge": null,
  "livemode": false,
  "metadata": {},
  "next_action": null,
  "payment_method": null,
  "payment_method_options": {"card": {"request_three_d_secure": "automatic"}},
  "status": "requires_payment_method"
}
```

Notas: `amount` en la unidad minima de la moneda, entero positivo, minimo 0,50 USD, hasta ocho digitos. `client_secret` "no debe almacenarse, registrarse ni exponerse a nadie salvo al cliente" y sirve para completar el pago desde el front con clave publicable. [fuente: https://docs.stripe.com/api/payment_intents/object]

### 2.4 Objeto Event

Ejemplo oficial [fuente: https://docs.stripe.com/api/events/object]:

```json
{
  "id": "evt_1NG8Du2eZvKYlo2CUI79vXWy",
  "object": "event",
  "api_version": "2019-02-19",
  "created": 1686089970,
  "data": { "object": { "id": "seti_1NG8Du2eZvKYlo2C9XMqbR0x", "object": "setup_intent", "status": "requires_confirmation" } },
  "livemode": false,
  "pending_webhooks": 0,
  "request": { "id": null, "idempotency_key": null },
  "type": "setup_intent.created"
}
```

Atributos documentados (misma fuente): `id`, `object` ("event"), `account` (cuenta conectada origen, nullable), `api_version` (version usada para renderizar `data`; no cambia), `context` (nullable), `created` (segundos Unix), `data` (con `data.object`), `livemode`, `pending_webhooks` (entregas no exitosas), `request` (`id`, `idempotency_key`), `type`. `data.previous_attributes` aparece en eventos `*.updated`: NO VERIFICADO en la pagina leida (la pagina oficial colapsa los campos anidados). Existe ademas el formato "thin" de eventos (`v1.*`) frente al "snapshot"; esta ficha solo cubre snapshot. [fuente: https://docs.stripe.com/webhooks]

Tipos de evento citados en la documentacion consultada: `checkout.session.completed`, `checkout.session.async_payment_succeeded`, `checkout.session.async_payment_failed`, `payment_intent.succeeded`, `payment_intent.payment_failed`, `payment_intent.processing`, `payment_intent.requires_action`, `payment_intent.canceled`, `charge.succeeded`. [fuente: https://docs.stripe.com/checkout/fulfillment.md?ui=full-page ; https://docs.stripe.com/testing ; https://docs.stripe.com/webhooks]

---

## 3. Webhooks y verificacion de `Stripe-Signature`

### 3.1 Registro y entrega
- Endpoint HTTPS publico (HTTP solo en desarrollo local); hasta 16 destinos de eventos; metodo POST con carga JSON. [fuente: https://docs.stripe.com/webhooks]
- Al crear el endpoint aparece un secreto de firma que empieza por `whsec_`; es unico por endpoint y distinto para modo test y live. [fuente: https://docs.stripe.com/webhooks]
- TLS: solo v1.2 y v1.3. Las redirecciones 3xx se consideran fallo. [fuente: https://docs.stripe.com/webhooks]
- El handler debe devolver 2xx rapido, antes de logica compleja. Se recomienda cola asincrona. [fuente: https://docs.stripe.com/webhooks]
- Se necesita el cuerpo crudo (raw body); cualquier manipulacion rompe la verificacion. [fuente: https://docs.stripe.com/webhooks]

### 3.2 Formato de la cabecera
Entradas separadas por coma, cada una `prefijo=valor`. Ejemplo oficial (en una sola linea en la realidad) [fuente: https://docs.stripe.com/webhooks]:

```
Stripe-Signature: t=1798765432,v1=5257a869e7ecebeda32affa62cdca3fa51cad7e77a0e56ff536d0ce8e108d8bd,v1=38c9f77a6fdb86d7f67e427e6076f1e38e244eb8ddc7a90f7f9dd4478d5bb2c2,v0=6ffbb59b2300aae63f272406069a9788598b792a944a07aba816edb039989a39
```

| Entrada | Significado (fuente: https://docs.stripe.com/webhooks) |
|---|---|
| `t` | Marca de tiempo (segundos Unix) de cuando Stripe firmo el evento; no es cuando se genero el evento. |
| `v1` | Firma HMAC-SHA256 (hex). Puede aparecer varias veces (rotacion de secretos). Basta que una coincida. |
| `v0` | Firma ficticia solo para eventos de cuentas sandbox; debe ignorarse. |
| `secret`, `destination`, `payload` | Metadatos opcionales de depuracion (`secret` redactado, `destination` = `we_`/`ed_`, `payload` = sufijo del SHA-256 del cuerpo). NO estan cubiertos por el HMAC; no usarlos para autenticar. |

La integracion debe aceptar entradas desconocidas y no depender del numero ni del orden. Para evitar ataques de degradacion: ignorar esquemas distintos de `v1` y usar solo `t` y `v1`. [fuente: https://docs.stripe.com/webhooks]

### 3.3 Formula de firma

```
signed_payload = str(t) + "." + raw_body          # cuerpo HTTP sin modificar
expected       = HMAC_SHA256(key = whsec_..., msg = signed_payload)   # hex en minusculas
```

Pasos oficiales [fuente: https://docs.stripe.com/webhooks]:
1. Separar por `,` y luego por `=`; conservar `t` y todos los `v1`.
2. `signed_payload` = timestamp (como cadena) + `.` + cuerpo JSON sin modificar.
3. HMAC-SHA256 usando como clave un secreto de firma activo del endpoint.
4. Comparacion en tiempo constante con cada `v1`; si alguna coincide, comprobar la diferencia entre ahora y `t` y rechazar si excede la tolerancia; si ninguna coincide, rechazar.

Detalle a validar en el laboratorio: la pagina dice "secreto de firma activo ... como clave"; si la clave es la cadena completa incluyendo el prefijo `whsec_` o su parte decodificada: NO VERIFICADO en esta pagina (no se afirma; comprobar contra el codigo de las librerias oficiales antes de emular).

### 3.4 Tolerancia temporal y replay
- Las librerias oficiales usan tolerancia por defecto de 5 minutos. Tolerancia 0 desactiva la comprobacion de recencia: no usarla. Usar NTP. [fuente: https://docs.stripe.com/webhooks]
- El timestamp va dentro del payload firmado, por lo que un atacante no puede cambiarlo sin invalidar la firma. En cada reintento Stripe genera nuevo timestamp y nueva firma. [fuente: https://docs.stripe.com/webhooks]

### 3.5 Rotacion de secretos
Se puede rotar el secreto y mantener el anterior activo hasta 7 dias; Stripe genera una firma `v1` por cada secreto activo. [fuente: https://docs.stripe.com/webhooks]

### 3.6 Reintentos y reenvios
- Live: reintentos automaticos hasta 3 dias con backoff exponencial. Sandbox: 3 reintentos en unas horas. Calendario exacto de intervalos: NO VERIFICADO. [fuente: https://docs.stripe.com/webhooks]
- Reenvio manual: Dashboard (hasta 15 dias) o CLI `stripe events resend <event_id> --webhook-endpoint=<id>` (hasta 30 dias); no cancela los reintentos automaticos. [fuente: https://docs.stripe.com/webhooks]
- Sin garantia de orden de entrega; `created` tiene resolucion de segundos y no debe usarse para ordenar ni deduplicar; usar el id del evento. Puede haber duplicados; a veces dos objetos Event distintos: deduplicar por `data.object.id` + `type`. [fuente: https://docs.stripe.com/webhooks]
- Stripe tambien recomienda lista blanca de IPs de Stripe (https://docs.stripe.com/ips) ademas de la firma. [fuente: https://docs.stripe.com/webhooks]
- Codigos de respuesta: 2xx = entregado; 3xx/4xx/5xx/timeout/TLS = fallo. [fuente: https://docs.stripe.com/webhooks]
- Respuesta de fallo en el ejemplo oficial: HTTP 400 para firma o payload invalidos. [fuente: https://docs.stripe.com/webhooks]

---

## 4. Idempotencia (`Idempotency-Key`)

Cabecera `Idempotency-Key: <clave>` [fuente: https://docs.stripe.com/api/idempotent_requests]:
- En API v1 todas las peticiones POST aceptan clave; no enviar en GET ni DELETE (sin efecto).
- Se guarda codigo de estado y cuerpo de la primera peticion (tras empezar la ejecucion del endpoint); los reintentos con la misma clave devuelven la respuesta guardada, incluidos los 500.
- Longitud maxima 255 caracteres; se sugiere UUID v4 u otra cadena aleatoria; no usar datos sensibles.
- Las claves se eliminan tras al menos 24 horas; despues la peticion se trata como nueva.
- Si los parametros difieren de los de la peticion original, la capa de idempotencia devuelve error. Codigo/tipo exacto de ese error: NO VERIFICADO (la pagina remite a https://docs.stripe.com/error-low-level).
- No se guarda resultado si la validacion de parametros falla o hay conflicto con otra peticion concurrente con la misma clave; esas peticiones se pueden reintentar.
- API v2 tiene semantica distinta (no repite operaciones exitosas).

---

## 5. Autenticacion y claves

- Esquema: HTTP Basic con la clave como usuario y sin contrasena (`-u sk_test_...:`). Alternativa: `Authorization: Bearer <clave>`. [fuente: https://docs.stripe.com/api/authentication]
- Tipos de clave [fuente: https://docs.stripe.com/keys ; https://docs.stripe.com/api/authentication]:

| Tipo | Prefijo | Uso |
|---|---|---|
| Publicable | `pk_test_` / `pk_live_` | Codigo cliente; segura de exponer; no lee ni modifica datos; no expira. |
| Secreta (acceso total) | `sk_test_` / `sk_live_` | Solo servidor; confidencial. |
| Restringida | `rk_live_` (y `rk_test_` en sandbox: ver nota) | Solo servidor; permisos limitados por recurso (Read/Write; Write incluye Read). |
| Organizacion | `sk_org_live_` / `sk_org_test_` | Alcance de organizacion o cuenta. |

Nota: la pagina `keys` dice "keys con permisos limitados empiezan por `rk_`" y la de autenticacion nombra `rk_live_`; la existencia literal de `rk_test_` no esta explicitamente enumerada: NO VERIFICADO.
- Secreto de webhook `whsec_` es distinto de las claves API; se obtiene en la seccion Webhooks de cada endpoint. [fuente: https://docs.stripe.com/keys]
- Claves restringidas: plantillas de permisos, permisos personalizados, "acceso total salvo sensibles"; los permisos "elevated risk" (movimiento de dinero, Issuing, Connect, gestion de claves/IAM, datos PII) deben aislarse en claves dedicadas. Se puede cambiar permisos despues, salvo las de acceso total. Una clave por servicio. [fuente: https://docs.stripe.com/keys]
- En live la clave secreta se muestra una sola vez; en sandbox siempre se puede revelar. [fuente: https://docs.stripe.com/keys]
- Rotacion: periodo de gracia de hasta 7 dias con ambas claves validas; hay politicas de acceso (IP/CIDR, ASN, pais, bloqueo de VPN/proxies/Tor) que sustituyen a la lista blanca de IP. [fuente: https://docs.stripe.com/keys]
- Errores: clave ausente o invalida -> error de peticion invalida; clave expirada -> error de autenticacion; permiso insuficiente -> error de permisos. [fuente: https://docs.stripe.com/keys] Codigos HTTP exactos y forma del cuerpo de error: NO VERIFICADO (remite a https://docs.stripe.com/error-handling).
- Cabecera `Stripe-Version` (ej. `2026-11-18.endive` en los ejemplos); comportamiento de version por defecto de la cuenta: parcialmente confirmado en https://docs.stripe.com/webhooks (la version de la cuenta determina la estructura del Event). [fuente: https://docs.stripe.com/api/checkout/sessions/create]

---

## 6. Estados

### 6.1 PaymentIntent (`status`) [fuente: https://docs.stripe.com/api/payment_intents/object ; https://docs.stripe.com/payments/paymentintents/lifecycle]

| Estado | Significado |
|---|---|
| `requires_payment_method` | Creado, falta metodo de pago; tambien vuelve a este estado si un intento falla (reintentable). |
| `requires_confirmation` | Listo para confirmar (muchas integraciones lo omiten). |
| `requires_action` | Requiere accion del cliente (p. ej. 3DS). |
| `processing` | Procesando (p. ej. metodos asincronos como debitos bancarios). |
| `requires_capture` | Autorizado, pendiente de captura (captura manual). |
| `succeeded` | Flujo completo; fondos en cuenta; se puede cumplir el pedido. |
| `canceled` | Cancelado, irreversible; posible antes de `processing`/`succeeded`. |

Transiciones documentadas: fallo -> `requires_payment_method`; tras 3DS autenticado -> `processing` y luego `succeeded` o `requires_capture`; 3DS fallido -> `requires_payment_method`. [fuente: https://docs.stripe.com/payments/3d-secure/authentication-flow] Un PaymentIntent puede pasar a `canceled` automaticamente si se confirma demasiadas veces. [fuente: https://docs.stripe.com/payments/paymentintents/lifecycle]

### 6.2 Checkout Session
Ver seccion 2.1: `status` (`open`/`complete`/`expired`) y `payment_status` (`paid`/`unpaid`/`no_payment_required`). El ejemplo oficial de cumplimiento comprueba `payment_status != 'unpaid'`. [fuente: https://docs.stripe.com/checkout/fulfillment.md?ui=full-page]

---

## 7. 3D Secure

- Con 3DS requerido, el PaymentIntent pasa a `requires_action`. Si `next_action.type == "redirect_to_url"`, hay que redirigir a `next_action.redirect_to_url.url` (`https://hooks.stripe.com/...`); al terminar vuelve a `return_url` anadiendo `payment_intent` y `payment_intent_client_secret` como parametros de consulta. [fuente: https://docs.stripe.com/payments/3d-secure/authentication-flow]
- Otro tipo de `next_action` (`use_stripe_sdk`) cuando se usa Stripe.js/SDK: NO VERIFICADO en las paginas leidas.
- Forzar 3DS: `payment_method_options[card][request_three_d_secure]` = `any` (preferencia frictionless) o `challenge`; valor `automatic` aparece en el objeto por defecto. No se puede desactivar 3DS por API. [fuente: https://docs.stripe.com/payments/3d-secure/authentication-flow ; https://docs.stripe.com/api/payment_intents/object]
- Resultado de autenticacion en `charge.payment_method_details.card.three_d_secure.result` (p. ej. `authenticated`, `attempt_acknowledged`) y `authentication_flow`. [fuente: https://docs.stripe.com/payments/3d-secure/authentication-flow]
- En sandbox, con claves de prueba se muestra una pagina simulada de autenticacion con opcion de autorizar o fallar (boton "Failure"). [fuente: https://docs.stripe.com/payments/3d-secure/authentication-flow]
- La autenticacion 3DS exitosa no garantiza el traspaso de responsabilidad (liability shift). [fuente: https://docs.stripe.com/payments/3d-secure/authentication-flow]

---

## 8. Tarjetas de prueba oficiales (solo sandbox)

Guia: fecha futura valida (ej. 12/34), CVC de 3 digitos (4 en Amex), cualquier otro dato. Si se omite CVC no se comprueba. [fuente: https://docs.stripe.com/testing]

### 8.1 Exito
| Marca | Numero |
|---|---|
| Visa | 4242424242424242 |
(Tambien `pm_card_visa`.) [fuente: https://docs.stripe.com/testing ; https://docs.stripe.com/payments/3d-secure/authentication-flow]

### 8.2 Rechazos [fuente: https://docs.stripe.com/testing]
| Descripcion | Numero | Codigo de error | Decline code |
|---|---|---|---|
| Rechazo generico | 4000000000000002 | card_declined | generic_decline |
| Fondos insuficientes | 4000000000009995 | card_declined | insufficient_funds |
| Tarjeta perdida | 4000000000009987 | card_declined | lost_card |
| Tarjeta robada | 4000000000009979 | card_declined | stolen_card |
| Tarjeta caducada | 4000000000000069 | expired_card | n/a |
| CVC incorrecto | 4000000000000127 | incorrect_cvc | n/a |
| Error de procesamiento | 4000000000000119 | processing_error | n/a |
| Numero incorrecto | 4242424242424241 | incorrect_number | n/a |
| Limite de velocidad | 4000000000006975 | card_declined | card_velocity_exceeded |

### 8.3 Escenarios 3DS [fuente: https://docs.stripe.com/testing ; https://docs.stripe.com/payments/3d-secure/authentication-flow]
| Numero | Comportamiento |
|---|---|
| 4000000000003220 | 3DS2 obligatorio; debe completarse para que el pago tenga exito (Radar lo solicita por defecto). |
| 4000008400000027 | 3DS obligatorio; debe completarse (emitida en EE. UU.). |
| 4000002500003155 | Requiere autenticacion en off-session salvo que se haya configurado para uso futuro; on-session siempre autentica. |
| 4000002760003184 | Requiere autenticacion en todas las transacciones. |
| 4000003800000446 | Ya configurada para off-session; one-time/on-session requieren autenticacion; off-session tiene exito. |
| 4000008260003178 | Requiere autenticacion en pagos unicos; todos se rechazan con `insufficient_funds` incluso tras autenticar. |
| 4000008400001629 | Autenticacion requerida; tras autenticar el pago se rechaza con `card_declined`. |
| 4000008400001280 | Autenticacion requerida; el lookup 3DS falla con error de procesamiento; rechazo `card_declined`. |
| 4000000000003055 | 3DS soportado, no obligatorio. |
| 4000000000003097 | Intentar 3DS produce error de procesamiento. |
| 4242424242424242 | Soporta 3DS pero no esta inscrita; no se pide autenticar. |
| 378282246310005 | No soporta 3DS; el pago sigue sin autenticacion. |
| 4000000032200000 | Autenticacion obligatoria y exitosa por flujo frictionless. |

Retos nativos iOS/Android/React Native: 4000582600000094 (Out of Band), 4000582600000045 (One Time Passcode), 4000582600000102 (Single Select), 4000582600000110 (Multi Select). [fuente: https://docs.stripe.com/payments/3d-secure/authentication-flow]

PaymentMethods de prueba: `pm_card_threeDSecure2Required`, `pm_card_threeDSecureRequiredChargeDeclined`, `pm_card_threeDSecureOptional`, `pm_card_visa`, `pm_card_amex_threeDSecureNotSupported`. [fuente: https://docs.stripe.com/payments/3d-secure/authentication-flow]

Pendiente: la tarjeta 4000000000003063 NO aparece en las paginas leidas (NO VERIFICADO); no usarla.

Pagos asincronos de prueba: en sandbox las transiciones con retardo tardan unos 3 minutos; flujos `processing` -> `succeeded` / `requires_payment_method`; eventos `payment_intent.processing`, `.succeeded`, `.payment_failed`. [fuente: https://docs.stripe.com/testing]

Herramientas CLI: `stripe listen --all-snapshot --forward-to localhost:4242/webhook` (imprime un `whsec_` temporal) y `stripe trigger payment_intent.succeeded`. [fuente: https://docs.stripe.com/webhooks]

---

## 9. Impacto de seguridad (para el laboratorio defensivo)

Cada punto indica su base documental; las recomendaciones marcadas "(inferencia)" son conclusiones propias, no texto de Stripe.

1. Webhook sin verificar = eventos falsos para cumplir pedidos, dar acceso o modificar registros. [fuente: https://docs.stripe.com/webhooks] Probar: firma ausente, `v1` incorrecto, secreto equivocado, cuerpo re-serializado (raw body alterado).
2. Replay: aceptar firmas validas antiguas. Tolerancia por defecto 5 min; `0` desactiva la comprobacion. [fuente: https://docs.stripe.com/webhooks] Probar: reenviar misma carga tras >5 min; manipular `t`.
3. Downgrade/entradas extra: ignorar `v0` y todo salvo `t` y `v1`; no autenticar con `secret`/`destination`/`payload`. [fuente: https://docs.stripe.com/webhooks]
4. Comparacion en tiempo constante de firmas. [fuente: https://docs.stripe.com/webhooks]
5. Idempotencia de cumplimiento: duplicados, desorden y concurrencia son esperados; deduplicar por id de evento y por sesion. [fuente: https://docs.stripe.com/webhooks ; https://docs.stripe.com/checkout/fulfillment.md?ui=full-page]
6. No fiarse de la redireccion a `success_url`: el cliente puede forjar la URL (inferencia) y la documentacion indica que no debe ser la unica via de cumplimiento; verificar `payment_status` consultando la API del lado servidor. [fuente: https://docs.stripe.com/checkout/fulfillment.md?ui=full-page]
7. Los estados `processing`/`unpaid` no equivalen a pago confirmado: no cumplir bienes fisicos hasta `payment_intent.succeeded`/`paid`. [fuente: https://docs.stripe.com/testing ; https://docs.stripe.com/api/checkout/sessions/object]
8. Claves: `sk_`/`rk_` nunca en cliente ni en control de versiones; `pk_` es publica; principio de minimo privilegio, una clave por servicio, rotacion, politicas de acceso. [fuente: https://docs.stripe.com/keys] Probar: uso de clave de modo equivocado, clave expirada, permiso insuficiente.
9. `client_secret` del PaymentIntent: sensible, no registrarlo ni exponerlo (salvo al cliente). [fuente: https://docs.stripe.com/api/payment_intents/object]
10. `Idempotency-Key`: evitar datos personales como clave; reusar clave con parametros distintos debe fallar; las claves caducan a 24 h. [fuente: https://docs.stripe.com/api/idempotent_requests]
11. Abuso de creacion de sesiones: proteger el endpoint propio con control de acceso y limites. [fuente: https://docs.stripe.com/api/checkout/sessions/create]
12. CSRF: excluir la ruta del webhook de la proteccion CSRF del framework. [fuente: https://docs.stripe.com/webhooks]
13. Rate limiting del lado Stripe y formato de errores 429: NO VERIFICADO.
14. Tarjetas de prueba solo funcionan en sandbox; no deben mezclarse claves `*_test_` con `*_live_`. [fuente: https://docs.stripe.com/keys]

---

## 10. Resumen (10 lineas)

1. Verificado: Checkout Session `POST /v1/checkout/sessions`; campos `mode`, `line_items`, `success_url`, `cancel_url`, `expires_at` (30 min a 24 h), respuesta con `url`, `status` y `payment_status`.
2. Verificado: `success_url` admite `{CHECKOUT_SESSION_ID}`; Checkout espera hasta 10 s la respuesta del webhook antes de redirigir.
3. Verificado: estados de PaymentIntent (7) y de Checkout Session (`open/complete/expired`, `paid/unpaid/no_payment_required`).
4. Verificado: firma `Stripe-Signature: t=,v1=[,v1=...][,v0=]`; `signed_payload = t + "." + raw_body`; HMAC-SHA256 con secreto `whsec_`; comparacion en tiempo constante; tolerancia por defecto 5 min (0 prohibido).
5. Verificado: reintentos live hasta 3 dias con backoff exponencial, sandbox 3 veces en horas; reenvio manual 15 dias (Dashboard) / 30 dias (CLI); sin orden garantizado; duplicados posibles.
6. Verificado: `Idempotency-Key` (POST, max 255 caracteres, retencion 24 h, error si cambian parametros, se guardan incluso los 500).
7. Verificado: autenticacion Basic (clave como usuario) o Bearer; `pk_`, `sk_`, `rk_`, `sk_org_`; permisos Read/Write, rotacion con gracia de 7 dias, politicas de acceso.
8. Verificado: tarjetas de prueba (exito, 9 rechazos, 13 escenarios 3DS) y flujo 3DS con `requires_action` / `redirect_to_url` y modal de prueba autorizar/fallar.
9. NO VERIFICADO: calendario exacto de reintentos, cuerpo y codigos de error (incl. conflicto de idempotencia y 429), `rk_test_` literal, `use_stripe_sdk`, `data.previous_attributes`, tarjeta 4000000000003063, y si la clave HMAC incluye el prefijo `whsec_`.
10. Pendiente: leer https://docs.stripe.com/error-handling, https://docs.stripe.com/error-low-level, https://docs.stripe.com/rate-limits y el codigo de una libreria oficial (`construct_event`) para fijar el contrato de errores y la derivacion exacta de la clave HMAC antes de emularlos.

---

## Cierre de puntos abiertos

Fecha de cierre: 2026-12-14. Perfil `stripe`, prefijo `/stripe` (API en `/stripe/v1`), variables `STRIPE_*`. Version de API emulada: **`2026-11-18.endive`** (se acepta `Stripe-Version: 2026-11-18` o `2026-11-18.endive`; cualquier otra se rechaza con 400).

| Punto abierto | Resultado | Fuente |
|---|---|---|
| Clave HMAC de `Stripe-Signature`: cadena `whsec_...` completa o parte decodificada | **La cadena completa como bytes UTF-8** (con el prefijo `whsec_`, sin base64). stripe-java: `Webhook.Util.computeHmacSha256(key, msg)` usa `new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256")` y `Signature.verifyHeader` le pasa `secret` tal cual. stripe-go: `ComputeSignature` hace `hmac.New(sha256.New, []byte(secret))`. Tolerancia por defecto 300 s en ambas. Comprobado ademas contra la libreria oficial stripe-python 17.1.0 (`WebhookSignature.verify_header`): acepta la firma generada por el perfil (vector `whsec_test_secret`, ver `StripeTests`) y rechaza la clave sin prefijo. | https://github.com/stripe/stripe-java/blob/master/src/main/java/com/stripe/net/Webhook.java ; https://github.com/stripe/stripe-go/blob/master/webhooks.go ; https://github.com/stripe/stripe-go/blob/master/webhook/client.go ; https://github.com/stripe/stripe-java/blob/master/src/test/java/com/stripe/net/WebhookTest.java |
| Version de API a fijar | `2026-11-18.endive` (`ApiVersion.CURRENT` en stripe-java v34.1.0; `APIVersion` en stripe-go v87.2.0; los ejemplos de la documentacion llevan `Stripe-Version: 2026-11-18.endive`). El `api_version` de cada Event y la cabecera de respuesta `Stripe-Version` llevan ese valor. | https://github.com/stripe/stripe-java/blob/master/src/main/java/com/stripe/ApiVersion.java ; https://github.com/stripe/stripe-go/blob/master/api_version.go ; https://docs.stripe.com/api/checkout/sessions/retrieve |
| Ruta exacta de recuperacion de Checkout Session | `GET /v1/checkout/sessions/{id}` (id max. 66 car.). Expirar: `POST /v1/checkout/sessions/{id}/expire`, solo sesiones `open`; devuelve la sesion con `status: expired` y `url: null`; error si ya expiro o no es expirable. | https://docs.stripe.com/api/checkout/sessions/retrieve ; https://docs.stripe.com/api/checkout/sessions/expire |
| Formato form-urlencoded | Confirmado: los ejemplos oficiales usan `-d` con claves anidadas por corchetes; el perfil solo acepta `application/x-www-form-urlencoded` (JSON -> 400). | https://docs.stripe.com/api/checkout/sessions/create |
| Cuerpo y codigos de error | Objeto `error` con `type` (`api_error`, `card_error`, `idempotency_error`, `invalid_request_error`), `code`, `message`, `param` (y `decline_code`, `payment_intent`... segun el caso). HTTP: 400, 401, 402, 403, 404, 409, 424, 429, 5xx. Codigos usados: `parameter_missing`, `parameter_unknown`, `parameter_invalid_integer`, `url_invalid`, `resource_missing`, `amount_too_large/small`, `secret_key_required`, `rate_limit`, `idempotency_key_in_use`, `email_invalid`. | https://docs.stripe.com/api/errors ; https://docs.stripe.com/error-codes ; https://docs.stripe.com/error-low-level |
| Error de `Idempotency-Key` con parametros distintos | **HTTP 400, `type: idempotency_error`** (definicion oficial: clave reutilizada en una peticion que no coincide con endpoint y parametros de la primera; stripe-java lo mapea a `IdempotencyException` dentro de la rama 400/404 de `LiveStripeResponseGetter`). Peticion concurrente con la misma clave: **HTTP 409, `code: idempotency_key_in_use`**, no se guarda resultado y se puede reintentar. Los 4xx por validacion previa no se guardan. Cabecera `Idempotent-Replayed: true` en repeticiones. El texto literal del `message` NO esta en la documentacion primaria: es redaccion de laboratorio. | https://docs.stripe.com/api/errors ; https://docs.stripe.com/error-codes ; https://docs.stripe.com/error-low-level ; https://docs.stripe.com/api/idempotent_requests ; https://github.com/stripe/stripe-java/blob/master/src/main/java/com/stripe/net/LiveStripeResponseGetter.java |
| `rk_test_` literal | Sigue sin enumerarse en la documentacion. Decision de laboratorio: claves `sk_test_lab_`, `rk_test_lab_`, `pk_test_lab_` (solo modo test; no existe ninguna `*_live_`). | https://docs.stripe.com/keys |
| Tarjeta `4000000000003063` | **No figura** en https://docs.stripe.com/testing (leida completa). Eliminada de `stripe-cards.yaml`. | https://docs.stripe.com/testing |
| `data.previous_attributes` | No aplica: el lab no emite eventos `*.updated`. | https://docs.stripe.com/webhooks |
| `next_action` `use_stripe_sdk` | No emulado; solo `redirect_to_url` (la pagina 3DS alojada del nucleo). | https://docs.stripe.com/payments/3d-secure/authentication-flow |
| Calendario exacto de reintentos | Sigue sin publicarse (live: backoff exponencial hasta 3 dias; sandbox: 3 reintentos en unas horas). Decision de laboratorio: como el lab solo emite modo test se aplica la politica sandbox = **3 reintentos a +5 min, +30 min, +2 h**; solo 2xx cuenta como entregado. Reemplazable con `STRIPE_RETRY_BACKOFF_SECONDS` (solo para pruebas aceleradas). | https://docs.stripe.com/webhooks |
| 429 | Codigo `rate_limit`, mensaje "Too many requests hit the API too quickly..."; cabecera `Stripe-Should-Retry: true` (semantica documentada). | https://docs.stripe.com/error-codes ; https://docs.stripe.com/error-low-level |

### Decisiones de laboratorio (no son contrato de Stripe)
1. **Eventos**: el nucleo emite un evento canonico por sesion; el perfil lo traduce a: aprobado -> `checkout.session.completed` + `payment_intent.succeeded`; rechazado -> `payment_intent.payment_failed` + `checkout.session.expired`; expirado/cancelado -> `checkout.session.expired` (+ `payment_intent.canceled` si hubo intento de pago). Los eventos extra se encolan en `webhook_events` con id determinista (`ON CONFLICT DO NOTHING`) y viajan con tipo `stripe:<tipo>`. Cada evento lleva su propio id `evt_`; el mismo id y cuerpo se repite en cada reintento, con `t` y firma nuevos. Sin garantia de orden (como Stripe).
2. **Rechazo = sesion `expired`**: en Stripe real un rechazo deja la sesion abierta para reintentar; aqui el rechazo (y el cancelar del cliente) es terminal en el nucleo, y la sesion pasa a `expired`/`unpaid`, el PaymentIntent a `requires_payment_method` con `last_payment_error`.
3. **PaymentIntent**: se crea con la sesion (`pi_...` en `provider_refs`) pero `checkout.session.payment_intent` es `null` hasta que hay un intento de pago (el ejemplo oficial lo muestra `null`; el momento exacto real es NO VERIFICADO). Se consulta con `GET /v1/payment_intents/{id}` (`sk_`/`rk_`; `pk_` solo con `?client_secret=`). `client_secret` va cifrado en reposo y **no se incluye en los eventos de webhook** (endurecimiento).
4. **`rk_` = solo lectura**; `pk_` no puede llamar a la API (401 `secret_key_required`) salvo GET de PaymentIntent con su `client_secret`.
5. **`expires_at`**: 30 min a 24 h (defecto 24 h). El nucleo fija 30 min, asi que el perfil actualiza `payment_sessions.expires_at` en la misma transaccion.
6. **`success_url`**: `{CHECKOUT_SESSION_ID}` se sustituye por el id `cs_test_...` al crear la sesion (antes de validar y guardar); la API devuelve `success_url` con el literal original. `success_url` y `cancel_url` se validan con el criterio de `SessionService` (hosts registrados del comercio, http/https, sin userinfo, 2048 car.). Tras un pago no aprobado el navegador va a `cancel_url` (o, si no hay, a `success_url`): es informativo, la verdad es la API/webhook.
7. **Solo `mode=payment`, `ui_mode=hosted_page`, `line_items[n][price_data]`** (no `price` ids). Parametros desconocidos -> `parameter_unknown`; claves anidadas duplicadas o contradictorias -> 400 (anti contaminacion de parametros). `payment_method_options[card][request_three_d_secure]` se acepta y se refleja, pero el reto 3DS lo decide la tarjeta de prueba (ver cards.yaml).
8. **Idempotencia**: POST (crear y expirar), clave <=255 car. ASCII visible, retencion 24 h, por comercio; se guarda solo el resultado de peticiones ejecutadas con exito (los errores de validacion no se guardan); el registro vive en `provider_refs` (kind `idem`) y se escribe en la misma transaccion que la sesion. El control de concurrencia (409) es en memoria: valido para un solo nodo.
9. **Webhook**: destino SOLO la URL registrada del comercio (Stripe real tambien: el endpoint se registra, no viaja en la peticion). Solo `t` y `v1` en la cabecera (sin `v0`, sin `secret/destination/payload`). Una sola firma `v1` (sin rotacion de secretos).
10. **Errores**: se omite `doc_url`/`request_log_url`; los mensajes de error de autenticacion y permisos son redaccion de laboratorio con la clave enmascarada (`sk_test****abcd`).
11. **Limites**: rate limit por IP (2x `apiPerMin`) y por comercio (`apiPerMin`), y bloqueo por 10 fallos de autenticacion/min/IP; todos con evento `rate_limited`/`auth_failed`.

### Verificacion
- Tests unitarios `core/src/test/java/com/paylab/core/provider/stripe/StripeTests.java` (firma con vector de stripe-java/stripe-python, parser form, validaciones, errores, mapeo de estados).
- Humo `scripts/profile-smoke/stripe.sh` (85 comprobaciones contra el stack aislado, con receptor Python independiente).

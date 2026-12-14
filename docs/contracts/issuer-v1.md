# Contrato interno adquirente <-> emisor (ISO 8583:1987 sobre TCP) y control del emisor

Cadena reproducida: comercio -> pasarela (nucleo) -> **adquirente** (`acquirer:9100`, HTTP/JSON, contrato generico v1 sec. 4 sin cambios) -> **ISO 8583/TCP** -> **emisor** (`issuer:9300`, solo red `cde`, nunca publicado al host).
Todo es ficticio y de laboratorio. **El formato es una DECISION DE LABORATORIO inspirada en paquetizadores ASCII tipo jPOS (ISO87A); no es el formato exacto de ninguna red de tarjetas** (Visa, Mastercard, etc. usan variantes propias, campos privados y binarios).

## 1. Encuadre y codificacion
- Trama = 2 bytes de longitud big-endian (no cuentan a si mismos) + carga util. Tope de la carga: **4096 bytes**; una longitud mayor se rechaza sin reservar memoria y se cierra la conexion (evento `frame_rejected`). Un mensaje ilegible tambien cierra el enlace (se pierde la sincronia).
- Carga: MTI (4 digitos ASCII) + bitmap primario (16 caracteres hex ASCII, mayusculas) + [bitmap secundario de 16 si el bit 1 esta activo, es decir hay campos 65-128] + campos en orden.
- Tipos: `n` digitos, `an` alfanumerico, `ans` ASCII imprimible. Fijos `an/ans`: relleno con espacios a la derecha (se recortan al decodificar). Fijos `n`: longitud exacta. `LLVAR`/`LLLVAR`: longitud en 2/3 digitos ASCII.
- Campos no soportados o bit 65 en un mensaje entrante => mensaje rechazado (conexion cerrada).

## 2. Campos soportados
| Campo | Nombre | Formato | Notas de laboratorio |
|---|---|---|---|
| 1 | Bitmap secundario | (implicito) | lo gestiona el codec |
| 2 | PAN | LLVAR n..19 | nunca se registra completo (solo BIN6+last4) |
| 3 | Processing code | n6 | `000000` compra |
| 4 | Monto | n12 | entero tal cual lo envia el nucleo (sin escalar decimales) |
| 7 | Fecha/hora de transmision | n10 MMDDhhmmss (UTC) | con STAN y terminal forma la clave de duplicados |
| 11 | STAN | n6 | 000001..999999, cicla; lo genera el adquirente |
| 12 / 13 | Hora / fecha local | n6 hhmmss / n4 MMDD | UTC en el lab |
| 14 | Vencimiento | n4 YYMM | no se registra |
| 18 | MCC | n4 | `5999` |
| 22 | POS entry mode | n3 | `812` (clave manual, tarjeta no presente) |
| 25 | POS condition code | n2 | `59` (comercio electronico) |
| 32 | Id adquirente | LLVAR n..11 | `400001` |
| 37 | RRN | an12 | lo genera el adquirente: `<digito anio><dia juliano 3><hora 2><STAN 6>` |
| 38 | Codigo de autorizacion | an6 | lo pone el emisor (determinista a partir de STAN/F7/RRN/terminal) |
| 39 | Codigo de respuesta | an2 | ver sec. 4 |
| 41 | Terminal id | ans8 | `PAYLAB01` |
| 42 | Comercio id | ans15 | `merchant_id` del nucleo (truncado) |
| 43 | Nombre/ubicacion | ans40 | fijo: `PAYLAB LAB COMERCIO` / `BOGOTA` / `CO` |
| 48 | Datos privados | LLLVAR ans..999 | `clave=valor;...`: `3DS=0\|1` (1 = reto superado), `CSTAN=<stan del nucleo>` |
| 49 | Moneda | n3 | ISO 4217 numerico (COP 170, USD 840, CLP 152, MXN 484, ARS 032, PEN 604, BRL 986, EUR 978, UYU 858; otra => 999) |
| 54 | Montos adicionales | LLLVAR an..120 | en 0110/0210 de tarjetas con saldo: `0002` + moneda + `C` + n12 = saldo disponible |
| 70 | Codigo de gestion de red | n3 | `001` sign-on, `002` sign-off, `301` echo |
| 90 | Elementos de datos originales | n42 | MTI(4)+STAN(6)+F7(10)+F32 a 11(11)+reenvio(11, ceros) del mensaje original |

Las respuestas repiten 3, 4, 7, 11, 12, 13, 32, 37, 41, 42, 49 y (0810) 70. **No devuelven el PAN** (decision del lab: no propagar PAN).

## 3. Mensajes
| MTI | Sentido | Uso |
|---|---|---|
| 0100 / 0110 | adq -> emisor | solicitud de autorizacion (`capture:false` o `ACQ_MSG_TYPE=0100`) |
| 0200 / 0210 | adq -> emisor | financiero / compra (defecto) |
| 0400 / 0410 | adq -> emisor | reverso automatico tras timeout o enlace perdido en vuelo |
| 0401 | adq -> emisor | repeticion del reverso (mismo STAN: el emisor responde lo ya respondido) |
| 0420 / 0430 | adq -> emisor | advice de reverso: el adquirente lo encola (store-and-forward, cola acotada a 1000) cuando ni 0400 ni 0401 se confirmaron y lo reenvia al volver el enlace |
| 0800 / 0810 | ambos | sign-on (`001`) al conectar; echo (`301`) cada `ACQ_ECHO_INTERVAL_S` (30). El emisor exige sign-on en la conexion: sin el responde `96` |

## 4. Codigos de respuesta (F39)
| Cod | Significado | Como se obtiene |
|---|---|---|
| 00 | Aprobada | cualquier PAN Luhn valido no listado; tarjetas de laboratorio con saldo/limites OK |
| 05 | No honrar | `4000000000000002` y PAN publicados de rechazo |
| 12 | Transaccion invalida | `4599000000000801` |
| 13 | Monto invalido | `4599000000000900` |
| 14 | Tarjeta invalida | no cumple Luhn (el adquirente ni lo envia al emisor) |
| 30 | Error de formato | campos obligatorios ausentes / codigo 70 desconocido |
| 41 | Tarjeta perdida | `4599000000000603` |
| 43 | Tarjeta robada | `4599000000000702` |
| 51 | Fondos insuficientes | `4000000000009995`; tarjetas con saldo cuando monto > disponible |
| 54 | Tarjeta vencida | `4000000000000069`; vencimiento pasado (F14) |
| 55 | PIN incorrecto | `4599000000000108` |
| 57 | Transaccion no permitida al titular | `4599000000000207` |
| 58 | Transaccion no permitida a la terminal | `4599000000001007` |
| 61 | Excede limite de monto | `...0306` (monto > 100000), credito `5186000000000104` (diario 150000) |
| 62 | Tarjeta restringida | `4599000000000405` |
| 65 | Excede limite de transacciones | `4599000000000504` (3 aprobadas por dia UTC) |
| 75 | Intentos de PIN excedidos | `4599000000001106` |
| 91 | Emisor no disponible | `4000000000000119` y PAN publicado; emisor marcado `down` (la red lo informa); sin respuesta tras timeout |
| 96 | Error del sistema | `error_rate` inyectado; mensaje antes del sign-on |
| 1A | Autenticacion adicional requerida (3DS) | tarjetas 3DS con `3DS=0` |

Tabla completa de PAN: `docs/providers/issuer-cards.yaml`. El adquirente traduce a `message` del contrato HTTP (`approved`, `do_not_honor`, `insufficient_funds`, `expired_card`, `issuer_unavailable`, `system_error`, `3ds_required`, ... y los nuevos `incorrect_pin`, `transaction_not_permitted`, `exceeds_amount_limit`, `restricted_card`, `exceeds_count_limit`, ...). El nucleo solo distingue `00`, `1A`, `91/96` (error reintentable) y cualquier otro (rechazo): los codigos nuevos no requirieron cambios en el nucleo.

## 5. Comportamiento del emisor
- **Emisores ficticios** (prefijo de BIN mas largo gana; sin coincidencia => `generico`, que aprueba todo PAN Luhn valido no listado, como antes):
  | id | Nombre | Pais | Marca | Producto | Prefijos | p50/p95 ms por defecto |
  |---|---|---|---|---|---|---|
  | andino | Banco Andino | CO | VISA | credito | 4599 4242 4000 4005 4110 4381 4716 | 60/180 |
  | pacifico | Banco del Pacifico Sur | CL | MASTERCARD | debito | 5186 5367 5180 5292 5555 | 90/260 |
  | caribe | Caribe Financiera | MX | AMEX | credito | 34 37 4999 | 140/450 |
  | generico | Emisor generico | ZZ | ANY | mixto | (resto) | 80/250 |
- **Resultado fijo para PAN heredados y publicados por proveedores** (se evaluan con `simulator/internal/cards`): sin saldo ni limites, nunca cambian. **Solo las tarjetas de `issuer-cards.yaml` tienen estado** (saldo, acumulado diario, contador diario), determinista y visible en `GET /issuer/config` (`lab_card_state`, solo BIN6...last4). Los limites diarios se reinician al cambiar el dia UTC o con `reset_state`.
- Aprobar retiene el monto (0100 y 0200 por igual); 0400/0401/0420 lo devuelven una sola vez (idempotente). Reverso de un original desconocido => `00` (nada que devolver; evento `reversal` con `status: unknown_original`).
- **Duplicados**: la misma tripleta (STAN, F7, terminal) o el mismo RRN+terminal en 0100/0200 devuelve la respuesta ya dada sin reprocesar (evento con `duplicate:true`).
- **Latencia por emisor**: lognormal con mediana p50 y percentil 95 configurable (tope 4*p95).
- **Timeout** (`timeout_rate`): el emisor PROCESA (debita) y no responde; el adquirente lo vera como timeout y reversara. Aplica solo a 0100/0200 (los reversos siempre se contestan).
- **Emisor `down` por emisor**: la red responde `91` sin procesar. **`ISSUER_DOWN`/`down` global**: el proceso cierra conexiones y no acepta (el adquirente ve enlace caido).
- `error_rate`: responde `96`.

## 6. Comportamiento del adquirente
- Conexion TCP persistente unica, multiplexada por STAN, con reconexion (backoff 100 ms..2 s), sign-on y echo. Concurrencia segura (probada con `-race`).
- Valida PAN (Luhn) antes de enrutar (`14` sin llegar al emisor).
- Sin respuesta en `ACQ_ISSUER_TIMEOUT_MS` (2000): devuelve `91 issuer_unavailable` y emite **0400** (+ `ACQ_REVERSAL_RETRIES` repeticiones 0401, cada una con `ACQ_REVERSAL_TIMEOUT_MS`); si nadie contesta, encola **0420**. Presupuesto total < 5 s (el cliente del nucleo corta a los 5 s).
- **Stand-in** (`ACQ_STANDIN=approve`): solo si el emisor es **inalcanzable** (sin enlace o enlace perdido), no ante un simple timeout ni ante un `91` explicito del emisor; aprueba hasta `ACQ_STANDIN_LIMIT` con `auth_code` `SI....`, `message: approved_standin`, `standin:true`. Limite del lab: no hay conciliacion posterior del stand-in contra el emisor.
- Logs JSON: `authorize` (bin, last4, response_code, stan del nucleo, iso_stan, path = issuer|timeout|standin|unavailable|acquirer_reject, reversal_sent, issuer_latency_ms, latency_ms), `reversal_sent`, `reversal_queued`, `link_up/link_down`, `late_response`, `advice_delivered`, y `metrics` cada `ACQ_METRICS_INTERVAL_S` (30) con contadores y p50/p95 de latencia del emisor. Nunca PAN completo, CVV ni vencimiento.
- Ampliaciones compatibles de `POST /authorize`: peticion opcional `capture` (bool); respuesta con `iso_stan`, `standin`; `rrn` ahora se devuelve tambien en rechazos. Variables: `ACQ_LATENCY_MS` pasa a ser solo el procesamiento propio del adquirente (defecto 20 en lugar de 150; la latencia observable la pone el emisor).

## 7. Control interno del emisor (solo red `mgmt`)
- `http://issuer-ctl:9301` (alias de red existente SOLO en `mgmt`; el proceso escucha en la IP de esa red, no en `cde`). Nunca publicado al host.
- Autenticacion: `Authorization: Bearer <ISSUER_CONTROL_TOKEN>` (token de laboratorio generado por `scripts/init-env.sh`/`env.d/issuer.sh`, comparacion en tiempo constante, nunca registrado). Sin token configurado: `503 control_disabled`.
- `GET /issuer/config` -> `{"down":false,"issuers":{"andino":{"latency_p50_ms":60,"latency_p95_ms":180,"error_rate":0,"timeout_rate":0,"down":false},...},"issuer_table":[...],"lab_card_state":[...]}`
- `PATCH /issuer/config` (parcial, campos desconocidos => 400, nada se aplica si algun valor es invalido): `{"down":true,"issuers":{"caribe":{"latency_p50_ms":300,"latency_p95_ms":900,"timeout_rate":0.2,"down":false}},"reset_state":true}`. Rangos: p50 0..30000, p95 0..60000 y >= p50, tasas 0..1.
- Variables de entorno equivalentes (arranque): `ISSUER_LATENCY_P50_MS`, `ISSUER_LATENCY_P95_MS`, `ISSUER_ERROR_RATE`, `ISSUER_TIMEOUT_RATE` (globales) y `ISSUER_<ID>_P50_MS|_P95_MS|_ERROR_RATE|_TIMEOUT_RATE|_DOWN` por emisor; `ISSUER_DOWN` (proceso caido).

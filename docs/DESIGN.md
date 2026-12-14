# PayLab: diseño

Laboratorio local de una pasarela de pagos realista y endurecida, con datos 100% falsos, para practicar ataque, defensa y auditoría sobre infraestructura propia y legal. Este documento fija el diseño antes de escribir código. Las fichas de cada proveedor están en `docs/providers/`.

## 1. Alcance

**Se construye:** el entorno. Pasarela, simulador de pagos, panel de control y despliegue en nube emulada.

**No se construye:** herramientas de monitoreo, ataque o defensa (SIEM, escáneres, WAF, EDR). Cada quien trae las suyas y el lab solo ofrece dónde conectarlas (sección 9).

**Principios**
1. Endurecido por defecto. No hay vulnerabilidades sembradas. Los hallazgos salen de auditar el sistema, como en un entorno real.
2. Realismo antes que atajos: segmentación de red, llaves en KMS, logs estructurados, firmas de webhook reales.
3. Todo es dato falso: tarjetas de prueba, claves con prefijo `lab_`, nada que se pueda confundir con un servicio real.
4. Se clona el **contrato** de cada pasarela (endpoints, campos, estados, firmas), no su marca. La página de pago alojada usa estilo neutro, sin logos ni textos copiados.
5. Todo corre en contenedores, redes separadas y sin exposición fuera de loopback por defecto.

## 2. Pila tecnológica

| Capa | Tecnología | Razón |
|---|---|---|
| Núcleo de pagos | Java 21, Spring Boot, jPOS (ISO 8583) | Es el mundo de Evertec y los procesadores |
| Plano de control y simulador | Go | Ligero y usado en MercadoLibre |
| Panel | React + TypeScript | Decidido |
| Infraestructura | Terraform (módulos `infra/aws` e `infra/azure`) | Mismo código contra el emulador y contra la nube real |
| Emuladores de nube | LocalStack AWS y LocalStack for Azure | Verificar licencia vigente (AWS requiere token, plan Hobby no comercial; Azure en preview) |
| Datos | PostgreSQL, Redis, cola SQS/Service Bus emulada | |
| Ejecución | Docker Compose, con perfiles | |

## 3. Arquitectura lógica

```
 Panel (React) ──► Control (Go) ──► Terraform ──► Emulador de nube (AWS | Azure)
                      │                               │
                      │                    despliega como ECS|EKS | Container Apps|AKS
                      ▼                               ▼
              Simulador (Go) ──────► Edge/API ──► Núcleo Java
                (comercios,           (TLS,        ├─ Perfiles de proveedor (adaptadores)
                 escenarios)          ruteo)       ├─ Sesiones y checkout alojado
                                                   ├─ Simulador 3DS/ACS
                                                   ├─ Autorizador ─HTTP─► Adquirente ─ISO 8583/TCP─► Emisor simulado
                                                   ├─ Bóveda de tokens (KMS / SoftHSM)
                                                   ├─ Antifraude (reglas de velocidad)
                                                   ├─ Despachador de webhooks
                                                   └─ Libro contable y conciliación
```

### Núcleo Java (módulos)
- `api-core`: modelo canónico de pago y casos de uso, independiente de cualquier proveedor.
- `provider-spi` y un módulo por perfil: traducen entre el modelo canónico y el contrato de cada proveedor.
- `checkout`: página de pago alojada y paso 3DS simulado.
- `authorizer`: llama al adquirente simulado (HTTP/JSON, contrato v1) y mapea la respuesta; el ISO 8583 se habla entre adquirente y emisor (sección 11.1).
- `vault`: tokenización; el PAN nunca sale de esta zona ni se registra.
- `fraud`: reglas de velocidad por IP, BIN, tarjeta y comercio.
- `webhooks`: cola de entrega, firmas y reintentos por perfil.
- `ledger`: asientos, liquidación y conciliación diaria.

## 4. Perfiles de proveedor

Un solo modelo canónico y un adaptador por proveedor. Perfiles iniciales: PlacetoPay, Mercado Pago, Wompi, Stripe, PayPal, PayU Latam, Transbank Webpay y Genérico (contrato propio y limpio).

### Interfaz del adaptador (`provider-spi`)

| Responsabilidad | Detalle |
|---|---|
| Rutas y esquemas | Endpoints, formato de request y response del proveedor |
| Autenticación | Valida credenciales a su manera (tranKey, Bearer, Basic, cabeceras Tbk) |
| Mapeo de estados | Canónico ↔ estados del proveedor |
| Firmante de notificaciones | Su fórmula exacta de firma |
| Política de entrega | Reintentos, plazos, orden, duplicados (cada proveedor distinto) |
| Escenarios de prueba | Tarjetas o nombres de titular que fuerzan cada resultado |
| Errores | Formato y códigos de error del proveedor |

**Lo que las fichas muestran que difiere** y obliga a este diseño: algunos proveedores firman con SHA-256 simple (PlacetoPay, Wompi), otros con HMAC (Mercado Pago, Stripe), PayPal usa CRC32 y certificado, PayU usa MD5/SHA con reglas de redondeo propias y Transbank no documenta webhook firmado. Los reintentos van desde ninguno (PlacetoPay) hasta 25 en 3 días (PayPal).

### Fidelidad por capas
1. Flujo feliz y estados principales.
2. Errores, expiraciones, cancelaciones, reembolsos.
3. Casos de borde de cada proveedor y reintentos.

### Estado de verificación
Las fichas son un punto de partida. Cada perfil se implementa solo tras cerrar sus puntos críticos (sección 12). No se escribe ninguna fórmula de firma de memoria.

## 5. Modelo de datos canónico (núcleo)

| Entidad | Campos clave |
|---|---|
| `merchant` | id, nombre, perfil de proveedor, credenciales (hash), webhook_url registrada, estado |
| `payment_session` | id, merchant_id, referencia, monto, moneda, estado canónico, expira_en, return_url, idempotency_key |
| `payment_attempt` | id, session_id, token de tarjeta, BIN, últimos 4, resultado 3DS, código de autorización, ip, user_agent |
| `card_token` | token, PAN cifrado (solo en bóveda), llave KMS, huella, BIN, últimos 4 |
| `webhook_event` | id, session_id, tipo, cuerpo, firma, intentos, último código HTTP, próximo reintento |
| `ledger_entry` | id, session_id, cuenta, débito/crédito, monto, moneda, fecha valor |
| `settlement_batch` | id, merchant_id, fecha, total, estado de conciliación |
| `fraud_decision` | id, attempt_id, regla, puntaje, acción |
| `audit_log` | id, actor, acción, recurso, resultado, ip, ts |

Reglas: el PAN solo existe cifrado en `card_token` dentro de la zona del titular; el CVV nunca se almacena; los identificadores públicos no son secuenciales; toda consulta se filtra por `merchant_id` del llamador.

### Estados canónicos
`CREATED → PENDING_AUTH → (3DS_REQUIRED →) APPROVED | DECLINED | EXPIRED | CANCELLED | ERROR`, más `REFUNDED` y `CHARGEBACK`. Cada adaptador los traduce a los suyos.

## 6. Eventos y logs

Todo servicio escribe JSON por línea a stdout y a un volumen `/var/log/paylab/`. Campos comunes: `ts`, `service`, `level`, `event`, `trace_id`, `src_ip`, `merchant_id`, `session_id`, `provider_profile`.

Eventos mínimos:
`auth_ok`, `auth_failed`, `session_created`, `session_queried`, `access_denied`, `attempt_started`, `three_ds_challenge`, `attempt_result`, `fraud_rule_hit`, `webhook_sent`, `webhook_failed`, `webhook_rejected_signature`, `webhook_replay_detected`, `rate_limited`, `secret_rotated`, `config_changed`.

Reglas de logging: nunca PAN, CVV, claves, tranKey ni cuerpos de tarjeta; solo BIN, últimos 4 y token. Esto es un control de PCI DSS y debe poder auditarse.

## 7. Redes y Docker Compose

```
 red `edge`        puerto 8080 solo en 127.0.0.1: proxy TLS y ruteo
 red `app`         núcleo (checkout, API, webhooks, fraude), simulador, control
 red `cde`         bóveda, autorizador, adquirente simulado, emisor simulado (ISO 8583), base de datos de tarjetas
 red `mgmt`        panel, plano de control, acceso a emuladores, control interno del emisor (`issuer-ctl:9301`)
 red `tools`       punto de conexión para las herramientas que traiga el usuario
```

- Solo `edge` expone un puerto, y solo en loopback.
- `cde` solo acepta tráfico desde `app` por puertos concretos. Es la zona del titular de tarjeta en términos PCI.
- Contenedores endurecidos: imagen mínima, usuario sin privilegios, sistema de archivos de solo lectura, sin capacidades extra, sin secretos en capas, límites de CPU y memoria.
- El plano de control necesita hablar con Docker: usar un proxy de socket con permisos mínimos o Docker en modo rootless. No montar `docker.sock` completo.
- Perfiles de Compose para elegir nube y modo de cómputo, y límites por contenedor para entrar en 8 a 16 GB.

## 8. Nube emulada y despliegue

- El panel pide Terraform al plano de control contra el emulador elegido. **Una nube activa a la vez** por la memoria.
- **AWS:** VPC y subredes (pública, app, CDE), ECS o EKS, RDS, KMS, Secrets Manager, SQS/SNS, S3, IAM, CloudTrail.
- **Azure:** VNet y subredes, Container Apps o AKS, PostgreSQL, Key Vault, Service Bus, Storage, Entra ID donde el emulador lo permita.
- Mismas imágenes de aplicación en ambas. Solo cambia la infraestructura.
- Cada recurso se etiqueta con `paylab=true` para poder destruir el entorno completo.
- El módulo de Terraform debe poder apuntar a una cuenta de nube real de pruebas del propio usuario. Ese uso queda fuera del lab y es responsabilidad de quien lo configure.

## 9. Puntos de conexión para herramientas externas

El lab no incluye monitoreo ni ataque, pero deja listo:
- Logs JSON en volumen y envío por syslog configurable.
- Red `tools` con acceso controlado a `edge`, y a `app` solo si el usuario lo habilita.
- Roles de nube de solo lectura para escáneres de configuración.
- OpenAPI por perfil publicado en el propio lab, y endpoints de salud y métricas (Prometheus).
- Exportación de eventos de auditoría y de la configuración desplegada (para escaneo de IaC).
- Instrucciones por herramienta en `docs/integrations/` (cada una la aporta quien la use).

## 10. Panel de control (React)

- **Plataforma:** elegir nube, cómputo y perfil de proveedor; levantar y destruir; estado y consumo de cada componente.
- **Pagos:** definir y lanzar escenarios; ver sesiones, intentos, webhooks y asientos.
- **Escenarios:** volumen, ritmo, tasa de aprobación, 3DS, rechazos por tipo, reembolsos, contracargos, varios comercios, y patrones de tráfico de abuso (por ejemplo muchas pequeñas rechazadas desde una IP) contra el propio lab.
- **Accesos:** credenciales y URLs que el usuario copia hacia sus herramientas.
- **Auditoría:** seguimiento de hallazgos que el usuario registre y marque como abiertos, corregidos o verificados.

## 11. Simulador (Go)

- Comercios virtuales con sus credenciales y su servidor de webhooks, uno por perfil.
- Cliente que recorre el checkout, incluido 3DS.
- Escenarios declarativos (YAML): quién paga, con qué tarjeta de prueba, cuánto, a qué ritmo.
- Tarjetas y resultados se toman de cada ficha, no se inventan.
- Un adquirente simulado (HTTP hacia el núcleo) y un emisor simulado separado que hablan ISO 8583 entre sí (sección 11.1), con latencias y fallos configurables.

### 11.1 Emisor simulado e ISO 8583

Cadena reproducida a nivel de mensajería: comercio → pasarela (núcleo) → **adquirente** (`acquirer`, HTTP/JSON hacia el núcleo, contrato v1 intacto) → **ISO 8583:1987 sobre TCP** → **emisor** (`issuer`, solo red `cde`, nunca publicado). Detalle y tablas de campos y códigos en `docs/contracts/issuer-v1.md`; tarjetas de laboratorio en `docs/providers/issuer-cards.yaml`.

- **Formato (decisión de laboratorio, no el de una red real):** trama de 2 bytes de longitud + MTI ASCII + bitmap primario/secundario en hexadecimal ASCII (estilo jPOS ISO87A) + campos ASCII; tope de 4096 bytes por trama. Solo biblioteca estándar de Go. Mensajes 0100/0110, 0200/0210, 0400/0410 (0401 repetición), 0420/0430, 0800/0810.
- **Emisor:** tabla de BIN → 3 emisores ficticios con país, marca y débito/crédito (+ uno genérico); códigos ISO 00, 05, 12, 13, 14, 30, 41, 43, 51, 54, 55, 57, 58, 61, 62, 65, 75, 91, 96, 1A; saldo y límites diarios deterministas **solo** en las tarjetas de `issuer-cards.yaml` (los PAN clásicos y los publicados por proveedores conservan su resultado fijo); latencia lognormal por emisor (p50/p95), `timeout_rate` (procesa y no responde), `error_rate`, caída por emisor o global, duplicados por STAN/RRN.
- **Adquirente:** conexión TCP persistente con reconexión, sign-on 0800, echo, multiplexado por STAN; ante un timeout emite 0400 (+0401) y, si nadie responde, deja un 0420 en cola (store-and-forward); *stand-in* opcional solo si el emisor es inalcanzable.
- **Control interno:** `GET/PATCH /issuer/config` en `issuer-ctl:9301`, solo red `mgmt`, con `ISSUER_CONTROL_TOKEN` de laboratorio.
- **Límites:** el stand-in no se concilia después; los saldos viven en memoria (se pierden al reiniciar el emisor); el monto del campo 4 es el entero del núcleo, sin decimales de moneda.

## 12. Puntos abiertos por cerrar antes de implementar

| Perfil | Pendiente crítico | Fuente a consultar |
|---|---|---|
| PlacetoPay | Codificación de la firma (hex o base64); configuración de `notificationUrl`; anti-replay del nonce | Código de `dnetix/redirection`, OpenAPI y Postman oficiales |
| Mercado Pago | Texto a firmar literal; minúsculas en `data.id`; unidad y tolerancia de `ts` | Documentación (pestaña sin SDK) y SDK oficial |
| Wompi | Posición de `timestamp` en el evento; vigencia del `acceptance_token`; llave en consulta | SwaggerHub, documentación de eventos |
| Stripe | Si la clave HMAC incluye el prefijo `whsec_`; versión de API a fijar (2026-11-18); formato form-urlencoded | Código de una librería oficial |
| PayPal | Enlaces `approve` y `payer-action`; validación de cadena de certificados; tarjetas sandbox | Documentación de Orders y Webhooks |
| PayU | Confirmar host canónico; vector de confirmación con hash erróneo; firma en Payments API | Documentación en español, `developers.payulatam.com` |
| Transbank | Resto de la página de referencia (truncada); método de redirección; doble commit | Documentación oficial completa |

Cada punto se cierra con una fuente primaria y queda anotado en la ficha. Mientras esté abierto, el perfil se marca experimental en el panel.

## 13. Fases

1. **Núcleo y simulador en Docker** (perfil Genérico primero): sesión, checkout, 3DS simulado, autorizador, webhooks firmados, bóveda, libro contable. Redes segmentadas y logs JSON.
2. **Perfiles**, uno por uno: PlacetoPay, Transbank, Mercado Pago, Wompi, Stripe, PayU, PayPal, cada uno tras cerrar sus puntos abiertos.
3. **Plano de control y panel:** levantar y destruir, escenarios, vistas.
4. **Nube emulada:** Terraform para AWS, luego Azure, con perfiles de cómputo.
5. **Endurecimiento y puntos de conexión:** límites, proxy de socket, exportaciones para herramientas externas, documentación de integraciones.
6. **Afinado de fidelidad:** casos de borde, conciliación, contracargos.

## 14. Riesgos y decisiones pendientes

- **Memoria (8 a 16 GB):** Java más emuladores. Mitigar con perfiles ligeros y límites por contenedor.
- **Dependencia de LocalStack:** licencia y token de terceros, y Azure en preview. Revisar antes de la fase 4 y mantener el módulo Terraform portable.
- **Fidelidad frente a esfuerzo:** ocho perfiles son mucho trabajo. Se abordan de uno en uno, y el modelo canónico debe estabilizarse con el perfil Genérico y uno real antes de multiplicarlos.
- **Documentación cambiante:** los proveedores cambian versiones. Cada perfil fija la versión de API que emula.
- **Uso responsable:** el lab no debe apuntarse a sistemas ajenos. Todo ataque y toda auditoría ocurren dentro del entorno propio.

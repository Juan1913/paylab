# Guia para implementar un perfil de proveedor (obligatoria)

Laboratorio local de seguridad defensiva, datos 100% falsos. Se clona el CONTRATO de API (rutas, campos, estados, firmas), no la marca: la pagina de pago es la alojada generica y neutra. Endurecido por defecto, sin vulnerabilidades sembradas.

## 1. Lee antes de escribir
`docs/DESIGN.md` (sec. 4 y 5), `docs/contracts/generic-v1.md`, tu ficha `docs/providers/<perfil>.md`, y el codigo del nucleo: `core/src/main/java/com/paylab/core/provider/*` (SPI: ProviderAdapter, Notification, NotificationEvent, Redirect, MerchantProvisioner, ProviderRefs, GenericAdapter como ejemplo), `session/SessionService`, `merchant/MerchantRepo`, `checkout/*`, `security/*` (RateLimiter, ApiException, estilo de eventos con `Events.log`), `webhook/WebhookService`, `db/migration/V1..V3`.

## 2. Cierra los puntos abiertos ANTES de codificar firmas
Cada ficha lista puntos NO VERIFICADO. Ciérralos con fuente PRIMARIA (docs oficiales, codigo fuente de SDKs oficiales en GitHub, OpenAPI oficiales; herramienta web-fetch/WebFetch/WebSearch y `gh api` si hay). Una formula de firma solo se implementa con evidencia primaria o con un vector oficial que reproduzcas en un test. Si algo no se puede confirmar, toma una decision de laboratorio EXPLICITA y marcala asi. Añade al final de tu ficha una seccion `## Cierre de puntos abiertos` con: punto, resultado, URL de la fuente, y las decisiones de laboratorio. No inventes.

## 3. Que debes entregar (solo estos archivos)
- `core/src/main/java/com/paylab/core/provider/<perfil>/**` (paquete propio; un `@Component` que implementa `ProviderAdapter` con `profile()` = el nombre del perfil, mas sus `@RestController` bajo el prefijo `/<perfil>/...` reproduciendo las rutas REAL del proveedor detras de ese prefijo).
- `core/src/test/java/com/paylab/core/provider/<perfil>/**` (tests unitarios con vectores oficiales).
- `scripts/env.d/<perfil>.sh`: imprime lineas `KEY=valor` (puedes usar las funciones `hex N` y `b64 N`); credenciales de laboratorio con prefijos claros (p. ej. `lab_`), una o dos cuentas de comercio para probar aislamiento entre comercios.
- `scripts/profile-smoke/<perfil>.sh`: prueba de humo contra un stack vivo (ver 6).
- `docs/providers/<perfil>.md` (cierre de puntos abiertos) y `docs/providers/<perfil>-cards.yaml`: tarjetas/escenarios de prueba PUBLICADOS por el proveedor, cada uno con el resultado que debe producir (`approve|decline_05|insufficient_51|expired_54|issuer_91|three_ds_challenge|three_ds_fail`) — otra persona los cargara en el simulador del adquirente.
NO modifiques archivos compartidos del nucleo (SPI, SessionService, CheckoutService, migraciones, pom.xml, docker-compose, nginx...). Si necesitas un cambio compartido, NO lo hagas: descríbelo en tu informe final. Si necesitas otra tabla, usa `ProviderRefs` (id externo -> sesion). No agregues dependencias nuevas al pom: usa las de Spring Boot/JDK (JDK 21: HttpClient, MessageDigest, Signature, java.util.zip.CRC32, etc.).

## 4. Requisitos de seguridad (son parte del producto)
- Autenticacion propia del proveedor en tu API, comparacion en tiempo constante, ventanas de tiempo/nonce cuando el proveedor las define (y endurecimiento de laboratorio documentado si no), `Events.log("auth_failed", "profile", ...)` en fallos, `RateLimiter` por IP y por comercio con `rate_limited`. NUNCA registrar secretos, tokens, firmas completas, PAN ni CVV.
- Aislamiento entre comercios: cualquier objeto de otro comercio responde exactamente igual que uno inexistente (misma forma de error del proveedor) y emite `session_not_found`-style con scope `other_merchant`. Usa `ProviderRefs.find(..., merchantId)`.
- Idempotencia segun el proveedor, validacion estricta de entradas (montos, monedas, longitudes, URLs de retorno solo a hosts registrados del comercio via el mismo criterio que `SessionService`), errores con el formato exacto del proveedor, sin trazas ni detalles internos.
- Notificaciones: URL de destino SOLO la registrada del comercio (nunca la del request: el proveedor real puede aceptarla por peticion; en el lab se valida contra el host registrado y se documenta). Politica de reintentos y criterio de entregado segun el proveedor (`retryBackoffSeconds`, `delivered`). Fija la version/fecha de API que emulas.
- El estado en redirecciones del navegador es informativo; la verdad es la consulta por API/notificacion.
- Usa `CardVault`/pagina alojada del nucleo para datos de tarjeta; tu API no debe aceptar PAN salvo que el proveedor lo haga y entonces va directo a `CardVault.tokenize`, sin logs.

## 5. Calidad
Tests unitarios (firma/auth/estados/validaciones, vectores oficiales) que pasen. Codigo claro y comentado donde haya una decision de laboratorio. Eventos de log por accion relevante (`<perfil>_session_created`...).

## 6. Como compilar y probar sin pisar a los demas (hay otros agentes en paralelo)
1. Trabaja en una COPIA: `S=/tmp/paylab-work/<perfil>; mkdir -p $S; cp -a <repo>/core $S/core`. Edita ahi. Cuando termines, copia SOLO tus archivos (paquete, tests) al repo real. Nadie debe ver tu codigo a medias.
2. Tests: `docker run --rm -v paylab-m2:/root/.m2 -v $S/core:/src -w /src maven:3.9-eclipse-temurin-21 mvn -B -q test` (el volumen `paylab-m2` ya tiene la cache; si hay fallo de red intermitente reintenta).
3. Stack aislado y ligero: `<repo>/scripts/dev-stack.sh up <perfil> <puerto> $S/core` (puerto asignado abajo; levanta db+acquirer+core+edge con su propio nombre de proyecto, escucha solo en 127.0.0.1:<puerto>; el `.env` esta en /tmp/paylab-dev/<perfil>/.env y se actualiza con tu `scripts/env.d/<perfil>.sh` que debe estar en el repo real o copiarlo a /tmp/paylab-dev/<perfil>/scripts/env.d antes de `up`). `dev-stack.sh rebuild ...` tras cambios, `down` AL TERMINAR (memoria limitada: un solo stack tuyo).
4. Receptor de notificaciones: un contenedor Python (`python:3.13-alpine`, `python -I`) en la red `paylab-<perfil>_app` que implemente INDEPENDIENTEMENTE (en Python, sin reutilizar tu Java) la verificacion de firma del proveedor segun la ficha, y registre lo recibido; apunta `<PERFIL>_WEBHOOK_URL` a ese contenedor. Que tu humo pruebe: firma valida aceptada, firma falsa rechazada, replay, y la politica de reintentos.
5. Humo `scripts/profile-smoke/<perfil>.sh`: crear sesion por la API del proveedor (con SU autenticacion), consultar estado, intentar leer la sesion con el OTRO comercio (debe fallar igual que inexistente), pagar en la pagina alojada (curl con cookie jar, extrae `_csrf`, ejemplo en `scripts/smoke.sh`), comprobar estado final por API y la notificacion recibida. Ejecutalo contra tu stack y haz que pase.
6. Prohibido: tocar puertos 8080/8090 del host, el stack `paylab` principal, `docker compose` del repo sin -p propio, ni otros stacks. Entorno: `wc` y `grep` de este shell estan alterados (usa awk o python3 -I -c).

## 7. Informe final
Arbol de archivos entregados, puntos abiertos cerrados (con fuente) y los que quedaron como decision de laboratorio, resultados de tests y humo, cambios compartidos que necesitas (si hay), y limites conocidos.

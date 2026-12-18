# PayLab

Laboratorio local de una pasarela de pagos realista y endurecida, con **datos 100% falsos**, para practicar ataque, defensa y auditoría sobre infraestructura propia. Diseño completo en `docs/DESIGN.md`; fichas de proveedores en `docs/providers/`; contrato en `docs/contracts/generic-v1.md`.

Este repo construye el **entorno**. Las herramientas de monitoreo, ataque y defensa las traes tú (ver "Conectar tus herramientas").

## Qué incluye
- **Núcleo (Java/Spring Boot):** sesiones, checkout alojado, 3DS simulado, autorizador contra un adquirente simulado, bóveda de tokens (AES-GCM), antifraude por velocidad, webhooks firmados con reintentos, libro contable, logs JSON.
- **Perfiles de proveedor** (contrato, no marca; una API por perfil bajo `/<perfil>/...`): `generic` (listo) y, como **experimentales**, PlacetoPay, Mercado Pago, Wompi, Stripe, PayU Latam, PayPal y Transbank Webpay. Cada ficha en `docs/providers/<perfil>.md` separa lo cerrado con fuente oficial de las **decisiones de laboratorio** y los puntos aún no verificados; las tarjetas de prueba están en `docs/providers/<perfil>-cards.yaml`.
- **Simulador (Go):** adquirente simulado, **emisor ficticio que habla ISO 8583 por TCP** (latencias por emisor, timeouts con reverso 0400 automático, stand-in, límites y saldos por tarjeta de laboratorio) y generador de pagos con escenarios (`simulator/scenarios/`). Ver `docs/contracts/issuer-v1.md`.
- **Plano de control (Go) + panel (React)** en `http://localhost:8090`: estado de servicios, ejecutar escenarios **eligiendo las transacciones por minuto** (1 a 600000, llegada constante o Poisson) y el **limite de tasa** del nucleo en caliente, ver pagos/webhooks/fraude, accesos y registro de hallazgos. El resultado informa el ritmo pedido frente al logrado. Requiere `LAB_CONTROL_TOKEN` (en `.env`).

## Inicio rápido

```bash
./scripts/paylab.sh up      # genera el .env si falta, levanta todo y abre el panel en el navegador
./scripts/paylab.sh down    # detiene (status: estado; reset: borra la base)
```
Requisitos: Docker con Compose v2. El panel (http://localhost:8090) **entra directo, sin login**: es una herramienta de pruebas y solo escucha en 127.0.0.1. Por detrás el proxy del panel añade el token de control (`LAB_CONTROL_TOKEN`) y solo acepta `Host` localhost y peticiones del propio panel (frena DNS rebinding y peticiones desde otras webs). Si prefieres que pida el token, pon `PAYLAB_PANEL_OPEN=0` en `.env` y recrea `panelproxy`. `PAYLAB_NO_OPEN=1` evita abrir el navegador. La seguridad que se practica en el laboratorio está en las pasarelas, no en el panel.

## Uso
```bash
./scripts/init-env.sh          # genera .env con secretos aleatorios (una vez)
./scripts/gen-certs.sh         # CA de laboratorio y certificado TLS en ./certs (paylab.sh up lo hace solo)
docker compose up -d --build   # entrada HTTPS en https://localhost:8443 (solo loopback)
./scripts/smoke.sh             # 48 verificaciones: controles de seguridad, TLS y WAF (perfil genérico)
# Para llamar a la pasarela desde tus herramientas: curl --cacert certs/ca.pem https://localhost:8443/...
./scripts/init-env.sh --update # añade al .env las variables de perfiles nuevos (scripts/env.d/*.sh)
# humo por perfil: scripts/profile-smoke/<perfil>.sh (levanta su propio receptor; lee la cabecera del script)

# escenarios de pago (desde el contenedor del simulador)
docker compose exec -T merchantsim /app run -f /scenarios/basico.yaml
docker compose exec -T merchantsim /app run -f /scenarios/mezcla.yaml
docker compose exec -T merchantsim /app run -f /scenarios/card_testing.yaml
docker compose down            # detener (usa -v para borrar la base)
```
Tarjetas de prueba: `4242424242424242` aprueba, `4000000000000002` rechaza, `4000000000009995` fondos insuficientes, `4000000000000069` vencida, `4000000000000119` emisor caído, `4000002500003155` exige 3DS (OTP `123456`).
Tarjetas del emisor ISO 8583 (códigos 55, 57, 61, 62, 65, 41, 43, 12, 13, 58, 75 y tarjetas con saldo/límites): `docs/providers/issuer-cards.yaml`; escenario `emisor.yaml`. El emisor se ajusta en caliente (latencias, timeouts, caída) con `GET/PATCH /issuer/config` en `issuer-ctl:9301` (solo red `mgmt`, `Authorization: Bearer $ISSUER_CONTROL_TOKEN`). Tras actualizar, ejecuta `./scripts/init-env.sh --update` para generar ese token y las variables `ISSUER_*`/`ACQ_*`.

## Generadores de tráfico por proveedor

El simulador trae un *driver* por proveedor (`simulator/internal/driver/<perfil>/`): cada comercio virtual habla la API **real** de ese proveedor (autenticación, firma, página alojada, consulta de estado) y **verifica sus webhooks con su algoritmo real** en `/webhooks/<perfil>/<n>`. Hay un escenario por proveedor con sus tarjetas de prueba publicadas.

```bash
docker compose exec -T merchantsim /app run -f /scenarios/stripe.yaml -tpm 600 -duration 60 -arrival poisson
# perfiles: placetopay mercadopago wompi stripe payu paypal transbank (transbank-diferida = captura diferida)
```

Desde el panel (Pagos) se elige proveedor, comercio (1 o 2) y transacciones por minuto. Para pasar de ~600 tpm sube `PAYLAB_API_PER_MIN` (los límites por IP de cada perfil crecen con él).

Decisiones de laboratorio: PayPal no emite webhook en rechazos (los rechazos se esperan como CANCELLED); Transbank no tiene webhook (el commit se hace en `Finish`); en PayU y Mercado Pago el resultado depende del titular, no del PAN; los PAN publicados con resultado contradictorio entre proveedores (p. ej. 4111111111111111) no se cargan en el adquirente.

## Arquitectura de red
`waf` (WAF ModSecurity + OWASP CRS en modo bloqueo y TLS 1.2/1.3: única entrada publicada, `127.0.0.1:8443`; el 8080 solo redirige a HTTPS) → `edge` (proxy interno con límite de tasa) · `app` (núcleo, simulador, sin salida a internet) · `cde` (base, adquirente, emisor ISO 8583; aislada) · `mgmt` (control interno del emisor; reservada) · `tools` (para tus herramientas).

## Conectar tus herramientas
- **Logs JSON:** `./logs/core.json` (aplicación y eventos de seguridad), `./logs/edge-access.json` y `edge-access.log` (proxy), `./logs/waf-audit.json` (bloqueos del WAF: regla, mensaje e IP; sin cabeceras ni cuerpos).
- **Eventos de interés:** `auth_failed`, `rate_limited`, `fraud_rule_hit`, `session_not_found` (scope `other_merchant` = intento de acceso a sesión ajena), `csrf_rejected`, `webhook_failed`, `three_ds_failed_otp`.
- **Métricas:** Prometheus en el puerto de gestión 8081 del núcleo (no publicado; accesible por red interna).
- **Credenciales de comercio:** en `.env` (falsas, generadas localmente).
- Apunta solo a este entorno. No uses estas herramientas contra sistemas ajenos.

## Pendiente y límites conocidos
- ISO 8583: se habla entre adquirente y emisor (formato de laboratorio, no el de una red real, sin jPOS); el núcleo sigue llamando al adquirente por HTTP/JSON. Los saldos del emisor viven en memoria y el stand-in no se concilia.
- Llave de la bóveda en KMS/SoftHSM: hoy viene del entorno.
- Limitador de tasa y antirepetición en memoria (un solo nodo); Redis queda para más adelante.
- La carga elegida en el panel se genera con la API del perfil **generico**; los perfiles de proveedor aun no tienen su propio generador de trafico.
- Los humos por perfil se validaron en stacks aislados; la regresión conjunta cubre el humo genérico y los escenarios.
- El adquirente simulado aprueba toda tarjeta válida por Luhn que no esté listada: los `*-cards.yaml` de cada perfil aún no se cargan en él.
- Puntos "NO VERIFICADO" por proveedor: ver la sección *Cierre de puntos abiertos* de cada ficha.

## Licencia
[MIT](LICENSE). PayLab es un laboratorio con datos 100 % falsos: no procesa dinero ni datos reales
y está pensado para practicar sobre infraestructura propia. Las marcas de proveedores se mencionan
solo para describir el contrato de API que se imita; no hay afiliación con ellas.

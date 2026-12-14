# PayLab simulator (Go)

Datos 100% falsos, solo para el laboratorio local. Modulo `paylab/simulator`, dependencia unica: `gopkg.in/yaml.v3` (vendorizada).

## Servicios

| Binario | Puerto | Funcion |
|---|---|---|
| `cmd/acquirer` | 9100 | Adquirente simulado: `POST /authorize`, `GET /health` (contrato v1 sec. 4); habla ISO 8583 con el emisor |
| `cmd/issuer` | 9300 (ISO 8583/TCP, red cde) y 9301 (control, red mgmt) | Emisor ficticio: ver `docs/contracts/issuer-v1.md` |
| `cmd/merchantsim` | 9200 | Comercios virtuales 1 y 2: `POST /webhooks/{merchant}`, `GET /events[?merchant=&session_id=]`, `POST /run`, `GET /health` |

Ambos aceptan el subcomando `healthcheck` (lo usa el `HEALTHCHECK` de la imagen, que no tiene shell).

### Variables de entorno
- acquirer: `ACQ_LATENCY_MS` (20, solo procesamiento propio), `ACQ_JITTER_PCT` (30), `ACQ_ERROR_RATE` (0..1, inyecta `96`), `ACQ_ADDR` (:9100), `ACQ_ISSUER_ADDR` (issuer:9300), `ACQ_ISSUER_TIMEOUT_MS` (2000), `ACQ_REVERSAL_TIMEOUT_MS` (800), `ACQ_REVERSAL_RETRIES` (1), `ACQ_STANDIN` (off|approve), `ACQ_STANDIN_LIMIT` (100000), `ACQ_MSG_TYPE` (0200|0100), `ACQ_ECHO_INTERVAL_S` (30), `ACQ_METRICS_INTERVAL_S` (30).
- issuer: `ISSUER_ADDR` (:9300), `ISSUER_CONTROL_TOKEN`, `ISSUER_LATENCY_P50_MS`/`ISSUER_LATENCY_P95_MS`/`ISSUER_ERROR_RATE`/`ISSUER_TIMEOUT_RATE` (globales), `ISSUER_<ANDINO|PACIFICO|CARIBE|GENERICO>_P50_MS|_P95_MS|_ERROR_RATE|_TIMEOUT_RATE|_DOWN`, `ISSUER_DOWN` (proceso caído), `ISSUER_CTL_PORT` (9301).
- merchantsim: `CORE_URL`, `MERCHANT_{1,2}_KEY`, `MERCHANT_{1,2}_WHSEC`, `MERCHANT_{1,2}_RETURN_URL` (def. `http://merchantsim:9200/return/N`), `CHECKOUT_REWRITE_HOST` (def. true: reescribe host de `checkout_url` al de `CORE_URL`), `MERCHANTSIM_ADDR`, `MERCHANTSIM_URL` (para el CLI).

Webhook URL a registrar en el nucleo: `http://merchantsim:9200/webhooks/1` y `/2` (tambien `m1`, `merchant1`).

## Ejecutar
```sh
go run ./cmd/acquirer
go run ./cmd/merchantsim                      # servidor
go run ./cmd/merchantsim run -f scenarios/basico.yaml [-core URL] [-events URL|""]
curl -s -X POST --data-binary @scenarios/mezcla.yaml http://merchantsim:9200/run   # YAML o JSON
```
El CLI imprime el resumen JSON en stdout (logs en stderr); codigo de salida 3 si hay errores o expectativas incumplidas.

## Escenarios (`scenarios/*.yaml`)
Campos: `name, type (payments|card_testing), merchant, payments, concurrency, rate_per_sec, currency, amount{min,max}, cards[{pan,weight,exp,cvv,name,three_ds,expect}], three_ds_otp, card_testing{bin,luhn_valid_ratio}, webhook_wait_seconds, expect_webhooks`.
`three_ds: true` en una tarjeta indica que se espera el desafio (se cuenta como incumplimiento si no aparece); el OTP se envia siempre que el checkout lo pida.
Resumen: totales por estado, errores, 429, p50/p95/max, 3DS esperado/visto, webhooks esperados (uno por pago APPROVED/DECLINED) vs recibidos.

## Docker
```sh
docker build --build-arg CMD=acquirer   --build-arg PORT=9100 -t paylab-acquirer .
docker build --build-arg CMD=merchantsim --build-arg PORT=9200 -t paylab-merchantsim .
```
Imagen distroless `static:nonroot` (uid 65532), binario estatico, sin shell, compatible con `read_only: true` (no escribe en disco).

## Pruebas
`go vet ./... && gofmt -l . && go test ./...` (tras cambiar dependencias: `go mod vendor`).

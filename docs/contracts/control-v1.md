# Contrato del plano de control (Go) y del panel (React)

Servicio `control` (Go): API JSON + sirve el panel estático. Escucha :9300 en la red `mgmt`; el compose lo publica solo en `127.0.0.1:8090`.
Auth: `Authorization: Bearer $LAB_CONTROL_TOKEN` en todo `/api/*` excepto `/api/health`. El panel pide el token una vez y lo guarda en sessionStorage. Errores: `{"error":{"code","message"}}`. Todo dato es falso.

## Plataforma
- `GET /api/health` -> `{"ok":true}`
- `GET /api/platform` -> `{"stack":{"services":[{"name":"core","state":"running|exited|restarting|absent","health":"healthy|unhealthy|none","uptime_s":123,"mem_mb":210}]},"cloud":{"provider":"none|aws|azure","compute":"ecs|eks|container_apps|aks","region":"us-east-1","state":"down|starting|applying|up|destroying|error","last_error":null,"started_at":null},"profiles":[{"name":"generic","status":"ready|experimental|planned"}]}`
- `POST /api/platform/services/{name}/{action}` action = `start|stop|restart` (solo servicios del proyecto compose `paylab`; lista blanca; acceso a Docker solo via proxy de socket con permisos minimos).
- `GET /api/platform/services/{name}/logs?tail=200` -> `{"lines":["..."]}` (los logs ya no llevan secretos).
- `POST /api/cloud` body `{"provider":"aws|azure","compute":"ecs|eks|container_apps|aks","region":"...","action":"apply|destroy"}` -> 202 `{"job_id":"..."}`. Una nube a la vez: si ya hay una activa y es otra, 409. Arranca el emulador (contenedor `localstack-aws` o `localstack-azure`), ejecuta OpenTofu/Terraform en `infra/<provider>` contra el emulador y actualiza el estado.
- `GET /api/jobs/{id}` -> `{"id","kind":"cloud_apply|cloud_destroy|scenario","state":"running|ok|error","log_tail":["..."],"started_at","finished_at"}`
- `GET /api/cloud/resources` -> `{"provider","resources":[{"type":"aws_kms_key","name":"vault","id":"..."}]}`

## Pagos y escenarios
- `GET /api/scenarios` -> `[{"name":"basico","description":"...","payments":5}]` (lee `/scenarios/*.yaml`)
- `POST /api/scenarios/run` body `{"name":"mezcla"}` o `{"yaml":"..."}` -> 202 `{"job_id"}` (llama a `POST http://merchantsim:9200/run`; el resultado del simulador queda en el job como `result`).
  - Carga elegida (opcional, sustituye lo del escenario): `{"name":"mezcla","tpm":1200,"duration_seconds":60,"arrival":"poisson"}`. `tpm` = transacciones por minuto (1 a 600000, exige `duration_seconds`, 1 a 3600; total = tpm x duracion / 60, tope 100000 pagos); `arrival` = `constant` (intervalos iguales, defecto) o `poisson` (rafagas, como trafico real). La concurrencia se calcula sola (ritmo x 2 + 4, tope 200).
  - `result.load`: `{arrival, target_tpm, achieved_tpm, max_schedule_lag_ms, saturated, concurrency}`. `saturated` = el generador no pudo cumplir el ritmo (retraso > 1 s o logrado < 90% del pedido); no oculta la degradacion.
- `GET /api/limits` -> `{"api_per_min":600,"checkout_per_min":20,"api_per_min_default":600,"checkout_per_min_default":20,"overridden":false}`; `PATCH /api/limits` body `{"api_per_min":5000}` y/o `{"checkout_per_min":..}` (1 a 1000000); `DELETE /api/limits` restablece. Ajuste en caliente del limitador de tasa del nucleo (por comercio y por IP en el checkout); vive en memoria y se pierde al reiniciar el nucleo. Se registra como `limits_changed` en `core.json`.
- `GET /api/payments?limit=50&status=APPROVED` -> proxy a `core /admin/payments` (solo lectura, datos enmascarados: BIN y ultimos 4).
- `GET /api/webhooks?limit=50`, `GET /api/fraud?limit=50`, `GET /api/stats` -> proxies a `core /admin/webhooks|fraud|stats` con cabecera `X-Admin-Token: $LAB_ADMIN_TOKEN`.
  - stats: `{"sessions_by_status":{"APPROVED":12},"approval_rate":0.82,"webhooks":{"delivered":10,"pending":1,"failed":0},"fraud_blocks":13,"volume_by_currency":{"COP":1234500}}`

## Accesos para herramientas del usuario
- `GET /api/access` -> `{"edge_url":"http://localhost:8080","control_url":"http://localhost:8090","log_files":["./logs/core.json","./logs/edge-access.json"],"events":["auth_failed","rate_limited","fraud_rule_hit",...],"merchants":[{"name":"Comercio demo 1","profile":"generic","api_key":"lab_sk_..."}]}` (las claves son de laboratorio y salen del entorno; solo tras autenticar).

## Auditoria (hallazgos que registra el usuario)
Persistidos en `/data/findings.json` (volumen).
- `GET/POST /api/findings`, `PATCH/DELETE /api/findings/{id}`
- Objeto: `{"id","title","severity":"critical|high|medium|low|info","control":"PCI DSS 6.4.1","tool":"nessus|zap|trivy|prowler|wazuh|manual|...","status":"open|fixed|verified","evidence":"texto libre","created_at","updated_at","fixed_at","verified_at"}`
- `GET /api/findings/summary` -> conteos por estado y severidad.

## Entorno
`LAB_CONTROL_TOKEN`, `LAB_ADMIN_TOKEN`, `CORE_ADMIN_URL=http://core:8080`, `MERCHANTSIM_URL=http://merchantsim:9200`, `DOCKER_HOST=tcp://dockerproxy:2375`, `COMPOSE_PROJECT=paylab`, `SCENARIOS_DIR=/scenarios`, `INFRA_DIR=/infra`.

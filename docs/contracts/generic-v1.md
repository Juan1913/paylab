# Contrato Genérico v1 (núcleo ↔ comercios ↔ adquirente simulado)

Todo dato es falso. Claves con prefijo `lab_`. Montos en unidades menores (enteros). Moneda ISO 4217.

## 1. API de comercio (núcleo, `http://core:8080`)
Auth: `Authorization: Bearer lab_sk_<keyid>_<secreto>`. Respuestas de error: `{"error":{"code":"...","message":"..."}}` con HTTP 401/403/404/409/422/429.

- `POST /v1/sessions`  (cabecera obligatoria `Idempotency-Key`, máx. 64 car.)
  body: `{"reference":"ORD-1","amount":25000,"currency":"COP","return_url":"https://...","cancel_url":"https://..."}`
  201: `{"id":"ses_<26 car base32>","status":"CREATED","reference":"ORD-1","amount":25000,"currency":"COP","checkout_url":"http://localhost:8080/checkout/ses_...?t=<token>","expires_at":"ISO8601","created_at":"ISO8601"}`
  Misma Idempotency-Key + mismo cuerpo => misma respuesta (200). Mismo key + cuerpo distinto => 409.
- `GET /v1/sessions/{id}`: 200 igual que arriba más `"payment":{"brand":"visa","last4":"4242","auth_code":"123456","three_ds":"none|challenge_ok|challenge_failed"}` si hubo intento. Sesión de otro comercio => 404.
- `POST /v1/sessions/{id}/cancel`: solo si CREATED o PENDING_AUTH.
- Estados: `CREATED, PENDING_AUTH, THREEDS_REQUIRED, APPROVED, DECLINED, EXPIRED, CANCELLED, ERROR`.

## 2. Checkout alojado (navegador)
`GET /checkout/{id}?t=<token>` formulario; `POST /checkout/{id}/pay` (campos `pan, exp(MM/YY), cvv, name, _csrf`); si exige 3DS, `GET/POST /checkout/{id}/3ds` (campo `otp`); al final 303 a `return_url?session_id=..&status=..`. Los simuladores deben tratarlo como un navegador (cookies, extraer `_csrf` del HTML).

## 3. Webhooks (núcleo → comercio)
POST al `webhook_url` registrado del comercio. Cabeceras: `Content-Type: application/json`, `Lab-Event-Id: evt_...`, `Lab-Delivery-Attempt: n`, `Lab-Signature: t=<unix>,v1=<hex>` donde `v1 = HMAC_SHA256(whsec, t + "." + cuerpo_crudo)` en hex minúscula.
Cuerpo: `{"id":"evt_...","type":"payment.approved|payment.declined|payment.expired|payment.cancelled","created":<unix>,"data":{"session_id":"ses_...","reference":"ORD-1","status":"APPROVED","amount":25000,"currency":"COP"}}`
El comercio debe: verificar firma en tiempo constante sobre el cuerpo crudo, rechazar si |now-t|>300 s, deduplicar por `Lab-Event-Id`, responder 2xx rápido y confirmar el estado consultando la API. Reintentos del núcleo ante no-2xx o timeout (5 s): +1 min, +5 min, +30 min, +2 h, +12 h.

## 4. Adquirente/emisor simulado (`http://acquirer:9100`, solo red cde)
`POST /authorize` body: `{"merchant_id":"mer_x","pan":"4242424242424242","exp_month":12,"exp_year":2030,"amount":25000,"currency":"COP","stan":"000123","three_ds":"none|challenge_ok"}`
200: `{"response_code":"00","auth_code":"123456","rrn":"<12 dígitos>","message":"approved"}` o código ISO 8583 simplificado: `05` rechazo genérico, `51` fondos insuficientes, `54` tarjeta vencida, `91` emisor no disponible (además HTTP 200), `96` error del sistema. Si la tarjeta exige 3DS y `three_ds` = none => `{"response_code":"1A","message":"3ds_required"}`.
`GET /health`.
**Ampliaciones compatibles (v1.1):** el adquirente ahora consulta a un emisor por ISO 8583 (ver `docs/contracts/issuer-v1.md`); la petición admite `capture` (bool, opcional) y la respuesta añade `iso_stan`, `standin` y devuelve `rrn` también en rechazos; códigos nuevos (todos se tratan como rechazo salvo `1A`, `91`, `96`): `12 13 30 41 43 55 57 58 61 62 65 75`.
Tarjetas de prueba (cualquier otra Luhn-válida aprueba; no-Luhn => `14`):
- 4242424242424242 aprueba · 4000000000000002 `05` · 4000000000009995 `51` · 4000000000000069 `54` · 4000000000000119 `91` · 4000002500003155 exige 3DS (OTP `123456`) y luego aprueba.
Latencia: la pone el emisor (p50/p95 por emisor); `ACQ_LATENCY_MS` (def. 20) es solo el procesamiento propio del adquirente. Nunca registrar el PAN completo en logs: solo BIN y últimos 4.

## 5. Variables de entorno compartidas
`CORE_URL=http://core:8080`, `PUBLIC_BASE_URL=http://localhost:8080`, `MERCHANT_1_KEY=lab_sk_...`, `MERCHANT_1_WHSEC=lab_whsec_...`, `MERCHANT_2_KEY`, `MERCHANT_2_WHSEC` (los genera `scripts/init-env.sh`).

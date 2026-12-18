# PayLab como fuente para Wazuh, Elastic, Splunk y Nessus

PayLab **solo es la fuente**: emite logs y expone un objetivo escaneable. Las
herramientas (Wazuh, Elastic, Splunk, Nessus...) las instalas y manejas tú, en
este mismo equipo. Todo con datos falsos y solo en `127.0.0.1`.

## Qué emite

| Origen | Dónde | Formato |
|---|---|---|
| Núcleo (`core`) | `logs/core.json` (rota por día y 50 MB, 7 días) | JSON, una línea por evento |
| WAF (ModSecurity/CRS) | `logs/waf-audit.json` | JSON: solo lo bloqueado/relevante (regla, mensaje, IP); sin cabeceras ni cuerpos |
| WAF | `logs/waf-error.log` | texto nginx |
| Edge (nginx) | `logs/edge-access.log` | `combined` estándar (la ruta va sin tokens ni query) |
| Edge (nginx) | `logs/edge-access.json` | JSON (`ts, src_ip, method, path, status, bytes, rt, ua, req_id`) |
| Edge (nginx) | `logs/edge-error.log` | texto nginx estándar |
| Todos los servicios | syslog RFC 5424 (opcional, ver abajo) | cada línea de stdout; core, waf, edge, acquirer, issuer, merchantsim, control y db |

Eventos de seguridad del núcleo (campo `event`): `auth_failed`, `auth_ok`,
`rate_limited`, `csrf_rejected`, `session_expired`, `session_not_found`,
`wompi_integrity_rejected`, `payu_form_rejected`, `transbank_commit_rejected`,
`webhook_failed`, `unhandled_error`, `limits_changed`... y de negocio:
`session_created`, `attempt_result`, `webhook_sent`, `three_ds_challenge`...
Llevan `src_ip`, `trace_id` y `merchant_id` cuando aplica. El edge quita de la ruta
los tokens de 64 hex antes de registrar.

Para generar tráfico (normal y de ataque) usa los escenarios del panel
(`http://localhost:8090`).

## Syslog (universal)

```bash
SYSLOG_ADDRESS=udp://127.0.0.1:514 \
docker compose -f docker-compose.yml -f docker-compose.syslog.yml up -d
```

El daemon de Docker envía desde el anfitrión, así que `127.0.0.1` es tu equipo.
Es UDP a propósito (si no hay receptor, los contenedores arrancan igual). Para
volver a lo normal: `docker compose up -d` sin el archivo extra.

## Cómo lo consume cada herramienta (ejemplos)

- **Wazuh** (agente en tu equipo): en `ossec.conf`
  `<localfile><log_format>json</log_format><location>/RUTA/pay/logs/core.json</location></localfile>`,
  lo mismo con `edge-access.json`; para `edge-access.log` usa `log_format` `apache`.
  O abre el receptor syslog del manager y apunta `SYSLOG_ADDRESS` a él.
- **Elastic**: Filebeat con `filestream` sobre `logs/*.json` (`parsers: ndjson`) y el
  módulo `nginx` sobre `edge-access.log`; o Logstash con entrada `syslog`.
- **Splunk**: Universal Forwarder con `[monitor:///RUTA/pay/logs]` (`sourcetype = _json`
  para los `.json`, `nginx:plus:access` o `access_combined` para el `.log`); o una entrada UDP.
  El marcador de tiempo del JSON es `ts`.
- **Nessus** (en el mismo equipo): objetivo `127.0.0.1`, puertos `8443` (la pasarela, HTTPS tras el
  WAF), `8080` (solo redirige a HTTPS) y `8090` (panel). El edge y el resto de servicios no se
  publican. Para que valide el certificado, importa `certs/ca.pem` (CA del laboratorio) o
  desactiva la verificación en el escaneo. El WAF bloqueará parte de lo que lance un escáner:
  es lo esperado (ver `logs/waf-audit.json`).
  Nessus Essentials es de uso no comercial.

Los archivos de `logs/` son legibles por tu usuario (el contenedor escribe con otro
uid, modo 644); el agente solo necesita lectura.

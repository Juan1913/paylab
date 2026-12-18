# WAF y TLS de PayLab

`waf/nginx.conf` (TLS + proxy), `modsecurity.conf` (motor, modo bloqueo y auditoría JSON),
`crs-setup.conf` (ajustes de OWASP CRS) y `setup.conf` (orden de carga). La imagen es la oficial
`owasp/modsecurity-crs:nginx-alpine`, fijada por digest en `docker-compose.yml`.

- **TLS:** solo 1.2 y 1.3, suites ECDHE con AEAD, sin tickets de sesión. Certificados de laboratorio
  con `scripts/gen-certs.sh` (CA propia, certificado de 90 días para `localhost`); `certs/` no se sube a git.
- **WAF:** CRS en bloqueo, paranoia 1, umbral de anomalía 5. Métodos `GET HEAD POST PUT PATCH DELETE OPTIONS`
  (las APIs de los proveedores los usan). Cuerpo máximo 64 KB.
- **Auditoría:** `logs/waf-audit.json` guarda solo regla, mensaje, IP y URI: nada de cabeceras ni
  cuerpos, para que claves de API o tarjetas no acaben en el log.
- **Exclusión conocida:** regla 943120 sobre `json.session_id` en la creación de Transbank (la API real
  envía ese campo). Está acotada a una ruta y un campo.
- **Sin HSTS a propósito:** el navegador lo asocia a `localhost` entero (incluido el panel en
  `http://localhost:8090`) y lo rompería.
- Tráfico legítimo de los 7 proveedores verificado a través del WAF sin bloqueos; si añades un perfil
  nuevo, pruébalo así y revisa `waf-audit.json` antes de excluir una regla.

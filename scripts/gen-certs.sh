#!/usr/bin/env bash
# Genera la CA de laboratorio y el certificado TLS del WAF en ./certs (fuera de git).
# Solo para localhost. La clave de la CA se borra al terminar: para renovar, vuelve a ejecutarlo.
# Uso: scripts/gen-certs.sh [--force]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
D="$ROOT/certs"
if [ -f "$D/server.pem" ] && [ "${1:-}" != "--force" ]; then
  openssl x509 -in "$D/server.pem" -noout -checkend $((30*86400)) >/dev/null 2>&1 && { echo "certs: vigentes (usa --force para regenerar)"; exit 0; }
fi
command -v openssl >/dev/null || { echo "Falta openssl"; exit 1; }
mkdir -p "$D"; umask 077
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT

openssl ecparam -name prime256v1 -genkey -noout -out "$T/ca.key"
openssl req -x509 -new -key "$T/ca.key" -sha256 -days 365 -subj "/O=PayLab/CN=PayLab Lab CA" \
  -addext "basicConstraints=critical,CA:TRUE,pathlen:0" -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -out "$D/ca.pem"

openssl ecparam -name prime256v1 -genkey -noout -out "$T/server.key"
openssl req -new -key "$T/server.key" -subj "/O=PayLab/CN=localhost" -out "$T/server.csr"
cat > "$T/ext" <<X
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature
extendedKeyUsage=serverAuth
subjectAltName=DNS:localhost,DNS:waf,IP:127.0.0.1,IP:::1
X
openssl x509 -req -in "$T/server.csr" -CA "$D/ca.pem" -CAkey "$T/ca.key" -CAcreateserial -sha256 -days 90 \
  -extfile "$T/ext" -out "$T/server.crt" 2>/dev/null

cat "$T/server.crt" "$D/ca.pem" > "$D/server.pem"
cp "$T/server.key" "$D/server.key"
# El WAF corre como usuario 101 y debe leer la clave: es de laboratorio y de localhost.
chmod 644 "$D/ca.pem" "$D/server.pem" "$D/server.key"; chmod 755 "$D"
echo "certs: CA y certificado generados en ./certs (CA: certs/ca.pem; servidor 90 dias)"

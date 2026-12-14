#!/usr/bin/env bash
# Genera .env con secretos aleatorios de laboratorio. No sobrescribe uno existente.
set -euo pipefail
cd "$(dirname "$0")/.."
hex() { openssl rand -hex "$1"; }
b64() { openssl rand -base64 "$1"; }
export -f hex b64
umask 077
# Cada perfil de proveedor aporta scripts/env.d/<perfil>.sh que imprime sus variables KEY=valor.
if [ -e .env ]; then
  [ "${1:-}" = "--update" ] || { echo ".env ya existe (usa --update para anadir variables de perfiles nuevos sin cambiar las existentes)."; exit 0; }
  for f in scripts/env.d/*.sh; do [ -e "$f" ] || continue
    bash "$f" | while IFS= read -r line; do k="${line%%=*}"; grep -q "^${k}=" .env || { echo "$line" >> .env; echo "anadida $k"; }; done
  done
  exit 0
fi
{
  echo "# Generado por scripts/init-env.sh. Solo laboratorio. No subir a git."
  echo "POSTGRES_USER=paylab"
  echo "POSTGRES_PASSWORD=$(hex 24)"
  echo "VAULT_KEY=$(openssl rand -base64 32)"
  echo "CHECKOUT_SECRET=$(hex 32)"
  echo "LAB_ADMIN_TOKEN=$(hex 24)"
  echo "LAB_CONTROL_TOKEN=$(hex 24)"
  echo "# Token de LocalStack (cuenta propia; plan Hobby = uso no comercial). Vacio = la nube emulada no arrancara."
  echo "LOCALSTACK_AUTH_TOKEN="
  echo "DOCKER_GID=$(stat -c %g /var/run/docker.sock 2>/dev/null || echo 999)"
  echo "PUBLIC_BASE_URL=http://localhost:8080"
  for n in 1 2; do
    echo "MERCHANT_${n}_NAME=\"Comercio demo ${n}\""
    echo "MERCHANT_${n}_KEY=lab_sk_$(hex 4)_$(hex 16)"
    echo "MERCHANT_${n}_WHSEC=lab_whsec_$(hex 24)"
    echo "MERCHANT_${n}_WEBHOOK_URL=http://merchantsim:9200/webhooks/${n}"
  done
} > .env
for f in scripts/env.d/*.sh; do [ -e "$f" ] && bash "$f" >> .env; done
mkdir -p logs && chmod 0777 logs   # los contenedores corren con uids distintos y sin privilegios
echo ".env generado (permisos 600)."

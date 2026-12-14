#!/usr/bin/env bash
# Crea (sin arrancar) los contenedores de los emuladores de nube para que el panel pueda iniciarlos.
# Descarga imagenes grandes de LocalStack. Para ARRANCAR la nube necesitas LOCALSTACK_AUTH_TOKEN en .env.
set -euo pipefail
cd "$(dirname "$0")/.."
docker compose --profile aws --profile azure create localstack-aws localstack-azure
echo "Listo. Desde el panel (Plataforma > Nube) puedes aplicar AWS o Azure. Recuerda definir LOCALSTACK_AUTH_TOKEN en .env."

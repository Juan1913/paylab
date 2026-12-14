#!/usr/bin/env bash
# Stack aislado y ligero (db + acquirer + core + edge) para desarrollar un perfil sin tocar el lab principal.
#   dev-stack.sh up|rebuild <nombre> <puerto> [dir-core]   (por defecto copia ./core)
#   dev-stack.sh down|logs|ps <nombre>
# Cada stack usa su propio proyecto compose, red, volumenes e imagenes; escucha solo en 127.0.0.1:<puerto>.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cmd=${1:?uso: up|rebuild|down|logs|ps}; name=${2:?nombre}; port=${3:-18080}; src=${4:-$ROOT/core}
D="${DEV_STACKS_DIR:-/tmp/paylab-dev}/$name"
dc() { (cd "$D" && docker compose -f docker-compose.yml -f override.yml "$@"); }
case $cmd in
  up|rebuild)
    [ "$name" = "paylab" ] && { echo "nombre reservado"; exit 1; }
    mkdir -p "$D/logs" "$D/scripts"; chmod 777 "$D/logs"
    rm -rf "$D/core"; mkdir -p "$D/core"; (cd "$src" && tar --exclude=target -cf - .) | tar -xf - -C "$D/core"
    ln -sfn "${SIM_SRC:-$ROOT/simulator}" "$D/simulator"; ln -sfn "$ROOT/nginx" "$D/nginx"
    cp "$ROOT/docker-compose.yml" "$D/docker-compose.yml"; cp -r "$ROOT/scripts/." "$D/scripts/"
    [ -e "$D/.env" ] || (cd "$D" && ./scripts/init-env.sh >/dev/null)
    (cd "$D" && ./scripts/init-env.sh --update >/dev/null || true)
    # Subredes fijas por stack (10.A.B.0/24, A = 100 + puerto%100): el pool por defecto de Docker se agota con
    # varios stacks y falla con "all predefined address pools have been fully subnetted". Usa puertos distintos.
    A=$((100 + port % 100))
    cat > "$D/override.yml" <<YML
name: paylab-$name
services:
  core:
    image: paylab-core:$name
    environment: {PUBLIC_BASE_URL: "http://localhost:$port"}
  acquirer: {image: paylab-acquirer:$name}
  issuer: {image: paylab-issuer:$name}
  edge: {ports: !override ["127.0.0.1:$port:8080"]}
  # merchantsim activo: receptor de webhooks y generador de carga (red interna: se usa con `docker compose exec`).
  merchantsim:
    profiles: !reset []
    image: paylab-merchantsim:$name
networks:
  edge: {ipam: {config: [{subnet: 10.$A.0.0/24}]}}
  app: {ipam: {config: [{subnet: 10.$A.1.0/24}]}}
  cde: {ipam: {config: [{subnet: 10.$A.2.0/24}]}}
  mgmt: {ipam: {config: [{subnet: 10.$A.3.0/24}]}}
  tools: {ipam: {config: [{subnet: 10.$A.4.0/24}]}}
  ui: {ipam: {config: [{subnet: 10.$A.5.0/24}]}}
  cloudegress: {ipam: {config: [{subnet: 10.$A.6.0/24}]}}
YML
    dc up -d --build db issuer acquirer core edge merchantsim
    echo "stack '$name' en http://localhost:$port  (env: $D/.env)";;
  down) dc down -v --remove-orphans;;
  logs) dc logs --no-log-prefix --tail "${3:-200}" core;;
  ps) dc ps;;
  *) echo "comando desconocido"; exit 1;;
esac

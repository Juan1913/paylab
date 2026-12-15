#!/usr/bin/env bash
# PayLab: punto de entrada unico. Uso: ./scripts/paylab.sh [up|down|status|token|reset]
set -euo pipefail
cd "$(dirname "$0")/.."

PANEL="http://localhost:8090"
GATEWAY="http://localhost:8080"

need() { command -v "$1" >/dev/null 2>&1 || { echo "Falta '$1'. Instalalo y vuelve a ejecutar." >&2; exit 1; }; }

token() {
  [ -f .env ] || { echo "Aun no hay .env: ejecuta ./scripts/paylab.sh up" >&2; exit 1; }
  sed -n 's/^LAB_CONTROL_TOKEN=//p' .env | head -n1
}

banner() {
  cat <<TXT

  ============================================================
   PayLab esta listo
  ------------------------------------------------------------
   Panel:       $PANEL
   Pasarela:    $GATEWAY   (solo accesible desde esta maquina)

   Token de acceso al panel (pegalo en el campo "Token"):

       $(token)

   Es una contrasena local: no la compartas. Para verla otra vez:
       ./scripts/paylab.sh token
  ============================================================

TXT
}

wait_panel() {
  for _ in $(seq 1 60); do
    code=$(curl -s -o /dev/null -w '%{http_code}' "$PANEL/" 2>/dev/null || true)
    [ "$code" = "200" ] && return 0
    sleep 2
  done
  echo "El panel no respondio a tiempo. Revisa: docker compose ps  y  docker compose logs control" >&2
  return 1
}

case "${1:-up}" in
  up)
    need docker
    docker compose version >/dev/null 2>&1 || { echo "Falta 'docker compose' (v2)." >&2; exit 1; }
    if [ ! -f .env ]; then
      echo "Primera vez: generando .env con secretos aleatorios..."
      ./scripts/init-env.sh
    else
      ./scripts/init-env.sh --update >/dev/null 2>&1 || true
    fi
    docker compose up -d --build
    wait_panel
    banner
    ;;
  token) token ;;
  status) docker compose ps ;;
  down) docker compose down ;;
  reset)
    echo "Esto BORRA la base de datos del laboratorio (datos falsos)."
    read -r -p "Escribe 'borrar' para continuar: " r
    [ "$r" = "borrar" ] && docker compose down -v || echo "Cancelado."
    ;;
  *) echo "Uso: $0 [up|down|status|token|reset]" >&2; exit 2 ;;
esac

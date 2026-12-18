#!/usr/bin/env bash
# Wazuh (SIEM/EDR) de un solo nodo, solo en 127.0.0.1, leyendo los logs de PayLab.
# Pide ~4-8 GB de RAM: levántalo solo cuando lo vayas a usar.
# Uso: security-lab/scripts/wazuh.sh [up|down|status|clean]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
WZ_VERSION="${WZ_VERSION:-v4.14.11}"
BASE="$ROOT/security-lab/.cache/wazuh-docker"
DIR="$BASE/single-node"
OVR="$ROOT/security-lab/wazuh.override.yml"
dc() { (cd "$DIR" && docker compose -p paylab-wazuh -f docker-compose.yml -f "$OVR" "$@"); }

prepare() {
  [ -d "$BASE/.git" ] || git clone --quiet --depth 1 --branch "$WZ_VERSION" https://github.com/wazuh/wazuh-docker.git "$BASE"
  if [ ! -d "$DIR/config/wazuh_indexer_ssl_certs" ]; then
    (cd "$DIR" && docker compose -f generate-indexer-certs.yml run --rm generator)
  fi
  # Añade la lectura de los logs JSON de PayLab al gestor (una sola vez)
  local conf="$DIR/config/wazuh_cluster/wazuh_manager.conf"
  if ! grep -q '/var/log/paylab' "$conf"; then
    python3 - "$conf" <<'PY'
import sys
p = sys.argv[1]; s = open(p).read()
block = """
  <!-- PayLab: logs de la pasarela -->
  <localfile><log_format>json</log_format><location>/var/log/paylab/core.json</location></localfile>
  <localfile><log_format>json</log_format><location>/var/log/paylab/edge-access.json</location></localfile>
  <localfile><log_format>syslog</log_format><location>/var/log/paylab/edge-error.log</location></localfile>
"""
i = s.rindex('</ossec_config>')
open(p, 'w').write(s[:i] + block + s[i:])
PY
  fi
}

case "${1:-up}" in
  up)
    [ "$(sysctl -n vm.max_map_count)" -ge 262144 ] || { echo "Falta: sudo sysctl -w vm.max_map_count=262144"; exit 1; }
    prepare
    dc up -d
    echo "Panel: https://127.0.0.1:5601  (certificado autofirmado; usuario/clave en el .env de $DIR)"
    ;;
  down)   dc down ;;
  status) dc ps ;;
  clean)  dc down -v; rm -rf "$BASE" ;;
  *) echo "uso: $0 [up|down|status|clean]"; exit 2 ;;
esac

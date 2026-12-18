#!/usr/bin/env bash
# Escanea con Trivy las imágenes :dev de PayLab, el compose y el código.
# Sin socket de Docker: las imágenes se pasan con `docker save`.
# Uso: security-lab/scripts/trivy.sh [images|config|fs|all]   (por defecto: all)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="$ROOT/security-lab/reports/trivy"
CACHE="$ROOT/security-lab/.cache/trivy"
IMG="aquasec/trivy:latest"
SEV="${SEVERITY:-HIGH,CRITICAL}"
mkdir -p "$OUT" "$CACHE"

trivy() {
  docker run --rm --user "$(id -u):$(id -g)" -e HOME=/tmp \
    -v "$CACHE:/tmp/.cache/trivy" -v "$ROOT:/work:ro" -v "$OUT:/out" "$@"
}

images() {
  local tmp="$CACHE/tmp"; mkdir -p "$tmp"
  for svc in core control acquirer merchantsim issuer; do
    ref="paylab-$svc:dev"
    docker image inspect "$ref" >/dev/null 2>&1 || { echo "· $ref no existe, se omite"; continue; }
    echo "== imagen $ref"
    docker save -o "$tmp/$svc.tar" "$ref"
    trivy "$IMG" image --input "/tmp/.cache/trivy/tmp/$svc.tar" --severity "$SEV" --ignore-unfixed \
      --quiet --format json --output "/out/image-$svc.json" || true
    trivy "$IMG" convert --format table --severity "$SEV" "/out/image-$svc.json" | tail -n 30 || true
    rm -f "$tmp/$svc.tar"
  done
}

config() {
  echo "== compose, Dockerfiles y nginx (misconfiguraciones)"
  trivy "$IMG" config --severity "$SEV,MEDIUM" --quiet --format table /work
}

fs() {
  echo "== dependencias y secretos en el código"
  trivy "$IMG" fs --offline-scan --scanners vuln,secret --severity "$SEV" --ignore-unfixed --quiet \
    --skip-dirs /work/logs,/work/security-lab,/work/panel/node_modules --format table /work
}

case "${1:-all}" in
  images) images ;; config) config ;; fs) fs ;;
  all) images; config; fs ;;
  *) echo "uso: $0 [images|config|fs|all]"; exit 2 ;;
esac
echo "Informes JSON en security-lab/reports/trivy/"

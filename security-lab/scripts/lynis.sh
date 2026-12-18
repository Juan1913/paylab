#!/usr/bin/env bash
# Audita el equipo donde corre el laboratorio con Lynis (solo lectura).
# Sin root se omiten pruebas; con `sudo` el resultado es más completo.
# Uso: security-lab/scripts/lynis.sh [--root]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="$ROOT/security-lab/reports/lynis"; mkdir -p "$OUT"
command -v lynis >/dev/null || { echo "Instala Lynis (p. ej. 'sudo dnf install lynis')"; exit 1; }
RUN=(lynis)
[ "${1:-}" = "--root" ] && RUN=(sudo lynis)
"${RUN[@]}" audit system --quick --no-colors --quiet \
  --logfile "$OUT/lynis.log" --report-file "$OUT/lynis-report.dat" >"$OUT/lynis.txt" 2>&1 || true
echo "Informe: security-lab/reports/lynis/"
grep -E '^(hardening_index|warning\[\]|suggestion\[\])' "$OUT/lynis-report.dat" 2>/dev/null \
  | sed -e 's/|/ · /g' | head -40

#!/usr/bin/env bash
# Emisor ISO 8583 y adquirente: variables con valores por defecto. init-env.sh solo anade las que faltan en .env.
# El token de control del emisor (GET/PATCH /issuer/config, solo red mgmt) se genera aleatoriamente una unica vez.
echo "ISSUER_CONTROL_TOKEN=lab_issuer_$(hex 24)"
echo "ISSUER_ERROR_RATE=0"
echo "ISSUER_TIMEOUT_RATE=0"
echo "ISSUER_DOWN=false"
# Vacias = latencia propia de cada emisor (ver docs/contracts/issuer-v1.md); defina ambas para igualarlas todas.
echo "ISSUER_LATENCY_P50_MS="
echo "ISSUER_LATENCY_P95_MS="
echo "ACQ_ISSUER_TIMEOUT_MS=2000"
echo "ACQ_REVERSAL_TIMEOUT_MS=800"
echo "ACQ_REVERSAL_RETRIES=1"
echo "ACQ_STANDIN=off"
echo "ACQ_STANDIN_LIMIT=100000"
echo "ACQ_MSG_TYPE=0200"

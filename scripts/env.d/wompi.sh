#!/usr/bin/env bash
# Variables del perfil wompi (laboratorio, datos falsos). Usa hex N de init-env.sh.
# Llaves: pub_lab_<32 hex> / prv_lab_<32 hex> (mismo id en los primeros 8 hex); secretos lab_events_ / lab_integrity_.
echo "WOMPI_ACCEPTANCE_SECRET=lab_acceptance_$(hex 24)"
echo "WOMPI_WEBHOOK_URL=http://merchantsim:9200/webhooks/wompi"
for n in 1 2; do
  id=$(hex 4)
  echo "WOMPI_${n}_WEBHOOK_URL=http://merchantsim:9200/webhooks/wompi/${n}"
  echo "WOMPI_${n}_NAME=\"Comercio Wompi lab ${n}\""
  echo "WOMPI_${n}_PUBLIC_KEY=pub_lab_${id}$(hex 12)"
  echo "WOMPI_${n}_PRIVATE_KEY=prv_lab_${id}$(hex 12)"
  echo "WOMPI_${n}_EVENTS_SECRET=lab_events_$(hex 16)"
  echo "WOMPI_${n}_INTEGRITY_SECRET=lab_integrity_$(hex 16)"
done

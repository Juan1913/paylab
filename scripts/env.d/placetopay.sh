#!/usr/bin/env bash
# Perfil placetopay (WebCheckout). Credenciales de laboratorio (prefijo lab_), dos sitios para probar aislamiento.
# login: max 32 car. (lab_ptp_ + 16 hex). secret = secretKey, solo servidor.
for n in 1 2; do
  echo "PLACETOPAY_${n}_LOGIN=lab_ptp_$(hex 8)"
  echo "PLACETOPAY_${n}_SECRET=lab_ptp_secret_$(hex 16)"
  echo "PLACETOPAY_${n}_RETURN_HOSTS=localhost,merchantsim,ptp-receiver"
done
# Destino de las notificaciones: URL REGISTRADA del comercio (se le anade /<n>). SIN reintentos.
echo "PLACETOPAY_WEBHOOK_URL=http://merchantsim:9200/webhooks/placetopay"   # el adaptador agrega /<n> por comercio

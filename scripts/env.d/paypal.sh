#!/usr/bin/env bash
# Variables del perfil paypal (laboratorio, datos falsos). Las consume init-env.sh (funciones hex/b64 exportadas).
# Dos comercios para probar aislamiento. Credenciales con prefijo lab_pp_.
for n in 1 2; do
  echo "PAYPAL_MERCHANT_${n}_NAME=\"PayPal demo ${n}\""
  echo "PAYPAL_MERCHANT_${n}_CLIENT_ID=lab_pp_client_$(hex 12)"
  echo "PAYPAL_MERCHANT_${n}_CLIENT_SECRET=lab_pp_secret_$(hex 24)"
  echo "PAYPAL_MERCHANT_${n}_WEBHOOK_ID=LABWH$(hex 6 | tr 'a-f' 'A-F')"
  # Receptor de notificaciones del lab (contenedor paypal-receiver en la red app); solo esta URL registrada recibe webhooks.
  echo "PAYPAL_MERCHANT_${n}_WEBHOOK_URL=http://merchantsim:9200/webhooks/paypal/${n}"
  echo "PAYPAL_MERCHANT_${n}_RETURN_HOSTS=localhost,merchantsim"
done
# Base publica del certificado de firma (PAYPAL-CERT-URL) tal como la alcanzan los receptores dentro de la red del lab.
echo "PAYPAL_CERT_BASE_URL=http://edge:8080"
# Vida del token OAuth (s) y retraso de captura PENDING simulada (s).
echo "PAYPAL_TOKEN_TTL_SECONDS=900"
echo "PAYPAL_PENDING_CAPTURE_SECONDS=30"

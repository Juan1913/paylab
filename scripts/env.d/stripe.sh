#!/usr/bin/env bash
# Perfil stripe: dos comercios de laboratorio (aislamiento entre comercios). Claves SOLO modo test, prefijo *_test_lab_.
#   sk_test_lab_<8 hex id><32 hex secreto>  (rk_ y pk_ comparten el id; la rk es de SOLO LECTURA en el lab)
#   whsec_lab_<hex>  (la clave HMAC de Stripe-Signature es esta cadena COMPLETA como bytes UTF-8)
for n in 1 2; do
  id=$(hex 4)
  echo "STRIPE_MERCHANT_${n}_SK=sk_test_lab_${id}$(hex 16)"
  echo "STRIPE_MERCHANT_${n}_RK=rk_test_lab_${id}$(hex 16)"
  echo "STRIPE_MERCHANT_${n}_PK=pk_test_lab_${id}$(hex 16)"
  echo "STRIPE_MERCHANT_${n}_WHSEC=whsec_lab_$(hex 24)"
  echo "STRIPE_MERCHANT_${n}_WEBHOOK_URL=http://merchantsim:9200/webhooks/stripe/${n}"
  echo "STRIPE_MERCHANT_${n}_RETURN_HOSTS=localhost,merchantsim"
done

# Perfil mercadopago: dos comercios de laboratorio (aislamiento entre comercios). Todo dato falso.
echo "MERCADOPAGO_WEBHOOK_URL=http://merchantsim:9200/webhooks/mercadopago"
for n in 1 2; do
  cid=$((100000000 + 0x$(hex 3)))
  echo "MERCADOPAGO_${n}_NAME=\"Comercio MP lab ${n}\""
  echo "MERCADOPAGO_${n}_ACCESS_TOKEN=LAB-${cid}-$(hex 16)"
  echo "MERCADOPAGO_${n}_PUBLIC_KEY=LAB-PUB-${cid}-$(hex 16)"
  echo "MERCADOPAGO_${n}_WEBHOOK_SECRET=lab_whsec_mp_$(hex 24)"
  echo "MERCADOPAGO_${n}_WEBHOOK_URL=http://merchantsim:9200/webhooks/mercadopago/${n}"
done

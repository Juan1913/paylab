# Perfil payu (PayU Latam Colombia: WebCheckout + Reports API 4.0 + Payments API 4.0). Todo dato falso, prefijo lab_.
# Dos comercios para probar aislamiento. NO son las credenciales publicas de sandbox de PayU (apiLogin pRRXKOl8ikMmt9u / merchantId 508029):
# no sirven de secreto y el laboratorio no debe parecerse a un servicio real.
# merchantId num(<=12), accountId num(<=6), apiLogin 12-32 [A-Za-z0-9_], apiKey 6-32 [A-Za-z0-9_] (sin '~': separa la firma).
# Destino de la CONFIRMACION: URL REGISTRADA del comercio (nunca la confirmationUrl de la peticion; solo se valida su host).
for n in 1 2; do
  echo "PAYU_${n}_NAME=\"Comercio PayU lab ${n}\""
  echo "PAYU_${n}_MERCHANT_ID=710010${n}"
  echo "PAYU_${n}_ACCOUNT_ID=71001${n}"
  echo "PAYU_${n}_API_LOGIN=lab_login_$(hex 6)"
  echo "PAYU_${n}_API_KEY=lab_key_$(hex 12)"
  echo "PAYU_${n}_RETURN_HOSTS=localhost,merchantsim,payu-recv"
  echo "PAYU_${n}_WEBHOOK_URL=http://merchantsim:9200/webhooks/payu/${n}"
done

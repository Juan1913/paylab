# Perfil transbank (Webpay Plus REST v1.2): credenciales de LABORATORIO, no las publicadas por Transbank (el nucleo las rechaza).
# Cabeceras: Tbk-Api-Key-Id = codigo de comercio (12 digitos), Tbk-Api-Key-Secret = llave secreta (lab_tbk_..., 64 car.).
# Comercio 1: Webpay Plus normal. Comercio 2: captura diferida (para probar PUT .../capture) y aislamiento entre comercios.
echo "TRANSBANK_1_NAME=\"Comercio Webpay 1\""
echo "TRANSBANK_1_COMMERCE_CODE=597900000001"
echo "TRANSBANK_1_SECRET=lab_tbk_$(hex 28)"
echo "TRANSBANK_2_NAME=\"Comercio Webpay 2 (captura diferida)\""
echo "TRANSBANK_2_COMMERCE_CODE=597900000002"
echo "TRANSBANK_2_SECRET=lab_tbk_$(hex 28)"
echo "TRANSBANK_2_DEFERRED=true"
# Opcionales (valores por defecto en docs/providers/transbank.md): TRANSBANK_RETURN_METHOD=GET|POST, TRANSBANK_ABORT_METHOD=GET|POST,
# TRANSBANK_COMMIT_WINDOW_SECONDS=300, TRANSBANK_REVERSE_WINDOW_MINUTES=180, TRANSBANK_FORM_TIMEOUT_SECONDS=600

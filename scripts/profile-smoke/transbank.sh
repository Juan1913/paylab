#!/usr/bin/env bash
# Prueba de humo del perfil transbank contra un stack vivo (por defecto el aislado: puerto 18102, proyecto paylab-transbank).
# Uso: scripts/profile-smoke/transbank.sh [puerto]   (variables: ENV_FILE, PROJECT)
set -uo pipefail
PORT=${1:-18102}; PROJECT=${PROJECT:-paylab-transbank}; ENV_FILE=${ENV_FILE:-/tmp/paylab-dev/transbank/.env}
set -a; . "$ENV_FILE"; set +a
B=http://localhost:$PORT; API=$B/transbank/rswebpaytransaction/api/webpay/v1.2/transactions
RET=http://merchantsim:9200/return/tbk
DBC=$PROJECT-db-1; CORE=$PROJECT-core-1
pass=0; fail=0; W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
ok()  { echo "  PASS  $1"; pass=$((pass+1)); }
bad() { echo "  FAIL  $1"; fail=$((fail+1)); }
chk() { [ "$2" = "$3" ] && ok "$1" || bad "$1 (esperado '$3', obtenido '$2')"; }
j() { python3 -I -c "import sys,json
try:
  d=json.load(sys.stdin)
  for k in '$1'.split('.'): d=d[k]
  print(d)
except Exception: print('')"; }
sql() { docker exec "$DBC" psql -U "$POSTGRES_USER" -d paylab -tAc "$1" | tr -d '\r'; }
# req CODE_ID SECRET METHOD PATH [BODY] -> escribe $W/body, imprime el HTTP code
req() { local id=$1 sec=$2 m=$3 p=$4 b=${5:-}
  if [ -n "$b" ]; then curl -s -o $W/body -w '%{http_code}' -X "$m" "$API$p" -H "Tbk-Api-Key-Id: $id" -H "Tbk-Api-Key-Secret: $sec" -H 'Content-Type: application/json' -d "$b"
  else curl -s -o $W/body -w '%{http_code}' -X "$m" "$API$p" -H "Tbk-Api-Key-Id: $id" -H "Tbk-Api-Key-Secret: $sec" -H 'Content-Type: application/json'; fi; }
M1() { req "$TRANSBANK_1_COMMERCE_CODE" "$TRANSBANK_1_SECRET" "$@"; }
M2() { req "$TRANSBANK_2_COMMERCE_CODE" "$TRANSBANK_2_SECRET" "$@"; }
newtx() { # $1=M1|M2 $2=buy_order $3=amount -> imprime token
  $1 POST "" "{\"buy_order\":\"$2\",\"session_id\":\"sesion-$RANDOM\",\"amount\":${3:-10000},\"return_url\":\"$RET\"}" >/dev/null; j token < $W/body; }
# Recorre el navegador: POST token_ws al formulario, abre la pagina alojada y paga con la tarjeta dada. Imprime el Location final.
browser_pay() { local tok=$1 pan=$2 jar=$W/jar.$RANDOM
  local loc; loc=$(curl -s -D- -o /dev/null -c $jar -X POST "$B/transbank/webpayserver/initTransaction" -d "token_ws=$tok" | awk 'tolower($1)=="location:"{print $2}' | tr -d '\r')
  [ -z "$loc" ] && { echo "NOFORM"; return; }
  local html; html=$(curl -s -b $jar -c $jar "$loc"); local csrf; csrf=$(echo "$html" | sed -n 's/.*name="_csrf" value="\([^"]*\)".*/\1/p' | head -1)
  local path=${loc#http://localhost:$PORT}; local base=${path%%\?*} q=${path#*\?}
  curl -s -D- -o /dev/null -b $jar -c $jar -X POST "$B$base/pay?$q" --data-urlencode "pan=$pan" -d 'exp=12/30&cvv=123&name=Lab+Test' --data-urlencode "_csrf=$csrf" | awk 'tolower($1)=="location:"{print $2}' | tr -d '\r'; }
has() { awk -v p="$1" 'index($0,p){f=1} END{exit !f}'; }   # grep de este entorno esta alterado
sidof() { sql "select session_id from provider_refs where profile='transbank' and ref='$1'"; }

# si se ejecuto hace menos de 1 minuto, el contador de fallos de autenticacion por IP (429) aun esta activo: esperar a que se libere
[ "$(req 597900009999 x GET /$(printf 'a%.0s' {1..64}))" = 429 ] && { echo "(esperando 65 s a que se libere el limite de fallos de autenticacion)"; sleep 65; }
echo "== Autenticacion (cabeceras Tbk-Api-Key-Id / Tbk-Api-Key-Secret)"
chk "sin cabeceras -> 401" "$(curl -s -o $W/b0 -w %{http_code} -X POST $API -H 'Content-Type: application/json' -d '{}')" 401
chk "cuerpo 401 con formato del proveedor" "$(j error_message < $W/b0)" "Not Authorized"
chk "secreto falso -> 401" "$(M1 POST '' '{}' >/dev/null; req $TRANSBANK_1_COMMERCE_CODE lab_tbk_falso POST '' '{}')" 401
cp $W/body $W/b_wrongsecret
chk "comercio desconocido -> 401 identico" "$(req 597900009999 lab_tbk_falso POST '' '{}')" 401
chk "mismo cuerpo para secreto falso y comercio desconocido" "$(cmp -s $W/body $W/b_wrongsecret && echo same || echo diff)" same
chk "llave del comercio 2 con codigo del 1 -> 401" "$(req $TRANSBANK_1_COMMERCE_CODE $TRANSBANK_2_SECRET POST '' '{}')" 401
chk "credenciales de integracion publicadas -> 401" "$(req 597055555532 579B532A7440BB0C9079DED94D31EA1615BACEB56610332264630D42D0A36B1C POST '' '{}')" 401

echo "== Crear transaccion y validacion"
OKB="{\"buy_order\":\"ordenCompra12345678\",\"session_id\":\"sesion1234557545\",\"amount\":10000,\"return_url\":\"$RET\"}"
chk "crear (ejemplo oficial) -> 200" "$(M1 POST '' "$OKB")" 200
TOK=$(j token < $W/body); URL=$(j url < $W/body)
chk "token de 64 caracteres" "$(printf %s "$TOK" | awk '{print length($0)}')" 64
chk "url del formulario" "${URL#http*://*/}" "transbank/webpayserver/initTransaction"
chk "buy_order de 27 caracteres -> 422" "$(M1 POST '' "{\"buy_order\":\"$(printf 'a%.0s' {1..27})\",\"session_id\":\"s\",\"amount\":1,\"return_url\":\"$RET\"}")" 422
chk "formato de error 422" "$(j error_message < $W/body | awk '{print ($0!="")}')" 1
chk "monto con decimales (CLP) -> 422" "$(M1 POST '' "{\"buy_order\":\"o1\",\"session_id\":\"s\",\"amount\":100.5,\"return_url\":\"$RET\"}")" 422
chk "monto negativo -> 422" "$(M1 POST '' "{\"buy_order\":\"o1\",\"session_id\":\"s\",\"amount\":-1,\"return_url\":\"$RET\"}")" 422
chk "return_url a host no registrado (open redirect) -> 422" "$(M1 POST '' '{"buy_order":"o1","session_id":"s","amount":10,"return_url":"http://evil.example/x"}')" 422
chk "campo inesperado -> 400" "$(M1 POST '' "{\"buy_order\":\"o1\",\"session_id\":\"s\",\"amount\":10,\"return_url\":\"$RET\",\"x\":1}")" 400
chk "JSON roto -> 400" "$(M1 POST '' '{"buy_order"')" 400
chk "Content-Type no JSON -> 415" "$(curl -s -o /dev/null -w %{http_code} -X POST $API -H "Tbk-Api-Key-Id: $TRANSBANK_1_COMMERCE_CODE" -H "Tbk-Api-Key-Secret: $TRANSBANK_1_SECRET" -H 'Content-Type: text/plain' -d x)" 415
chk "metodo no permitido -> 405" "$(M1 DELETE "/$TOK")" 405

echo "== Estado inicial y aislamiento entre comercios"
chk "status propio -> 200" "$(M1 GET "/$TOK")" 200
chk "status INITIALIZED" "$(j status < $W/body)" INITIALIZED
chk "status sin datos de autorizacion" "$(j authorization_code < $W/body)" ""
FAKE=$(openssl rand -hex 32)
chk "status de token inexistente -> 404" "$(M1 GET "/$FAKE")" 404; cp $W/body $W/b_nf
chk "comercio 2 lee token del 1 -> 404" "$(M2 GET "/$TOK")" 404
chk "misma respuesta que un token inexistente" "$(cmp -s $W/body $W/b_nf && echo same || echo diff)" same
chk "comercio 2 hace commit de token del 1 -> 404" "$(M2 PUT "/$TOK")" 404
chk "comercio 2 anula token del 1 -> 404" "$(M2 POST "/$TOK/refunds" '{"amount":1}')" 404
chk "token mal formado -> 422" "$(M1 GET "/corto")" 422
chk "sin pago, commit -> 422 (while authorizing)" "$(M1 PUT "/$TOK")" 422

echo "== Formulario (POST token_ws) y pago en la pagina alojada"
chk "GET al formulario -> 405 (solo POST)" "$(curl -s -o /dev/null -w %{http_code} "$B/transbank/webpayserver/initTransaction?token_ws=$TOK")" 405
chk "POST con token falso -> 400" "$(curl -s -o /dev/null -w %{http_code} -X POST $B/transbank/webpayserver/initTransaction -d "token_ws=$FAKE")" 400
LOC=$(browser_pay "$TOK" 4242424242424242)
echo "     retorno: ${LOC//$TOK/<token>}"
case "$LOC" in "$RET?token_ws=$TOK") ok "retorno normal: solo token_ws por GET (sin estado en la URL)";; *) bad "retorno normal inesperado";; esac
chk "antes del commit el comercio ve INITIALIZED" "$(M1 GET "/$TOK" >/dev/null; j status < $W/body)" INITIALIZED

echo "== Commit"
chk "commit -> 200" "$(M1 PUT "/$TOK")" 200
cp $W/body $W/b_commit
chk "status AUTHORIZED" "$(j status < $W/b_commit)" AUTHORIZED
chk "response_code 0" "$(j response_code < $W/b_commit)" 0
chk "buy_order y session_id devueltos" "$(j buy_order < $W/b_commit)" ordenCompra12345678
chk "amount entero" "$(j amount < $W/b_commit)" 10000
chk "card_detail.card_number = ultimos 4" "$(j card_detail.card_number < $W/b_commit)" 4242
chk "payment_type_code VN" "$(j payment_type_code < $W/b_commit)" VN
chk "authorization_code de 6 digitos" "$(j authorization_code < $W/b_commit | awk '{print ($0 ~ /^[0-9]{1,6}$/)}')" 1
chk "commit repetido -> 200 mismo resultado (sin re-autorizar)" "$(M1 PUT "/$TOK" >/dev/null; cmp -s $W/body $W/b_commit && echo same || echo diff)" same
chk "status AUTHORIZED tras commit" "$(M1 GET "/$TOK" >/dev/null; j status < $W/body)" AUTHORIZED

echo "== Anulacion parcial y total"
chk "anular mas que el saldo -> 422" "$(M1 POST "/$TOK/refunds" '{"amount":10001}')" 422
chk "mensaje oficial de saldo" "$(j error_message < $W/body)" "Amount to refund is bigger than authorized"
chk "anulacion parcial 1000 -> 200" "$(M1 POST "/$TOK/refunds" '{"amount":1000}')" 200
chk "type NULLIFIED, balance 9000" "$(j type < $W/body)/$(j balance < $W/body)/$(j nullified_amount < $W/body)" NULLIFIED/9000/1000
chk "status PARTIALLY_NULLIFIED" "$(M1 GET "/$TOK" >/dev/null; j status < $W/body)/$(j balance < $W/body)" PARTIALLY_NULLIFIED/9000
chk "anulacion del saldo -> 200" "$(M1 POST "/$TOK/refunds" '{"amount":9000}')" 200
chk "status NULLIFIED" "$(M1 GET "/$TOK" >/dev/null; j status < $W/body)" NULLIFIED
chk "anular de nuevo -> 422" "$(M1 POST "/$TOK/refunds" '{"amount":1}')" 422
chk "commit tras anulacion -> 422" "$(M1 PUT "/$TOK")" 422

echo "== Reversa (total antes de 3 h)"
T=$(newtx M1 REV-$RANDOM 5000); browser_pay "$T" 4242424242424242 >/dev/null; M1 PUT "/$T" >/dev/null
chk "refund total inmediato -> 200" "$(M1 POST "/$T/refunds" '{"amount":5000}')" 200
chk "type REVERSED (solo type)" "$(j type < $W/body)/$(j nullified_amount < $W/body)" REVERSED/
chk "status REVERSED" "$(M1 GET "/$T" >/dev/null; j status < $W/body)" REVERSED
chk "sesion canonica REFUNDED y asientos de reversa" "$(sql "select status from payment_sessions where id='$(sidof $T)'")/$(sql "select count(*) from ledger_entries where session_id='$(sidof $T)'")" REFUNDED/4

echo "== Rechazo (FAILED)"
T=$(newtx M1 DEC-$RANDOM 7000); LOC=$(browser_pay "$T" 4000000000000002)
case "$LOC" in "$RET?token_ws=$T") ok "rechazo tambien vuelve solo con token_ws";; *) bad "retorno de rechazo inesperado: $LOC";; esac
chk "commit de rechazo -> 200" "$(M1 PUT "/$T")" 200
chk "status FAILED, response_code negativo" "$(j status < $W/body)/$(j response_code < $W/body | awk '{print ($0<0)}')" FAILED/1
chk "sin authorization_code" "$(j authorization_code < $W/body)" ""
chk "anular un FAILED -> 422" "$(M1 POST "/$T/refunds" '{"amount":1}')" 422

echo "== Abandono (TBK_TOKEN) y timeout"
T=$(newtx M1 ABA-$RANDOM 3000); SID=$(sidof $T); JAR=$W/jar.aba
LOC=$(curl -s -D- -o /dev/null -c $JAR -X POST "$B/transbank/webpayserver/initTransaction" -d "token_ws=$T" | awk 'tolower($1)=="location:"{print $2}' | tr -d '\r')
HTML=$(curl -s -b $JAR -c $JAR "$LOC"); CSRF=$(echo "$HTML" | sed -n 's/.*name="_csrf" value="\([^"]*\)".*/\1/p' | head -1); P=${LOC#http://localhost:$PORT}
LOC2=$(curl -s -D- -o /dev/null -b $JAR -X POST "$B${P%%\?*}/cancel?${P#*\?}" --data-urlencode "_csrf=$CSRF" | awk 'tolower($1)=="location:"{print $2}' | tr -d '\r')
echo "     retorno: ${LOC2//$T/<token>}"
case "$LOC2" in *TBK_TOKEN=$T*TBK_ID_SESION=*TBK_ORDEN_COMPRA=ABA-*) ok "abandono: TBK_TOKEN + TBK_ID_SESION + TBK_ORDEN_COMPRA";; *) bad "abandono inesperado";; esac
case "$LOC2" in *token_ws=*) bad "abandono no debe traer token_ws";; *) ok "abandono sin token_ws";; esac
chk "commit de un pago abandonado -> 422 (aborted)" "$(M1 PUT "/$T")" 422
chk "mensaje aborted" "$(j error_message < $W/body)" "Transaction has an invalid finished state: aborted"
chk "status sigue INITIALIZED" "$(M1 GET "/$T" >/dev/null; j status < $W/body)" INITIALIZED
T=$(newtx M1 TMO-$RANDOM 3000); SID=$(sidof $T); JAR=$W/jar.tmo
LOC=$(curl -s -D- -o /dev/null -c $JAR -X POST "$B/transbank/webpayserver/initTransaction" -d "token_ws=$T" | awk 'tolower($1)=="location:"{print $2}' | tr -d '\r')
sql "update payment_sessions set expires_at = now() - interval '1 second' where id='$SID'" >/dev/null
LOC3=$(curl -s -D- -o /dev/null -b $JAR "$LOC" | awk 'tolower($1)=="location:"{print $2}' | tr -d '\r')
echo "     retorno: ${LOC3//$T/<token>}"
case "$LOC3" in *TBK_ID_SESION=*TBK_ORDEN_COMPRA=TMO-*) ok "timeout: TBK_ID_SESION + TBK_ORDEN_COMPRA";; *) bad "timeout inesperado";; esac
case "$LOC3" in *"$T"*) bad "timeout no debe traer token";; *) ok "timeout sin token";; esac
T=$(newtx M1 OLD-$RANDOM 3000)
sql "update provider_refs set data=(jsonb_set(data::jsonb,'{created_ms}','1000'::jsonb))::text where ref='$T'" >/dev/null
chk "token de mas de 5 min no abre el formulario -> 400" "$(curl -s -o /dev/null -w %{http_code} -X POST $B/transbank/webpayserver/initTransaction -d "token_ws=$T")" 400

echo "== Autorizacion sin commit (ventana vencida => reversa automatica)"
T=$(newtx M1 NOC-$RANDOM 4000); browser_pay "$T" 4242424242424242 >/dev/null; SID=$(sidof $T)
sql "update payment_sessions set updated_at = now() - interval '10 minutes' where id='$SID'" >/dev/null
chk "commit fuera de ventana -> 422 aborted" "$(M1 PUT "/$T")" 422
chk "mensaje aborted" "$(j error_message < $W/body)" "Transaction has an invalid finished state: aborted"
chk "status REVERSED" "$(M1 GET "/$T" >/dev/null; j status < $W/body)" REVERSED
chk "sesion REFUNDED y fondos devueltos en libro" "$(sql "select status from payment_sessions where id='$SID'")/$(sql "select count(*) from ledger_entries where session_id='$SID'")" REFUNDED/4

echo "== Captura diferida (comercio 2)"
T=$(newtx M2 CAP-$RANDOM 8000); browser_pay "$T" 4242424242424242 >/dev/null; M2 PUT "/$T" >/dev/null; AC=$(j authorization_code < $W/body)
chk "commit en comercio diferido -> AUTHORIZED" "$(M2 GET "/$T" >/dev/null; j status < $W/body)" AUTHORIZED
chk "capture con codigo falso -> 422" "$(M2 PUT "/$T/capture" "{\"buy_order\":\"$(j buy_order < $W/body)\",\"authorization_code\":\"000000x\",\"capture_amount\":8000}")" 422
BO=$(M2 GET "/$T" >/dev/null; j buy_order < $W/body)
chk "capture de mas del autorizado -> 422" "$(M2 PUT "/$T/capture" "{\"buy_order\":\"$BO\",\"authorization_code\":\"$AC\",\"capture_amount\":8001}")" 422
chk "capture -> 200" "$(M2 PUT "/$T/capture" "{\"buy_order\":\"$BO\",\"authorization_code\":\"$AC\",\"capture_amount\":8000}")" 200
chk "respuesta de captura" "$(j captured_amount < $W/body)/$(j response_code < $W/body)/$(j token < $W/body | awk '{print length($0)}')" 8000/0/64
chk "status CAPTURED" "$(M2 GET "/$T" >/dev/null; j status < $W/body)" CAPTURED
chk "segunda captura -> 422" "$(M2 PUT "/$T/capture" "{\"buy_order\":\"$BO\",\"authorization_code\":\"$AC\",\"capture_amount\":1}")" 422
T1=$(newtx M1 CAP1-$RANDOM 100)
chk "capture en comercio sin captura diferida -> 422" "$(M1 PUT "/$T1/capture" "{\"buy_order\":\"x\",\"authorization_code\":\"1\",\"capture_amount\":1}")" 422
chk "comercio 1 captura token del 2 -> 404" "$(M1 PUT "/$T/capture" "{\"buy_order\":\"$BO\",\"authorization_code\":\"$AC\",\"capture_amount\":1}")" 404

echo "== Sin webhook (buildNotification = null)"
sleep 6
chk "eventos de transbank: ninguno entregado ni pendiente" "$(sql "select count(*) from webhook_events where profile='transbank' and status<>'SKIPPED'")" 0
chk "eventos encolados quedaron SKIPPED" "$(sql "select (count(*)>0)::int from webhook_events where profile='transbank' and status='SKIPPED'")" 1

echo "== Limite de peticiones y secretos en logs"
LAST=0; for i in $(seq 1 30); do LAST=$(req $TRANSBANK_1_COMMERCE_CODE lab_tbk_intento$i GET "/$FAKE"); done
chk "tras muchos fallos de autenticacion -> 429" "$LAST" 429
LOGS="$(docker logs $CORE 2>&1)"
echo "$LOGS" | has "$TRANSBANK_1_SECRET" && bad "secreto del comercio 1 en logs" || ok "secreto del comercio 1 no aparece en logs"
echo "$LOGS" | has "$TRANSBANK_2_SECRET" && bad "secreto del comercio 2 en logs" || ok "secreto del comercio 2 no aparece en logs"
# El token va en la RUTA (/transactions/{token}) [DOC]; el filtro compartido LabRequestFilter registra la ruta en "http_request"
# (y nginx en edge-access.json). Eso es un cambio compartido pendiente (ver informe); aqui se exige que los eventos del perfil NO lleven tokens.
echo "$LOGS" | awk '!index($0,"\"event\":\"http_request\"")' | has "$TOK" && bad "token de transaccion en eventos del perfil" || ok "eventos del perfil no registran tokens"
echo "$LOGS" | has "$TOK" && echo "  WARN  el token aparece en el log http_request del filtro compartido (ruta con token): requiere cambio en LabRequestFilter/nginx"
echo "$LOGS" | has 4242424242424242 && bad "PAN en logs" || ok "PAN no aparece en logs"
echo "$LOGS" | has '"event":"auth_failed"' && ok "evento auth_failed registrado" || bad "falta auth_failed"
echo "$LOGS" | has '"scope":"other_merchant"' && ok "evento session_not_found scope other_merchant" || bad "falta other_merchant"
echo "$LOGS" | has '"event":"rate_limited"' && ok "evento rate_limited registrado" || bad "falta rate_limited"

echo; echo "Resultado: $pass OK, $fail fallos"; [ $fail -eq 0 ]

#!/usr/bin/env bash
# Prueba de humo del perfil wompi contra un stack vivo (dev-stack.sh up wompi 18104 <core>). Solo laboratorio.
# Uso: scripts/profile-smoke/wompi.sh   (variables: NAME=wompi PORT=18104 DEV_STACKS_DIR=/tmp/paylab-dev)
# Nota: los fallos de autenticacion se limitan a 10/min por IP; no repetir la prueba en menos de un minuto.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
NAME=${NAME:-wompi}; PORT=${PORT:-18104}; D="${DEV_STACKS_DIR:-/tmp/paylab-dev}/$NAME"
set -a; . "$D/.env"; set +a
B=http://127.0.0.1:$PORT; API=$B/wompi/v1; NET=paylab-${NAME}_app; REC=wompi-recv-$NAME; DB=paylab-${NAME}-db-1
pass=0; fail=0
ok()  { echo "  PASS  $1"; pass=$((pass+1)); }
bad() { echo "  FAIL  $1"; fail=$((fail+1)); }
chk() { [ "$2" = "$3" ] && ok "$1" || bad "$1 (esperado '$3', obtenido '$2')"; }
J() { python3 -I -c "
import sys,json
d=json.load(sys.stdin)
for k in sys.argv[1].split('.'):
    d=d.get(k) if isinstance(d,dict) else None
print('' if d is None else d)" "$1"; }
code() { curl -s -o /dev/null -w %{http_code} "$@"; }
sha() { printf %s "$1" | sha256sum | awk '{print $1}'; }
sig() { sha "$1$2COP${4:-}$3"; }   # reference amount secret [expiration]; independiente del Java
INFO() { curl -s $API/merchants/info -H "x-merchant-public-key: $1"; }
FUT=$(date -u -d '+1 day' +%Y-%m-%dT%H:%M:%S.000Z)

# ---- receptor independiente (Python) y URL de eventos registrada
docker rm -f $REC >/dev/null 2>&1
docker run -d --name $REC --network $NET --network-alias wompi-recv -e EVENTS_SECRETS="$WOMPI_1_EVENTS_SECRET,$WOMPI_2_EVENTS_SECRET" \
  -v "$HERE/wompi-receiver.py:/r.py:ro" python:3.13-alpine python -I /r.py >/dev/null
if [ "$WOMPI_WEBHOOK_URL" != "http://wompi-recv:9300/events" ]; then
  sed -i 's#^WOMPI_WEBHOOK_URL=.*#WOMPI_WEBHOOK_URL=http://wompi-recv:9300/events#' "$D/.env"
  (cd "$D" && docker compose -f docker-compose.yml -f override.yml up -d --force-recreate core >/dev/null 2>&1)
fi
for i in $(seq 1 60); do [ "$(code $B/healthz)" = 200 ] && curl -s -o /dev/null -w %{http_code} $API/merchants/info | grep -q 404 && break; sleep 2; done
set -a; . "$D/.env"; set +a
RL() { docker exec $REC wget -qO- http://127.0.0.1:9300/_log; }
RC() { docker exec $REC wget -qO- --post-data "$1" --header 'Content-Type: application/json' http://127.0.0.1:9300/_control >/dev/null; }
mk() { # reference amount [merchant n] [pm json] -> cuerpo de respuesta
  local n=${3:-1} pk sk is ref=$1 amt=$2
  eval "pk=\$WOMPI_${n}_PUBLIC_KEY sk=\$WOMPI_${n}_PRIVATE_KEY is=\$WOMPI_${n}_INTEGRITY_SECRET"
  local info a p; info=$(INFO $pk); a=$(echo "$info" | J data.presigned_acceptance.acceptance_token); p=$(echo "$info" | J data.presigned_personal_data_auth.acceptance_token)
  curl -s -X POST $API/transactions -H "Authorization: Bearer $sk" -H 'Content-Type: application/json' -d "{\"acceptance_token\":\"$a\",\"accept_personal_auth\":\"$p\",\"amount_in_cents\":$amt,\"currency\":\"COP\",\"customer_email\":\"lab@example.com\",\"reference\":\"$ref\",\"signature\":\"$(sig $ref $amt $is)\",\"redirect_url\":\"http://merchantsim:9200/return/1\",\"payment_method\":${4:-{\"type\":\"CARD\"\}}}"
}
get() { curl -s $API/transactions/$1 -H "Authorization: Bearer ${2:-$WOMPI_1_PRIVATE_KEY}"; }
pay() { # checkout_url pan -> Location final
  local u=$1 pan=$2 jar; jar=$(mktemp); local path=${u#http://localhost:$PORT}
  local html; html=$(curl -s -c $jar -b $jar "$B$path"); local cs; cs=$(echo "$html" | sed -n 's/.*name="_csrf" value="\([^"]*\)".*/\1/p' | head -1)
  curl -s -o /dev/null -D- -c $jar -b $jar -X POST "$B${path%%\?*}/pay?t=${path#*t=}" --data-urlencode "_csrf=$cs" -d "pan=$pan&exp=12/30&cvv=123&name=Lab+Tester" | tr -d '\r' | awk 'tolower($1)=="location:"{print $2}'
  rm -f $jar
}

echo "== Aceptacion y autenticacion"
chk "merchants/info sin llave -> 404" "$(code $API/merchants/info)" 404
chk "llave publica inexistente -> 404" "$(code $API/merchants/info -H 'x-merchant-public-key: pub_lab_00000000000000000000000000000000')" 404
chk "endpoint retirado /merchants/<llave> -> 404" "$(code $API/merchants/$WOMPI_1_PUBLIC_KEY)" 404
R=$(INFO $WOMPI_1_PUBLIC_KEY)
A=$(echo "$R" | J data.presigned_acceptance.acceptance_token); P=$(echo "$R" | J data.presigned_personal_data_auth.acceptance_token)
[ "${A:0:20}" = "eyJhbGciOiJIUzI1NiJ9" ] && ok "acceptance_token es JWT HS256" || bad "acceptance_token: $R"
[ -n "$P" ] && [ "$A" != "$P" ] && ok "personal_data_auth distinto" || bad "personal_data_auth"
chk "POST /transactions sin auth -> 401" "$(code -X POST $API/transactions -H 'Content-Type: application/json' -d '{}')" 401
chk "POST /transactions con llave publica -> 401" "$(code -X POST $API/transactions -H "Authorization: Bearer $WOMPI_1_PUBLIC_KEY" -H 'Content-Type: application/json' -d '{}')" 401
H1="Authorization: Bearer $WOMPI_1_PRIVATE_KEY"
BASE="\"amount_in_cents\":1000000,\"currency\":\"COP\",\"customer_email\":\"lab@example.com\",\"payment_method\":{\"type\":\"CARD\"}"
chk "sin tokens de aceptacion -> 422" "$(code -X POST $API/transactions -H "$H1" -H 'Content-Type: application/json' -d "{$BASE,\"reference\":\"SM-X1\",\"signature\":\"$(sig SM-X1 1000000 $WOMPI_1_INTEGRITY_SECRET)\"}")" 422
chk "acceptance_token falso -> 400" "$(code -X POST $API/transactions -H "$H1" -H 'Content-Type: application/json' -d "{$BASE,\"acceptance_token\":\"x.y.z\",\"accept_personal_auth\":\"$P\",\"reference\":\"SM-X2\",\"signature\":\"$(sig SM-X2 1000000 $WOMPI_1_INTEGRITY_SECRET)\"}")" 400
chk "tokens de aceptacion intercambiados (tipo) -> 400" "$(code -X POST $API/transactions -H "$H1" -H 'Content-Type: application/json' -d "{$BASE,\"acceptance_token\":\"$P\",\"accept_personal_auth\":\"$A\",\"reference\":\"SM-X3\",\"signature\":\"$(sig SM-X3 1000000 $WOMPI_1_INTEGRITY_SECRET)\"}")" 400
R2=$(INFO $WOMPI_2_PUBLIC_KEY); A2=$(echo "$R2" | J data.presigned_acceptance.acceptance_token); P2=$(echo "$R2" | J data.presigned_personal_data_auth.acceptance_token)
chk "tokens de aceptacion de otro comercio -> 400" "$(code -X POST $API/transactions -H "$H1" -H 'Content-Type: application/json' -d "{$BASE,\"acceptance_token\":\"$A2\",\"accept_personal_auth\":\"$P2\",\"reference\":\"SM-X4\",\"signature\":\"$(sig SM-X4 1000000 $WOMPI_1_INTEGRITY_SECRET)\"}")" 400
chk "firma de integridad falsa -> 422" "$(code -X POST $API/transactions -H "$H1" -H 'Content-Type: application/json' -d "{$BASE,\"acceptance_token\":\"$A\",\"accept_personal_auth\":\"$P\",\"reference\":\"SM-X5\",\"signature\":\"$(printf 'a%.0s' {1..64})\"}")" 422
chk "monto alterado con la firma del monto original -> 422" "$(code -X POST $API/transactions -H "$H1" -H 'Content-Type: application/json' -d "{\"amount_in_cents\":1,\"currency\":\"COP\",\"customer_email\":\"lab@example.com\",\"payment_method\":{\"type\":\"CARD\"},\"acceptance_token\":\"$A\",\"accept_personal_auth\":\"$P\",\"reference\":\"SM-X6\",\"signature\":\"$(sig SM-X6 1000000 $WOMPI_1_INTEGRITY_SECRET)\"}")" 422

echo "== Transaccion con tarjeta en pagina alojada"
REF="SM-$RANDOM$RANDOM"
T=$(mk $REF 1000000); TX=$(echo "$T" | J data.id); CU=$(echo "$T" | J data.payment_method.extra.async_payment_url)
chk "crea transaccion -> PENDING" "$(echo "$T" | J data.status)" PENDING
echo "$TX" | grep -qE '^[0-9]{5}-[0-9]{10}-[0-9]{5}$' && ok "id opaco ($TX)" || bad "id de transaccion: $T"
chk "referencia duplicada -> 422" "$(mk $REF 1000000 | J error.type)" INPUT_VALIDATION_ERROR
chk "referencia duplicada con otro monto -> 422" "$(code -X POST $API/transactions -H "$H1" -H 'Content-Type: application/json' -d "{\"amount_in_cents\":2000000,\"currency\":\"COP\",\"customer_email\":\"lab@example.com\",\"payment_method\":{\"type\":\"CARD\"},\"acceptance_token\":\"$A\",\"accept_personal_auth\":\"$P\",\"reference\":\"$REF\",\"signature\":\"$(sig $REF 2000000 $WOMPI_1_INTEGRITY_SECRET)\"}")" 422
chk "misma referencia en OTRO comercio -> permitida (unica por comercio)" "$(mk $REF 1000000 2 | J data.status)" PENDING
chk "consulta con llave privada -> 200 PENDING" "$(get $TX | J data.status)" PENDING
N1=$(curl -s -o /dev/null -w %{http_code} $API/transactions/$TX -H "Authorization: Bearer $WOMPI_2_PRIVATE_KEY")
B_OTHER=$(get $TX $WOMPI_2_PRIVATE_KEY); B_NONE=$(get 00000-0000000000-00000 $WOMPI_2_PRIVATE_KEY)
chk "comercio 2 consulta tx de comercio 1 -> 404" "$N1" 404
chk "misma forma de error que una transaccion inexistente" "$B_OTHER" "$B_NONE"
chk "consulta con llave publica -> 404 (doc oficial)" "$(code $API/transactions/$TX -H "Authorization: Bearer $WOMPI_1_PUBLIC_KEY")" 404
chk "consulta sin autenticacion -> 404 (doc oficial)" "$(code $API/transactions/$TX)" 404
chk "return/redirect_url a host no registrado -> 422" "$(code -X POST $API/transactions -H "$H1" -H 'Content-Type: application/json' -d "{$BASE,\"redirect_url\":\"http://evil.example/x\",\"acceptance_token\":\"$A\",\"accept_personal_auth\":\"$P\",\"reference\":\"SM-OR1\",\"signature\":\"$(sig SM-OR1 1000000 $WOMPI_1_INTEGRITY_SECRET)\"}")" 422
LOC=$(pay "$CU" 4242424242424242)
echo "$LOC" | grep -q "^http://merchantsim:9200/return/1?id=$TX\$" && ok "redirige a redirect_url con ?id=<tx>" || bad "redireccion: $LOC"
chk "estado final por API -> APPROVED" "$(get $TX | J data.status)" APPROVED
chk "payment_method.extra.last_four" "$(get $TX | J data.payment_method.extra.last_four)" 4242
sleep 6
L=$(RL)
chk "evento recibido y verificado (Python): valido" "$(echo "$L" | python3 -I -c "import sys,json; print(sum(1 for r in json.load(sys.stdin) if r.get('tx_id')=='$TX' and r['status']=='APPROVED' and r['valid'] and r['code']==200))")" 1
chk "timestamp en la raiz del evento, no en signature" "$(echo "$L" | python3 -I -c "import sys,json; r=[r for r in json.load(sys.stdin) if r.get('tx_id')=='$TX'][0]; print(r['timestamp_root'], r['timestamp_in_signature'])")" "True False"
RAW=$(echo "$L" | python3 -I -c "import sys,json; print([r for r in json.load(sys.stdin) if r.get('tx_id')=='$TX'][0]['raw'])")
chk "evento: nombre transaction.updated" "$(echo "$RAW" | J event)" transaction.updated
echo "== Eventos: falsificacion y replay"
FORGED=$(echo "$RAW" | sed 's/"amount_in_cents":1000000/"amount_in_cents":1/')
CS=$(echo "$RAW" | J signature.checksum)
chk "evento con monto alterado -> receptor 401" "$(docker run --rm --network $NET curlimages/curl -s -o /dev/null -w %{http_code} -X POST http://wompi-recv:9300/events -H "X-Event-Checksum: $CS" -d "$FORGED")" 401
chk "evento sin cabecera de checksum -> 401" "$(docker run --rm --network $NET curlimages/curl -s -o /dev/null -w %{http_code} -X POST http://wompi-recv:9300/events -d "$RAW")" 401
docker run --rm --network $NET curlimages/curl -s -o /dev/null -X POST http://wompi-recv:9300/events -H "X-Event-Checksum: $CS" -d "$RAW"
chk "replay del mismo evento detectado (dedupe tx+estado+timestamp)" "$(RL | python3 -I -c "import sys,json; print(sum(1 for r in json.load(sys.stdin) if r.get('replay')))")" 1

echo "== Reintentos (3 en 24 h: 30 min, 3 h, 24 h)"
RC '{"fail_next":1}'
R3="SM-RT$RANDOM$RANDOM"; T3=$(mk $R3 500000); TX3=$(echo "$T3" | J data.id)
pay "$(echo "$T3" | J data.payment_method.extra.async_payment_url)" 4000000000000002 >/dev/null
sleep 6
chk "tarjeta rechazada -> DECLINED" "$(get $TX3 | J data.status)" DECLINED
Q=$(docker exec $DB psql -U "$POSTGRES_USER" -d paylab -tAc "select status||'|'||attempts||'|'||last_http||'|'||(extract(epoch from next_attempt_at-now())::int between 1700 and 1801) from webhook_events where profile='wompi' and session_id=(select session_id from provider_refs where ref='$TX3')")
chk "primer intento 500 -> PENDING, intento 1, reintento en ~30 min" "$Q" "PENDING|1|500|true"

echo "== Web checkout (GET /wompi/p/)"
WR="SM-WC$RANDOM$RANDOM"; WS=$(sig $WR 2490000 $WOMPI_1_INTEGRITY_SECRET)
Q="public-key=$WOMPI_1_PUBLIC_KEY&currency=COP&amount-in-cents=2490000&reference=$WR&signature:integrity=$WS&redirect-url=http://merchantsim:9200/return/1"
chk "firma invalida -> 422" "$(code "$B/wompi/p/?public-key=$WOMPI_1_PUBLIC_KEY&currency=COP&amount-in-cents=1&reference=$WR&signature:integrity=$WS")" 422
chk "llave publica falsa -> 404" "$(code "$B/wompi/p/?public-key=pub_lab_00000000000000000000000000000000&currency=COP&amount-in-cents=2490000&reference=$WR&signature:integrity=$WS")" 404
chk "redirect-url a host ajeno -> 422" "$(code "$B/wompi/p/?public-key=$WOMPI_1_PUBLIC_KEY&currency=COP&amount-in-cents=2490000&reference=$WR&signature:integrity=$WS&redirect-url=http://evil.example/")" 422
WL=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' "$B/wompi/p/?$Q")
echo "$WL" | grep -q "^302 http://localhost:$PORT/checkout/ses_" && ok "web checkout -> 302 a la pagina alojada" || bad "web checkout: $WL"
WCU=${WL#302 }
chk "referencia reutilizada en web checkout -> 422" "$(code "$B/wompi/p/?$Q")" 422
LOC=$(pay "$WCU" 4242424242424242); WTX=${LOC##*id=}
echo "$LOC" | grep -q "^http://merchantsim:9200/return/1?id=" && ok "vuelve a redirect-url con ?id=" || bad "retorno web checkout: $LOC"
chk "transaccion de web checkout APPROVED por API" "$(get $WTX | J data.status)" APPROVED

echo "== Metodos simulados"
NQ=$(mk "SM-NQ$RANDOM" 300000 1 '{"type":"NEQUI","phone_number":"3991111111"}'); NQID=$(echo "$NQ" | J data.id)
chk "Nequi 3991111111 nace PENDING" "$(echo "$NQ" | J data.status)" PENDING
ND=$(mk "SM-ND$RANDOM" 300000 1 '{"type":"NEQUI","phone_number":"3992222222"}' | J data.id)
NE=$(mk "SM-NE$RANDOM" 300000 1 '{"type":"NEQUI","phone_number":"3003334444"}' | J data.id)
PS=$(mk "SM-PS$RANDOM" 300000 1 '{"type":"PSE","user_type":0,"user_legal_id_type":"CC","user_legal_id":"123456789","financial_institution_code":"1","payment_description":"pago lab"}' | J error.messages.customer_data)
chk "PSE sin customer_data -> 422" "$([ -n "$PS" ] && echo y)" y
sleep 4
chk "Nequi 3991111111 -> APPROVED" "$(get $NQID | J data.status)" APPROVED
chk "Nequi 3992222222 -> DECLINED" "$(get $ND | J data.status)" DECLINED
chk "Nequi otro -> ERROR" "$(get $NE | J data.status)" ERROR
chk "telefono Nequi enmascarado en la respuesta" "$(get $NQID | J data.payment_method.extra.phone_number)" "******1111"
chk "banco PSE listado" "$(curl -s $API/pse/financial_institutions -H "Authorization: Bearer $WOMPI_1_PUBLIC_KEY" | python3 -I -c 'import sys,json; print(len(json.load(sys.stdin)["data"]))')" 2

echo "== Higiene de logs"
LOGS="$(docker logs paylab-${NAME}-core-1 2>&1; cat "$D"/logs/*.json 2>/dev/null)"
for s in 4242424242424242 4000000000000002 "$WOMPI_1_PRIVATE_KEY" "$WOMPI_1_EVENTS_SECRET" "$WOMPI_1_INTEGRITY_SECRET" "$WOMPI_ACCEPTANCE_SECRET"; do
  grep -qF -- "$s" <<<"$LOGS" && bad "secreto/PAN aparece en logs" || ok "no aparece en logs: ${s:0:12}..."; done
grep -q wompi_transaction_created <<<"$LOGS" && ok "evento de log wompi_transaction_created" || bad "falta wompi_transaction_created"
grep -q '"scope":"other_merchant"' <<<"$LOGS" && ok "scope other_merchant registrado" || bad "falta other_merchant"

echo "== Limite de peticiones y fallos de autenticacion"
n429=0; for i in $(seq 1 14); do [ "$(code $API/merchants/info -H 'x-merchant-public-key: nope')" = 429 ] && n429=$((n429+1)); done
[ $n429 -ge 1 ] && ok "rate_limited tras fallos repetidos ($n429 x 429)" || bad "sin 429 tras fallos repetidos"
docker rm -f $REC >/dev/null 2>&1
echo; echo "Resultado: $pass OK, $fail fallos"; [ $fail -eq 0 ]

#!/usr/bin/env bash
# Prueba de humo del perfil payu contra un stack vivo (dev-stack.sh up payu 18106 <core>). Solo laboratorio.
# Uso: scripts/profile-smoke/payu.sh   (variables: NAME=payu PORT=18106 DEV_STACKS_DIR=/tmp/paylab-dev)
# Notas: los fallos de autenticacion se limitan (10/min por IP). La prueba de reintentos espera ~70 s (primer reintento a +60 s).
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
NAME=${NAME:-payu}; PORT=${PORT:-18106}; D="${DEV_STACKS_DIR:-/tmp/paylab-dev}/$NAME"
set -a; . "$D/.env"; set +a
B=http://127.0.0.1:$PORT; WC=$B/payu/ppp-web-gateway-payu/; PAY=$B/payu/payments-api/4.0/service.cgi; REP=$B/payu/reports-api/4.0/service.cgi
NET=paylab-${NAME}_app; REC=payu-recv-$NAME
pass=0; fail=0
ok()  { echo "  PASS  $1"; pass=$((pass+1)); }
bad() { echo "  FAIL  $1"; fail=$((fail+1)); }
chk() { [ "$2" = "$3" ] && ok "$1" || bad "$1 (esperado '$3', obtenido '$2')"; }
J() { python3 -I -c "
import sys,json
try: d=json.load(sys.stdin)
except Exception: d=None
for k in sys.argv[1].split('.'):
    d=(d.get(k) if isinstance(d,dict) else (d[int(k)] if isinstance(d,list) and k.isdigit() and int(k)<len(d) else None))
print('' if d is None else json.dumps(d) if isinstance(d,(dict,list)) else d)" "$1"; }
code() { curl -s -o /dev/null -w %{http_code} "$@"; }
md5() { printf %s "$1" | md5sum | awk '{print $1}'; }
sha1() { printf %s "$1" | sha1sum | awk '{print $1}'; }
sha256() { printf %s "$1" | sha256sum | awk '{print $1}'; }
hmac() { printf %s "$2" | openssl dgst -sha256 -hmac "$1" | awk '{print $NF}'; }
RAND() { echo "$RANDOM$RANDOM"; }

# ---- receptor independiente (Python)
docker rm -f $REC >/dev/null 2>&1
docker run -d --name $REC --network $NET --network-alias payu-recv -e PAYU_KEYS="$PAYU_1_MERCHANT_ID=$PAYU_1_API_KEY,$PAYU_2_MERCHANT_ID=$PAYU_2_API_KEY" \
  -v "$HERE/payu-receiver.py:/r.py:ro" python:3.13-alpine python -I /r.py >/dev/null
for i in $(seq 1 60); do [ "$(code $B/healthz)" = 200 ] && [ "$(code -X POST -H 'Content-Type: application/json' -d '{}' $PAY)" = 200 ] && break; sleep 2; done
RL() { docker exec $REC wget -qO- http://127.0.0.1:9300/_log; }
RC() { docker exec $REC wget -qO- --post-data "$1" --header 'Content-Type: application/json' http://127.0.0.1:9300/_control >/dev/null; }
# confirmaciones validas recibidas para una referencia: "n_total n_validas estados intentos"
CONF() { RL | python3 -I -c "
import sys,json
l=[e for e in json.load(sys.stdin) if e['fields'].get('reference_sale')==sys.argv[1]]
print(len(l), sum(1 for e in l if e['valid']), ','.join(e['fields'].get('state_pol','') for e in l), ','.join(e['fields'].get('attempts','') for e in l), ','.join(str(e.get('responded')) for e in l))" "$1"; }
CONFF() { RL | python3 -I -c "
import sys,json
l=[e['fields'] for e in json.load(sys.stdin) if e['fields'].get('reference_sale')==sys.argv[1] and e['valid']]
print(l[-1].get(sys.argv[2],'') if l else '')" "$1" "$2"; }
waitconf() { for i in $(seq 1 ${2:-40}); do [ "$(CONF "$1" | awk '{print $2}')" -ge 1 ] && return 0; sleep 2; done; return 1; }

# ---- helpers de WebCheckout: formulario firmado (calculado aqui, independiente del Java)
form() { # n ref amount currency [extra curl args...]; algoritmo MD5 salvo ALGO=...
  local n=$1 ref=$2 amt=$3 cur=${4:-COP}; shift 4
  local mid acc key; eval "mid=\$PAYU_${n}_MERCHANT_ID acc=\$PAYU_${n}_ACCOUNT_ID key=\$PAYU_${n}_API_KEY"
  local msg="$key~$mid~$ref~$amt~$cur" sg
  case "${ALGO:-MD5}" in MD5) sg=$(md5 "$msg");; SHA) sg=$(sha1 "$msg");; SHA256) sg=$(sha256 "$msg");; HMAC-SHA256) sg=$(hmac "$key" "$msg");; esac
  curl -s -o /dev/null -D- -X POST $WC --data-urlencode "merchantId=$mid" --data-urlencode "accountId=$acc" --data-urlencode "referenceCode=$ref" \
    --data-urlencode "description=Pago de prueba" --data-urlencode "amount=$amt" --data-urlencode "currency=$cur" --data-urlencode "signature=${SIG:-$sg}" \
    --data-urlencode "algorithmSignature=${ALGO:-MD5}" --data-urlencode "test=1" --data-urlencode "buyerEmail=lab@example.com" \
    --data-urlencode "responseUrl=http://merchantsim:9200/return/1" --data-urlencode "confirmationUrl=http://payu-recv:9300/confirmation/$n" "$@" | tr -d '\r'
}
status() { awk 'NR==1{print $2}'; }
loc() { awk 'tolower($1)=="location:"{print $2}'; }
hosted() { # checkout_url pan cvv name -> Location final (hacia responseUrl)
  local u=$1 jar; jar=$(mktemp); local path=${u#http://localhost:$PORT}
  local html; html=$(curl -s -c $jar -b $jar "$B$path"); local cs; cs=$(echo "$html" | sed -n 's/.*name="_csrf" value="\([^"]*\)".*/\1/p' | head -1)
  curl -s -o /dev/null -D- -c $jar -b $jar -X POST "$B${path%%\?*}/pay?t=${path#*t=}" --data-urlencode "_csrf=$cs" -d "pan=$2&exp=12/30&cvv=${3:-777}&name=${4:-APPROVED}" | tr -d '\r' | loc
  rm -f $jar
}
# valida la pagina de respuesta con una implementacion INDEPENDIENTE (half-even a 1 decimal): imprime "OK <estado> <ref>"
respchk() { python3 -I -c "
import sys,hashlib,hmac
from urllib.parse import urlparse,parse_qs
from decimal import Decimal,ROUND_HALF_EVEN
q={k:v[0] for k,v in parse_qs(urlparse(sys.argv[1]).query,keep_blank_values=True).items()}
nv=str(Decimal(q['TX_VALUE']).quantize(Decimal('0.1'),rounding=ROUND_HALF_EVEN))
m='~'.join([sys.argv[2],q['merchantId'],q['referenceCode'],nv,q['currency'],q['transactionState']])
g=q['signature']; algo=sys.argv[3]
c={'MD5':hashlib.md5(m.encode()).hexdigest(),'SHA':hashlib.sha1(m.encode()).hexdigest(),'SHA256':hashlib.sha256(m.encode()).hexdigest(),'HMAC-SHA256':hmac.new(sys.argv[2].encode(),m.encode(),hashlib.sha256).hexdigest()}[algo]
print('OK' if c==g else 'BAD', q['transactionState'], q['polTransactionState'], q['referenceCode'], q['TX_VALUE'])
" "$1" "$2" "${3:-MD5}"; }

K1=$PAYU_1_API_KEY; K2=$PAYU_2_API_KEY
echo "== WebCheckout: formulario firmado"
R=$(form 1 SM-$(RAND) 20000 COP); chk "formulario valido -> 303 a la pagina alojada del nucleo" "$(echo "$R" | status)" 303
echo "$R" | loc | grep -q "^http://localhost:$PORT/checkout/ses_" && ok "Location = checkout alojado" || bad "Location: $(echo "$R" | loc)"
chk "firma invalida -> 400 (pagina de error, sin redireccion)" "$(SIG=$(printf 'a%.0s' {1..32}) form 1 SM-$(RAND) 20000 COP | status)" 400
chk "firma vacia/ausente -> 400" "$(SIG=x form 1 SM-$(RAND) 20000 COP | status)" 400
chk "monto alterado (firma del monto original) -> 400" "$(curl -s -o /dev/null -w %{http_code} -X POST $WC -d "merchantId=$PAYU_1_MERCHANT_ID&accountId=$PAYU_1_ACCOUNT_ID&referenceCode=SM-T1&description=x&amount=1&currency=COP&signature=$(md5 "$K1~$PAYU_1_MERCHANT_ID~SM-T1~20000~COP")&responseUrl=http://merchantsim:9200/r")" 400
chk "firma del comercio 2 sobre comercio 1 -> 400" "$(SIG=$(md5 "$K2~$PAYU_1_MERCHANT_ID~SM-T2~20000~COP") form 1 SM-T2 20000 COP | status)" 400
chk "merchantId inexistente -> 400" "$(curl -s -o /dev/null -w %{http_code} -X POST $WC -d "merchantId=9999999&accountId=1&referenceCode=x&description=x&amount=1&currency=COP&signature=$(printf 'a%.0s' {1..32})")" 400
chk "parametro duplicado (HPP amount) -> 400" "$(curl -s -o /dev/null -w %{http_code} -X POST $WC -d "merchantId=$PAYU_1_MERCHANT_ID&accountId=$PAYU_1_ACCOUNT_ID&referenceCode=SM-T3&description=x&amount=20000&amount=1&currency=COP&signature=$(md5 "$K1~$PAYU_1_MERCHANT_ID~SM-T3~20000~COP")")" 400
chk "accountId ajeno -> 400" "$(curl -s -o /dev/null -w %{http_code} -X POST $WC -d "merchantId=$PAYU_1_MERCHANT_ID&accountId=999999&referenceCode=SM-T4&description=x&amount=20000&currency=COP&signature=$(md5 "$K1~$PAYU_1_MERCHANT_ID~SM-T4~20000~COP")")" 400
chk "responseUrl a host no registrado (open redirect) -> 400" "$(form 1 SM-$(RAND) 20000 COP --data-urlencode responseUrl=http://evil.example/steal | status)" 400
chk "confirmationUrl a host distinto del registrado -> 400" "$(form 1 SM-$(RAND) 20000 COP --data-urlencode confirmationUrl=http://evil.example/c | status)" 400
chk "GET al formulario -> 405" "$(code $WC)" 405
chk "monto con 3 decimales -> 400" "$(form 1 SM-$(RAND) 100.123 COP | status)" 400
for A in SHA SHA256 HMAC-SHA256; do chk "algorithmSignature=$A -> 303" "$(ALGO=$A form 1 SM-$(RAND) 15000 COP | status)" 303; done
# reanudacion: misma referencia abierta, mismo monto -> mismo checkout; otro monto -> 409
REFD=SM-D$(RAND); L1=$(form 1 $REFD 11000 COP | loc); L2=$(form 1 $REFD 11000 COP | loc)
[ -n "$L1" ] && [ "$L1" = "$L2" ] && ok "misma referencia abierta se reanuda (mismo checkout)" || bad "reanudar: $L1 vs $L2"
chk "misma referencia con otro monto -> 409" "$(form 1 $REFD 12000 COP | status)" 409

echo "== WebCheckout: pago, pagina de respuesta y confirmacion"
REF=SM-A$(RAND); CU=$(form 1 $REF 150.25 COP | loc)
RET=$(hosted "$CU" 4111111111111111 777 APPROVED)
echo "$RET" | grep -q '^http://merchantsim:9200/return/1?' && ok "retorna al responseUrl del comercio" || bad "retorno: $RET"
echo "pagina de respuesta (firma independiente, half-even 150.25->150.2): $(respchk "$RET" $K1 MD5)"
chk "firma de respuesta valida y transactionState=4" "$(respchk "$RET" $K1 MD5 | awk '{print $1,$2,$3,$4,$5}')" "OK 4 4 $REF 150.25"
waitconf $REF && ok "confirmacion recibida" || bad "sin confirmacion"
chk "confirmacion: 1 entrega valida, state_pol=4" "$(CONF $REF | awk '{print $1,$2,$3}')" "1 1 4"
chk "confirmacion: value=150.25 (sign sobre 150.25, no 150.2)" "$(CONFF $REF value)" 150.25
[ "$(CONFF $REF reference_pol)" != "" ] && ok "reference_pol presente" || bad "reference_pol"
# confirmacion falsificada contra el receptor (control del propio receptor)
chk "confirmacion con sign falso -> 401" "$(docker exec $REC wget -qO- --server-response --post-data "merchant_id=$PAYU_1_MERCHANT_ID&reference_sale=X&value=1.00&currency=COP&state_pol=4&sign=$(printf 'a%.0s' {1..32})" http://127.0.0.1:9300/confirmation/1 2>&1 | awk '/HTTP\//{print $2; exit}')" 401
# decline: la pagina alojada usa el adquirente (PAN 4000000000000002 -> 05)
REF2=SM-B$(RAND); CU2=$(form 1 $REF2 30000 COP | loc); RET2=$(hosted "$CU2" 4000000000000002 777 APPROVED)
chk "rechazo: transactionState=6 con firma valida" "$(respchk "$RET2" $K1 MD5 | awk '{print $1,$2,$3}')" "OK 6 6"
waitconf $REF2 && chk "confirmacion de rechazo state_pol=6" "$(CONFF $REF2 state_pol)" 6
RM=$(CONFF $REF2 response_message_pol); [ "$RM" = ANTIFRAUD_REJECTED ] && RM=ENTITY_DECLINED   # antifraude del nucleo si se repite la prueba
chk "rechazo: response_message_pol=ENTITY_DECLINED" "$RM" ENTITY_DECLINED
# referencia aprobada no se vuelve a aceptar
chk "referencia ya aprobada -> 409" "$(form 1 $REF 150.25 COP | status)" 409
# referencia rechazada si puede reintentarse (nueva orden, mismo reference_sale)
chk "referencia rechazada admite nuevo intento -> 303" "$(form 1 $REF2 30000 COP | status)" 303
# HMAC-SHA256: sign de confirmacion con la apiKey como secreto
REF3=SM-C$(RAND); CU3=$(ALGO=HMAC-SHA256 form 2 $REF3 20000 COP | loc); RET3=$(hosted "$CU3" 4111111111111111)
chk "HMAC-SHA256: respuesta con firma valida" "$(respchk "$RET3" $K2 HMAC-SHA256 | awk '{print $1,$2}')" "OK 4"
waitconf $REF3 && ok "HMAC-SHA256: confirmacion valida (value 20000.00 -> sign sobre 20000.0)" || bad "HMAC: sin confirmacion valida"

echo "== Reports API 4.0"
H='Content-Type: application/json'
rep() { curl -s -X POST $REP -H "$H" -d "$1"; }
cmd() { # n json_details command
  local n=$1 login key; eval "login=\$PAYU_${n}_API_LOGIN key=\$PAYU_${n}_API_KEY"
  rep "{\"test\":false,\"language\":\"en\",\"command\":\"$3\",\"merchant\":{\"apiLogin\":\"$login\",\"apiKey\":\"$key\"},\"details\":$2}"; }
chk "PING" "$(cmd 1 '{}' PING | J result.payload)" ping
OID=$(cmd 1 "{\"referenceCode\":\"$REF\"}" ORDER_DETAIL_BY_REFERENCE_CODE | J result.payload.0.id)
[ -n "$OID" ] && ok "ORDER_DETAIL_BY_REFERENCE_CODE devuelve la orden ($OID)" || bad "by reference"
O=$(cmd 1 "{\"orderId\":$OID}" ORDER_DETAIL)
chk "ORDER_DETAIL status=CAPTURED" "$(echo "$O" | J result.payload.status)" CAPTURED
chk "ORDER_DETAIL TX_VALUE=150.25" "$(echo "$O" | J result.payload.additionalValues.TX_VALUE.value)" 150.25
chk "ORDER_DETAIL referenceCode" "$(echo "$O" | J result.payload.referenceCode)" $REF
TID=$(echo "$O" | J result.payload.transactions.0.id)
chk "TRANSACTION_RESPONSE_DETAIL state=APPROVED" "$(cmd 1 "{\"transactionId\":\"$TID\"}" TRANSACTION_RESPONSE_DETAIL | J result.payload.state)" APPROVED
echo "$O" | grep -q 4111111111111111 && bad "PAN completo en ORDER_DETAIL" || ok "ORDER_DETAIL no expone el PAN"
# aislamiento: el comercio 2 consulta objetos del 1 -> igual que inexistente
X=$(cmd 2 "{\"orderId\":$OID}" ORDER_DETAIL); Y=$(cmd 2 "{\"orderId\":999999999}" ORDER_DETAIL)
chk "ORDER_DETAIL ajeno == inexistente (misma respuesta)" "$X" "$Y"
X=$(cmd 2 "{\"transactionId\":\"$TID\"}" TRANSACTION_RESPONSE_DETAIL); Y=$(cmd 2 "{\"transactionId\":\"00000000-0000-4000-8000-000000000000\"}" TRANSACTION_RESPONSE_DETAIL)
chk "TRANSACTION_RESPONSE_DETAIL ajeno == inexistente" "$X" "$Y"
X=$(cmd 2 "{\"referenceCode\":\"$REF\"}" ORDER_DETAIL_BY_REFERENCE_CODE); Y=$(cmd 2 '{"referenceCode":"NO-EXISTE-1"}' ORDER_DETAIL_BY_REFERENCE_CODE)
chk "BY_REFERENCE_CODE ajeno == inexistente" "$X" "$Y"
chk "credenciales invalidas -> code ERROR" "$(rep '{"command":"PING","merchant":{"apiLogin":"lab_login_000000","apiKey":"lab_key_000000000000"}}' | J code)" ERROR
chk "apiKey incorrecta con login valido -> mismo error" "$(rep "{\"command\":\"PING\",\"merchant\":{\"apiLogin\":\"$PAYU_1_API_LOGIN\",\"apiKey\":\"lab_key_000000000000\"}}" | J error)" "Invalid credentials"
chk "sin merchant -> code ERROR" "$(rep '{"command":"PING"}' | J code)" ERROR
chk "comando desconocido -> ERROR" "$(cmd 1 '{}' NOPE | J code)" ERROR
chk "JSON invalido -> 400 sin eco del cuerpo" "$(curl -s -o /tmp/payu-smoke-body -w %{http_code} -X POST $REP -H "$H" -d '{"command":')" 400
grep -q '"command"' /tmp/payu-smoke-body && bad "el error refleja el cuerpo" || ok "el error no refleja el cuerpo"; rm -f /tmp/payu-smoke-body
chk "sin Content-Type JSON -> 415" "$(code -X POST $REP -H 'Content-Type: text/plain' -d x)" 415

echo "== Payments API 4.0"
pay() { curl -s -X POST $PAY -H "$H" -d "$1"; }
paycmd() { local n=$1 login key; eval "login=\$PAYU_${n}_API_LOGIN key=\$PAYU_${n}_API_KEY"; pay "{\"language\":\"es\",\"command\":\"$2\",\"merchant\":{\"apiLogin\":\"$login\",\"apiKey\":\"$key\"},\"test\":true${3:+,$3}}"; }
chk "PING" "$(paycmd 1 PING | J code)" SUCCESS
chk "GET_PAYMENT_METHODS lista VISA" "$(paycmd 1 GET_PAYMENT_METHODS | J paymentMethods.0.description)" VISA
chk "GET_BANKS_LIST (PSE/CO)" "$(paycmd 1 GET_BANKS_LIST '"bankListInformation":{"paymentMethod":"PSE","paymentCountry":"CO"}' | J code)" SUCCESS
submit() { # n ref amount pan cvv name [method] [sig-override] [exp]
  local n=$1 ref=$2 amt=$3 mid acc key login; eval "mid=\$PAYU_${n}_MERCHANT_ID acc=\$PAYU_${n}_ACCOUNT_ID key=\$PAYU_${n}_API_KEY login=\$PAYU_${n}_API_LOGIN"
  local sg=${8:-$(md5 "$key~$mid~$ref~$amt~COP")}
  pay "{\"language\":\"es\",\"command\":\"SUBMIT_TRANSACTION\",\"merchant\":{\"apiLogin\":\"$login\",\"apiKey\":\"$key\"},\"transaction\":{\"order\":{\"accountId\":\"$acc\",\"referenceCode\":\"$ref\",\"description\":\"pago de prueba\",\"language\":\"es\",\"signature\":\"$sg\",\"notifyUrl\":\"http://payu-recv:9300/confirmation/$n\",\"additionalValues\":{\"TX_VALUE\":{\"value\":$amt,\"currency\":\"COP\"}},\"buyer\":{\"fullName\":\"Lab Buyer\",\"emailAddress\":\"lab@example.com\"}},\"payer\":{\"fullName\":\"Lab Buyer\"},\"creditCard\":{\"number\":\"$4\",\"securityCode\":\"$5\",\"expirationDate\":\"${9:-2030/05}\",\"name\":\"$6\"},\"extraParameters\":{\"INSTALLMENTS_NUMBER\":1},\"type\":\"AUTHORIZATION_AND_CAPTURE\",\"paymentMethod\":\"${7:-VISA}\",\"paymentCountry\":\"CO\",\"deviceSessionId\":\"vghs6tvkcle931686k1900o6e1\",\"ipAddress\":\"127.0.0.1\",\"cookie\":\"c\",\"userAgent\":\"smoke\"},\"test\":true}"
}
RA=SM-P$(RAND); A=$(submit 1 $RA 65000 4111111111111111 777 APPROVED)
chk "SUBMIT APPROVED/777 -> state APPROVED" "$(echo "$A" | J transactionResponse.state)" APPROVED
chk "SUBMIT APPROVED -> responseCode APPROVED y authorizationCode" "$(echo "$A" | J transactionResponse.responseCode)/$([ -n "$(echo "$A" | J transactionResponse.authorizationCode)" ] && echo auth)" APPROVED/auth
echo "$A" | grep -q 4111111111111111 && bad "la respuesta refleja el PAN" || ok "la respuesta no refleja el PAN"
waitconf $RA && chk "confirmacion de la transaccion por API (state_pol=4)" "$(CONFF $RA state_pol)" 4 || bad "sin confirmacion de API"
RR=SM-R$(RAND); Rj=$(submit 1 $RR 65000 4111111111111111 666 REJECTED)
chk "SUBMIT REJECTED/666 -> DECLINED" "$(echo "$Rj" | J transactionResponse.state)" DECLINED
chk "SUBMIT REJECTED -> PAYMENT_NETWORK_REJECTED" "$(echo "$Rj" | J transactionResponse.responseCode)" PAYMENT_NETWORK_REJECTED
waitconf $RR && chk "confirmacion del rechazo (state_pol=6)" "$(CONFF $RR state_pol)" 6
# si se repite la prueba <10 min el antifraude del nucleo (3 rechazos por tarjeta) responde ANTIFRAUD_REJECTED (tambien DECLINED)
QC=$(submit 1 SM-Q$(RAND) 65000 4000000000000002 777 APPROVED | J transactionResponse.responseCode); [ "$QC" = ANTIFRAUD_REJECTED ] && QC=ENTITY_DECLINED
chk "PAN con rechazo del adquirente (4000000000000002) -> ENTITY_DECLINED (o ANTIFRAUD si se repite)" "$QC" ENTITY_DECLINED
QF=$(submit 1 SM-S$(RAND) 65000 4000000000009995 777 APPROVED | J transactionResponse.responseCode); [ "$QF" = ANTIFRAUD_REJECTED ] && QF=INSUFFICIENT_FUNDS
chk "fondos insuficientes (4000000000009995) -> INSUFFICIENT_FUNDS (o ANTIFRAUD si se repite)" "$QF" INSUFFICIENT_FUNDS
chk "tarjeta vencida -> EXPIRED_CARD" "$(submit 1 SM-V$(RAND) 65000 4111111111111111 777 APPROVED VISA '' 2020/05 | J transactionResponse.responseCode)" EXPIRED_CARD
chk "PAN no Luhn -> INVALID_CARD" "$(submit 1 SM-W$(RAND) 65000 4111111111111112 777 APPROVED | J transactionResponse.responseCode)" INVALID_CARD
chk "3DS exigido (4000002500003155) -> declinada (3DS no emulado por API)" "$(submit 1 SM-X$(RAND) 65000 4000002500003155 777 APPROVED | J transactionResponse.state)" DECLINED
chk "firma de la orden invalida -> ERROR Invalid signature" "$(submit 1 SM-Y$(RAND) 65000 4111111111111111 777 APPROVED VISA $(printf 'a%.0s' {1..32}) | J error)" "Invalid signature"
chk "monto alterado con la firma original -> ERROR" "$(submit 1 SM-Z$(RAND) 65000 4111111111111111 777 APPROVED VISA $(md5 "$K1~$PAYU_1_MERCHANT_ID~SM-ZZ~100~COP") | J code)" ERROR
chk "referencia ya aprobada -> ERROR" "$(submit 1 $RA 65000 4111111111111111 777 APPROVED | J code)" ERROR
chk "marca no coincide con el PAN -> DECLINED INVALID_CARD" "$(submit 1 SM-M$(RAND) 65000 4111111111111111 777 APPROVED MASTERCARD | J transactionResponse.responseCode)" INVALID_CARD
chk "credenciales del comercio 2 con accountId del 1 -> ERROR" "$(pay "{\"command\":\"SUBMIT_TRANSACTION\",\"merchant\":{\"apiLogin\":\"$PAYU_2_API_LOGIN\",\"apiKey\":\"$K2\"},\"transaction\":{\"order\":{\"accountId\":\"$PAYU_1_ACCOUNT_ID\"}}}" | J code)" ERROR
# la orden creada por API es visible para su comercio y no para el otro
OID2=$(cmd 1 "{\"referenceCode\":\"$RA\"}" ORDER_DETAIL_BY_REFERENCE_CODE | J result.payload.0.id)
chk "Reports ve la orden creada por Payments API (CAPTURED)" "$(cmd 1 "{\"orderId\":$OID2}" ORDER_DETAIL | J result.payload.status)" CAPTURED
chk "Reports del comercio 2 no la ve" "$(cmd 2 "{\"orderId\":$OID2}" ORDER_DETAIL | J result.payload)" ""

echo "== Politica de reintentos de la confirmacion (decision de laboratorio: 1 + 5 reintentos; entregado = HTTP 200)"
RT=SM-T$(RAND); RC "{\"fail_ref\":\"$RT\",\"fail_n\":1}"; CUT=$(form 1 $RT 42000 COP | loc); hosted "$CUT" 4111111111111111 >/dev/null
for i in $(seq 1 60); do [ "$(CONF $RT | awk '{print $1}')" -ge 1 ] && break; sleep 1; done
chk "1er intento recibido y respondido 500 por el receptor" "$(CONF $RT | awk '{print $1,$5}')" "1 500"
echo "  (esperando el reintento a +60 s...)"
for i in $(seq 1 50); do [ "$(CONF $RT | awk '{print $1}')" -ge 2 ] && break; sleep 2; done
chk "reintento recibido (2 entregas, la 2a con attempts=2 y respuesta 200)" "$(CONF $RT | awk '{print $1,$4,$5}')" "2 1,2 500,200"
RL | python3 -I -c "
import sys,json
l=[e for e in json.load(sys.stdin) if e['fields'].get('reference_sale')==sys.argv[1]]
print('replay' if len(l)==2 and l[1].get('replay') else 'noreplay')" $RT | grep -q '^replay$' && ok "el receptor detecta la repeticion (mismo reference_sale/transaction_id) y la deduplica" || bad "replay"
sleep 3; chk "tras el 200 no hay mas entregas" "$(CONF $RT | awk '{print $1}')" 2

echo "== Logs"
LOGS=$(cd "$D" && docker compose -f docker-compose.yml -f override.yml logs --no-log-prefix core 2>&1)
for pan in 4111111111111111 4000000000000002 4000002500003155; do echo "$LOGS" | awk -v p=$pan 'index($0,p){f=1} END{exit !f}' && bad "PAN $pan en logs" || ok "PAN $pan no aparece en logs"; done
echo "$LOGS" | awk -v a=$K1 -v b=$K2 -v c=$PAYU_1_API_LOGIN 'index($0,a)||index($0,b)||index($0,c){f=1} END{exit !f}' && bad "apiKey/apiLogin en logs" || ok "apiKey y apiLogin no aparecen en logs"
echo "$LOGS" | awk 'index($0,"auth_failed"){f=1} END{exit !f}' && ok "auth_failed registrado" || bad "sin auth_failed"
echo "$LOGS" | awk 'index($0,"other_merchant"){f=1} END{exit !f}' && ok "acceso a objeto ajeno registrado (other_merchant)" || bad "sin other_merchant"
docker rm -f $REC >/dev/null 2>&1
echo; echo "Resultado: $pass OK, $fail fallos"; [ $fail -eq 0 ]

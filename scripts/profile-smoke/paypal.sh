#!/usr/bin/env bash
# Prueba de humo del perfil paypal contra un stack vivo (solo laboratorio).
#   scripts/profile-smoke/paypal.sh [base-url] [dir-del-stack]     (por defecto http://localhost:18107 y /tmp/paylab-dev/paypal)
# Arranca el receptor independiente (Python) en la red del stack, ejecuta el flujo completo y las pruebas adversarias.
# Tarda ~2 min: espera el primer reintento de webhook (60 s) y la captura PENDING simulada.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
B=${1:-http://localhost:18107}; D=${2:-/tmp/paylab-dev/paypal}
set -a; . "$D/.env"; set +a
NET=paylab-paypal_app; RC=paylab-paypal-receiver; CORE=paylab-paypal-core-1
pass=0; fail=0; CF=$(mktemp)
ok()  { echo "  PASS  $1"; pass=$((pass+1)); }
bad() { echo "  FAIL  $1"; fail=$((fail+1)); }
chk() { [ "$2" = "$3" ] && ok "$1" || bad "$1 (esperado '$3', obtenido '$2')"; }
pj()  { python3 -I -c "
import sys,json
try:
    d=json.load(sys.stdin); v=eval(sys.argv[1]); print('' if v is None else v)
except Exception: print('')" "$1"; }
rx()  { docker exec $RC python -I -c "import urllib.request,sys;print(urllib.request.urlopen('http://127.0.0.1:9300$1').read().decode())"; }
ctl() { docker exec $RC python -I -c "import urllib.request,sys;urllib.request.urlopen(urllib.request.Request('http://127.0.0.1:9300/control',data=sys.argv[1].encode(),method='POST'))" "$1"; }

tok() { curl -s -u "$1:$2" -d grant_type=client_credentials "$B/paypal/v1/oauth2/token" | pj "d['access_token']"; }
# api METODO RUTA TOKEN [cuerpo] [cabeceras extra...]  -> imprime cuerpo; codigo HTTP en $CODE
api() { local m=$1 p=$2 t=$3 body=${4:-}; shift 4 2>/dev/null || shift $#; local args=(-s -o /tmp/pp_body.$$ -w %{http_code} -X "$m" "$B$p" -H "Authorization: Bearer $t" -H 'Content-Type: application/json')
  for h in "$@"; do args+=(-H "$h"); done; [ -n "$body" ] && args+=(-d "$body"); CODE=$(curl "${args[@]}"); echo "$CODE" > "$CF"; cat /tmp/pp_body.$$; rm -f /tmp/pp_body.$$; }
code() { cat "$CF"; }
neworder() { # token intent valor [return_url] [con_payment_source]
  local ru=${4:-http://localhost:18999/return} ps=${5:-}
  local src=""; [ -n "$ps" ] && src="\"payment_source\":{\"paypal\":{\"experience_context\":{\"return_url\":\"$ru\",\"cancel_url\":\"http://localhost:18999/cancel\",\"user_action\":\"PAY_NOW\"}}},"
  local ac=""; [ -z "$ps" ] && ac=",\"application_context\":{\"return_url\":\"$ru\",\"cancel_url\":\"http://localhost:18999/cancel\"}"
  echo "{${src}\"intent\":\"$2\",\"purchase_units\":[{\"reference_id\":\"pedido-$RANDOM\",\"amount\":{\"currency_code\":\"USD\",\"value\":\"$3\"}}]$ac}"; }
# pay_hosted HREF [pan] -> imprime Location final (sin seguir); usa cookie jar propio
pay_hosted() { local href=$1 pan=${2:-4242424242424242} jar; jar=$(mktemp)
  local path=${href#*://*/}; path="/${path}"; local sid=${path#/checkout/}; sid=${sid%%\?*}; local t=${href#*t=}
  local html; html=$(curl -s -c "$jar" -b "$jar" "$B$path"); local csrf; csrf=$(echo "$html" | python3 -I -c "import sys,re;m=re.search(r'name=\"_csrf\"[^>]*value=\"([^\"]+)\"|value=\"([^\"]+)\"[^>]*name=\"_csrf\"',sys.stdin.read());print((m.group(1) or m.group(2)) if m else '')")
  curl -s -o /dev/null -D- -c "$jar" -b "$jar" -X POST "$B/checkout/$sid/pay?t=$t" --data-urlencode "pan=$pan" --data-urlencode "exp=12/30" --data-urlencode "cvv=123" --data-urlencode "name=Comprador Lab" --data-urlencode "_csrf=$csrf" | tr -d '\r' | awk 'tolower($1)=="location:"{print $2}'; rm -f "$jar"; }
cancel_hosted() { local href=$1 jar; jar=$(mktemp); local path=${href#*://*/}; path="/${path}"; local sid=${path#/checkout/}; sid=${sid%%\?*}; local t=${href#*t=}
  local csrf; csrf=$(curl -s -c "$jar" -b "$jar" "$B$path" | python3 -I -c "import sys,re;m=re.search(r'name=\"_csrf\"[^>]*value=\"([^\"]+)\"|value=\"([^\"]+)\"[^>]*name=\"_csrf\"',sys.stdin.read());print((m.group(1) or m.group(2)) if m else '')")
  curl -s -o /dev/null -D- -c "$jar" -b "$jar" -X POST "$B/checkout/$sid/cancel?t=$t" --data-urlencode "_csrf=$csrf" | tr -d '\r' | awk 'tolower($1)=="location:"{print $2}'; rm -f "$jar"; }
events() { rx /events | python3 -I -c "import sys,json;print('\n'.join('%s|%s|%s|%s|%s'%(e['status'],e['verified'],e['event_type'],e['event_id'],e['transmission_id']) for e in json.load(sys.stdin)))"; }
wait_event() { # tipo [segundos] -> espera un evento verificado 200 de ese tipo
  local n=${2:-40} i; for i in $(seq 1 $n); do events | awk -F'|' -v t="$1" '$1==200&&$2=="True"&&$3==t{f=1}END{exit !f}' && return 0; sleep 1; done; return 1; }

echo "== Receptor independiente (Python) en la red $NET"
docker rm -f $RC >/dev/null 2>&1
docker run -d --name $RC --network $NET --network-alias paypal-receiver --read-only --cap-drop ALL --memory 64m \
  -e WEBHOOK_ID_1="$PAYPAL_MERCHANT_1_WEBHOOK_ID" -e WEBHOOK_ID_2="$PAYPAL_MERCHANT_2_WEBHOOK_ID" -e ALLOWED_CERT_HOSTS=edge \
  -v "$HERE/paypal_receiver.py:/r.py:ro" python:3.13-alpine python -I /r.py >/dev/null || { echo "no se pudo arrancar el receptor"; exit 1; }
for i in $(seq 1 20); do rx /health >/dev/null 2>&1 && break; sleep 0.5; done
rx /health >/dev/null 2>&1 && ok "receptor arriba" || { bad "receptor no responde"; exit 1; }

echo "== OAuth2 client_credentials"
# El limitador de fallos de autenticacion es de 10/min por IP: esperar a que una ejecucion anterior no lo deje activo.
for i in $(seq 1 70); do [ "$(curl -s -o /dev/null -w %{http_code} -u x:y -d grant_type=client_credentials $B/paypal/v1/oauth2/token)" = 401 ] && break; sleep 1; done
C1=$PAYPAL_MERCHANT_1_CLIENT_ID; S1=$PAYPAL_MERCHANT_1_CLIENT_SECRET; C2=$PAYPAL_MERCHANT_2_CLIENT_ID; S2=$PAYPAL_MERCHANT_2_CLIENT_SECRET
R=$(curl -s -u "$C1:$S1" -d grant_type=client_credentials "$B/paypal/v1/oauth2/token"); T1=$(echo "$R" | pj "d['access_token']"); T2=$(tok "$C2" "$S2")
[ -n "$T1" ] && [ -n "$T2" ] && ok "token emitido a ambos comercios" || bad "token: $R"
chk "token_type Bearer" "$(echo "$R" | pj "d['token_type']")" Bearer
chk "expires_in corto (<= 900)" "$(echo "$R" | pj "d['expires_in']<=900")" True
chk "respuesta incluye scope, app_id y nonce" "$(echo "$R" | pj "all(k in d for k in ('scope','app_id','nonce'))")" True
chk "sin credenciales -> 401" "$(curl -s -o /dev/null -w %{http_code} -d grant_type=client_credentials $B/paypal/v1/oauth2/token)" 401
chk "secreto incorrecto -> 401" "$(curl -s -o /dev/null -w %{http_code} -u "$C1:lab_pp_secret_incorrecta" -d grant_type=client_credentials $B/paypal/v1/oauth2/token)" 401
chk "grant_type no soportado -> 400" "$(curl -s -o /dev/null -w %{http_code} -u "$C1:$S1" -d grant_type=password $B/paypal/v1/oauth2/token)" 400
chk "secreto del comercio 2 con id del 1 -> 401" "$(curl -s -o /dev/null -w %{http_code} -u "$C1:$S2" -d grant_type=client_credentials $B/paypal/v1/oauth2/token)" 401
chk "API sin Bearer -> 401" "$(curl -s -o /dev/null -w %{http_code} $B/paypal/v2/checkout/orders/ABCDEFGHJ1234567K)" 401
chk "Bearer inventado -> 401" "$(curl -s -o /dev/null -w %{http_code} -H 'Authorization: Bearer A21AAinventado' $B/paypal/v2/checkout/orders/ABCDEFGHJ1234567K)" 401
chk "token en query no se acepta -> 401" "$(curl -s -o /dev/null -w %{http_code} "$B/paypal/v2/checkout/orders/ABCDEFGHJ1234567K?access_token=$T1")" 401

echo "== Crear orden (CAPTURE, flujo de dos pasos: rel approve)"
ctl '{"reset":true,"fail_next":1}'   # el PRIMER webhook que llegue devuelve 500: prueba la politica de reintentos
RID="req-$RANDOM-$RANDOM"
BODY=$(neworder "$T1" CAPTURE 10.00)
O=$(api POST /paypal/v2/checkout/orders "$T1" "$BODY" "PayPal-Request-Id: $RID"); chk "crear -> 201" "$(code)" 201
OID=$(echo "$O" | pj "d['id']")
chk "id opaco de 17 caracteres [0-9A-Z]" "$(echo "$OID" | grep -cE '^[0-9A-Z]{17}$')" 1
chk "estado CREATED (sin payment_source)" "$(echo "$O" | pj "d['status']")" CREATED
chk "respuesta minima: solo id, status y links" "$(echo "$O" | pj "sorted(d.keys())")" "['id', 'links', 'status']"
chk "links incluye rel approve" "$(echo "$O" | pj "[l['rel'] for l in d['links'] if l['rel']=='approve'][0]")" approve
HREF=$(echo "$O" | pj "[l['href'] for l in d['links'] if l['rel'] in ('approve','payer-action')][0]")
chk "enlace de aprobacion apunta a la pagina alojada del nucleo" "$(echo "$HREF" | grep -cE '/checkout/ses_[a-z2-7]{26}\?t=')" 1
O2=$(api POST /paypal/v2/checkout/orders "$T1" "$BODY" "PayPal-Request-Id: $RID"); chk "idempotencia: mismo Request-Id y cuerpo -> 201 repetido" "$(code)" 201
chk "idempotencia: misma orden, sin duplicar" "$(echo "$O2" | pj "d['id']")" "$OID"
O3=$(api POST /paypal/v2/checkout/orders "$T1" "$(neworder "$T1" CAPTURE 11.00)" "PayPal-Request-Id: $RID"); chk "mismo Request-Id con cuerpo distinto -> 422" "$(code)" 422
chk "  nombre DUPLICATE_REQUEST_ID" "$(echo "$O3" | pj "d['details'][0]['issue']")" DUPLICATE_REQUEST_ID
O4=$(api POST /paypal/v2/checkout/orders "$T2" "$BODY" "PayPal-Request-Id: $RID"); chk "el Request-Id es por comercio (otro comercio crea su propia orden)" "$(echo "$O4" | pj "d['id']!='$OID'")" True
ORD=$(api GET /paypal/v2/checkout/orders/$OID "$T1" ""); chk "GET orden -> 200" "$(code)" 200
chk "GET: amount.value decimal en string" "$(echo "$ORD" | pj "d['purchase_units'][0]['amount']")" "{'currency_code': 'USD', 'value': '10.00'}"
chk "GET: intent CAPTURE, status CREATED" "$(echo "$ORD" | pj "d['intent']+d['status']")" CAPTURECREATED

echo "== Validacion de entradas"
v() { api POST /paypal/v2/checkout/orders "$T1" "$1" >/dev/null; echo "$(code)"; }
chk "value numerico (no string) -> 400" "$(v '{"intent":"CAPTURE","purchase_units":[{"amount":{"currency_code":"USD","value":10}}],"application_context":{"return_url":"http://localhost:18999/r"}}')" 400
chk "value con 3 decimales -> 422" "$(v '{"intent":"CAPTURE","purchase_units":[{"amount":{"currency_code":"USD","value":"10.001"}}],"application_context":{"return_url":"http://localhost:18999/r"}}')" 422
chk "value negativo -> 400" "$(v '{"intent":"CAPTURE","purchase_units":[{"amount":{"currency_code":"USD","value":"-5.00"}}],"application_context":{"return_url":"http://localhost:18999/r"}}')" 400
chk "moneda no soportada -> 422" "$(v '{"intent":"CAPTURE","purchase_units":[{"amount":{"currency_code":"EUR","value":"5.00"}}],"application_context":{"return_url":"http://localhost:18999/r"}}')" 422
chk "intent invalido -> 400" "$(v '{"intent":"SALE","purchase_units":[{"amount":{"currency_code":"USD","value":"5.00"}}],"application_context":{"return_url":"http://localhost:18999/r"}}')" 400
chk "return_url a host NO registrado (open redirect) -> 400" "$(v "$(neworder "$T1" CAPTURE 5.00 http://evil.example/steal)")" 400
chk "cancel_url a host no registrado -> 400" "$(v '{"intent":"CAPTURE","purchase_units":[{"amount":{"currency_code":"USD","value":"5.00"}}],"application_context":{"return_url":"http://localhost:18999/r","cancel_url":"http://evil.example/c"}}')" 400
chk "payment_source con tarjeta (PAN) rechazado -> 422" "$(v '{"intent":"CAPTURE","purchase_units":[{"amount":{"currency_code":"USD","value":"5.00"}}],"payment_source":{"card":{"number":"4242424242424242"}}}')" 422
chk "JSON malformado -> 400" "$(v '{"intent":')" 400
chk "varios purchase_units -> 422" "$(v '{"intent":"CAPTURE","purchase_units":[{"amount":{"currency_code":"USD","value":"1.00"}},{"amount":{"currency_code":"USD","value":"1.00"}}],"application_context":{"return_url":"http://localhost:18999/r"}}')" 422
E1=$(api POST /paypal/v2/checkout/orders "$T1" '{"intent":"CAPTURE","purchase_units":[{"amount":{"currency_code":"USD","value":"1.00"}}],"application_context":{"return_url":"http://evil.example/x"}}')
chk "error con formato PayPal (name, message, debug_id, details)" "$(echo "$E1" | pj "all(k in d for k in ('name','message','debug_id','details'))")" True
chk "el error no filtra trazas" "$(echo "$E1" | grep -ciE 'exception|stack|\.java|at com\.')" 0

echo "== Orden con payment_source (flujo de un paso: rel payer-action)"
OPS=$(api POST /paypal/v2/checkout/orders "$T1" "$(neworder "$T1" CAPTURE 7.50 http://localhost:18999/return ps)" "Prefer: return=representation"); chk "crear -> 201" "$(code)" 201
OIDP=$(echo "$OPS" | pj "d['id']")
chk "estado PAYER_ACTION_REQUIRED" "$(echo "$OPS" | pj "d['status']")" PAYER_ACTION_REQUIRED
chk "link payer-action presente (y no approve)" "$(echo "$OPS" | pj "sorted(l['rel'] for l in d['links'])")" "['payer-action', 'self']"
chk "Prefer return=representation devuelve purchase_units" "$(echo "$OPS" | pj "d['purchase_units'][0]['amount']['value']")" 7.50
api POST /paypal/v2/checkout/orders/$OIDP/capture "$T1" "" >/tmp/pp_e.json; chk "capturar con PAYER_ACTION_REQUIRED -> 422" "$(code)" 422
chk "  issue PAYER_ACTION_REQUIRED" "$(pj "d['details'][0]['issue']" </tmp/pp_e.json)" PAYER_ACTION_REQUIRED
api POST /paypal/v2/checkout/orders/$OID/capture "$T1" "" >/tmp/pp_e.json; chk "capturar sin aprobar (CREATED) -> 422" "$(code)" 422
chk "  issue ORDER_NOT_APPROVED" "$(pj "d['details'][0]['issue']" </tmp/pp_e.json)" ORDER_NOT_APPROVED

echo "== Aislamiento entre comercios (IDOR)"
api GET /paypal/v2/checkout/orders/$OID "$T2" "" >/tmp/pp_other.json; OC=$(code)
api GET /paypal/v2/checkout/orders/ZZZZZZZZZZZZZZZZZ "$T2" "" >/tmp/pp_none.json; NC=$(code)
chk "orden ajena -> 404" "$OC" 404
chk "orden inexistente -> 404" "$NC" 404
chk "misma forma de error (name/issue/message) ajena vs inexistente" "$(python3 -I -c "
import json;a=json.load(open('/tmp/pp_other.json'));b=json.load(open('/tmp/pp_none.json'))
print([a[k] for k in ('name','message','details')]==[b[k] for k in ('name','message','details')])")" True
api POST /paypal/v2/checkout/orders/$OID/capture "$T2" "" >/dev/null; chk "capturar orden ajena -> 404" "$(code)" 404
api POST /paypal/v2/checkout/orders/$OID/authorize "$T2" "" >/dev/null; chk "autorizar orden ajena -> 404" "$(code)" 404
api GET "/paypal/v2/checkout/orders/..%2F..%2Fadmin" "$T1" "" >/dev/null; chk "id con path traversal -> 404/400" "$([ "$(code)" = 404 ] || [ "$(code)" = 400 ] && echo ok)" ok
sleep 1; docker logs $CORE >/tmp/pp_l.$$ 2>&1; [ "$(grep -cF '"scope":"other_merchant"' /tmp/pp_l.$$)" -gt 0 ] && ok "log session_not_found con scope other_merchant" || bad "falta log other_merchant"; rm -f /tmp/pp_l.$$

echo "== Pago en la pagina alojada y retorno del comprador"
LOC=$(pay_hosted "$HREF")
echo "  Location: ${LOC%%\?*}?token=...&PayerID=..."
chk "redirige a return_url" "$(echo "$LOC" | grep -c '^http://localhost:18999/return?')" 1
chk "return_url lleva token = id de la orden" "$(echo "$LOC" | grep -c "token=$OID")" 1
chk "return_url lleva PayerID de 13 caracteres" "$(echo "$LOC" | grep -cE 'PayerID=[0-9A-Z]{13}($|&)')" 1
ORD=$(api GET /paypal/v2/checkout/orders/$OID "$T1" ""); chk "GET orden tras pagar: APPROVED" "$(echo "$ORD" | pj "d['status']")" APPROVED
chk "payer.payer_id presente" "$(echo "$ORD" | pj "len(d['payer']['payer_id'])")" 13
chk "estado sin links de aprobacion tras aprobar" "$(echo "$ORD" | pj "'approve' in [l['rel'] for l in d['links']]")" False

echo "== Captura (idempotente)"
CRID="cap-$RANDOM-$RANDOM"
C=$(api POST /paypal/v2/checkout/orders/$OID/capture "$T1" "" "PayPal-Request-Id: $CRID"); chk "capturar -> 201" "$(code)" 201
chk "orden COMPLETED" "$(echo "$C" | pj "d['status']")" COMPLETED
CAPID=$(echo "$C" | pj "d['purchase_units'][0]['payments']['captures'][0]['id']")
chk "captura id 17 caracteres" "$(echo "$CAPID" | grep -cE '^[0-9A-Z]{17}$')" 1
chk "captura COMPLETED, final_capture y monto" "$(echo "$C" | pj "(lambda c:(c['status'],c['final_capture'],c['amount']['value']))(d['purchase_units'][0]['payments']['captures'][0])")" "('COMPLETED', True, '10.00')"
C2=$(api POST /paypal/v2/checkout/orders/$OID/capture "$T1" "" "PayPal-Request-Id: $CRID"); chk "reintento con el mismo Request-Id -> 201, misma captura" "$(echo "$C2" | pj "d['purchase_units'][0]['payments']['captures'][0]['id']")" "$CAPID"
api POST /paypal/v2/checkout/orders/$OID/capture "$T1" "" "PayPal-Request-Id: otro-$RANDOM" >/tmp/pp_e.json; chk "segunda captura (otro Request-Id) -> 422" "$(code)" 422
chk "  issue ORDER_ALREADY_CAPTURED" "$(pj "d['details'][0]['issue']" </tmp/pp_e.json)" ORDER_ALREADY_CAPTURED
api POST /paypal/v2/checkout/orders/$OID/authorize "$T1" "" >/tmp/pp_e.json; chk "authorize sobre orden CAPTURE -> 422" "$(code)" 422
chk "  issue ACTION_DOES_NOT_MATCH_INTENT" "$(pj "d['details'][0]['issue']" </tmp/pp_e.json)" ACTION_DOES_NOT_MATCH_INTENT
chk "GET orden: COMPLETED con la captura" "$(api GET /paypal/v2/checkout/orders/$OID "$T1" "" | pj "d['status']+d['purchase_units'][0]['payments']['captures'][0]['status']")" COMPLETEDCOMPLETED
chk "GET captura propia -> 200" "$(api GET /paypal/v2/payments/captures/$CAPID "$T1" "" >/dev/null; echo $(code))" 200
chk "GET captura ajena -> 404" "$(api GET /paypal/v2/payments/captures/$CAPID "$T2" "" >/dev/null; echo $(code))" 404
api POST /paypal/v2/payments/captures/$CAPID/refund "$T2" "" >/dev/null; chk "reembolsar captura ajena -> 404" "$(code)" 404

echo "== Reembolso (parcial y total)"
RF=$(api POST /paypal/v2/payments/captures/$CAPID/refund "$T1" '{"amount":{"currency_code":"USD","value":"4.00"}}' "PayPal-Request-Id: ref-$RANDOM"); chk "reembolso parcial -> 201" "$(code)" 201
chk "captura PARTIALLY_REFUNDED" "$(api GET /paypal/v2/payments/captures/$CAPID "$T1" "" | pj "d['status']")" PARTIALLY_REFUNDED
api POST /paypal/v2/payments/captures/$CAPID/refund "$T1" '{"amount":{"currency_code":"USD","value":"9.00"}}' >/dev/null; chk "reembolso por encima del saldo -> 422" "$(code)" 422
api POST /paypal/v2/payments/captures/$CAPID/refund "$T1" '' >/dev/null; chk "reembolso del resto -> 201" "$(code)" 201
chk "captura REFUNDED" "$(api GET /paypal/v2/payments/captures/$CAPID "$T1" "" | pj "d['status']")" REFUNDED
api POST /paypal/v2/payments/captures/$CAPID/refund "$T1" '' >/dev/null; chk "reembolso de captura ya reembolsada -> 422" "$(code)" 422

echo "== AUTHORIZE: authorize, captura parcial/final y void"
A=$(api POST /paypal/v2/checkout/orders "$T1" "$(neworder "$T1" AUTHORIZE 20.00)"); AID=$(echo "$A" | pj "d['id']"); AH=$(echo "$A" | pj "[l['href'] for l in d['links'] if l['rel'] in ('approve','payer-action')][0]")
api POST /paypal/v2/checkout/orders/$AID/authorize "$T1" "" >/tmp/pp_e.json; chk "authorize sin aprobar -> 422" "$(code)" 422
pay_hosted "$AH" >/dev/null
api POST /paypal/v2/checkout/orders/$AID/capture "$T1" "" >/tmp/pp_e.json; chk "capture sobre orden AUTHORIZE -> 422" "$(code)" 422
chk "  issue ACTION_DOES_NOT_MATCH_INTENT" "$(pj "d['details'][0]['issue']" </tmp/pp_e.json)" ACTION_DOES_NOT_MATCH_INTENT
AZ=$(api POST /paypal/v2/checkout/orders/$AID/authorize "$T1" "" "PayPal-Request-Id: az-$RANDOM"); chk "authorize -> 201" "$(code)" 201
AUTHID=$(echo "$AZ" | pj "d['purchase_units'][0]['payments']['authorizations'][0]['id']")
chk "autorizacion CREATED con expiration_time" "$(echo "$AZ" | pj "(lambda a:(a['status'], 'expiration_time' in a))(d['purchase_units'][0]['payments']['authorizations'][0])")" "('CREATED', True)"
api POST /paypal/v2/checkout/orders/$AID/authorize "$T1" "" >/tmp/pp_e.json; chk "segunda authorize -> 422" "$(code)" 422
chk "  issue ORDER_ALREADY_AUTHORIZED" "$(pj "d['details'][0]['issue']" </tmp/pp_e.json)" ORDER_ALREADY_AUTHORIZED
api GET /paypal/v2/payments/authorizations/$AUTHID "$T2" "" >/dev/null; chk "autorizacion ajena -> 404" "$(code)" 404
api POST /paypal/v2/payments/authorizations/$AUTHID/void "$T2" "" >/dev/null; chk "void de autorizacion ajena -> 404" "$(code)" 404
P1=$(api POST /paypal/v2/payments/authorizations/$AUTHID/capture "$T1" '{"amount":{"currency_code":"USD","value":"5.00"},"final_capture":false}'); chk "captura parcial -> 201" "$(code)" 201
chk "autorizacion PARTIALLY_CAPTURED y orden SAVED" "$(api GET /paypal/v2/payments/authorizations/$AUTHID "$T1" "" | pj "d['status']")$(api GET /paypal/v2/checkout/orders/$AID "$T1" "" | pj "d['status']")" PARTIALLY_CAPTUREDSAVED
api POST /paypal/v2/payments/authorizations/$AUTHID/capture "$T1" '{"amount":{"currency_code":"USD","value":"99.00"}}' >/dev/null; chk "captura por encima de lo autorizado -> 422" "$(code)" 422
api POST /paypal/v2/payments/authorizations/$AUTHID/capture "$T1" '{"final_capture":true}' >/dev/null; chk "captura final del resto -> 201" "$(code)" 201
chk "autorizacion CAPTURED y orden COMPLETED" "$(api GET /paypal/v2/payments/authorizations/$AUTHID "$T1" "" | pj "d['status']")$(api GET /paypal/v2/checkout/orders/$AID "$T1" "" | pj "d['status']")" CAPTUREDCOMPLETED
api POST /paypal/v2/payments/authorizations/$AUTHID/void "$T1" "" >/dev/null; chk "void de autorizacion ya capturada -> 422" "$(code)" 422
# segunda orden AUTHORIZE: void
A=$(api POST /paypal/v2/checkout/orders "$T1" "$(neworder "$T1" AUTHORIZE 12.00)"); AID2=$(echo "$A" | pj "d['id']"); pay_hosted "$(echo "$A" | pj "[l['href'] for l in d['links'] if l['rel'] in ('approve','payer-action')][0]")" >/dev/null
AUTH2=$(api POST /paypal/v2/checkout/orders/$AID2/authorize "$T1" "" | pj "d['purchase_units'][0]['payments']['authorizations'][0]['id']")
api POST /paypal/v2/payments/authorizations/$AUTH2/void "$T1" "" >/dev/null; chk "void -> 204" "$(code)" 204
chk "autorizacion VOIDED y orden VOIDED" "$(api GET /paypal/v2/payments/authorizations/$AUTH2 "$T1" "" | pj "d['status']")$(api GET /paypal/v2/checkout/orders/$AID2 "$T1" "" | pj "d['status']")" VOIDEDVOIDED
api POST /paypal/v2/payments/authorizations/$AUTH2/capture "$T1" "" >/tmp/pp_e.json; chk "capturar autorizacion anulada -> 422" "$(code)" 422
api POST /paypal/v2/payments/authorizations/$AUTH2/void "$T1" "" >/dev/null; chk "void repetido -> 422" "$(code)" 422

echo "== PayPal-Mock-Response y captura PENDING"
M=$(api POST /paypal/v2/checkout/orders "$T1" "$(neworder "$T1" CAPTURE 3.00)"); MID=$(echo "$M" | pj "d['id']"); pay_hosted "$(echo "$M" | pj "[l['href'] for l in d['links'] if l['rel']=='approve'][0]")" >/dev/null
api POST /paypal/v2/checkout/orders/$MID/capture "$T1" "" 'PayPal-Mock-Response: {"mock_application_codes":"INSTRUMENT_DECLINED"}' >/tmp/pp_e.json
chk "mock INSTRUMENT_DECLINED -> 422" "$(code)$(pj "d['details'][0]['issue']" </tmp/pp_e.json)" 422INSTRUMENT_DECLINED
chk "tras el mock la orden sigue APPROVED (sin efectos)" "$(api GET /paypal/v2/checkout/orders/$MID "$T1" "" | pj "d['status']")" APPROVED
api POST /paypal/v2/checkout/orders/$MID/capture "$T1" "" 'PayPal-Mock-Response: no-es-json' >/dev/null; chk "cabecera mock malformada -> 400" "$(code)" 400
MC=$(api POST /paypal/v2/checkout/orders/$MID/capture "$T1" "" 'PayPal-Mock-Response: {"mock_application_codes":"PENDING_CAPTURE"}'); chk "mock PENDING_CAPTURE -> 201" "$(code)" 201
chk "captura PENDING" "$(echo "$MC" | pj "d['purchase_units'][0]['payments']['captures'][0]['status']")" PENDING
MCAP=$(echo "$MC" | pj "d['purchase_units'][0]['payments']['captures'][0]['id']")
api POST /paypal/v2/payments/captures/$MCAP/refund "$T1" "" >/dev/null; chk "reembolsar captura PENDING -> 422" "$(code)" 422

echo "== Cancelacion del comprador y retorno"
X=$(api POST /paypal/v2/checkout/orders "$T1" "$(neworder "$T1" CAPTURE 4.00)"); XID=$(echo "$X" | pj "d['id']")
XL=$(cancel_hosted "$(echo "$X" | pj "[l['href'] for l in d['links'] if l['rel']=='approve'][0]")")
chk "cancelar redirige a cancel_url con token" "$(echo "$XL" | grep -c "^http://localhost:18999/cancel?token=$XID\$")" 1
chk "orden cancelada: estado VOIDED" "$(api GET /paypal/v2/checkout/orders/$XID "$T1" "" | pj "d['status']")" VOIDED
api POST /paypal/v2/checkout/orders/$XID/capture "$T1" "" >/dev/null; chk "capturar orden cancelada -> 422" "$(code)" 422

echo "== Webhooks: entrega, firma y reintentos (receptor independiente)"
wait_event CHECKOUT.ORDER.APPROVED 100 && ok "CHECKOUT.ORDER.APPROVED recibido con firma valida" || bad "no llego CHECKOUT.ORDER.APPROVED verificado"
wait_event PAYMENT.CAPTURE.COMPLETED 30 && ok "PAYMENT.CAPTURE.COMPLETED verificado" || bad "falta PAYMENT.CAPTURE.COMPLETED"
wait_event PAYMENT.CAPTURE.REFUNDED 30 && ok "PAYMENT.CAPTURE.REFUNDED verificado" || bad "falta PAYMENT.CAPTURE.REFUNDED"
wait_event PAYMENT.AUTHORIZATION.CREATED 30 && ok "PAYMENT.AUTHORIZATION.CREATED verificado" || bad "falta PAYMENT.AUTHORIZATION.CREATED"
wait_event PAYMENT.AUTHORIZATION.VOIDED 30 && ok "PAYMENT.AUTHORIZATION.VOIDED verificado" || bad "falta PAYMENT.AUTHORIZATION.VOIDED"
wait_event PAYMENT.CAPTURE.PENDING 30 && ok "PAYMENT.CAPTURE.PENDING verificado" || bad "falta PAYMENT.CAPTURE.PENDING"
echo "  esperando la finalizacion simulada de la captura PENDING (${PAYPAL_PENDING_CAPTURE_SECONDS}s)..."
for i in $(seq 1 60); do [ "$(api GET /paypal/v2/payments/captures/$MCAP "$T1" "" | pj "d['status']")" = COMPLETED ] && break; sleep 2; done
chk "captura PENDING pasa a COMPLETED" "$(api GET /paypal/v2/payments/captures/$MCAP "$T1" "" | pj "d['status']")" COMPLETED
wait_event PAYMENT.CAPTURE.COMPLETED 30 >/dev/null
echo "  esperando el primer reintento del webhook que fallo (calendario: +60 s)..."
for i in $(seq 1 120); do events | awk -F'|' '$3=="CHECKOUT.ORDER.APPROVED"{ if($1==500)f[$4]=1; if($1==200)s[$4]=1 }END{for(k in f) if(k in s) exit 0; exit 1}' && break; sleep 1; done
chk "primer intento fallido (500 forzado) y reintento posterior con el MISMO id de evento" "$(events | awk -F'|' '$3=="CHECKOUT.ORDER.APPROVED"{ids[$4]++; if($1==500)f=1; if($1==200)s=1}END{for(k in ids) if(ids[k]>=2&&f&&s) print "ok"}' | head -1)" ok
chk "el reintento usa otro PAYPAL-TRANSMISSION-ID" "$(events | awk -F'|' '$3=="CHECKOUT.ORDER.APPROVED"{t[$5]=1}END{n=0;for(k in t)n++;print (n>=2)?"ok":"no"}')" ok
chk "el reintento no antes de ~60 s (calendario 1er reintento)" "$(rx /events | python3 -I -c "
import sys,json
e=[x for x in json.load(sys.stdin) if x['event_type']=='CHECKOUT.ORDER.APPROVED']
f={x['event_id']:x['ts'] for x in e if x['status']==500}
g=[x['ts']-f[x['event_id']] for x in e if x['status']==200 and x['event_id'] in f]
print('ok' if g and min(g)>=55 and max(g)<150 else 'no')")" ok
chk "ningun evento no verificable entregado como valido" "$(events | awk -F'|' '$1==200&&$2!="True"' | awk 'END{print NR}')" 0

echo "== Falsificacion, replay y postback (contenedor efimero en la red del stack)"
OUT=$(docker run --rm --network $NET --read-only --cap-drop ALL -v "$HERE/paypal_forge.py:/f.py:ro" python:3.13-alpine \
  python -I /f.py http://paypal-receiver:9300 http://edge:8080 "$T1" "$T2" "$PAYPAL_MERCHANT_1_WEBHOOK_ID" "$PAYPAL_MERCHANT_2_WEBHOOK_ID" 2>&1)
while IFS= read -r l; do case "$l" in PASS*) ok "${l#PASS }";; FAIL*) bad "${l#FAIL }";; *) echo "  $l";; esac; done <<< "$OUT"

echo "== Higiene de logs y limites"
LF=$(mktemp); docker logs $CORE >"$LF" 2>&1
has() { [ "$(grep -cF -- "$1" "$LF")" -gt 0 ]; }
for s in "$S1" "$S2" "$T1" "$T2" 4242424242424242 "BEGIN PRIVATE" "BEGIN RSA"; do
  has "$s" && bad "aparece un secreto/PAN en logs: ${s:0:12}..." || ok "no aparece ${s:0:14}... en logs"; done
has 'paypal_cert_generated' && ok "evento paypal_cert_generated (solo id y huella)" || bad "falta paypal_cert_generated"
for ev in paypal_order_created paypal_order_captured paypal_idempotent_replay auth_failed webhook_sent webhook_failed; do has "\"event\":\"$ev\"" && ok "log $ev" || bad "falta log $ev"; done
rm -f "$LF"
n=0; for i in $(seq 1 14); do c=$(curl -s -o /dev/null -w %{http_code} -u "$C1:mala" -d grant_type=client_credentials $B/paypal/v1/oauth2/token); [ "$c" = 429 ] && n=$((n+1)); done
[ $n -ge 1 ] && ok "fuerza bruta en /oauth2/token -> 429 (rate_limited)" || bad "sin limite de fuerza bruta"

docker rm -f $RC >/dev/null 2>&1
echo; echo "Resultado: $pass OK, $fail fallos"; [ $fail -eq 0 ]

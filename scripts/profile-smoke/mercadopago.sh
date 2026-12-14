#!/usr/bin/env bash
# Humo del perfil mercadopago contra un stack vivo (puerto 18103 del stack aislado). Solo datos de laboratorio.
#   Preparacion (una vez):  dev-stack.sh up mercadopago 18103 <core>;  luego en $ENVF poner
#     MERCADOPAGO_n_WEBHOOK_URL=http://mprecv:9300/hook/n  y  MERCADOPAGO_n_RETURN_HOSTS=localhost,mprecv ; dev-stack.sh rebuild ...
#   Las reglas antifraude del nucleo limitan intentos por IP (20 en 5 min, 8 tarjetas distintas en 10 min): espacia las ejecuciones >= 10 min.
#   Este script levanta el receptor Python independiente (contenedor mprecv-mercadopago) y ejecuta las comprobaciones.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ENVF=${ENVF:-/tmp/paylab-dev/mercadopago/.env}; B=${BASE:-http://localhost:18103}; R=http://127.0.0.1:18113
DEVDIR=$(dirname "$ENVF"); NET=paylab-mercadopago_app
set -a; . "$ENVF"; set +a
pass=0; fail=0
ok()  { echo "  PASS  $1"; pass=$((pass+1)); }
bad() { echo "  FAIL  $1"; fail=$((fail+1)); }
chk() { [ "$2" = "$3" ] && ok "$1" || bad "$1 (esperado '$3', obtenido '$2')"; }
py() { python3 -I -c "import sys,json; d=json.load(sys.stdin); print($1)" 2>/dev/null; }
sql() { (cd "$DEVDIR" && docker compose -f docker-compose.yml -f override.yml exec -T db psql -U "$POSTGRES_USER" -d paylab -Atc "$1"); }
C1=$(echo "$MERCADOPAGO_1_ACCESS_TOKEN" | cut -d- -f2); T1=$MERCADOPAGO_1_ACCESS_TOKEN; T2=$MERCADOPAGO_2_ACCESS_TOKEN; PK1=$MERCADOPAGO_1_PUBLIC_KEY
api() { local tok=$1 m=$2 p=$3; shift 3; curl -s -X "$m" "$B/mercadopago$p" -H "Authorization: Bearer $tok" -H 'Content-Type: application/json' "$@"; }
code() { local tok=$1 m=$2 p=$3; shift 3; curl -s -o /dev/null -w '%{http_code}' -X "$m" "$B/mercadopago$p" -H "Authorization: Bearer $tok" -H 'Content-Type: application/json' "$@"; }
rcv() { curl -s "$R/received"; }
wait_rcv() { # espera hasta que haya >= $1 entregas
  for _ in $(seq 1 40); do [ "$(rcv | py 'len(d)')" -ge "$1" ] && return 0; sleep 1; done; return 1; }

echo "== Receptor independiente"
case "$MERCADOPAGO_1_WEBHOOK_URL" in http://mprecv:9300/hook/1) ;; *) echo "Configura MERCADOPAGO_n_WEBHOOK_URL=http://mprecv:9300/hook/n en $ENVF y reconstruye"; exit 2;; esac
docker rm -f mprecv-mercadopago >/dev/null 2>&1
# La red app es interna: se publica el puerto desde la red bridge por defecto y despues se conecta a la red app con el alias mprecv.
docker run -d --name mprecv-mercadopago -p 127.0.0.1:18113:9300 \
  -e MP_SECRET_1="$MERCADOPAGO_1_WEBHOOK_SECRET" -e MP_SECRET_2="$MERCADOPAGO_2_WEBHOOK_SECRET" \
  -v "$HERE/mercadopago_receiver.py:/r.py:ro" python:3.13-alpine python -I /r.py >/dev/null || { echo "no se pudo arrancar el receptor"; exit 2; }
docker network connect --alias mprecv "$NET" mprecv-mercadopago || { echo "no se pudo conectar a $NET"; exit 2; }
for _ in $(seq 1 20); do curl -s "$R/received" >/dev/null && break; sleep 0.5; done
curl -s -X POST "$R/reset" >/dev/null

echo "== Autenticacion"
chk "sin Authorization -> 403" "$(curl -s -o /dev/null -w '%{http_code}' $B/mercadopago/v1/payments/1)" 403
chk "token invalido -> 401" "$(code LAB-123456789-$(printf 'a%.0s' $(seq 32)) GET /v1/payments/1)" 401
BODY=$(api 'APP_USR-123-abc' GET /v1/payments/1); chk "401 con JSON de error MP (error=unauthorized, status=401)" "$(echo "$BODY" | py 'd["error"]+str(d["status"])')" unauthorized401
chk "clave publica NO sirve como Bearer" "$(code $PK1 GET /v1/payments/1)" 401
chk "token valido, pago inexistente -> 404" "$(code $T1 GET /v1/payments/12345678901)" 404

echo "== Checkout Pro: preferencia"
pref() { # $1=token $2=external_reference ; imprime JSON
  api "$1" POST /checkout/preferences -d "{\"items\":[{\"id\":\"sku1\",\"title\":\"Pizza\",\"quantity\":2,\"currency_id\":\"COP\",\"unit_price\":\"12500.50\"}],
   \"back_urls\":{\"success\":\"http://mprecv:9300/ok\",\"pending\":\"http://mprecv:9300/pend\",\"failure\":\"http://mprecv:9300/fail\"},\"auto_return\":\"approved\",
   \"external_reference\":\"$2\",\"notification_url\":\"http://mprecv:9300/hook/1\",\"payer\":{\"email\":\"test_user@example.com\"}}"; }
P=$(pref $T1 MP-ORD-1); PID=$(echo "$P" | py 'd["id"]'); IP=$(echo "$P" | py 'd["init_point"]')
case "$PID" in 1*-*-*-*-*-*) ok "preferencia creada ($PID)";; *) bad "crear preferencia: $P";; esac
case "$IP" in "$B"/checkout/ses_*"?t="*) ok "init_point apunta a la pagina alojada del nucleo";; *) bad "init_point=$IP";; esac
chk "sandbox_init_point presente" "$(echo "$P" | py '"sandbox_init_point" in d')" True
chk "GET preferencia propia" "$(code $T1 GET /checkout/preferences/$PID)" 200
chk "GET preferencia de otro comercio -> 404" "$(code $T2 GET /checkout/preferences/$PID)" 404
chk "back_url de host no registrado -> 400" "$(code $T1 POST /checkout/preferences -d '{"items":[{"id":"a","title":"a","quantity":1,"unit_price":10}],"back_urls":{"success":"https://evil.example/x"}}')" 400
chk "auto_return sin back_urls.success -> 400" "$(code $T1 POST /checkout/preferences -d '{"items":[{"id":"a","title":"a","quantity":1,"unit_price":10}],"auto_return":"approved"}')" 400
chk "external_reference de 65 -> 400" "$(code $T1 POST /checkout/preferences -d "{\"items\":[{\"id\":\"a\",\"title\":\"a\",\"quantity\":1,\"unit_price\":10}],\"external_reference\":\"$(printf 'x%.0s' $(seq 65))\"}")" 400
chk "notification_url con host ajeno -> 400" "$(code $T1 POST /checkout/preferences -d '{"items":[{"id":"a","title":"a","quantity":1,"unit_price":10}],"notification_url":"http://evil.example:9300/hook"}')" 400
chk "notification_url de 249 car. -> 400" "$(code $T1 POST /checkout/preferences -d "{\"items\":[{\"id\":\"a\",\"title\":\"a\",\"quantity\":1,\"unit_price\":10}],\"notification_url\":\"http://mprecv:9300/$(printf 'a%.0s' $(seq 235))\"}")" 400
chk "unit_price con 3 decimales -> 400" "$(code $T1 POST /checkout/preferences -d '{"items":[{"id":"a","title":"a","quantity":1,"unit_price":1.234}]}')" 400

pay_hosted() { # $1=init_point $2=pan $3=name -> imprime Location del 303 final
  local jar; jar=$(mktemp); local path=${1#$B}; local page csrf
  page=$(curl -s -c "$jar" "$B$path"); csrf=$(echo "$page" | python3 -I -c "import sys,re; m=re.search(r'name=\"_csrf\" value=\"([^\"]+)\"',sys.stdin.read()); print(m.group(1) if m else '')")
  local t=${path#*t=} id=${path%%\?*}
  curl -s -b "$jar" -c "$jar" -o /dev/null -D - -X POST "$B$id/pay?t=$t" --data-urlencode "pan=$2" -d 'exp=12/30' -d 'cvv=123' --data-urlencode "name=$3" --data-urlencode "_csrf=$csrf" \
    | awk 'tolower($1)=="location:"{print $2}' | tr -d '\r'; rm -f "$jar"; }
qs() { python3 -I -c "import sys,urllib.parse as u; q=u.parse_qs(u.urlsplit(sys.argv[1]).query); print(q.get(sys.argv[2],[''])[0])" "$1" "$2"; }

echo "== Pago en la pagina alojada y confirmacion por API"
LOC=$(pay_hosted "$IP" 4242424242424242 APRO)
case "$LOC" in http://mprecv:9300/ok\?*) ok "retorno a back_urls.success";; *) bad "Location=$LOC";; esac
PAYID=$(qs "$LOC" payment_id)
case "$PAYID" in [1-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*) ok "payment_id numerico en el retorno ($PAYID)";; *) bad "payment_id=$PAYID";; esac
chk "retorno trae external_reference y preference_id" "$(qs "$LOC" external_reference)|$(qs "$LOC" preference_id)" "MP-ORD-1|$PID"
G=$(api $T1 GET /v1/payments/$PAYID)
chk "GET payment: approved/accredited" "$(echo "$G" | py 'd["status"]+"/"+d["status_detail"]')" approved/accredited
chk "GET payment: monto y moneda" "$(echo "$G" | py 'str(d["transaction_amount"])+d["currency_id"]')" 25001.0COP
chk "GET payment: external_reference y collector_id" "$(echo "$G" | py 'd["external_reference"]+"|"+str(d["collector_id"])')" "MP-ORD-1|$C1"
chk "GET payment: sin PAN completo ni CVV" "$(echo "$G" | python3 -I -c 'import sys; s=sys.stdin.read(); print("4242424242424242" in s or "cvv" in s.lower())')" False
chk "otro comercio -> 404" "$(code $T2 GET /v1/payments/$PAYID)" 404
A=$(api $T2 GET /v1/payments/$PAYID); Bn=$(api $T2 GET /v1/payments/99999999999)
chk "ajeno e inexistente: misma respuesta" "$A" "$Bn"
chk "id no numerico -> 400" "$(code $T1 GET /v1/payments/abc)" 400

echo "== Notificacion (receptor independiente)"
wait_rcv 1 && ok "llegaron notificaciones" || bad "no llegaron notificaciones"
N=$(rcv)
chk "firma valida aceptada (verify=ok) y respondida 200" "$(echo "$N" | py '[x["verify"]+str(x["responded"]) for x in d if x["data_id"]=="'$PAYID'"][0]')" ok200
chk "query data.id y type=payment" "$(echo "$N" | py '[x["data_id"]+x["query_type"] for x in d if x["data_id"]=="'$PAYID'"][0]')" "${PAYID}payment"
chk "cuerpo: action/api_version/data.id/user_id" "$(echo "$N" | py '[x["body"]["action"]+x["body"]["api_version"]+x["body"]["data"]["id"]+str(x["body"]["user_id"]) for x in d if x["data_id"]=="'$PAYID'"][0]')" "payment.createdv1${PAYID}${C1}"
chk "cuerpo con claves de la doc" "$(echo "$N" | py 'sorted([x for x in d if x["data_id"]=="'$PAYID'"][0]["body"].keys())')" "['action', 'api_version', 'data', 'date_created', 'id', 'live_mode', 'type', 'user_id']"
chk "el body data.id coincide con la query" "$(echo "$N" | py '[x["body_data_id"]==x["data_id"] for x in d if x["data_id"]=="'$PAYID'"][0]')" True
sig() { python3 -I -c "
import hmac,hashlib,sys
sec,did,rid,ts=sys.argv[1:5]
m=''
if did: m+='id:%s;'%did.lower()
if rid: m+='request-id:%s;'%rid
m+='ts:%s;'%ts
print('ts=%s,v1=%s'%(ts,hmac.new(sec.encode(),m.encode(),hashlib.sha256).hexdigest()))" "$@"; }
NOW=$(python3 -I -c 'import time; print(int(time.time()*1000))')
hook() { curl -s -o /dev/null -w '%{http_code}' -X POST "$R/hook/1?data.id=$1&type=payment" -H "x-signature: $2" -H "x-request-id: $3" -H 'Content-Type: application/json' -d '{"data":{"id":"'$1'"}}'; }
S=$(sig "$MERCADOPAGO_1_WEBHOOK_SECRET" 555 rid-1 $NOW)
chk "receptor: firma valida -> 200" "$(hook 555 "$S" rid-1)" 200
chk "receptor: firma falsificada -> 401" "$(hook 555 "ts=$NOW,v1=$(printf '0%.0s' $(seq 64))" rid-1)" 401
chk "receptor: firma de otra clave -> 401" "$(hook 555 "$(sig "$MERCADOPAGO_2_WEBHOOK_SECRET" 555 rid-1 $NOW)" rid-1)" 401
chk "receptor: data.id manipulado -> 401" "$(hook 556 "$S" rid-1)" 401
chk "receptor: request-id manipulado -> 401" "$(hook 555 "$S" rid-2)" 401
chk "receptor: ts fuera de ventana (10 min) -> 401" "$(hook 555 "$(sig "$MERCADOPAGO_1_WEBHOOK_SECRET" 555 rid-1 $((NOW-600000)))" rid-1)" 401
chk "receptor: ts en segundos (unidad equivocada) -> 401" "$(hook 555 "$(sig "$MERCADOPAGO_1_WEBHOOK_SECRET" 555 rid-1 $((NOW/1000)))" rid-1)" 401
hook 555 "$S" rid-1 >/dev/null
chk "replay detectado por el receptor" "$(rcv | py '[x["replay"] for x in d if x["request_id"]=="rid-1" and x["verify"]=="ok"][-1]')" True

echo "== Politica de reintentos (200/201 = entregado; otro codigo = reintento a +15 min)"
curl -s -X POST "$R/control" -d '{"respond":[202]}' >/dev/null
N0=$(rcv | py 'len(d)')
P2=$(pref $T1 MP-ORD-RETRY); L=$(pay_hosted "$(echo "$P2" | py 'd["init_point"]')" 4242424242424242 APRO); RID=$(qs "$L" payment_id)
wait_rcv $((N0+1)) && ok "primer envio recibido (respondido 202)" || bad "sin primer envio"
sleep 3
chk "202 NO cuenta como entregado: PENDING, 1 intento, reintento a ~15 min" "$(sql "select status||'/'||attempts||'/'||(extract(epoch from next_attempt_at-now())>800 and extract(epoch from next_attempt_at-now())<=900) from webhook_events where session_id=(select session_id from provider_refs where profile='mercadopago' and kind='payment' and ref='$RID')")" "PENDING/1/true"
sql "update webhook_events set next_attempt_at=now() where session_id=(select session_id from provider_refs where profile='mercadopago' and kind='payment' and ref='$RID')" >/dev/null
wait_rcv $((N0+2)) && ok "reintento recibido" || bad "sin reintento"
sleep 2
chk "tras 200: DELIVERED con 2 intentos" "$(sql "select status||'/'||attempts from webhook_events where session_id=(select session_id from provider_refs where profile='mercadopago' and kind='payment' and ref='$RID')")" DELIVERED/2
chk "el reintento usa firma fresca y nuevo x-request-id" "$(rcv | py 'len(set(x["request_id"] for x in d if x["data_id"]=="'$RID'"))')" 2
curl -s -X POST "$R/control" -d '{"respond":[201]}' >/dev/null
P3=$(pref $T1 MP-ORD-201); L=$(pay_hosted "$(echo "$P3" | py 'd["init_point"]')" 4242424242424242 APRO); R3=$(qs "$L" payment_id); sleep 6
chk "201 cuenta como entregado" "$(sql "select status||'/'||attempts from webhook_events where session_id=(select session_id from provider_refs where profile='mercadopago' and kind='payment' and ref='$R3')")" DELIVERED/1

chk "ids no secuenciales (3 pagos)" "$(python3 -I -c "import sys; a=sorted(int(x) for x in sys.argv[1:]); print(any(b-c==1 for c,b in zip(a,a[1:])))" $PAYID $RID $R3)" False

echo "== Cancelacion del comprador (sin pago): payment_id=null y sin notificacion de payment"
P4=$(pref $T1 MP-ORD-CANCEL); IP4=$(echo "$P4" | py 'd["init_point"]'); jar=$(mktemp); path=${IP4#$B}
csrf=$(curl -s -c $jar "$B$path" | python3 -I -c "import sys,re; print(re.search(r'name=\"_csrf\" value=\"([^\"]+)\"',sys.stdin.read()).group(1))")
LC=$(curl -s -b $jar -o /dev/null -D - -X POST "$B${path%%\?*}/cancel?t=${path#*t=}" --data-urlencode "_csrf=$csrf" | awk 'tolower($1)=="location:"{print $2}' | tr -d '\r'); rm -f $jar
chk "cancelacion vuelve a failure con payment_id=null" "$(echo "$LC" | python3 -I -c "import sys,urllib.parse as u; s=sys.stdin.read().strip(); q=u.parse_qs(u.urlsplit(s).query); print(u.urlsplit(s).path, q['payment_id'][0], q['status'][0])")" "/fail null null"

echo "== Pago directo: tarjetas, estados e idempotencia"
tok() { # $1=pan $2=holder [$3=token]  (clave publica del comercio 1)
  curl -s -X POST "$B/mercadopago/v1/card_tokens?public_key=${3:-$PK1}" -H 'Content-Type: application/json' \
   -d "{\"card_number\":\"$1\",\"security_code\":\"123\",\"expiration_month\":11,\"expiration_year\":2030,\"cardholder\":{\"name\":\"$2\",\"identification\":{\"type\":\"CC\",\"number\":\"123456789\"}}}" | py 'd.get("id","")'; }
pay() { # $1=token de tarjeta $2=idem key $3=access token (def. comercio 1); imprime JSON
  curl -s -X POST "$B/mercadopago/v1/payments" -H "Authorization: Bearer ${3:-$T1}" -H "X-Idempotency-Key: $2" -H 'Content-Type: application/json' \
   -d "{\"transaction_amount\":24.50,\"installments\":1,\"token\":\"$1\",\"description\":\"Payment for product\",\"external_reference\":\"MP0001\",\"payer\":{\"email\":\"test_payer@example.com\"}}"; }
chk "card_tokens con llave publica invalida -> 401" "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$B/mercadopago/v1/card_tokens?public_key=LAB-PUB-123456789-$(printf '0%.0s' $(seq 32))" -H 'Content-Type: application/json' -d '{}')" 401
TK=$(tok 4242424242424242 APRO); IK=$(python3 -I -c 'import uuid;print(uuid.uuid4())')
D=$(pay "$TK" "$IK"); DID=$(echo "$D" | py 'd["id"]')
chk "POST /v1/payments APRO: approved/accredited" "$(echo "$D" | py 'd["status"]+"/"+d["status_detail"]')" approved/accredited
chk "respuesta sin PAN; solo first_six/last_four" "$(echo "$D" | py 'sorted(d["card"].keys())')" "['first_six_digits', 'last_four_digits']"
D2=$(pay "$TK" "$IK"); chk "misma clave y mismo cuerpo: mismo pago (sin duplicar)" "$(echo "$D2" | py 'd["id"]')" "$DID"
chk "mismo token con otra clave -> 400 (token de un solo uso)" "$(pay "$TK" "$IK-otra" | py 'd["cause"][0]["code"]')" 2006
TK2=$(tok 4242424242424242 APRO); chk "misma clave y cuerpo distinto -> 422" "$(curl -s -o /dev/null -w '%{http_code}' -X POST $B/mercadopago/v1/payments -H "Authorization: Bearer $T1" -H "X-Idempotency-Key: $IK" -H 'Content-Type: application/json' -d "{\"transaction_amount\":99,\"installments\":1,\"token\":\"$TK2\",\"payer\":{\"email\":\"a@b.co\"}}")" 422
chk "sin X-Idempotency-Key -> 400 (4292)" "$(curl -s -X POST $B/mercadopago/v1/payments -H "Authorization: Bearer $T1" -H 'Content-Type: application/json' -d '{}' | py 'd["cause"][0]["code"]')" 4292
chk "token de tarjeta de otro comercio -> 400 (2006)" "$(pay "$TK2" "k-$RANDOM" "$T2" | py 'd["cause"][0]["code"]')" 2006
chk "GET del pago directo por el dueno" "$(api $T1 GET /v1/payments/$DID | py 'd["status"]')" approved
chk "pago directo de otro comercio -> 404" "$(code $T2 GET /v1/payments/$DID)" 404
scen() { # nombre pan status detalle
  local t; t=$(tok "$2" "$1"); local r; r=$(pay "$t" "s-$RANDOM-$RANDOM")
  chk "titular $1 ($2): $3/$4" "$(echo "$r" | py 'd["status"]+"/"+d["status_detail"]')" "$3/$4"; echo "$r" | py 'd["id"]'; }
scen OTHE 4000000000000002 rejected cc_rejected_other_reason >/dev/null
scen FUND 4000000000009995 rejected cc_rejected_insufficient_amount >/dev/null
scen EXPI 4000000000000069 rejected cc_rejected_bad_filled_date >/dev/null
CONT_ID=$(scen CONT 4000000000000119 in_process pending_contingency | tail -1)
chk "PUT status=cancelled sobre pago pendiente -> cancelled/by_collector" "$(api $T1 PUT /v1/payments/$CONT_ID -d '{"status":"cancelled"}' | py 'd["status"]+"/"+d["status_detail"]')" cancelled/by_collector
chk "PUT con otro campo -> 400" "$(code $T1 PUT /v1/payments/$CONT_ID -d '{"status":"approved"}')" 400
t3=$(tok 4000002500003155 APRO); R3=$(pay "$t3" "s3-$RANDOM")
chk "tarjeta 3DS: pending/pending_challenge con three_ds_info" "$(echo "$R3" | py 'd["status"]+"/"+d["status_detail"]+"/"+str("external_resource_url" in d["three_ds_info"])')" pending/pending_challenge/True
U=$(echo "$R3" | py 'd["three_ds_info"]["external_resource_url"]'); jar=$(mktemp); path=${U#$B}
csrf=$(curl -s -c $jar "$B$path" | python3 -I -c "import sys,re; print(re.search(r'name=\"_csrf\" value=\"([^\"]+)\"',sys.stdin.read()).group(1))")
curl -s -b $jar -o /dev/null -X POST "$B${path%%\?*}?t=${path#*t=}" -d 'otp=123456' --data-urlencode "_csrf=$csrf"; rm -f $jar
chk "tras OTP correcto el pago queda approved" "$(api $T1 GET /v1/payments/$(echo "$R3" | py 'd["id"]') | py 'd["status"]')" approved
chk "validaciones: monto 0 -> 400" "$(curl -s -o /dev/null -w '%{http_code}' -X POST $B/mercadopago/v1/payments -H "Authorization: Bearer $T1" -H 'X-Idempotency-Key: v1' -H 'Content-Type: application/json' -d '{"transaction_amount":0,"installments":1,"token":"x","payer":{"email":"a@b.co"}}')" 400
chk "notificaciones del pago directo recibidas y validas" "$(wait_rcv 1; sleep 4; rcv | py 'all(x["verify"]=="ok" for x in d if x["merchant"]=="1" and x["request_id"] not in ("rid-1","rid-2") and x["has_sig"] and x["data_id"] not in ("555","556"))')" True

echo "== Limites y registros"
n429=0; for i in $(seq 1 14); do [ "$(code LAB-123456789-$(printf 'b%.0s' $(seq 32)) GET /v1/payments/1)" = 429 ] && n429=$((n429+1)); done
[ "$n429" -ge 1 ] && ok "demasiados fallos de autenticacion -> 429 ($n429)" || bad "sin rate limit en fallos de auth"
LOGS=$(cd "$DEVDIR" && docker compose -f docker-compose.yml -f override.yml logs --no-log-prefix core 2>/dev/null)
chk "logs sin PAN ni tokens/secretos" "$(echo "$LOGS" | python3 -I -c "
import sys,os; s=sys.stdin.read()
bad=['4242424242424242','4000000000000002',os.environ['MERCADOPAGO_1_ACCESS_TOKEN'],os.environ['MERCADOPAGO_1_WEBHOOK_SECRET'],os.environ['MERCADOPAGO_1_PUBLIC_KEY']]
print(any(b in s for b in bad))")" False
chk "eventos: auth_failed y session_not_found other_merchant presentes" "$(echo "$LOGS" | python3 -I -c "
import sys; s=sys.stdin.read(); print('auth_failed' in s and 'other_merchant' in s and 'mercadopago_preference_created' in s)")" True

docker rm -f mprecv-mercadopago >/dev/null 2>&1
echo; echo "RESULTADO: $pass ok, $fail fallos"; [ "$fail" = 0 ]

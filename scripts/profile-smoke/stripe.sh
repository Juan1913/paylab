#!/usr/bin/env bash
# Prueba de humo del perfil stripe contra un stack vivo (solo laboratorio, datos falsos).
#   scripts/profile-smoke/stripe.sh [puerto=18105] [dir-del-stack=/tmp/paylab-dev/stripe]
# Requiere: stack levantado con `dev-stack.sh up stripe <puerto>` (proyecto compose paylab-stripe, red paylab-stripe_app)
# y en su .env: STRIPE_MERCHANT_{1,2}_WEBHOOK_URL=http://stripe-recv:9300/webhook/{1,2}, RETURN_HOSTS con localhost, y
# STRIPE_RETRY_BACKOFF_SECONDS=4,8,12 (reintentos acelerados solo para esta prueba).
# El receptor de webhooks es un contenedor Python INDEPENDIENTE del codigo Java: verifica Stripe-Signature segun la ficha.
set -uo pipefail
PORT=${1:-18105}; D=${2:-/tmp/paylab-dev/stripe}; B=http://localhost:$PORT; NET=paylab-stripe_app
[ -f "$D/.env" ] || { echo "no existe $D/.env"; exit 2; }
set -a; . "$D/.env"; set +a
W=$(mktemp -d); trap 'docker rm -f stripe-recv >/dev/null 2>&1; rm -rf "$W"' EXIT
pass=0; fail=0
ok()  { echo "  PASS  $1"; pass=$((pass+1)); }
bad() { echo "  FAIL  $1"; fail=$((fail+1)); }
chk() { [ "$2" = "$3" ] && ok "$1" || bad "$1 (esperado '$3', obtenido '$2')"; }
J() { python3 -I -c "
import sys,json
d=json.load(sys.stdin)
for k in sys.argv[1].split('.'):
    d=d.get(k) if isinstance(d,dict) else None
print('' if d is None else (json.dumps(d) if isinstance(d,(dict,list)) else d))" "$1"; }

# ---------------- receptor independiente (Python) ----------------
cat > "$W/recv.py" <<'PY'
import hmac, hashlib, json, os, time, sys
from http.server import BaseHTTPRequestHandler, HTTPServer
SECRETS = {"1": os.environ["WHSEC_1"], "2": os.environ["WHSEC_2"]}
LOG = "/w/log.jsonl"; seen = set()
def verify(header, body, secret, now):
    # Verificacion segun docs.stripe.com/webhooks y stripe-java Webhook.Signature: clave = cadena whsec_ COMPLETA como bytes.
    t, v1 = None, []
    for item in header.split(","):
        k, _, v = item.strip().partition("=")
        if k == "t": t = int(v)
        elif k == "v1": v1.append(v)
    if t is None or not v1: return False, "no_t_or_v1"
    exp = hmac.new(secret.encode(), (str(t) + ".").encode() + body, hashlib.sha256).hexdigest()
    if not any(hmac.compare_digest(exp, s) for s in v1): return False, "bad_signature"
    if abs(now - t) > 300: return False, "outside_tolerance"
    return True, "ok"
def fail_budget(etype):
    try:
        for line in open("/w/fail").read().split():
            t, _, n = line.partition(":")
            if t == etype and int(n) > 0:
                rest = [l for l in open("/w/fail").read().split() if l != line] + ["%s:%d" % (t, int(n) - 1)]
                open("/w/fail", "w").write("\n".join(rest)); return True
    except FileNotFoundError: pass
    return False
class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        m = self.path.rsplit("/", 1)[-1]; sig = self.headers.get("Stripe-Signature", "")
        rec = {"merchant": m, "path": self.path, "ua": self.headers.get("User-Agent"), "ct": self.headers.get("Content-Type")}
        try: ok, why = verify(sig, body, SECRETS.get(m, "x"), time.time())
        except Exception: ok, why = False, "malformed"
        rec.update(sig_ok=ok, reason=why)
        code = 400
        if ok:
            ev = json.loads(body); rec.update(event_id=ev["id"], type=ev["type"], obj_id=ev["data"]["object"].get("id"), api_version=ev.get("api_version"),
                livemode=ev.get("livemode"), obj=ev["data"]["object"].get("object"), status=ev["data"]["object"].get("status"),
                t=sig.split(",")[0], body_sha=hashlib.sha256(body).hexdigest(), keys=list(ev.keys()))
            rec["duplicate"] = ev["id"] in seen
            code = 500 if fail_budget(ev["type"]) else 200
            if code == 200: seen.add(ev["id"])
        rec["returned"] = code
        open(LOG, "a").write(json.dumps(rec) + "\n")
        self.send_response(code); self.send_header("Content-Length", "0"); self.end_headers()
HTTPServer(("0.0.0.0", 9300), H).serve_forever()
PY
touch "$W/log.jsonl" "$W/fail"; chmod 777 "$W"; chmod 666 "$W/log.jsonl" "$W/fail"
docker rm -f stripe-recv >/dev/null 2>&1
docker run -d --name stripe-recv --network "$NET" --network-alias stripe-recv -v "$W:/w" \
  -e WHSEC_1="$STRIPE_MERCHANT_1_WHSEC" -e WHSEC_2="$STRIPE_MERCHANT_2_WHSEC" python:3.13-alpine python -I /w/recv.py >/dev/null || { echo "no se pudo iniciar el receptor"; exit 2; }
rlog() { python3 -I -c "
import sys,json
for l in open('$W/log.jsonl'):
    r=json.loads(l)
    if all(str(r.get(k))==v for k,v in (a.split('=',1) for a in sys.argv[1:])): print(l.strip())" "$@"; }
rcount() { rlog "$@" | awk 'END{print NR}'; }
waitfor() { # waitfor <n> k=v...  (hasta 45 s)
  local n=$1; shift; for _ in $(seq 1 45); do [ "$(rcount "$@")" -ge "$n" ] && return 0; sleep 1; done; return 1; }
post_recv() { docker exec stripe-recv python -I -c "
import urllib.request,sys
r=urllib.request.Request('http://localhost:9300/webhook/$1',data=sys.argv[2].encode(),headers={'Stripe-Signature':sys.argv[1]},method='POST')
try: print(urllib.request.urlopen(r).status)
except urllib.error.HTTPError as e: print(e.code)" "$2" "$3"; }
hmac_hex() { python3 -I -c "import hmac,hashlib,sys;print(hmac.new(sys.argv[1].encode(),(sys.argv[2]+'.'+sys.argv[3]).encode(),hashlib.sha256).hexdigest())" "$1" "$2" "$3"; }
sleep 2

# ---------------- cliente de la API ----------------
SK1=$STRIPE_MERCHANT_1_SK; RK1=$STRIPE_MERCHANT_1_RK; PK1=$STRIPE_MERCHANT_1_PK; SK2=$STRIPE_MERCHANT_2_SK
api() { # api <metodo> <ruta> <clave> [args curl...]  -> $CODE, cuerpo en $W/body, cabeceras en $W/hdr
  local m=$1 p=$2 k=$3; shift 3
  CODE=$(curl -s -o "$W/body" -D "$W/hdr" -w '%{http_code}' -X "$m" "$B/stripe$p" ${k:+-H "Authorization: Bearer $k"} "$@"); BODY=$(cat "$W/body"); }
hdr() { awk -v k="$(echo "$1" | tr A-Z a-z)" 'tolower($1)==k":"{sub(/\r/,"");print $2}' "$W/hdr"; }
form() { # form <extra> -> cuerpo form-urlencoded valido (claves anidadas)
  echo "mode=payment&success_url=http%3A%2F%2Flocalhost%2Fok%3Fcs%3D%7BCHECKOUT_SESSION_ID%7D&cancel_url=http%3A%2F%2Flocalhost%2Fcancel&client_reference_id=ORD-$RANDOM&metadata%5Bsku%5D=taza"\
"&line_items%5B0%5D%5Bprice_data%5D%5Bcurrency%5D=usd&line_items%5B0%5D%5Bprice_data%5D%5Bunit_amount%5D=1099&line_items%5B0%5D%5Bprice_data%5D%5Bproduct_data%5D%5Bname%5D=Taza"\
"&line_items%5B0%5D%5Bquantity%5D=2${1:-}"; }
newsession() { api POST /v1/checkout/sessions "$1" -H "Idempotency-Key: $(cat /proc/sys/kernel/random/uuid)" -d "$(form "${2:-}")"; }
pay() { # pay <url_checkout> <pan> -> deja en $LOC el Location (303) o en $W/page el HTML siguiente
  local url=$1 pan=$2 jar=$W/jar.$RANDOM; local path=${url#$B}; local base=${path%%\?*} t=${path#*t=}
  local csrf; csrf=$(curl -s -c "$jar" "$url" | sed -n 's/.*name="_csrf" value="\([^"]*\)".*/\1/p' | head -1)
  curl -s -b "$jar" -c "$jar" -o "$W/page" -D "$W/phdr" "$B$base/pay?t=$t" --data-urlencode "_csrf=$csrf" --data-urlencode "pan=$pan" \
    --data-urlencode "exp=12/34" --data-urlencode "cvv=123" --data-urlencode "name=Lab Test"
  LOC=$(awk 'tolower($1)=="location:"{sub(/\r/,"");print $2}' "$W/phdr"); JAR=$jar; CK=$base?t=$t; }
otp() { local csrf; csrf=$(sed -n 's/.*name="_csrf" value="\([^"]*\)".*/\1/p' "$W/page" | head -1)
  curl -s -b "$JAR" -c "$JAR" -o "$W/page" -D "$W/phdr" "$B${CK%%\?*}/3ds?t=${CK#*t=}" --data-urlencode "_csrf=$csrf" --data-urlencode "otp=$1"
  LOC=$(awk 'tolower($1)=="location:"{sub(/\r/,"");print $2}' "$W/phdr"); }

echo "== Autenticacion y cabeceras"
api POST /v1/checkout/sessions ""; chk "sin clave -> 401 invalid_request_error" "$CODE $(echo "$BODY" | J error.type)" "401 invalid_request_error"
api POST /v1/checkout/sessions "sk_test_lab_00000000deadbeefdeadbeefdeadbeefdeadbeef"; chk "clave falsa -> 401" "$CODE" 401
case "$BODY" in *deadbeefdeadbeef*) bad "el mensaje de error filtra la clave completa";; *) ok "mensaje de clave invalida enmascarado";; esac
api POST /v1/checkout/sessions "$PK1" -d "$(form)"; chk "pk_ en POST -> 401 secret_key_required" "$CODE $(echo "$BODY" | J error.code)" "401 secret_key_required"
api POST /v1/checkout/sessions "$RK1" -d "$(form)"; chk "rk_ (solo lectura) en POST -> 403" "$CODE" 403
api POST /v1/checkout/sessions "" -H "Authorization: Basic $(printf '%s:' "$SK1" | base64 -w0)" -H "Idempotency-Key: basic-$RANDOM" -d "$(form)"; chk "auth Basic (clave como usuario) -> 200" "$CODE" 200
api POST /v1/checkout/sessions "$SK1" -H "Stripe-Version: 2019-01-01" -d "$(form)"; chk "Stripe-Version distinta -> 400" "$CODE" 400
api POST /v1/checkout/sessions "$SK1" -H "Stripe-Version: 2026-11-18" -H 'Content-Type: application/json' -d '{"mode":"payment"}'; chk "cuerpo JSON -> 400" "$CODE" 400
api GET /v1/nope "$SK1"; chk "ruta desconocida -> 404 formato Stripe" "$CODE $(echo "$BODY" | J error.type)" "404 invalid_request_error"

echo "== Validacion (errores con error{type,code,message,param})"
api POST /v1/checkout/sessions "$SK1" -d "success_url=http%3A%2F%2Flocalhost%2Fok"; chk "falta mode -> parameter_missing/mode" "$(echo "$BODY" | J error.code)/$(echo "$BODY" | J error.param)" "parameter_missing/mode"
api POST /v1/checkout/sessions "$SK1" -d "$(form '&bogus=1')"; chk "parametro desconocido -> parameter_unknown" "$(echo "$BODY" | J error.code)" parameter_unknown
api POST /v1/checkout/sessions "$SK1" -d "$(form | sed 's#localhost%2Fok#evil.example%2Fok#; s#http%3A%2F%2Flocalhost%2Fok#http%3A%2F%2Fevil.example%2Fok#')"; chk "success_url a host no registrado -> url_invalid/success_url" "$(echo "$BODY" | J error.code)/$(echo "$BODY" | J error.param)" "url_invalid/success_url"
api POST /v1/checkout/sessions "$SK1" -d "$(form "&expires_at=$(( $(date +%s) + 600 ))")"; chk "expires_at < 30 min -> 400 param expires_at" "$CODE/$(echo "$BODY" | J error.param)" "400/expires_at"
api POST /v1/checkout/sessions "$SK1" -d "$(form "&expires_at=$(( $(date +%s) + 90000 ))")"; chk "expires_at > 24 h -> 400" "$CODE" 400
api POST /v1/checkout/sessions "$SK1" -d "$(form | sed 's/unit_amount%5D=1099/unit_amount%5D=abc/')"; chk "unit_amount no entero -> parameter_invalid_integer" "$(echo "$BODY" | J error.code)" parameter_invalid_integer
api POST /v1/checkout/sessions "$SK1" -d "$(form '&mode=setup')"; chk "parametro duplicado -> 400" "$CODE" 400

echo "== Crear Checkout Session e idempotencia"
K="idem-$RANDOM-$RANDOM"; EXP=$(( $(date +%s) + 7200 ))
api POST /v1/checkout/sessions "$SK1" -H "Idempotency-Key: $K" -d "$(F=$(form "&expires_at=$EXP"); echo "$F")"; CS=$(echo "$BODY" | J id); FIRST=$BODY
chk "crea sesion -> 200 object checkout.session" "$CODE $(echo "$BODY" | J object)" "200 checkout.session"
chk "id cs_test_" "$(echo "$CS" | awk '/^cs_test_[A-Za-z0-9]+$/{print "ok"}')" ok
chk "status open / payment_status unpaid" "$(echo "$BODY" | J status)/$(echo "$BODY" | J payment_status)" open/unpaid
chk "amount_total = 2 x 1099" "$(echo "$BODY" | J amount_total)" 2198
chk "expires_at respeta el pedido" "$(echo "$BODY" | J expires_at)" "$EXP"
chk "success_url conserva {CHECKOUT_SESSION_ID}" "$(echo "$BODY" | J success_url | awk '/%7BCHECKOUT_SESSION_ID%7D|\{CHECKOUT_SESSION_ID\}/{print "ok"}')" ok
chk "url apunta a la pagina alojada del nucleo" "$(echo "$BODY" | J url | awk -v b="$B/checkout/" 'index($0,b)==1{print "ok"}')" ok
chk "Stripe-Version de respuesta fijada" "$(hdr Stripe-Version)" 2026-11-18.endive
chk "metadata reflejada" "$(echo "$BODY" | J metadata.sku)" taza
URL=$(echo "$BODY" | J url)
api POST /v1/checkout/sessions "$SK1" -H "Idempotency-Key: $K" -d "$(form "&expires_at=$EXP" | sed 's/client_reference_id=[^&]*/client_reference_id=X/')"; chk "misma clave, otros parametros -> 400 idempotency_error" "$CODE $(echo "$BODY" | J error.type)" "400 idempotency_error"
# repetir EXACTAMENTE el mismo cuerpo: recuperar el cuerpo original usando un fichero
BODY1=$(form "&expires_at=$EXP"); K2="idem2-$RANDOM-$RANDOM"
api POST /v1/checkout/sessions "$SK1" -H "Idempotency-Key: $K2" -d "$BODY1"; A=$(echo "$BODY" | J id)
api POST /v1/checkout/sessions "$SK1" -H "Idempotency-Key: $K2" -d "$BODY1"; chk "misma clave y cuerpo -> misma sesion + Idempotent-Replayed" "$(echo "$BODY" | J id)/$(hdr Idempotent-Replayed)" "$A/true"
api POST /v1/checkout/sessions "$SK2" -H "Idempotency-Key: $K2" -d "$BODY1"; [ "$(echo "$BODY" | J id)" != "$A" ] && ok "la clave de idempotencia es por comercio" || bad "clave de idempotencia compartida entre comercios"
api POST /v1/checkout/sessions "$SK1" -H "Idempotency-Key: $(printf 'k%.0s' $(seq 1 256))" -d "$(form)"; chk "Idempotency-Key > 255 -> 400" "$CODE" 400

echo "== Consulta y aislamiento entre comercios"
api GET "/v1/checkout/sessions/$CS" "$SK1"; chk "dueno consulta -> 200" "$CODE $(echo "$BODY" | J id)" "200 $CS"
api GET "/v1/checkout/sessions/$CS?expand%5B%5D=line_items" "$SK1"; chk "expand[]=line_items" "$(echo "$BODY" | J line_items.data | python3 -I -c 'import sys,json;print(json.load(sys.stdin)[0]["quantity"])')" 2
api GET "/v1/checkout/sessions/$CS" "$SK2"; OTHER="$CODE $BODY"
FAKE=cs_test_$(printf 'a%.0s' $(seq 1 20)); api GET "/v1/checkout/sessions/$FAKE" "$SK2"; MISSING="$CODE $BODY"
chk "sesion de otro comercio -> 404 resource_missing" "$(echo "$OTHER" | awk '{print $1}')" 404
chk "otro comercio == inexistente (misma forma)" "$(echo "$OTHER" | sed "s/$CS/ID/g")" "$(echo "$MISSING" | sed "s/$FAKE/ID/g")"
api GET "/v1/checkout/sessions/$CS" "$RK1"; chk "rk_ puede leer -> 200" "$CODE" 200
api GET "/v1/checkout/sessions/$CS" "$PK1"; chk "pk_ no puede leer sesiones -> 401" "$CODE" 401
api POST "/v1/checkout/sessions/$CS/expire" "$SK2"; chk "expirar sesion ajena -> 404" "$CODE" 404

echo "== Pago en la pagina alojada (4242...) y eventos"
pay "$URL" 4242424242424242
SUCC="http://localhost/ok?cs=$CS"
chk "redireccion a success_url con id sustituido" "$LOC" "$SUCC"
api GET "/v1/checkout/sessions/$CS" "$SK1"; chk "sesion complete/paid" "$(echo "$BODY" | J status)/$(echo "$BODY" | J payment_status)" complete/paid
PI=$(echo "$BODY" | J payment_intent); chk "payment_intent pi_" "$(echo "$PI" | awk '/^pi_/{print "ok"}')" ok; [ "$(echo "$BODY" | J url)" = "" ] && ok "url nula tras completar" || bad "url presente tras completar"
api GET "/v1/payment_intents/$PI" "$SK1"; chk "PaymentIntent succeeded" "$CODE $(echo "$BODY" | J status)/$(echo "$BODY" | J amount_received)" "200 succeeded/2198"
SECRET=$(echo "$BODY" | J client_secret)
api GET "/v1/payment_intents/$PI?client_secret=$SECRET" "$PK1"; chk "pk_ + client_secret -> 200" "$CODE" 200
api GET "/v1/payment_intents/$PI?client_secret=pi_x_secret_wrong" "$PK1"; chk "pk_ + client_secret erroneo -> 401" "$CODE" 401
api GET "/v1/payment_intents/$PI" "$SK2"; chk "PaymentIntent de otro comercio -> 404" "$CODE $(echo "$BODY" | J error.code)" "404 resource_missing"
waitfor 1 merchant=1 type=checkout.session.completed obj_id="$CS" sig_ok=True; chk "webhook checkout.session.completed recibido (firma valida)" "$(rcount merchant=1 type=checkout.session.completed obj_id="$CS" sig_ok=True)" 1
waitfor 1 merchant=1 type=payment_intent.succeeded obj_id="$PI" sig_ok=True; chk "webhook payment_intent.succeeded recibido (firma valida)" "$(rcount merchant=1 type=payment_intent.succeeded obj_id="$PI" sig_ok=True)" 1
R=$(rlog merchant=1 type=checkout.session.completed obj_id="$CS" | head -1)
chk "Event: api_version / livemode / object" "$(echo "$R" | J api_version)/$(echo "$R" | J livemode)/$(echo "$R" | J obj)" "2026-11-18.endive/False/checkout.session"
chk "Event: campos id,object,api_version,created,data,livemode,pending_webhooks,request,type" "$(echo "$R" | J keys)" '["id", "object", "api_version", "created", "data", "livemode", "pending_webhooks", "request", "type"]'
chk "Content-Type JSON y sin v0/otros esquemas" "$(echo "$R" | J ct)" "application/json; charset=utf-8"
chk "el otro comercio no recibio nada de esta sesion" "$(rcount merchant=2 obj_id="$CS")" 0

echo "== Receptor independiente: firma falsa, replay, duplicados"
EVB='{"id":"evt_forjado","object":"event","type":"payment_intent.succeeded","data":{"object":{"id":"pi_x","object":"payment_intent","status":"succeeded"}}}'
NOW=$(date +%s)
chk "firma falsa -> 400" "$(post_recv 1 "t=$NOW,v1=$(printf 'a%.0s' $(seq 1 64))" "$EVB")" 400
chk "sin cabecera valida -> 400" "$(post_recv 1 "v1=abc" "$EVB")" 400
chk "firma con otro secreto -> 400" "$(post_recv 1 "t=$NOW,v1=$(hmac_hex whsec_otro $NOW "$EVB")" "$EVB")" 400
chk "firma valida con clave DECODIFICADA (sin whsec_) -> 400 (la clave es la cadena completa)" "$(post_recv 1 "t=$NOW,v1=$(hmac_hex "${STRIPE_MERCHANT_1_WHSEC#whsec_}" $NOW "$EVB")" "$EVB")" 400
OLD=$((NOW-1000)); chk "replay con marca antigua (firma valida) -> 400" "$(post_recv 1 "t=$OLD,v1=$(hmac_hex "$STRIPE_MERCHANT_1_WHSEC" $OLD "$EVB")" "$EVB")" 400
chk "firma valida -> 200" "$(post_recv 1 "t=$NOW,v1=$(hmac_hex "$STRIPE_MERCHANT_1_WHSEC" $NOW "$EVB")" "$EVB")" 200
post_recv 1 "t=$NOW,v1=$(hmac_hex "$STRIPE_MERCHANT_1_WHSEC" $NOW "$EVB")" "$EVB" >/dev/null
chk "reenvio del mismo evento detectado como duplicado (dedupe por id)" "$(rcount event_id=evt_forjado duplicate=True)" 1

echo "== 3DS (4000002500003155): requires_action -> succeeded"
newsession "$SK1"; CS3=$(echo "$BODY" | J id); pay "$(echo "$BODY" | J url)" 4000002500003155
api GET "/v1/checkout/sessions/$CS3" "$SK1"; PI3=$(echo "$BODY" | J payment_intent); chk "sesion sigue open durante el reto" "$(echo "$BODY" | J status)" open
api GET "/v1/payment_intents/$PI3" "$SK1"; chk "PI requires_action + next_action.redirect_to_url" "$(echo "$BODY" | J status)/$(echo "$BODY" | J next_action.type)" "requires_action/redirect_to_url"
otp 123456; api GET "/v1/payment_intents/$PI3" "$SK1"; chk "tras OTP correcto PI succeeded" "$(echo "$BODY" | J status)" succeeded

echo "== 3DS fallido y rechazos"
newsession "$SK1"; CS4=$(echo "$BODY" | J id); pay "$(echo "$BODY" | J url)" 4000002500003155; otp 000000; otp 000000; otp 000000
api GET "/v1/checkout/sessions/$CS4" "$SK1"; PI4=$(echo "$BODY" | J payment_intent); chk "3DS fallido: sesion expired/unpaid" "$(echo "$BODY" | J status)/$(echo "$BODY" | J payment_status)" expired/unpaid
api GET "/v1/payment_intents/$PI4" "$SK1"; chk "PI requires_payment_method + payment_intent_authentication_failure" "$(echo "$BODY" | J status)/$(echo "$BODY" | J last_payment_error.code)" "requires_payment_method/payment_intent_authentication_failure"
waitfor 1 merchant=1 type=payment_intent.payment_failed obj_id="$PI4" sig_ok=True; chk "evento payment_intent.payment_failed" "$(rcount merchant=1 type=payment_intent.payment_failed obj_id="$PI4" sig_ok=True)" 1
newsession "$SK1"; CS5=$(echo "$BODY" | J id); pay "$(echo "$BODY" | J url)" 4000000000009995
api GET "/v1/checkout/sessions/$CS5" "$SK1"; PI5=$(echo "$BODY" | J payment_intent)
api GET "/v1/payment_intents/$PI5" "$SK1"; chk "fondos insuficientes -> card_declined/insufficient_funds" "$(echo "$BODY" | J last_payment_error.code)/$(echo "$BODY" | J last_payment_error.decline_code)/$(echo "$BODY" | J last_payment_error.type)" "card_declined/insufficient_funds/card_error"
newsession "$SK1"; CS8=$(echo "$BODY" | J id); pay "$(echo "$BODY" | J url)" 4000000000000069
api GET "/v1/checkout/sessions/$CS8" "$SK1"; api GET "/v1/payment_intents/$(echo "$BODY" | J payment_intent)" "$SK1"; chk "tarjeta caducada -> expired_card" "$(echo "$BODY" | J last_payment_error.code)" expired_card

echo "== Expirar sesion (POST .../expire)"
newsession "$SK1"; CS6=$(echo "$BODY" | J id); URL6=$(echo "$BODY" | J url)
api POST "/v1/checkout/sessions/$CS6/expire" "$RK1"; chk "expire con rk_ -> 403" "$CODE" 403
api POST "/v1/checkout/sessions/$CS6/expire" "$SK1" -H "Idempotency-Key: exp-$RANDOM"; chk "expire -> status expired, url nula" "$CODE $(echo "$BODY" | J status) [$(echo "$BODY" | J url)]" "200 expired []"
api POST "/v1/checkout/sessions/$CS6/expire" "$SK1"; chk "expire de sesion ya expirada -> 400" "$CODE" 400
waitfor 1 merchant=1 type=checkout.session.expired obj_id="$CS6" sig_ok=True; chk "evento checkout.session.expired" "$(rcount merchant=1 type=checkout.session.expired obj_id="$CS6" sig_ok=True)" 1
pay "$URL6" 4242424242424242; ok "intento de pago sobre sesion expirada ejecutado (se verifica el estado por API)"
api GET "/v1/checkout/sessions/$CS6" "$SK1"; chk "sigue expired/unpaid tras intentar pagar" "$(echo "$BODY" | J status)/$(echo "$BODY" | J payment_status)" expired/unpaid

echo "== Reintentos del webhook (receptor falla 2 veces; backoff de prueba 4,8,12 s)"
echo "checkout.session.completed:2" > "$W/fail"
newsession "$SK1"; CS7=$(echo "$BODY" | J id); pay "$(echo "$BODY" | J url)" 4242424242424242
waitfor 3 merchant=1 type=checkout.session.completed obj_id="$CS7" || true
chk "3 entregas del mismo evento (500, 500, 200)" "$(rlog merchant=1 type=checkout.session.completed obj_id="$CS7" | python3 -I -c 'import sys,json;print([json.loads(l)["returned"] for l in sys.stdin])')" "[500, 500, 200]"
chk "mismo id de evento y mismo cuerpo en cada reintento" "$(rlog merchant=1 type=checkout.session.completed obj_id="$CS7" | python3 -I -c 'import sys,json;r=[json.loads(l) for l in sys.stdin];print(len({x["event_id"] for x in r}),len({x["body_sha"] for x in r}))')" "1 1"
chk "marca de tiempo (t) fresca en cada reintento" "$(rlog merchant=1 type=checkout.session.completed obj_id="$CS7" | python3 -I -c 'import sys,json;r=[json.loads(l) for l in sys.stdin];print(len({x["t"] for x in r})>1)')" True
sleep 14; chk "tras 2xx no hay mas entregas" "$(rcount merchant=1 type=checkout.session.completed obj_id="$CS7")" 3

echo "== Secretos en logs"
LOGS="$( (cd "$D" && docker compose -f docker-compose.yml -f override.yml logs --no-log-prefix core edge 2>&1); cat "$D"/logs/*.json "$D"/logs/*.log 2>/dev/null)"
for s in "$STRIPE_MERCHANT_1_SK" "$STRIPE_MERCHANT_1_RK" "$STRIPE_MERCHANT_1_PK" "$STRIPE_MERCHANT_1_WHSEC" "$STRIPE_MERCHANT_2_SK" "$SECRET" 4242424242424242 4000000000009995; do
  case "$LOGS" in *"$s"*) bad "aparece en logs: ${s:0:14}...";; *) ok "no aparece en logs: ${s:0:14}...";; esac; done
case "$LOGS" in *auth_failed*) ok "evento auth_failed registrado";; *) bad "falta evento auth_failed";; esac
case "$LOGS" in *stripe_session_created*) ok "evento stripe_session_created registrado";; *) bad "falta stripe_session_created";; esac
echo; echo "Resultado: $pass OK, $fail fallos"; [ $fail -eq 0 ]

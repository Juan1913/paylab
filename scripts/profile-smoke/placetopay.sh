#!/usr/bin/env bash
# Prueba de humo del perfil placetopay (WebCheckout) contra un stack aislado vivo (dev-stack.sh up placetopay 18101 ...).
#   uso: scripts/profile-smoke/placetopay.sh [nombre-stack=placetopay] [puerto=18101]
# El receptor de notificaciones es INDEPENDIENTE del Java (Python): verifica la firma segun la ficha y registra lo recibido.
set -uo pipefail
NAME=${1:-placetopay}; PORT=${2:-18101}; D="${DEV_STACKS_DIR:-/tmp/paylab-dev}/$NAME"
B=http://localhost:$PORT; NET=paylab-$NAME"_app"; DB=paylab-$NAME-db-1; CORE=paylab-$NAME-core-1; RX=ptp-receiver
set -a; . "$D/.env"; set +a
pass=0; fail=0
ok()  { echo "  PASS  $1"; pass=$((pass+1)); }
bad() { echo "  FAIL  $1"; fail=$((fail+1)); }
chk() { [ "$2" = "$3" ] && ok "$1" || bad "$1 (esperado '$3', obtenido '$2')"; }
jq_() { python3 -I -c "import sys,json
d=json.load(sys.stdin)
for k in sys.argv[1].split('.'):
    d = d[int(k)] if isinstance(d,list) else (d.get(k) if isinstance(d,dict) else None)
print('null' if d is None else d)" "$1"; }

# ---- Receptor independiente (Python, sin reutilizar el Java) ----
RXD=$(mktemp -d); trap 'docker rm -f $RX >/dev/null 2>&1; rm -rf "$RXD"' EXIT
cat > "$RXD/receiver.py" <<'PY'
import hashlib, hmac, json, os, sys
from http.server import BaseHTTPRequestHandler, HTTPServer
SECRETS = {"1": os.environ["PTP_SECRET_1"], "2": os.environ["PTP_SECRET_2"]}
seen = set()
def log(**kw): print("RX " + json.dumps(kw), flush=True)
class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_GET(self):  # destino de returnUrl del navegador
        self.send_response(200); self.end_headers(); self.wfile.write(b"return")
    def do_POST(self):
        n = self.path.rsplit("/", 1)[-1]
        raw = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        try:
            d = json.loads(raw); rid = d["requestId"]; st = d["status"]; sig = d["signature"]; ref = d["reference"]
            assert isinstance(rid, int)
            if sig.startswith("sha256:"): alg, rec = hashlib.sha256, sig[7:]
            else: alg, rec = hashlib.sha1, sig   # sin prefijo = SHA-1 (deprecado)
            gen = alg((str(rid) + st["status"] + st["date"] + SECRETS[n]).encode()).hexdigest()
            valid = hmac.compare_digest(gen, rec)
        except Exception as e:
            log(event="malformed", merchant=n); self.send_response(400); self.end_headers(); return
        if not valid:
            log(event="bad_signature", merchant=n, requestId=rid); self.send_response(401); self.end_headers(); return
        dup = sig in seen; seen.add(sig)
        log(event="replay" if dup else "notification", merchant=n, requestId=rid, reference=ref,
            status=st["status"], reason=st["reason"], date=st["date"], prefix=sig.split(":")[0] if ":" in sig else "none", raw=raw.decode())
        code = 500 if ref.startswith("FAIL-") else 200   # para probar que el nucleo NO reintenta
        self.send_response(code); self.end_headers()
HTTPServer(("0.0.0.0", 9300), H).serve_forever()
PY
docker rm -f $RX >/dev/null 2>&1
docker run -d --rm --name $RX --network "$NET" --network-alias $RX -e PTP_SECRET_1="$PLACETOPAY_1_SECRET" -e PTP_SECRET_2="$PLACETOPAY_2_SECRET" \
  -v "$RXD/receiver.py:/r/receiver.py:ro" python:3.13-alpine python -I /r/receiver.py >/dev/null || { echo "no se pudo iniciar el receptor"; exit 1; }
sleep 2
rxlog() { docker logs $RX 2>&1 | awk '/^RX /{sub(/^RX /,""); print}'; }
rxcount() { rxlog | python3 -I -c "
import sys,json
n=0
for l in sys.stdin:
    d=json.loads(l)
    if d.get('requestId')==int(sys.argv[1]) and d['event']==sys.argv[2]: n+=1
print(n)" "$1" "$2"; }
rxfield() { rxlog | python3 -I -c "
import sys,json
for l in sys.stdin:
    d=json.loads(l)
    if d.get('requestId')==int(sys.argv[1]) and d['event']=='notification': print(d.get(sys.argv[2])); break" "$1" "$2"; }
waitrx() { for i in $(seq 1 20); do [ "$(rxcount $1 $2)" -ge 1 ] && return 0; sleep 1; done; return 1; }

# ---- Cliente WebCheckout (independiente: tranKey = Base64(SHA-256(nonce_crudo+seed+secretKey))) ----
# ptp PATH LOGIN SECRET 'json-sin-auth' [desfase_seed_s] [nonce_crudo]  -> imprime "cuerpo\nHTTP"
ptp() {
  local body; body=$(python3 -I -c "
import sys,json,hashlib,base64,os,datetime
path,login,secret,extra,off,nonce=sys.argv[1:7]
seed=(datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=-5)))+datetime.timedelta(seconds=int(off))).isoformat(timespec='seconds')
raw=(nonce or base64.b16encode(os.urandom(8)).decode()).encode()
tk=base64.b64encode(hashlib.sha256(raw+seed.encode()+secret.encode()).digest()).decode()
d=json.loads(extra); d['auth']={'login':login,'tranKey':tk,'nonce':base64.b64encode(raw).decode(),'seed':seed}
print(json.dumps(d))" "$1" "$2" "$3" "${4:-\{\}}" "${5:-0}" "${6:-}")
  curl -s -w '\n%{http_code}' -X POST "$B$1" -H 'Content-Type: application/json' -d "$body"
}
body_() { printf '%s' "$1" | sed '$d'; }
code_() { printf '%s' "$1" | tail -n1; }
L1=$PLACETOPAY_1_LOGIN; S1=$PLACETOPAY_1_SECRET; L2=$PLACETOPAY_2_LOGIN; S2=$PLACETOPAY_2_SECRET
RET="http://ptp-receiver:9300/return"
mk() { # mk login secret reference [extra-json-fields]
  ptp /placetopay/api/session "$1" "$2" "{\"payment\":{\"reference\":\"$3\",\"description\":\"Prueba\",\"amount\":{\"currency\":\"COP\",\"total\":${4:-100}}},\"returnUrl\":\"$RET\",\"cancelUrl\":\"http://ptp-receiver:9300/cancel\",\"ipAddress\":\"127.0.0.1\",\"userAgent\":\"smoke\",\"locale\":\"es_CO\"${5:+,$5}}"; }
pay() { # pay processUrl pan -> Location de la redireccion final
  local U=${1/http:\/\/localhost:$PORT/$B} CJ; CJ=$(mktemp)
  local P=${U%%\?*} T=${U#*t=}
  local C; C=$(curl -s -c "$CJ" -b "$CJ" "$U" | python3 -I -c "import sys,re; m=re.search(r'name=\"_csrf\"[^>]*value=\"([^\"]+)\"|value=\"([^\"]+)\"[^>]*name=\"_csrf\"', sys.stdin.read()); print((m.group(1) or m.group(2)) if m else '')")
  curl -s -o /dev/null -D- -c "$CJ" -b "$CJ" -X POST "$P/pay?t=$T" --data-urlencode "pan=$2" --data-urlencode "exp=12/30" --data-urlencode "cvv=123" --data-urlencode "name=Test User" --data-urlencode "_csrf=$C" \
    | awk 'tolower($1)=="location:"{print $2}' | tr -d '\r'; rm -f "$CJ"; }
psql_() { docker exec $DB psql -U "$POSTGRES_USER" -d paylab -tAc "$1" | tr -d '\r'; }

echo "== Autenticacion (auth{login,tranKey,nonce,seed})"
R=$(mk $L1 $S1 "SMK-$RANDOM$RANDOM"); chk "crear sesion con auth valida -> 200" "$(code_ "$R")" 200
chk "status OK / reason PC" "$(body_ "$R" | jq_ status.status)/$(body_ "$R" | jq_ status.reason)" "OK/PC"
RID=$(body_ "$R" | jq_ requestId); PU=$(body_ "$R" | jq_ processUrl)
chk "requestId entero grande no secuencial (>=10^12)" "$(python3 -I -c "print(int('$RID')>=10**12 and int('$RID')<2**53)")" True
RID_B=$(body_ "$(mk $L1 $S1 "SMK-$RANDOM$RANDOM")" | jq_ requestId)
chk "dos requestId consecutivos no son consecutivos" "$(python3 -I -c "print(abs(int('$RID_B')-int('$RID'))>1000)")" True
chk "processUrl apunta a la pagina alojada del nucleo" "$(echo "$PU" | awk -v p="$B/checkout/" 'index($0,p)==1{print "si"}')" si
R=$(ptp /placetopay/api/session $L1 "wrong-secret" '{}'); chk "tranKey incorrecto -> 401 'Authentication failed 102'" "$(code_ "$R") $(body_ "$R" | jq_ status.message)" "401 Authentication failed 102"
R=$(ptp /placetopay/api/session lab_ptp_noexiste $S1 '{}'); chk "login inexistente -> 101" "$(body_ "$R" | jq_ status.message)" "Authentication failed 101"
R=$(ptp /placetopay/api/session $L1 $S1 '{}' -400); chk "seed 400 s en el pasado -> 103" "$(body_ "$R" | jq_ status.message)" "Authentication failed 103"
R=$(ptp /placetopay/api/session $L1 $S1 '{}' 400); chk "seed 400 s en el futuro -> 103" "$(body_ "$R" | jq_ status.message)" "Authentication failed 103"
R=$(curl -s -X POST $B/placetopay/api/session -H 'Content-Type: application/json' -d '{"payment":{}}'); chk "sin auth -> 100" "$(echo "$R" | jq_ status.message)" "Authentication failed 100"
echo "  (pausa 35 s: el limite de 10 fallos de auth/min por IP es parte del producto)"; sleep 35
R=$(curl -s -X POST $B/placetopay/api/session -d '{"auth":{}}'); chk "sin Content-Type JSON -> Malformed authentication" "$(echo "$R" | jq_ status.message)" "Malformed authentication"
# anti-replay: mismo nonce dos veces (endurecimiento de laboratorio)
N="replay-$RANDOM$RANDOM"
R1=$(ptp /placetopay/api/session/$RID $L1 $S1 '{}' 0 "$N"); R2=$(ptp /placetopay/api/session/$RID $L1 $S1 '{}' 0 "$N")
chk "nonce nuevo -> 200" "$(code_ "$R1")" 200; chk "nonce reutilizado -> 401" "$(code_ "$R2")" 401

echo "== Consulta, validaciones y aislamiento entre comercios"
R=$(ptp /placetopay/api/session/$RID $L1 $S1 '{}'); chk "consulta -> PENDING/PT" "$(body_ "$R" | jq_ status.status)/$(body_ "$R" | jq_ status.reason)" "PENDING/PT"
chk "consulta devuelve requestId numerico y request.returnUrl" "$(body_ "$R" | jq_ requestId) $(body_ "$R" | jq_ request.returnUrl)" "$RID $RET"
R2=$(ptp /placetopay/api/session/$RID $L2 $S2 '{}'); RX404=$(ptp /placetopay/api/session/4999999999999 $L2 $S2 '{}')
strip() { body_ "$1" | python3 -I -c "import sys,json; d=json.load(sys.stdin); d['status'].pop('date',None); print(json.dumps(d,sort_keys=True))"; }
chk "comercio 2 consulta sesion de comercio 1 -> 404" "$(code_ "$R2")" 404
chk "...identico a una inexistente (mismo cuerpo y codigo)" "$(strip "$R2") $(code_ "$R2")" "$(strip "$RX404") $(code_ "$RX404")"
R2=$(ptp /placetopay/api/session/$RID/cancel $L2 $S2 '{}'); chk "comercio 2 cancela sesion de comercio 1 -> 404" "$(code_ "$R2")" 404
R=$(ptp /placetopay/api/session/abc $L1 $S1 '{}'); chk "requestId no numerico -> 404 uniforme" "$(code_ "$R")" 404
R=$(ptp /placetopay/api/session $L1 $S1 "{\"payment\":{\"reference\":\"R$RANDOM\",\"amount\":{\"currency\":\"COP\",\"total\":100}},\"returnUrl\":\"http://evil.example/steal\",\"ipAddress\":\"127.0.0.1\",\"userAgent\":\"x\"}")
chk "returnUrl a host no registrado (open redirect) -> 400 request_not_valid" "$(code_ "$R") $(body_ "$R" | jq_ status.reason)" "400 request_not_valid"
R=$(mk $L1 $S1 "R$RANDOM" 100 "\"expiration\":\"$(python3 -I -c "import datetime;print((datetime.datetime.now(datetime.timezone.utc)+datetime.timedelta(minutes=2)).isoformat())")\""); chk "expiration < 5 min -> 400" "$(code_ "$R")" 400
R=$(mk $L1 $S1 "R$RANDOM" 100 '"notificationUrl":"http://evil.example/hook"'); chk "notificationUrl a host no registrado -> 400" "$(code_ "$R")" 400
R=$(mk $L1 $S1 "R$RANDOM" 100 '"notificationUrl":"http://ptp-receiver:9300/otra"'); chk "notificationUrl con host registrado -> 200 (se usa SIEMPRE la registrada)" "$(code_ "$R")" 200
R=$(mk $L1 $S1 "R$RANDOM" -5); chk "monto negativo -> 400" "$(code_ "$R")" 400
R=$(mk $L1 $S1 "R$RANDOM" 100.555); chk "mas de 2 decimales -> 400" "$(code_ "$R")" 400
R=$(mk $L1 $S1 "$(printf 'x%.0s' {1..33})"); chk "reference > 32 -> 400" "$(code_ "$R")" 400
R=$(curl -s -w '\n%{http_code}' -X POST $B/placetopay/api/session -H 'Content-Type: application/json' -d '{"auth":{"login":"a","tranKey":"b","nonce":"YQ==","seed":"s"},"auth":{"login":"c","tranKey":"d","nonce":"YQ==","seed":"s"}}'); chk "claves JSON duplicadas (auth x2) -> 401" "$(code_ "$R")" 401

echo "== Pago en la pagina alojada y estado final"
LOC=$(pay "$PU" 4242424242424242)
chk "retorno al comercio SIN estado en la URL (informativo)" "$LOC" "$RET"
R=$(ptp /placetopay/api/session/$RID $L1 $S1 '{}')
chk "consulta -> APPROVED/00" "$(body_ "$R" | jq_ status.status)/$(body_ "$R" | jq_ status.reason)" "APPROVED/00"
chk "payment[0] APPROVED, lastDigits 4242" "$(body_ "$R" | jq_ payment.0.status.status)/$(body_ "$R" | jq_ payment.0.processorFields.0.value)" "APPROVED/4242"
chk "no expone PAN completo" "$(body_ "$R" | grep -c 4242424242424242 || true)" 0

echo "== Notificacion (receptor independiente)"
waitrx "$RID" notification && ok "notificacion recibida con firma VALIDA (sha256:hex)" || bad "no llego notificacion valida"
chk "estado notificado APPROVED/00 y prefijo sha256" "$(rxfield $RID status)/$(rxfield $RID reason)/$(rxfield $RID prefix)" "APPROVED/00/sha256"
# falsificacion y replay contra el receptor (verifica la logica del receptor y el formato)
post_rx() { docker exec $RX python -I -c "
import urllib.request,urllib.error,sys
r=urllib.request.Request('http://localhost:9300/notify/'+sys.argv[2],data=sys.argv[1].encode(),method='POST')
try: print(urllib.request.urlopen(r).status)
except urllib.error.HTTPError as e: print(e.code)" "$1" "$2"; }
FORGED='{"status":{"status":"APPROVED","reason":"00","message":"x","date":"2026-01-01T00:00:00-05:00"},"requestId":4999999999999,"reference":"X","signature":"sha256:0000000000000000000000000000000000000000000000000000000000000000"}'
chk "notificacion con firma falsa -> el receptor responde 401" "$(post_rx "$FORGED" 1)" 401
GENUINE=$(rxfield $RID raw)
TAMPER=$(python3 -I -c "import sys,json; d=json.loads(sys.argv[1]); d['status']['status']='REJECTED'; print(json.dumps(d))" "$GENUINE")
chk "notificacion genuina alterada (status cambiado) -> 401" "$(post_rx "$TAMPER" 1)" 401
chk "firma del comercio 1 no vale para el comercio 2 -> 401" "$(post_rx "$GENUINE" 2)" 401
sleep 8
chk "SIN reintentos: una sola entrega por requestId" "$(rxcount $RID notification)" 1
chk "ninguna entrega duplicada del nucleo (replay=0)" "$(rxcount $RID replay)" 0
post_rx "$GENUINE" 1 >/dev/null
chk "reenvio de la misma firma -> replay detectado por el receptor" "$(rxcount $RID replay)" 1

echo "== Rechazo, cancelacion y expiracion"
R=$(mk $L1 $S1 "SMK-D$RANDOM"); RID2=$(body_ "$R" | jq_ requestId); LOC=$(pay "$(body_ "$R" | jq_ processUrl)" 4000000000000002)
R=$(ptp /placetopay/api/session/$RID2 $L1 $S1 '{}'); chk "tarjeta rechazada -> REJECTED/XN" "$(body_ "$R" | jq_ status.status)/$(body_ "$R" | jq_ status.reason)" "REJECTED/XN"
waitrx "$RID2" notification && chk "notificacion REJECTED" "$(rxfield $RID2 status)" REJECTED || bad "sin notificacion de rechazo"
R=$(mk $L1 $S1 "SMK-C$RANDOM"); RID3=$(body_ "$R" | jq_ requestId)
R=$(ptp /placetopay/api/session/$RID3/cancel $L1 $S1 '{}'); chk "cancelar -> 200 OK y sesion REJECTED/MC" "$(code_ "$R") $(body_ "$R" | jq_ status.status) $(body_ "$R" | jq_ session.status.status)/$(body_ "$R" | jq_ session.status.reason)" "200 OK REJECTED/MC"
R=$(ptp /placetopay/api/session/$RID3/cancel $L1 $S1 '{}'); chk "cancelar de nuevo -> 400 ACTION NOT ALLOWED" "$(code_ "$R") $(body_ "$R" | jq_ status.message)" "400 ACTION NOT ALLOWED"
waitrx "$RID3" notification && chk "notificacion de cancelacion MC" "$(rxfield $RID3 reason)" MC || bad "sin notificacion de cancelacion"
R=$(ptp /placetopay/api/session/$RID $L1 $S1 '{}'); R=$(ptp /placetopay/api/session/$RID/cancel $L1 $S1 '{}'); chk "cancelar sesion APPROVED -> 400" "$(code_ "$R")" 400
R=$(mk $L1 $S1 "SMK-E$RANDOM"); RID4=$(body_ "$R" | jq_ requestId)
psql_ "UPDATE payment_sessions SET expires_at=now()-interval '1 minute' WHERE id=(SELECT session_id FROM provider_refs WHERE profile='placetopay' AND ref='$RID4')" >/dev/null
R=$(ptp /placetopay/api/session/$RID4 $L1 $S1 '{}'); chk "sesion vencida -> REJECTED" "$(body_ "$R" | jq_ status.status)" REJECTED
R=$(mk $L1 $S1 "SMK-X$RANDOM"); RID5=$(body_ "$R" | jq_ requestId)
chk "expiracion por defecto ~30 min" "$(body_ "$(ptp /placetopay/api/session/$RID5 $L1 $S1 '{}')" | jq_ request.expiration | python3 -I -c "
import sys,datetime
e=datetime.datetime.fromisoformat(sys.stdin.read().strip()); d=(e-datetime.datetime.now(datetime.timezone.utc)).total_seconds()/60
print(29<=d<=31)")" True

echo "== Politica de entrega: SIN reintentos"
R=$(mk $L1 $S1 "FAIL-$RANDOM"); RID6=$(body_ "$R" | jq_ requestId); pay "$(body_ "$R" | jq_ processUrl)" 4242424242424242 >/dev/null
sleep 6
chk "el receptor devolvio 500 y el nucleo NO reintenta (attempts=1, FAILED)" "$(psql_ "SELECT attempts||'/'||status FROM webhook_events w JOIN provider_refs r ON r.session_id=w.session_id WHERE r.ref='$RID6'")" "1/FAILED"
chk "una sola llamada recibida" "$(rxlog | python3 -I -c "
import sys,json
print(sum(1 for l in sys.stdin if json.loads(l).get('requestId')==int(sys.argv[1])))" $RID6)" 1

echo "== Logs"
LOGS="$(docker logs $CORE 2>&1)"
for s in "$S1" "$S2"; do echo "$LOGS" | awk -v s="$s" 'index($0,s){f=1} END{exit !f}' && bad "secretKey en logs" || ok "secretKey no aparece en logs"; done
echo "$LOGS" | awk 'index($0,"4242424242424242"){f=1} END{exit !f}' && bad "PAN en logs" || ok "PAN no aparece en logs"
echo "$LOGS" | awk '/auth_failed/{f=1} END{exit !f}' && ok "auth_failed registrado" || bad "sin eventos auth_failed"
echo "$LOGS" | awk '/other_merchant/{f=1} END{exit !f}' && ok "evento session_not_found scope other_merchant" || bad "sin evento other_merchant"
echo "== Fuerza bruta de auth por IP"
LAST=0; for i in $(seq 1 14); do LAST=$(code_ "$(ptp /placetopay/api/session $L1 wrong '{}')"); done
chk "tras >10 fallos/min desde la misma IP -> 429" "$LAST" 429
echo; echo "Resultado: $pass OK, $fail fallos"; [ $fail -eq 0 ]

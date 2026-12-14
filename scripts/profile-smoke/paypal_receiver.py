"""Receptor de webhooks estilo PayPal, INDEPENDIENTE del nucleo Java (solo biblioteca estandar de Python).

Verifica la firma como describe la guia oficial: RSA-SHA256 sobre `transmissionId|timeStamp|webhookId|crc32(cuerpo crudo)`,
con la clave publica del certificado descargado de PAYPAL-CERT-URL. El RSA PKCS#1 v1.5 se comprueba con aritmetica entera
(pow) para no depender de paquetes externos. Defensas propias: lista blanca de host para cert_url (anti-SSRF), ventana de
tiempo, deteccion de replay por transmission-id y deduplicacion por id de evento.
Uso solo en el laboratorio: python -I paypal_receiver.py   (env: WEBHOOK_ID_1, WEBHOOK_ID_2, ALLOWED_CERT_HOSTS)
"""
import base64, hashlib, hmac, json, os, re, sys, threading, time, urllib.request, zlib
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

WEBHOOK_IDS = {"1": os.environ.get("WEBHOOK_ID_1", ""), "2": os.environ.get("WEBHOOK_ID_2", "")}
ALLOWED = [h for h in os.environ.get("ALLOWED_CERT_HOSTS", "edge").split(",") if h]
WINDOW = int(os.environ.get("WINDOW_SECONDS", "300"))
SHA256_PREFIX = bytes.fromhex("3031300d060960864801650304020105000420")
OID_SHA256_RSA = bytes.fromhex("2a864886f70d01010b")

lock = threading.Lock()
EVENTS, SEEN_TID, SEEN_EID, CERTS = [], set(), set(), {}
STATE = {"fail_next": 0}

def log(**kw):
    print(json.dumps(kw, sort_keys=True), flush=True)

# ---- DER minimo ----
def tlv(b, i=0):
    tag = b[i]; l = b[i + 1]; j = i + 2
    if l & 0x80:
        n = l & 0x7F; l = int.from_bytes(b[j:j + n], "big"); j += n
    return tag, j, j + l           # tag, inicio del valor, fin del valor

def children(b, start, end):
    i = start
    while i < end:
        tag, s, e = tlv(b, i)
        yield tag, i, s, e         # tag, inicio del TLV, inicio valor, fin
        i = e

def parse_time(b, s, e, tag):
    t = b[s:e].decode()
    fmt = "%y%m%d%H%M%SZ" if tag == 0x17 else "%Y%m%d%H%M%SZ"
    return datetime.strptime(t, fmt).replace(tzinfo=timezone.utc)

def rsa_verify(n, e, sig, msg):
    k = (n.bit_length() + 7) // 8
    if len(sig) != k: return False
    m = pow(int.from_bytes(sig, "big"), e, n).to_bytes(k, "big")
    t = SHA256_PREFIX + hashlib.sha256(msg).digest()
    expected = b"\x00\x01" + b"\xff" * (k - len(t) - 3) + b"\x00" + t
    return hmac.compare_digest(m, expected)

def load_cert(pem):
    b64 = "".join(l for l in pem.splitlines() if l and not l.startswith("-----"))
    der = base64.b64decode(b64, validate=True)
    _, s, e = tlv(der)
    top = list(children(der, s, e))
    tbs_tlv_start, tbs_s, tbs_e = top[0][1], top[0][2], top[0][3]
    sigalg = top[1]; sigbits = top[2]
    if der[sigalg[2] + 2: sigalg[2] + 2 + 9] != OID_SHA256_RSA: raise ValueError("alg")
    sig = der[sigbits[2] + 1: sigbits[3]]
    tbs = list(children(der, tbs_s, tbs_e))
    idx = 1 if tbs[0][0] == 0xA0 else 0              # [0] version
    validity = tbs[idx + 3]
    v = list(children(der, validity[2], validity[3]))
    not_before = parse_time(der, v[0][2], v[0][3], v[0][0]); not_after = parse_time(der, v[1][2], v[1][3], v[1][0])
    spki = tbs[idx + 5]
    parts = list(children(der, spki[2], spki[3]))
    bitstr = parts[1]
    rsa = list(children(der, bitstr[2] + 1, bitstr[3]))   # SEQ{n, e}
    _, rs, re_ = tlv(der, rsa[0][1])
    ints = list(children(der, rs, re_))
    n = int.from_bytes(der[ints[0][2]:ints[0][3]], "big"); ex = int.from_bytes(der[ints[1][2]:ints[1][3]], "big")
    # el certificado debe estar autofirmado correctamente y vigente
    if not rsa_verify(n, ex, sig, der[tbs_tlv_start:tbs_e]): raise ValueError("self-signature")
    now = datetime.now(timezone.utc)
    if not (not_before <= now <= not_after): raise ValueError("validity")
    return n, ex

def get_cert(url):
    u = urlparse(url)
    if u.scheme not in ("http", "https") or u.hostname not in ALLOWED or u.username or not re.fullmatch(r"/paypal/certs/CERT-[0-9a-f-]+\.pem", u.path or ""):
        raise ValueError("cert_url no permitida")
    with lock:
        if url in CERTS: return CERTS[url]
    req = urllib.request.Request(url, headers={"User-Agent": "paylab-paypal-receiver"})
    with urllib.request.urlopen(req, timeout=3) as r:            # no sigue a otros hosts: ya validado arriba
        pem = r.read(20000).decode("ascii")
    key = load_cert(pem)
    with lock: CERTS[url] = key
    return key

def verify(raw, headers, webhook_id):
    """Devuelve (ok, motivo)."""
    h = {k.lower(): v for k, v in headers.items()}
    for k in ("paypal-transmission-id", "paypal-transmission-time", "paypal-transmission-sig", "paypal-cert-url", "paypal-auth-algo"):
        if k not in h: return False, "missing_" + k
    if h["paypal-auth-algo"] != "SHA256withRSA": return False, "auth_algo"
    try: n, e = get_cert(h["paypal-cert-url"])
    except Exception as ex: return False, "cert:" + type(ex).__name__
    try: t = datetime.strptime(h["paypal-transmission-time"], "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc)
    except ValueError: return False, "time_format"
    if abs((datetime.now(timezone.utc) - t).total_seconds()) > WINDOW: return False, "time_window"
    msg = "%s|%s|%s|%d" % (h["paypal-transmission-id"], h["paypal-transmission-time"], webhook_id, zlib.crc32(raw) & 0xFFFFFFFF)
    try: sig = base64.b64decode(h["paypal-transmission-sig"], validate=True)
    except Exception: return False, "sig_format"
    if not rsa_verify(n, e, sig, msg.encode()): return False, "signature"
    return True, "ok"

class H(BaseHTTPRequestHandler):
    server_version = "lab-receiver"
    def log_message(self, *a): pass
    def send(self, code, obj):
        b = json.dumps(obj).encode()
        self.send_response(code); self.send_header("Content-Type", "application/json"); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(min(n, 200000))
    def do_GET(self):
        if self.path == "/health": return self.send(200, {"ok": True})
        if self.path == "/events":
            with lock: return self.send(200, EVENTS)
        self.send(404, {})
    def do_POST(self):
        raw = self.body()
        if self.path == "/control":
            c = json.loads(raw or b"{}")
            with lock:
                if "fail_next" in c: STATE["fail_next"] = int(c["fail_next"])
                if c.get("reset"): EVENTS.clear(); SEEN_TID.clear(); SEEN_EID.clear()
            return self.send(200, {"ok": True})
        m = re.fullmatch(r"/hook/([12])", self.path)
        if not m: return self.send(404, {})
        wid = WEBHOOK_IDS[m.group(1)]
        ok, why = verify(raw, self.headers, wid)
        tid = self.headers.get("PAYPAL-TRANSMISSION-ID", "")
        eid = etype = None
        status = 200; note = why
        if ok:
            try:
                ev = json.loads(raw); eid, etype = ev.get("id"), ev.get("event_type")
            except ValueError: ok, why = False, "json"
        with lock:
            if not ok: status = 401
            elif tid in SEEN_TID: status, note, ok = 409, "replay_transmission_id", False
            else:
                SEEN_TID.add(tid)
                if STATE["fail_next"] > 0: STATE["fail_next"] -= 1; status, note = 500, "forced_failure"
                elif eid in SEEN_EID: note = "duplicate_event_ignored"
                else: SEEN_EID.add(eid)
            EVENTS.append({"hook": m.group(1), "ts": time.time(), "status": status, "verified": ok, "reason": note, "event_id": eid, "event_type": etype,
                           "transmission_id": tid, "headers": {k: v for k, v in self.headers.items() if k.upper().startswith("PAYPAL-")},
                           "body": raw.decode("utf-8", "replace")})
        log(event="webhook_received", status=status, verified=ok, reason=note, event_type=etype, event_id=eid)   # sin firma ni cuerpo
        self.send(status, {"status": status})

if __name__ == "__main__":
    ThreadingHTTPServer(("0.0.0.0", 9300), H).serve_forever()

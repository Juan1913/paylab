# Receptor de eventos de laboratorio para el perfil wompi. IMPLEMENTACION INDEPENDIENTE (Python, sin reutilizar el Java).
# Verifica segun la doc: SHA-256(valores de signature.properties en orden + timestamp + secreto de eventos), cabecera X-Event-Checksum
# o signature.checksum, comparacion en tiempo constante sin distinguir mayusculas. Registra lo recibido en GET /_log.
import hashlib, hmac, json, os, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SECRETS = [s for s in os.environ.get("EVENTS_SECRETS", "").split(",") if s]
LOG, SEEN, LOCK, FAIL = [], set(), threading.Lock(), [0]

def resolve(data, path):
    cur = data
    for p in path.split("."):
        cur = cur[p]
    return str(cur)

def verify(ev, header):
    sig = ev["signature"]
    vals = "".join(resolve(ev["data"], p) for p in sig["properties"])
    for sec in SECRETS:
        calc = hashlib.sha256((vals + str(ev["timestamp"]) + sec).encode()).hexdigest()
        if hmac.compare_digest(calc.lower(), str(header or "").lower()) and hmac.compare_digest(calc.lower(), str(sig["checksum"]).lower()):
            return True
    return False

class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def _send(self, code, body=b"ok"):
        self.send_response(code); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
    def do_GET(self):
        if self.path == "/_log":
            with LOCK: self._send(200, json.dumps(LOG).encode())
        else: self._send(404)
    def do_POST(self):
        raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.path == "/_control":
            with LOCK: FAIL[0] = int(json.loads(raw).get("fail_next", 0))
            return self._send(200)
        if self.path != "/events": return self._send(404)
        rec = {"raw": raw.decode("utf-8", "replace"), "valid": False, "replay": False, "code": 0}
        try:
            ev = json.loads(raw)
            rec["valid"] = verify(ev, self.headers.get("X-Event-Checksum"))
            tx = ev["data"]["transaction"]
            rec.update(tx_id=tx["id"], status=tx["status"], event=ev["event"], timestamp_root=isinstance(ev.get("timestamp"), int),
                       timestamp_in_signature="timestamp" in ev["signature"], sent_at=ev.get("sent_at"))
        except Exception as e:
            rec["error"] = type(e).__name__
        with LOCK:
            if rec["valid"]:
                key = (rec["tx_id"], rec["status"], json.loads(raw)["timestamp"])
                rec["replay"] = key in SEEN
                if FAIL[0] > 0:
                    FAIL[0] -= 1; rec["code"] = 500
                else:
                    SEEN.add(key); rec["code"] = 200   # idempotente: un duplicado tambien responde 200
            else:
                rec["code"] = 401
            LOG.append(rec)
        self._send(rec["code"])

ThreadingHTTPServer(("0.0.0.0", 9300), H).serve_forever()

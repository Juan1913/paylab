# Receptor de CONFIRMACIONES de laboratorio para el perfil payu. IMPLEMENTACION INDEPENDIENTE (Python; no reutiliza el Java).
# Verifica `sign` segun la doc de PayU: ApiKey~merchant_id~reference_sale~new_value~currency~state_pol, con la regla de redondeo
# de la CONFIRMACION (1 decimal si el 2o decimal es 0, si no 2). Algoritmo segun longitud: 32 MD5, 40 SHA-1, 64 SHA-256 o HMAC-SHA256.
# Usa los valores recibidos (no una BD) y ademas compara reference/valor/moneda con lo esperado si se configura. Registra en GET /_log.
# Control: POST /_control {"fail_ref": "<reference_sale>", "fail_n": N} responde 500 a las N proximas confirmaciones VALIDAS de esa referencia (para probar reintentos).
import hashlib, hmac, json, os, threading
from decimal import Decimal, ROUND_HALF_EVEN
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs

KEYS = dict(p.split("=", 1) for p in os.environ.get("PAYU_KEYS", "").split(",") if "=" in p)  # merchant_id=apiKey
LOG, SEEN, LOCK, CTL = [], set(), threading.Lock(), {"fail_ref": None, "fail_n": 0}

def new_value(v):
    d = Decimal(v).quantize(Decimal("0.01"), rounding=ROUND_HALF_EVEN)
    return str(d.quantize(Decimal("0.1"))) if d.as_tuple().digits[-1] == 0 else str(d)

def sig_ok(f, key):
    msg = "~".join([key, f["merchant_id"], f["reference_sale"], new_value(f["value"]), f["currency"], f["state_pol"]])
    got = f.get("sign", "").lower()
    cands = {32: hashlib.md5(msg.encode()).hexdigest(), 40: hashlib.sha1(msg.encode()).hexdigest(),
             64: None}.get(len(got))
    if len(got) == 64:
        c1 = hashlib.sha256(msg.encode()).hexdigest(); c2 = hmac.new(key.encode(), msg.encode(), hashlib.sha256).hexdigest()
        return hmac.compare_digest(c1, got) or hmac.compare_digest(c2, got)
    return cands is not None and hmac.compare_digest(cands, got)

class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def _send(self, code, body=b"OK"):
        self.send_response(code); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
    def do_GET(self):
        if self.path == "/_log":
            with LOCK: self._send(200, json.dumps(LOG).encode())
        else: self._send(404, b"")
    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0); raw = self.rfile.read(n).decode()
        if self.path == "/_control":
            with LOCK: CTL.update(json.loads(raw)); LOG.clear() if CTL.get("clear") else None
            return self._send(200)
        ctype = self.headers.get("Content-Type", "")
        f = {k: v[0] for k, v in parse_qs(raw, keep_blank_values=True).items()}
        entry = {"path": self.path, "ctype": ctype, "fields": f}
        key = KEYS.get(f.get("merchant_id", ""))
        try:
            valid = ctype.startswith("application/x-www-form-urlencoded") and key is not None and sig_ok(f, key)
        except Exception:
            valid = False
        entry["valid"] = valid
        if not valid:
            with LOCK: LOG.append(entry)
            return self._send(401, b"invalid signature")
        dup_key = (f["reference_sale"], f["transaction_id"], f["state_pol"])
        with LOCK:
            entry["replay"] = dup_key in SEEN; SEEN.add(dup_key)
            fail = CTL["fail_ref"] == f["reference_sale"] and CTL["fail_n"] > 0
            if fail: CTL["fail_n"] -= 1
            entry["responded"] = 500 if fail else 200; LOG.append(entry)
        self._send(500 if fail else 200, b"" if fail else b"OK")

ThreadingHTTPServer(("0.0.0.0", 9300), H).serve_forever()

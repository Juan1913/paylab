#!/usr/bin/env python3
"""Receptor de webhooks de Mercado Pago para el humo del perfil (implementacion INDEPENDIENTE en Python).
Verifica x-signature segun la ficha: manifest  id:<data.id minusculas>;request-id:<x-request-id>;ts:<ts>;  (pares ausentes se omiten),
HMAC-SHA256 hex con la clave del webhook, ts en milisegundos con tolerancia de 300 s, comparacion en tiempo constante.
Uso: python -I mercadopago_receiver.py   (env: MP_SECRET_1, MP_SECRET_2, PORT)
Rutas: POST /hook/<n> (entrega) | GET /received | POST /reset | POST /control {"respond":[codigos...]}  (respuestas forzadas, en orden)
"""
import hashlib, hmac, json, os, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit, parse_qs

TOL_MS = 300_000
SECRETS = {n: os.environ.get("MP_SECRET_" + n, "") for n in ("1", "2")}
LOCK = threading.Lock()
RECEIVED, SEEN, FORCED = [], set(), []

def verify(secret, sig, data_id, request_id, now_ms):
    parts = {}
    for p in (sig or "").split(","):
        k, _, v = p.partition("=")
        if k.strip() and v.strip():
            parts[k.strip().lower()] = v.strip()
    ts, v1 = parts.get("ts"), parts.get("v1")
    if not ts or not v1 or not ts.isdigit():
        return "malformed"
    manifest = ""
    if data_id:
        manifest += "id:%s;" % data_id.lower()
    if request_id:
        manifest += "request-id:%s;" % request_id
    manifest += "ts:%s;" % ts
    exp = hmac.new(secret.encode(), manifest.encode(), hashlib.sha256).hexdigest()
    if not hmac.compare_digest(exp, v1.lower()):
        return "bad_signature"
    if abs(now_ms - int(ts)) > TOL_MS:
        return "stale"
    return "ok"

class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def _send(self, code, obj=None):
        b = json.dumps(obj if obj is not None else {}).encode()
        self.send_response(code); self.send_header("Content-Type", "application/json"); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        if self.path == "/received":
            with LOCK: return self._send(200, RECEIVED)
        self._send(404)
    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n) if n else b""
        u = urlsplit(self.path)
        if u.path == "/reset":
            with LOCK: RECEIVED.clear(); SEEN.clear(); FORCED.clear()
            return self._send(200)
        if u.path == "/control":
            with LOCK: FORCED[:] = json.loads(raw or b"{}").get("respond", [])
            return self._send(200)
        if not u.path.startswith("/hook/") or u.path[6:] not in SECRETS:
            return self._send(404)
        who = u.path[6:]
        q = parse_qs(u.query)
        data_id = (q.get("data.id") or [""])[0]
        sig, rid = self.headers.get("x-signature"), self.headers.get("x-request-id")
        res = verify(SECRETS[who], sig, data_id, rid, int(time.time() * 1000))
        try: body = json.loads(raw)
        except Exception: body = None
        with LOCK:
            key = (who, rid, sig)
            replay = key in SEEN
            if res == "ok": SEEN.add(key)
            forced = FORCED.pop(0) if FORCED else None
            code = 401 if res != "ok" else (forced or 200)
            RECEIVED.append({"merchant": who, "verify": res, "replay": replay, "responded": code, "data_id": data_id, "query_type": (q.get("type") or [""])[0],
                             "request_id": rid, "has_sig": bool(sig), "body": body, "body_data_id": (body or {}).get("data", {}).get("id") if isinstance(body, dict) else None})
        self._send(code)

if __name__ == "__main__":
    ThreadingHTTPServer(("0.0.0.0", int(os.environ.get("PORT", "9300"))), H).serve_forever()

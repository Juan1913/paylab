"""Pruebas adversarias del perfil paypal (solo laboratorio): falsificacion/replay contra el receptor independiente y
verificacion por postback contra el nucleo. Imprime lineas 'PASS nombre' / 'FAIL nombre (detalle)'.
Uso: python -I paypal_forge.py <receptor_url> <core_base> <token_comercio1> <token_comercio2> <webhook_id_1> <webhook_id_2>
(se ejecuta en un contenedor efimero dentro de la red del stack).
"""
import base64, json, sys, urllib.error, urllib.request
from datetime import datetime, timedelta, timezone

recv, core, tok1, tok2, wid1, wid2 = sys.argv[1:7]

def req(url, data=None, headers=None, method=None):
    r = urllib.request.Request(url, data=data, headers=headers or {}, method=method or ("POST" if data is not None else "GET"))
    try:
        with urllib.request.urlopen(r, timeout=8) as x: return x.status, x.read()
    except urllib.error.HTTPError as e: return e.code, e.read()

def check(name, cond, detail=""):
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else " (%s)" % detail), flush=True)

evs = json.loads(req(recv + "/events")[1])
good = [e for e in evs if e["verified"] and e["status"] == 200 and e["hook"] == "1"]
if not good:
    check("hay una entrega verificada para falsificar", False); sys.exit(0)
d = good[-1]; body = d["body"].encode(); H = d["headers"]
hdr = lambda **o: {**{"Content-Type": "application/json"}, **H, **o}
hook = recv + "/hook/1"

st, _ = req(hook, body, hdr());                                              check("replay exacto (mismo transmission-id) -> 409", st == 409, st)
st, _ = req(hook, body.replace(b"COMPLETED", b"DECLINED", 1) if b"COMPLETED" in body else body + b" ", hdr()); check("cuerpo alterado (CRC32 distinto) -> 401", st == 401, st)
st, _ = req(hook, json.dumps(json.loads(body), indent=2).encode(), hdr());   check("cuerpo re-serializado -> 401", st == 401, st)
sig = bytearray(base64.b64decode(H["PAYPAL-TRANSMISSION-SIG"])); sig[10] ^= 1
st, _ = req(hook, body, hdr(**{"PAYPAL-TRANSMISSION-SIG": base64.b64encode(bytes(sig)).decode(), "PAYPAL-TRANSMISSION-ID": "forged-1"})); check("firma alterada -> 401", st == 401, st)
st, _ = req(hook, body, hdr(**{"PAYPAL-TRANSMISSION-ID": "forged-2"}));      check("transmission-id distinto sin re-firmar -> 401", st == 401, st)
st, _ = req(hook, body, hdr(**{"PAYPAL-TRANSMISSION-TIME": (datetime.now(timezone.utc) - timedelta(hours=2)).strftime("%Y-%m-%dT%H:%M:%SZ"), "PAYPAL-TRANSMISSION-ID": "forged-3"})); check("hora fuera de ventana -> 401", st == 401, st)
st, _ = req(hook, body, hdr(**{"PAYPAL-CERT-URL": "http://evil.example/paypal/certs/CERT-00000000-00000000-00000000.pem", "PAYPAL-TRANSMISSION-ID": "forged-4"})); check("cert_url de host ajeno (anti-SSRF) -> 401", st == 401, st)
st, _ = req(hook, body, hdr(**{"PAYPAL-AUTH-ALGO": "SHA1withRSA", "PAYPAL-TRANSMISSION-ID": "forged-5"})); check("algoritmo distinto -> 401", st == 401, st)
st, _ = req(recv + "/hook/2", body, hdr(**{"PAYPAL-TRANSMISSION-ID": "forged-6"})); check("evento de un comercio presentado a otro webhook_id -> 401", st == 401, st)
h2 = {k: v for k, v in hdr().items() if k != "PAYPAL-TRANSMISSION-SIG"}
st, _ = req(hook, body, h2);                                                  check("sin cabecera de firma -> 401", st == 401, st)

# ---- postback /v1/notifications/verify-webhook-signature (cuerpo del evento incrustado tal cual) ----
def postback(tok, wid, ev_bytes, **over):
    f = {"auth_algo": H["PAYPAL-AUTH-ALGO"], "cert_url": H["PAYPAL-CERT-URL"], "transmission_id": H["PAYPAL-TRANSMISSION-ID"],
         "transmission_sig": H["PAYPAL-TRANSMISSION-SIG"], "transmission_time": H["PAYPAL-TRANSMISSION-TIME"], "webhook_id": wid}
    f.update(over)
    raw = ("{" + ",".join('"%s":%s' % (k, json.dumps(v)) for k, v in f.items()) + ',"webhook_event":' + ev_bytes.decode() + "}").encode()
    st, b = req(core + "/paypal/v1/notifications/verify-webhook-signature", raw, {"Content-Type": "application/json", "Authorization": "Bearer " + tok})
    try: return st, json.loads(b).get("verification_status")
    except ValueError: return st, None

# La hora del evento puede tener mas de 15 min si la entrega es antigua: por eso se usa la entrega mas reciente.
st, v = postback(tok1, wid1, body);                                           check("postback con firma valida -> SUCCESS", (st, v) == (200, "SUCCESS"), (st, v))
st, v = postback(tok1, wid1, body.replace(b"WH-", b"WX-", 1));                check("postback con evento alterado -> FAILURE", (st, v) == (200, "FAILURE"), (st, v))
st, v = postback(tok1, wid2, body);                                           check("postback con webhook_id de otro comercio -> FAILURE", (st, v) == (200, "FAILURE"), (st, v))
st, v = postback(tok2, wid1, body);                                           check("postback de otro comercio con el webhook_id ajeno -> FAILURE", (st, v) == (200, "FAILURE"), (st, v))
st, v = postback(tok1, wid1, body, cert_url="http://evil.example/paypal/certs/CERT-00000000-00000000-00000000.pem"); check("postback con cert_url ajena (sin descargar) -> FAILURE", (st, v) == (200, "FAILURE"), (st, v))
st, v = postback(tok1, wid1, body, auth_algo="SHA1withRSA");                  check("postback con auth_algo distinto -> FAILURE", (st, v) == (200, "FAILURE"), (st, v))
st, v = postback(tok1, wid1, body, transmission_time="2020-01-01T00:00:00Z"); check("postback con hora fuera de ventana -> FAILURE", (st, v) == (200, "FAILURE"), (st, v))
st, _ = req(core + "/paypal/v1/notifications/verify-webhook-signature", b"{}", {"Content-Type": "application/json"}); check("postback sin Bearer -> 401", st == 401, st)
st, _ = req(core + "/paypal/v1/notifications/verify-webhook-signature", b"{}", {"Content-Type": "application/json", "Authorization": "Bearer " + tok1}); check("postback sin campos -> 400", st == 400, st)
st, b = req(H["PAYPAL-CERT-URL"]);                                            check("PAYPAL-CERT-URL sirve un PEM", st == 200 and b.startswith(b"-----BEGIN CERTIFICATE-----"), st)
st, _ = req(core + "/paypal/certs/CERT-00000000-00000000-00000000.pem");      check("certificado desconocido -> 404", st == 404, st)

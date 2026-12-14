package com.paylab.core.provider.paypal;

import com.paylab.core.obs.Events;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.zip.CRC32;
import org.springframework.stereotype.Component;

/**
 * Firma de webhooks estilo PayPal: RSA-SHA256 sobre {@code transmissionId|timeStamp|webhookId|crc32(cuerpo)}
 * (crc32 en decimal sobre el cuerpo crudo; fuente: https://developer.paypal.com/api/rest/webhooks/rest/).
 *
 * <p>Al arrancar se genera una clave RSA-2048 y un certificado X.509 AUTOFIRMADO de laboratorio (solo en memoria; la
 * clave privada nunca se escribe en disco ni se registra). El JDK no ofrece API publica para construir certificados,
 * asi que el DER se arma a mano (sin dependencias nuevas) y se re-parsea con CertificateFactory como autocomprobacion.
 */
@Component
public class PaypalSigner {
    public static final String AUTH_ALGO = "SHA256withRSA";
    private final PrivateKey privateKey;
    private final X509Certificate cert;
    private final String certId;
    private final String certPem;

    public PaypalSigner() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            KeyPair kp = g.generateKeyPair();
            this.privateKey = kp.getPrivate();
            this.cert = selfSigned(kp, "PayLab PayPal profile webhook signer (LAB, self-signed)");
            byte[] r = new byte[12];
            new SecureRandom().nextBytes(r);
            String h = HexFormat.of().formatHex(r);
            this.certId = "CERT-" + h.substring(0, 8) + "-" + h.substring(8, 16) + "-" + h.substring(16);
            this.certPem = "-----BEGIN CERTIFICATE-----\n"
                    + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(cert.getEncoded())
                    + "\n-----END CERTIFICATE-----\n";
            // Autocomprobacion: la firma propia del certificado debe verificar con su clave publica.
            cert.verify(cert.getPublicKey());
            // Solo informacion publica: id y huella del certificado, jamas la clave.
            Events.log("paypal_cert_generated", "cert_id", certId, "sha256",
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded())));
        } catch (Exception e) { throw new IllegalStateException("no se pudo generar el certificado de laboratorio", e); }
    }

    public String certId() { return certId; }
    public String certPem() { return certPem; }
    public PublicKey publicKey() { return cert.getPublicKey(); }
    public boolean knowsCert(String id) { return certId.equals(id); }

    /** CRC32 del cuerpo crudo, en decimal sin signo. */
    public static long crc32(byte[] raw) { CRC32 c = new CRC32(); c.update(raw); return c.getValue(); }

    public static String signedString(String transmissionId, String time, String webhookId, byte[] rawBody) {
        return transmissionId + "|" + time + "|" + webhookId + "|" + crc32(rawBody);
    }

    public String sign(String transmissionId, String time, String webhookId, byte[] rawBody) {
        try {
            Signature s = Signature.getInstance(AUTH_ALGO);
            s.initSign(privateKey);
            s.update(signedString(transmissionId, time, webhookId, rawBody).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(s.sign());
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    public static boolean verify(PublicKey key, String sigB64, String transmissionId, String time, String webhookId, byte[] rawBody) {
        try {
            byte[] sig = Base64.getDecoder().decode(sigB64);
            Signature s = Signature.getInstance(AUTH_ALGO);
            s.initVerify(key);
            s.update(signedString(transmissionId, time, webhookId, rawBody).getBytes(StandardCharsets.UTF_8));
            return s.verify(sig);
        } catch (Exception e) { return false; }
    }

    // ---- DER minimo para un certificado X.509 v3 autofirmado ----
    private static byte[] tlv(int tag, byte[]... parts) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] p : parts) body.writeBytes(p);
        byte[] b = body.toByteArray();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        if (b.length < 128) o.write(b.length);
        else if (b.length < 256) { o.write(0x81); o.write(b.length); }
        else if (b.length < 65536) { o.write(0x82); o.write(b.length >> 8); o.write(b.length & 0xff); }
        else { o.write(0x83); o.write(b.length >> 16); o.write((b.length >> 8) & 0xff); o.write(b.length & 0xff); }
        o.writeBytes(b);
        return o.toByteArray();
    }
    private static final byte[] SHA256_RSA_ALG = tlv(0x30,
            new byte[]{0x06, 0x09, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x0B}, new byte[]{0x05, 0x00});

    private static byte[] name(String cn) {
        return tlv(0x30, tlv(0x31, tlv(0x30, new byte[]{0x06, 0x03, 0x55, 0x04, 0x03}, tlv(0x0C, cn.getBytes(StandardCharsets.UTF_8)))));
    }
    private static byte[] utc(ZonedDateTime t) {
        return tlv(0x17, t.withZoneSameInstant(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'")).getBytes(StandardCharsets.US_ASCII));
    }

    static X509Certificate selfSigned(KeyPair kp, String cn) throws Exception {
        ZonedDateTime from = ZonedDateTime.now(ZoneOffset.UTC).minusMinutes(5), to = from.plusDays(825);
        byte[] serial = tlv(0x02, new BigInteger(127, new SecureRandom()).add(BigInteger.ONE).toByteArray());
        byte[] tbs = tlv(0x30,
                tlv(0xA0, tlv(0x02, new byte[]{0x02})),            // version v3
                serial, SHA256_RSA_ALG, name(cn),
                tlv(0x30, utc(from), utc(to)), name(cn),
                kp.getPublic().getEncoded());                       // SubjectPublicKeyInfo
        Signature s = Signature.getInstance(AUTH_ALGO);
        s.initSign(kp.getPrivate());
        s.update(tbs);
        byte[] sig = s.sign();
        byte[] bits = new byte[sig.length + 1];
        System.arraycopy(sig, 0, bits, 1, sig.length);
        byte[] der = tlv(0x30, tbs, SHA256_RSA_ALG, tlv(0x03, bits));
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new java.io.ByteArrayInputStream(der));
    }
}

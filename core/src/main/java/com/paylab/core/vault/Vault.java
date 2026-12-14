package com.paylab.core.vault;

import com.paylab.core.config.Props;
import com.paylab.core.util.Crypto;
import java.nio.ByteBuffer;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Boveda de tokens. AES-256-GCM con IV aleatorio por cifrado. La llave viene del entorno en la fase 1;
 * el diseno la mueve a KMS/SoftHSM (la interfaz publica no cambia).
 * Se cifra PAN y vencimiento. El CVV nunca llega aqui ni se guarda.
 */
@Component
public class Vault {
    private final SecretKeySpec key; private final byte[] fpKey;
    public Vault(Props p) {
        byte[] k = Base64.getDecoder().decode(p.vaultKey());
        if (k.length != 32) throw new IllegalStateException("VAULT_KEY debe ser 32 bytes en base64");
        key = new SecretKeySpec(k, "AES");
        fpKey = Crypto.hmac(k, "fingerprint-v1");
    }
    public String encrypt(String plain) {
        try {
            byte[] iv = Crypto.random(12);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(plain.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array());
        } catch (Exception e) { throw new IllegalStateException("cifrado fallido"); }
    }
    public String decrypt(String enc) {
        try {
            byte[] all = Base64.getDecoder().decode(enc);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, all, 0, 12));
            return new String(c.doFinal(all, 12, all.length - 12), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) { throw new IllegalStateException("descifrado fallido"); }
    }
    /** Huella estable de la tarjeta para antifraude, sin revelar el PAN. */
    public String fingerprint(String pan) { return Crypto.hmacHex(fpKey, pan).substring(0, 32); }
}

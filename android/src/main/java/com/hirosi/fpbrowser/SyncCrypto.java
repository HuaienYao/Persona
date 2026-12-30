package com.hirosi.fpbrowser;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Password encryption for export files: AES-256-GCM + PBKDF2-HMAC-SHA256.
 * Pure Java standard library. Envelope JSON:
 * {format:"fbrowser-export", version:1, encrypted:true, kdf:"PBKDF2WithHmacSHA256",
 *  iterations:210000, salt:b64, iv:b64, data:b64}
 */
public final class SyncCrypto {
    public static final int ITERATIONS = 210_000;

    private SyncCrypto() {}

    public static String encrypt(String plaintext, String password) throws Exception {
        SecureRandom rnd = new SecureRandom();
        byte[] salt = new byte[16];
        byte[] iv = new byte[12];
        rnd.nextBytes(salt);
        rnd.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt, ITERATIONS),
                new GCMParameterSpec(128, iv));
        byte[] data = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        JSONObject o = new JSONObject();
        o.put("format", SyncFormat.FORMAT);
        o.put("version", SyncFormat.VERSION);
        o.put("encrypted", true);
        o.put("kdf", "PBKDF2WithHmacSHA256");
        o.put("iterations", ITERATIONS);
        o.put("salt", Base64.getEncoder().encodeToString(salt));
        o.put("iv", Base64.getEncoder().encodeToString(iv));
        o.put("data", Base64.getEncoder().encodeToString(data));
        return o.toString(2);
    }

    public static boolean isEncrypted(String text) {
        try {
            JSONObject o = new JSONObject(text.trim());
            return o.optBoolean("encrypted", false) && o.has("data");
        } catch (JSONException e) {
            return false;
        }
    }

    /** Throws on wrong password / corrupted data (AEAD tag mismatch). */
    public static String decrypt(String envelopeText, String password) throws Exception {
        JSONObject o = new JSONObject(envelopeText.trim());
        if (!o.optBoolean("encrypted", false)) throw new IllegalArgumentException("文件未加密");
        int iterations = o.optInt("iterations", ITERATIONS);
        byte[] salt = Base64.getDecoder().decode(o.getString("salt"));
        byte[] iv = Base64.getDecoder().decode(o.getString("iv"));
        byte[] data = Base64.getDecoder().decode(o.getString("data"));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(password, salt, iterations),
                new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(data), StandardCharsets.UTF_8);
    }

    private static SecretKeySpec key(String password, byte[] salt, int iterations) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, 256);
        byte[] raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).getEncoded();
        return new SecretKeySpec(raw, "AES");
    }
}

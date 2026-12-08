package com.nobi.nobiremote;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pairing-code based end-to-end encryption. Pure Java (no Android APIs) so the
 * exact same code can be unit-tested on a desktop JVM.
 *
 * - Pairing code: 16 chars from an unambiguous alphabet, grouped XXXX-XXXX-XXXX-XXXX.
 * - Key: PBKDF2-HMAC-SHA256, fixed app salt, 120k iterations, AES-256.
 * - Payload: AES-GCM with a random 12-byte IV prepended, Base64 (own codec,
 *   because java.util.Base64 needs API 26 and minSdk is 24).
 * - Topics: SHA-256 of the normalised code, so the broker never sees the code.
 */
public final class Crypto {
    private static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final byte[] SALT = "NobiRemote-v1-pairing-salt".getBytes(StandardCharsets.UTF_8);
    private static final int ITERATIONS = 120_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    private Crypto() {}

    public static String generateCode() {
        StringBuilder raw = new StringBuilder(16);
        for (int i = 0; i < 16; i++) {
            raw.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return formatCode(raw.toString());
    }

    public static String formatCode(String raw) {
        String n = normalizeCode(raw);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < n.length(); i++) {
            if (i > 0 && i % 4 == 0) out.append('-');
            out.append(n.charAt(i));
        }
        return out.toString();
    }

    public static String normalizeCode(String code) {
        if (code == null) return "";
        return code.toUpperCase(Locale.US).replaceAll("[^A-Z0-9]", "");
    }

    public static boolean isValidCode(String code) {
        return normalizeCode(code).length() == 16;
    }

    public static String randomNonce() {
        byte[] b = new byte[12];
        RANDOM.nextBytes(b);
        return hex(b);
    }

    /** Topic names derived from the code hash; the broker learns nothing useful. */
    public static String topic(String code, String kind) {
        return "nobiremote/v1/" + sha256Hex("topic:" + normalizeCode(code)) + "/" + kind;
    }

    public static SecretKeySpec deriveKey(String code) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(normalizeCode(code).toCharArray(), SALT, ITERATIONS, 256);
        byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).getEncoded();
        return new SecretKeySpec(key, "AES");
    }

    public static String encrypt(SecretKeySpec key, String plaintext) throws Exception {
        byte[] iv = new byte[12];
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
        byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] joined = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, joined, 0, iv.length);
        System.arraycopy(ct, 0, joined, iv.length, ct.length);
        return base64Encode(joined);
    }

    public static String decrypt(SecretKeySpec key, String encoded) throws Exception {
        byte[] joined = base64Decode(encoded.trim());
        if (joined.length <= 12) throw new IllegalArgumentException("payload too short");
        byte[] iv = new byte[12];
        System.arraycopy(joined, 0, iv, 0, 12);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        byte[] pt = cipher.doFinal(joined, 12, joined.length - 12);
        return new String(pt, StandardCharsets.UTF_8);
    }

    // ---- Relay identity (derived client-side; server never sees the code) ----

    public static String deviceId(String code) {
        return sha256Hex("device:" + normalizeCode(code));
    }

    public static String hostToken(String code) {
        return sha256Hex("nobiremote-host-token:" + normalizeCode(code));
    }

    public static String adminToken(String code) {
        return sha256Hex("nobiremote-admin-token:" + normalizeCode(code));
    }

    public static String tokenHash(String token) {
        return sha256Hex(token);
    }

    public static String sha256Hex(String input) {
        try {
            return hex(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    // ---- Minimal Base64 codec (standard alphabet, with padding) ----

    private static final char[] B64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    public static String base64Encode(byte[] data) {
        StringBuilder out = new StringBuilder((data.length + 2) / 3 * 4);
        for (int i = 0; i < data.length; i += 3) {
            int b0 = data[i] & 0xff;
            int b1 = i + 1 < data.length ? data[i + 1] & 0xff : 0;
            int b2 = i + 2 < data.length ? data[i + 2] & 0xff : 0;
            out.append(B64[b0 >> 2]);
            out.append(B64[((b0 & 3) << 4) | (b1 >> 4)]);
            out.append(i + 1 < data.length ? B64[((b1 & 15) << 2) | (b2 >> 6)] : '=');
            out.append(i + 2 < data.length ? B64[b2 & 63] : '=');
        }
        return out.toString();
    }

    public static byte[] base64Decode(String s) {
        int[] rev = new int[128];
        java.util.Arrays.fill(rev, -1);
        for (int i = 0; i < B64.length; i++) rev[B64[i]] = i;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int acc = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '=' || ch == '\n' || ch == '\r' || ch == ' ') continue;
            if (ch >= 128 || rev[ch] < 0) throw new IllegalArgumentException("bad base64");
            acc = (acc << 6) | rev[ch];
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((acc >> bits) & 0xff);
            }
        }
        return out.toByteArray();
    }
}

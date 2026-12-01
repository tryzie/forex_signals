package com.smtbot.config;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/**
 * AES-256/CBC/PKCS5Padding. The key lives in files_storage/keys/app.key and is
 * generated on the first run. Ciphertext format: base64(IV[16] + encrypted bytes).
 *
 * Keep app.key safe and backed up: without it the ENCRYPTED values in conf.xml
 * cannot be read back, and you must re-enter them as PLAIN.
 */
public final class AESUtils {

    private static final String ALGO = "AES/CBC/PKCS5Padding";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static SecretKey secretKey;

    private AESUtils() {
    }

    public static synchronized void init(Path keyFile) throws IOException {
        if (Files.exists(keyFile)) {
            byte[] raw = Base64.getDecoder().decode(Files.readString(keyFile, StandardCharsets.UTF_8).trim());
            if (raw.length != 32) {
                throw new IllegalStateException("Key file " + keyFile + " is not a 256-bit AES key");
            }
            secretKey = new SecretKeySpec(raw, "AES");
            return;
        }
        try {
            KeyGenerator generator = KeyGenerator.getInstance("AES");
            generator.init(256, RANDOM);
            secretKey = generator.generateKey();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot generate AES key", e);
        }
        if (keyFile.getParent() != null) {
            Files.createDirectories(keyFile.getParent());
        }
        // Create the file owner-only from the start, so the key is never readable by others, not even briefly.
        try {
            Files.createFile(keyFile, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            Files.createFile(keyFile); // Windows: no POSIX permissions
        }
        Files.writeString(keyFile, Base64.getEncoder().encodeToString(secretKey.getEncoded()), StandardCharsets.UTF_8);
    }

    public static String encrypt(String plainText) throws Exception {
        requireKey();
        byte[] iv = new byte[16];
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance(ALGO);
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, new IvParameterSpec(iv));
        byte[] encrypted = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
        byte[] combined = new byte[iv.length + encrypted.length];
        System.arraycopy(iv, 0, combined, 0, iv.length);
        System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
        return Base64.getEncoder().encodeToString(combined);
    }

    public static String decrypt(String cipherText) throws Exception {
        requireKey();
        byte[] combined = Base64.getDecoder().decode(cipherText.trim());
        if (combined.length < 32 || combined.length % 16 != 0) {
            throw new IllegalArgumentException("not an AES ciphertext");
        }
        byte[] iv = Arrays.copyOfRange(combined, 0, 16);
        byte[] encrypted = Arrays.copyOfRange(combined, 16, combined.length);
        Cipher cipher = Cipher.getInstance(ALGO);
        cipher.init(Cipher.DECRYPT_MODE, secretKey, new IvParameterSpec(iv));
        return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
    }

    private static void requireKey() {
        if (secretKey == null) {
            throw new IllegalStateException("AESUtils.init() has not been called");
        }
    }
}

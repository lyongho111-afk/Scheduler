package com.example.scheduler;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

@Service
public class SensitiveDataEncryption {
    private static final String PREFIX = "enc:v1:";
    private static final int NONCE_LENGTH = 12;

    private final SecretKeySpec key;
    private final SecureRandom secureRandom = new SecureRandom();

    public SensitiveDataEncryption(@Value("${scheduler.encryption.key:}") String encodedKey) {
        try {
            byte[] keyBytes = Base64.getDecoder().decode(encodedKey);
            if (keyBytes.length != 32) throw new IllegalArgumentException();
            this.key = new SecretKeySpec(keyBytes, "AES");
            Arrays.fill(keyBytes, (byte) 0);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(
                    "SCHEDULER_ENCRYPTION_KEY must be a Base64-encoded 32-byte key.", exception);
        }
    }

    public String encrypt(String value) {
        if (value == null || value.isBlank()) return value;
        byte[] nonce = new byte[NONCE_LENGTH];
        secureRandom.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            byte[] encrypted = cipher.doFinal(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] combined = new byte[nonce.length + encrypted.length];
            System.arraycopy(nonce, 0, combined, 0, nonce.length);
            System.arraycopy(encrypted, 0, combined, nonce.length, encrypted.length);
            return PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("직원 계좌정보를 암호화하지 못했습니다.", exception);
        }
    }

    public String encryptIfNeeded(String value) {
        return value != null && value.startsWith(PREFIX) ? value : encrypt(value);
    }

    public String decrypt(String value) {
        if (value == null || value.isBlank() || !value.startsWith(PREFIX)) return value;
        byte[] combined;
        try {
            combined = Base64.getDecoder().decode(value.substring(PREFIX.length()));
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("저장된 직원 계좌정보가 손상되었습니다.", exception);
        }
        if (combined.length <= NONCE_LENGTH) {
            throw new IllegalStateException("저장된 직원 계좌정보가 손상되었습니다.");
        }
        byte[] nonce = Arrays.copyOfRange(combined, 0, NONCE_LENGTH);
        byte[] encrypted = Arrays.copyOfRange(combined, NONCE_LENGTH, combined.length);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            return new String(cipher.doFinal(encrypted), java.nio.charset.StandardCharsets.UTF_8);
        } catch (AEADBadTagException exception) {
            throw new IllegalStateException(
                    "계좌정보 복호화에 실패했습니다. SCHEDULER_ENCRYPTION_KEY가 올바른지 확인하세요.", exception);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("직원 계좌정보를 복호화하지 못했습니다.", exception);
        }
    }
}

package cn.ray.agent.common;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 基于 AES-256-GCM 的敏感凭据加密（用于加密存储用户自带模型 API Key）。
 *
 * <p>与历史版本保持完全一致的密文格式（{@code v1:base64(iv||cipher)}，密钥 = SHA-256(salt || secret)），
 * 因此升级后可以直接解密老库里已经存好的用户 Key，无需用户重新填写。
 */
@Slf4j
@Component
public class SecretCipher {

    private static final String V1_PREFIX = "enc:v1:";
    private static final int GCM_IV_LENGTH = 12;
    private static final int GCM_TAG_LENGTH_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] keyBytes;
    private final boolean configured;

    public SecretCipher(@Value("${app.crypto.secret:}") String secret,
                        @Value("${app.crypto.salt:ray-agent-crypto-salt-2026}") String salt) {
        if (secret != null && !secret.isBlank()) {
            this.keyBytes = deriveKey(secret.trim(), salt == null ? "" : salt.trim());
            this.configured = true;
        } else {
            this.keyBytes = null;
            this.configured = false;
        }
    }

    public boolean isConfigured() {
        return configured;
    }

    public String encrypt(String plainText) {
        if (plainText == null || plainText.isEmpty()) {
            return plainText;
        }
        if (!configured) {
            throw new IllegalStateException("服务端未配置加密密钥（APP_CRYPTO_SECRET），无法保存新的 API Key");
        }
        try {
            byte[] iv = new byte[GCM_IV_LENGTH];
            RANDOM.nextBytes(iv);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            SecretKey secretKey = new SecretKeySpec(keyBytes, "AES");
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));

            byte[] cipherBytes = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + cipherBytes.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(cipherBytes, 0, combined, iv.length, cipherBytes.length);
            return V1_PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("加密失败: " + e.getMessage(), e);
        }
    }

    /** 解密失败返回 null（安全降级，不把密文当成 Key 用）。 */
    public String decryptQuietly(String cipherOrPlain) {
        if (cipherOrPlain == null || cipherOrPlain.isEmpty()) {
            return null;
        }
        if (!cipherOrPlain.startsWith(V1_PREFIX)) {
            return cipherOrPlain;
        }
        if (!configured) {
            log.warn("[SecretCipher] 未配置 APP_CRYPTO_SECRET，无法解密已加密的 API Key");
            return null;
        }
        try {
            byte[] combined = Base64.getDecoder().decode(cipherOrPlain.substring(V1_PREFIX.length()));
            if (combined.length <= GCM_IV_LENGTH) {
                return null;
            }
            byte[] iv = new byte[GCM_IV_LENGTH];
            System.arraycopy(combined, 0, iv, 0, GCM_IV_LENGTH);
            byte[] cipherBytes = new byte[combined.length - GCM_IV_LENGTH];
            System.arraycopy(combined, GCM_IV_LENGTH, cipherBytes, 0, cipherBytes.length);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            SecretKey secretKey = new SecretKeySpec(keyBytes, "AES");
            cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
            return new String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            log.warn("[SecretCipher] 密文解密失败: {}", e.getMessage());
            return null;
        }
    }

    private static byte[] deriveKey(String secret, String salt) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(salt.getBytes(StandardCharsets.UTF_8));
            return md.digest(secret.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("密钥派生失败", e);
        }
    }
}

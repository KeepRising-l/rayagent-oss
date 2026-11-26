package cn.ray.runtime.infrastructure.security;

import cn.ray.application.security.SecretCipher;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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
 * 基于 AES-256-GCM 的敏感凭据加密实现。
 *
 * <p>特性：
 * <ul>
 *   <li>AEAD 认证加密：自带 128 位认证标签，任何对密文或 IV 的篡改在解密时均会被拒绝；</li>
 *   <li>每次加密使用 SecureRandom 生成独立的 12 字节 IV，同一明文多次加密产生不同的密文，抵抗重放与特征分析；</li>
 *   <li>密钥派生：由主密钥与盐值通过 SHA-256 派生 256 位 AES 密钥；</li>
 *   <li>未配置主密钥（app.crypto.secret 为空）时允许启动；调用加密抛出 IllegalStateException，解密旧明文正常放行，解密密文报错。</li>
 * </ul>
 */
@Slf4j
@Component
public class AesSecretCipher implements SecretCipher {

    private static final int GCM_IV_LENGTH = 12;
    private static final int GCM_TAG_LENGTH_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] keyBytes;
    private final boolean configured;

    @Autowired
    public AesSecretCipher(
            @Value("${app.crypto.secret:}") String secret,
            @Value("${app.crypto.salt:ray-agent-crypto-salt-2026}") String salt) {
        if (secret != null && !secret.isBlank()) {
            this.keyBytes = deriveKey(secret.trim(), salt == null ? "" : salt.trim());
            this.configured = true;
        } else {
            this.keyBytes = null;
            this.configured = false;
        }
    }

    /** 测试用构造方法 */
    public AesSecretCipher(String secret) {
        this(secret, "test-salt");
    }

    @Override
    public boolean isConfigured() {
        return configured;
    }

    @Override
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

    @Override
    public String decrypt(String cipherOrPlain) {
        if (cipherOrPlain == null || cipherOrPlain.isEmpty()) {
            return cipherOrPlain;
        }
        if (!cipherOrPlain.startsWith(V1_PREFIX)) {
            // 历史明文数据直接返回
            return cipherOrPlain;
        }
        if (!configured) {
            throw new IllegalStateException("服务端未配置加密密钥（APP_CRYPTO_SECRET），无法解密已加密的 API Key");
        }
        try {
            String payload = cipherOrPlain.substring(V1_PREFIX.length());
            byte[] combined = Base64.getDecoder().decode(payload);
            if (combined.length <= GCM_IV_LENGTH) {
                throw new IllegalArgumentException("密文长度非法");
            }
            byte[] iv = new byte[GCM_IV_LENGTH];
            System.arraycopy(combined, 0, iv, 0, GCM_IV_LENGTH);

            int cipherLength = combined.length - GCM_IV_LENGTH;
            byte[] cipherBytes = new byte[cipherLength];
            System.arraycopy(combined, GCM_IV_LENGTH, cipherBytes, 0, cipherLength);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            SecretKey secretKey = new SecretKeySpec(keyBytes, "AES");
            cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));

            byte[] plainBytes = cipher.doFinal(cipherBytes);
            return new String(plainBytes, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("密文解密失败，可能密钥不匹配或数据已被篡改: " + e.getMessage(), e);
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

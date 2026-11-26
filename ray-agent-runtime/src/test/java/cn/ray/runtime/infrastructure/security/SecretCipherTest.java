package cn.ray.runtime.infrastructure.security;

import cn.ray.application.security.SecretCipher;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 敏感信息对称加解密单测（AES-256-GCM + 前缀规范 + 篡改防护 + 历史明文兼容）。
 */
class SecretCipherTest {

    private final SecretCipher cipher = new AesSecretCipher("my-super-secret-key-123", "fixed-salt");

    @Test
    void configuredStateReflectsMasterKeyPresence() {
        assertTrue(cipher.isConfigured());

        SecretCipher emptyKeyCipher = new AesSecretCipher("", "salt");
        assertFalse(emptyKeyCipher.isConfigured());

        SecretCipher nullKeyCipher = new AesSecretCipher(null, "salt");
        assertFalse(nullKeyCipher.isConfigured());
    }

    @Test
    void roundTripEncryptionAndDecryption() {
        String plain = "sk-1234567890abcdefghijklmnopqrstuvwxyz";
        String encrypted = cipher.encrypt(plain);

        assertNotNull(encrypted);
        assertTrue(encrypted.startsWith(SecretCipher.V1_PREFIX), "必须带 enc:v1: 前缀");
        assertNotEquals(plain, encrypted);

        String decrypted = cipher.decrypt(encrypted);
        assertEquals(plain, decrypted);
    }

    @Test
    void distinctEncryptionsProduceDifferentCiphertextsDueToRandomIv() {
        String plain = "sk-same-plain-text-key";
        String c1 = cipher.encrypt(plain);
        String c2 = cipher.encrypt(plain);

        assertNotEquals(c1, c2, "不同加密应使用不同 IV，生成不同密文");
        assertEquals(plain, cipher.decrypt(c1));
        assertEquals(plain, cipher.decrypt(c2));
    }

    @Test
    void legacyPlaintextPassesThroughDecryptionUnchanged() {
        String legacyPlain = "sk-plain-text-without-prefix";
        assertEquals(legacyPlain, cipher.decrypt(legacyPlain));
        assertNull(cipher.decrypt(null));
        assertEquals("", cipher.decrypt(""));
    }

    @Test
    void tamperedCiphertextIsRejectedByAeadAuthTag() {
        String plain = "sk-secret-token";
        String encrypted = cipher.encrypt(plain);

        // 篡改密文字符串的一个字符
        char lastChar = encrypted.charAt(encrypted.length() - 1);
        char replaced = lastChar == 'A' ? 'B' : 'A';
        String tampered = encrypted.substring(0, encrypted.length() - 1) + replaced;

        assertThrows(IllegalStateException.class, () -> cipher.decrypt(tampered));
    }

    @Test
    void unconfiguredCipherBehavior() {
        SecretCipher unconfigured = new AesSecretCipher(null, "salt");

        assertFalse(unconfigured.isConfigured());

        // 加密新 key 时抛出明确异常
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> unconfigured.encrypt("sk-new-key"));
        assertTrue(e.getMessage().contains("APP_CRYPTO_SECRET"));

        // 历史明文解密仍旧直接放行，不影响存量用户
        assertEquals("sk-legacy-plain", unconfigured.decrypt("sk-legacy-plain"));

        // 密文解密抛出异常（因无法解密）
        assertThrows(IllegalStateException.class,
                () -> unconfigured.decrypt("enc:v1:someBase64Data"));
    }
}

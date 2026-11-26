package cn.ray.application.identity.service;

import cn.ray.application.identity.port.EmailCodeRepository;
import cn.ray.application.identity.port.UserRepository;
import cn.ray.domain.identity.model.SysUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.Map;
import java.util.Optional;
import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * BYOK 设置（用户自带对话模型 url/key/模型名）的行为测试：
 * URL 校验、Key 规则（首配必填/留空沿用）、重置、以及「接口永不回传明文 key」。
 */
class AuthServiceLlmConfigTest {

    @Mock
    private UserRepository userRepository;
    @Mock
    private EmailCodeRepository emailCodeRepository;
    @Mock
    private MailService mailService;
    @Mock
    private LoginTokenService loginTokenService;

    private cn.ray.application.security.SecretCipher secretCipher;
    private AuthService authService;

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        secretCipher = new cn.ray.runtime.infrastructure.security.AesSecretCipher("test-crypto-secret-key-2026", "test-salt");
        authService = new AuthService(userRepository, emailCodeRepository, mailService, loginTokenService, secretCipher);
        Field privateEndpoints = AuthService.class.getDeclaredField("allowPrivateLlmEndpoints");
        privateEndpoints.setAccessible(true);
        privateEndpoints.setBoolean(authService, true);
    }

    @Test
    void saveLlmConfig_rejectsPrivateAddressWithoutExplicitOverride() throws Exception {
        Field privateEndpoints = AuthService.class.getDeclaredField("allowPrivateLlmEndpoints");
        privateEndpoints.setAccessible(true);
        privateEndpoints.setBoolean(authService, false);

        assertThrows(IllegalArgumentException.class,
                () -> authService.saveLlmConfig(1L, "http://127.0.0.1:11434/v1", "sk-key", "model", false));
        verify(userRepository, never()).updateLlmConfig(anyLong(), any(), any(), any());
    }

    private SysUser userWithKey(String existingKey) {
        return SysUser.builder().id(1L).username("alice")
                .llmBaseUrl("https://api.example.com/v1")
                .llmApiKey(existingKey)
                .llmModel("example-chat")
                .build();
    }

    @Test
    void saveLlmConfig_rejectsBaseUrlWithoutHttpScheme() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(userWithKey(null)));
        assertThrows(IllegalArgumentException.class,
                () -> authService.saveLlmConfig(1L, "api.example.com/v1", "sk-key", "", false));
        verify(userRepository, never()).updateLlmConfig(anyLong(), any(), any(), any());
    }

    @Test
    void saveLlmConfig_firstTimeRequiresApiKey() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(userWithKey(null)));
        assertThrows(IllegalArgumentException.class,
                () -> authService.saveLlmConfig(1L, "https://api.example.com/v1", "  ", "", false));
        verify(userRepository, never()).updateLlmConfig(anyLong(), any(), any(), any());
    }

    @Test
    void saveLlmConfig_blankKeyKeepsExistingKey() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(userWithKey("sk-existing-key-1234")));
        authService.saveLlmConfig(1L, " https://api.example.com/v1 ", "", "my-model", false);
        // 留空 = 沿用旧 key；url/模型名已 trim
        verify(userRepository).updateLlmConfig(1L, "https://api.example.com/v1",
                "sk-existing-key-1234", "my-model");
    }

    @Test
    void saveLlmConfig_requiresModelName() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(userWithKey("sk-existing-key-1234")));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> authService.saveLlmConfig(1L,
                        "https://api.example.com/v1", "", "  ", false));

        assertEquals("请填写模型名", error.getMessage());
        verify(userRepository, never()).updateLlmConfig(anyLong(), any(), any(), any());
    }

    @Test
    void saveLlmConfig_resetClearsAllThree() {
        authService.saveLlmConfig(1L, "", "", "", true);
        verify(userRepository).updateLlmConfig(1L, null, null, null);
    }

    @Test
    void getLlmConfigView_neverReturnsRawKey() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(userWithKey("sk-abcdefghijklmnop")));
        Map<String, Object> view = authService.getLlmConfigView(1L);
        assertEquals(Boolean.TRUE, view.get("configured"));
        assertEquals("https://api.example.com/v1", view.get("baseUrl"));
        assertEquals("sk-ab****mnop", view.get("apiKeyMasked"));
        assertFalse(String.valueOf(view).contains("sk-abcdefghijklmnop"), "明文 key 不得出现在视图里");
    }

    @Test
    void getLlmConfigView_unconfiguredUserIsFlagged() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(SysUser.builder().id(1L).build()));
        Map<String, Object> view = authService.getLlmConfigView(1L);
        assertEquals(Boolean.FALSE, view.get("configured"));
        assertNull(view.get("apiKeyMasked"));
    }

    @Test
    void getLlmConfigView_partialLegacyConfigIsNotConfigured() {
        SysUser partial = userWithKey("sk-abcdefghijklmnop");
        partial.setLlmModel(null);
        when(userRepository.findById(1L)).thenReturn(Optional.of(partial));

        Map<String, Object> view = authService.getLlmConfigView(1L);

        assertEquals(Boolean.FALSE, view.get("configured"));
        assertNull(view.get("baseUrl"));
    }

    @Test
    void saveLlmConfig_encryptsNewKeyBeforeSavingToDatabase() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(userWithKey(null)));

        authService.saveLlmConfig(1L, "https://api.example.com/v1", "sk-secret-plain-key-999", "model-a", false);

        verify(userRepository).updateLlmConfig(eq(1L), eq("https://api.example.com/v1"),
                argThat(k -> k != null && k.startsWith("enc:v1:") && !k.contains("sk-secret-plain-key-999")),
                eq("model-a"));
    }

    @Test
    void saveLlmConfig_rejectsNewKeyIfMasterKeyNotConfigured() throws Exception {
        cn.ray.application.security.SecretCipher unconfigured =
                new cn.ray.runtime.infrastructure.security.AesSecretCipher(null, "salt");
        AuthService unconfiguredService = new AuthService(
                userRepository, emailCodeRepository, mailService, loginTokenService, unconfigured);
        Field privateEndpoints = AuthService.class.getDeclaredField("allowPrivateLlmEndpoints");
        privateEndpoints.setAccessible(true);
        privateEndpoints.setBoolean(unconfiguredService, true);
        when(userRepository.findById(1L)).thenReturn(Optional.of(userWithKey(null)));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> unconfiguredService.saveLlmConfig(1L, "https://api.example.com/v1", "sk-new-key", "model-a", false));

        assertTrue(e.getMessage().contains("APP_CRYPTO_SECRET"));
        verify(userRepository, never()).updateLlmConfig(anyLong(), any(), any(), any());
    }

    @Test
    void getLlmConfigRaw_decryptsEncryptedKey() {
        String encrypted = secretCipher.encrypt("sk-real-plain-key-8888");
        when(userRepository.findById(1L)).thenReturn(Optional.of(userWithKey(encrypted)));

        AuthService.LlmConfig raw = authService.getLlmConfigRaw(1L);

        assertNotNull(raw);
        assertEquals("sk-real-plain-key-8888", raw.apiKey(), "原始配置获取应自动解密密文为明文");
    }

    @Test
    void getLlmConfigRaw_safelyDegradesToNullWhenDecryptionFails() {
        cn.ray.application.security.SecretCipher oldCipher =
                new cn.ray.runtime.infrastructure.security.AesSecretCipher("old-master-key-1111", "old-salt");
        String staleEncrypted = oldCipher.encrypt("sk-stale-key-9999");
        when(userRepository.findById(1L)).thenReturn(Optional.of(userWithKey(staleEncrypted)));

        AuthService.LlmConfig raw = assertDoesNotThrow(() -> authService.getLlmConfigRaw(1L));
        assertNotNull(raw);
        assertNull(raw.apiKey(), "解密失败时应安全降级为 null 而不抛异常");

        Map<String, Object> view = assertDoesNotThrow(() -> authService.getLlmConfigView(1L));
        assertEquals(Boolean.FALSE, view.get("configured"), "密文损坏无法解密时应标记 configured=false");
    }

    @Test
    void changePassword_verifiesCurrentPasswordAndUpdatesHash() {
        org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder encoder =
                new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder();
        SysUser user = SysUser.builder()
                .id(7L)
                .username("bob")
                .email("bob@example.com")
                .passwordHash(encoder.encode("OldPass123"))
                .build();
        when(userRepository.findById(7L)).thenReturn(Optional.of(user));

        assertThrows(IllegalArgumentException.class,
                () -> authService.changePassword(7L, "WrongPass123", "NewPass456"));
        assertThrows(IllegalArgumentException.class,
                () -> authService.changePassword(7L, "OldPass123", "OldPass123"));

        authService.changePassword(7L, "OldPass123", "NewPass456");
        verify(userRepository).updatePassword(eq(7L), argThat(hash -> encoder.matches("NewPass456", hash)));
    }
}

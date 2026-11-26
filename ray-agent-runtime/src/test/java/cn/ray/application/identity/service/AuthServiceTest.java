package cn.ray.application.identity.service;

import cn.ray.application.identity.port.EmailCodeRepository;
import cn.ray.application.identity.port.UserRepository;
import cn.ray.domain.identity.model.EmailCode;
import cn.ray.domain.identity.model.SysUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * AuthService 单元测试
 *
 * 覆盖：
 * - BCrypt 密码哈希与校验（含旧 sha256 兼容）
 * - 登录账号可为邮箱或用户名
 * - 禁用用户登录被拒
 * - 邮箱/用户名唯一、验证码校验
 */
class AuthServiceTest {

    private AuthService authService;

    @Mock
    private UserRepository userRepository;
    @Mock
    private EmailCodeRepository emailCodeRepository;
    @Mock
    private MailService mailService;
    @Mock
    private LoginTokenService loginTokenService;
    @Mock
    private cn.ray.application.security.SecretCipher secretCipher;

    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder();

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        authService = new AuthService(userRepository, emailCodeRepository, mailService, loginTokenService, secretCipher);
        // 注入 @Value 字段
        Field f = AuthService.class.getDeclaredField("codeExpirationMinutes");
        f.setAccessible(true);
        f.setInt(authService, 5);
        Field fallback = AuthService.class.getDeclaredField("consoleCodeFallback");
        fallback.setAccessible(true);
        fallback.setBoolean(authService, true);
        Field privateEndpoints = AuthService.class.getDeclaredField("allowPrivateLlmEndpoints");
        privateEndpoints.setAccessible(true);
        privateEndpoints.setBoolean(authService, true);
    }

    // ---------- BCrypt ----------

    @Test
    void register_storesBcryptHash_notPlaintext() {
        when(userRepository.existsByEmail("a@b.com")).thenReturn(false);
        when(userRepository.existsByUsername("alice")).thenReturn(false);
        when(emailCodeRepository.findLatestByEmailAndNotExpired(eq("a@b.com"), eq("REGISTER"), any()))
                .thenReturn(Optional.of(EmailCode.builder()
                        .id(1L).email("a@b.com").code("123456")
                        .used(false).createdAt(LocalDateTime.now())
                        .expiredAt(LocalDateTime.now().plusMinutes(5))
                        .build()));
        when(userRepository.save(any())).thenAnswer(inv -> {
            SysUser u = inv.getArgument(0);
            u.setId(10L);
            return u;
        });

        SysUser user = authService.register("alice", "a@b.com", "raw-password-1", "123456");

        assertNotNull(user.getPasswordHash());
        assertNotEquals("raw-password-1", user.getPasswordHash());
        // BCrypt 前缀
        assertTrue(user.getPasswordHash().startsWith("$2a$")
                || user.getPasswordHash().startsWith("$2b$")
                || user.getPasswordHash().startsWith("$2y$"));
        // 可被 BCrypt 校验
        assertTrue(ENCODER.matches("raw-password-1", user.getPasswordHash()));
        assertFalse(ENCODER.matches("wrong-password", user.getPasswordHash()));
    }

    @Test
    void login_wrongPassword_rejected() {
        SysUser user = SysUser.builder()
                .id(1L).email("a@b.com")
                .passwordHash(ENCODER.encode("correct"))
                .status("ACTIVE").role("USER")
                .build();
        when(userRepository.findByEmail("a@b.com")).thenReturn(Optional.of(user));

        assertThrows(IllegalArgumentException.class,
                () -> authService.login("a@b.com", "wrong"));
        verify(userRepository, never()).updateLastLoginAt(any());
    }

    @Test
    void login_legacySha256Hash_stillWorks() {
        // 兼容旧演示哈希
        String raw = "old-pass";
        String sha256;
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            sha256 = "sha256:" + java.util.HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        SysUser user = SysUser.builder()
                .id(1L).email("a@b.com").passwordHash(sha256)
                .status("ACTIVE").role("USER")
                .build();
        when(userRepository.findByEmail("a@b.com")).thenReturn(Optional.of(user));

        SysUser loggedIn = authService.login("a@b.com", raw);
        assertEquals(1L, loggedIn.getId());
        verify(userRepository).updateLastLoginAt(1L);
    }

    /** 账号不含 @ → 按用户名查，不该去碰 findByEmail */
    @Test
    void login_byUsername_succeeds() {
        SysUser user = SysUser.builder()
                .id(1L).username("alice").email("a@b.com")
                .passwordHash(ENCODER.encode("correct"))
                .status("ACTIVE").role("USER")
                .build();
        when(userRepository.findByUsername("alice")).thenReturn(Optional.of(user));

        SysUser loggedIn = authService.login("alice", "correct");

        assertEquals(1L, loggedIn.getId());
        verify(userRepository, never()).findByEmail(any());
        verify(userRepository).updateLastLoginAt(1L);
    }

    @Test
    void login_unknownUsername_rejected() {
        when(userRepository.findByUsername("ghost")).thenReturn(Optional.empty());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> authService.login("ghost", "any-password"));
        assertTrue(ex.getMessage().contains("账号或密码错误"));
        verify(userRepository, never()).updateLastLoginAt(any());
    }

    // ---------- 禁用 ----------

    @Test
    void login_disabledUser_rejected() {
        SysUser disabled = SysUser.builder()
                .id(1L).email("a@b.com")
                .passwordHash(ENCODER.encode("pwd"))
                .status("DISABLED").role("USER")
                .build();
        when(userRepository.findByEmail("a@b.com")).thenReturn(Optional.of(disabled));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> authService.login("a@b.com", "pwd"));
        assertTrue(ex.getMessage().contains("禁用"));
        verify(userRepository, never()).updateLastLoginAt(any());
    }

    @Test
    void isDisabled_trueOnlyForDisabledStatus() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(
                SysUser.builder().id(1L).status("DISABLED").build()));
        when(userRepository.findById(2L)).thenReturn(Optional.of(
                SysUser.builder().id(2L).status("ACTIVE").build()));
        when(userRepository.findById(3L)).thenReturn(Optional.empty());

        assertTrue(authService.isDisabled(1L));
        assertFalse(authService.isDisabled(2L));
        // 用户不存在 → 不拦截（由上层登录/鉴权兜底）
        assertFalse(authService.isDisabled(3L));
    }

    // ---------- 注册校验 ----------

    @Test
    void register_duplicateEmail_rejected() {
        when(userRepository.existsByEmail("a@b.com")).thenReturn(true);

        assertThrows(IllegalArgumentException.class,
                () -> authService.register("alice", "a@b.com", "pwd-12345", "123456"));
    }

    @Test
    void register_duplicateUsername_rejected() {
        when(userRepository.existsByEmail("a@b.com")).thenReturn(false);
        when(userRepository.existsByUsername("alice")).thenReturn(true);

        assertThrows(IllegalArgumentException.class,
                () -> authService.register("alice", "a@b.com", "pwd-12345", "123456"));
    }

    @Test
    void register_wrongCode_rejected() {
        when(userRepository.existsByEmail("a@b.com")).thenReturn(false);
        when(userRepository.existsByUsername("alice")).thenReturn(false);
        when(emailCodeRepository.findLatestByEmailAndNotExpired(eq("a@b.com"), eq("REGISTER"), any()))
                .thenReturn(Optional.of(EmailCode.builder()
                        .id(1L).code("123456").used(false)
                        .createdAt(LocalDateTime.now())
                        .expiredAt(LocalDateTime.now().plusMinutes(5))
                        .build()));

        assertThrows(IllegalArgumentException.class,
                () -> authService.register("alice", "a@b.com", "pwd", "999999"));
        verify(userRepository, never()).save(any());
    }

    @Test
    void register_expiredOrMissingCode_rejected() {
        when(userRepository.existsByEmail("a@b.com")).thenReturn(false);
        when(userRepository.existsByUsername("alice")).thenReturn(false);
        when(emailCodeRepository.findLatestByEmailAndNotExpired(eq("a@b.com"), eq("REGISTER"), any()))
                .thenReturn(Optional.empty());

        assertThrows(IllegalArgumentException.class,
                () -> authService.register("alice", "a@b.com", "pwd-12345", "123456"));
    }

    @Test
    void sendRegisterCode_duplicateEmail_rejected() {
        when(userRepository.existsByEmail("a@b.com")).thenReturn(true);

        assertThrows(IllegalArgumentException.class,
                () -> authService.sendRegisterCode("a@b.com"));
        verify(emailCodeRepository, never()).save(any());
    }

    @Test
    void sendRegisterCode_savesCodeAndDoesNotBlockOnMailFailure() {
        when(userRepository.existsByEmail("new@b.com")).thenReturn(false);
        doThrow(new RuntimeException("SMTP down")).when(mailService)
                .sendText(anyString(), anyString(), anyString());

        // 邮件失败应降级，不抛出
        assertDoesNotThrow(() -> authService.sendRegisterCode("new@b.com"));
        verify(emailCodeRepository).save(any(EmailCode.class));
        verify(emailCodeRepository).invalidatePrevious(
                eq("new@b.com"), eq("REGISTER"), nullable(Long.class));
    }

    @Test
    void sendRegisterCode_withoutSmtpOrExplicitFallback_isRejected() throws Exception {
        Field fallback = AuthService.class.getDeclaredField("consoleCodeFallback");
        fallback.setAccessible(true);
        fallback.setBoolean(authService, false);
        when(userRepository.existsByEmail("new@b.com")).thenReturn(false);
        when(mailService.isConfigured()).thenReturn(false);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> authService.sendRegisterCode("new@b.com"));

        assertTrue(ex.getMessage().contains("暂不可用"));
        verify(emailCodeRepository, never()).save(any());
    }

    // ---------- C 方案：密码强度 ----------

    @Test
    void register_weakPassword_rejectedBeforeAnyWrite() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> authService.register("alice", "a@b.com", "123456", "123456"));
        assertTrue(ex.getMessage().contains("至少"));
        verify(userRepository, never()).save(any());
        verify(emailCodeRepository, never()).save(any());
    }

    @Test
    void register_passwordWithoutDigit_rejected() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> authService.register("alice", "a@b.com", "onlyletters", "123456"));
        assertTrue(ex.getMessage().contains("字母和数字"));
    }

    @Test
    void register_commonPassword_rejected() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> authService.register("alice", "a@b.com", "password123", "123456"));
        assertTrue(ex.getMessage().contains("常见"));
    }

    // ---------- C 方案：重置密码 ----------

    @Test
    void sendResetCode_unknownEmail_silentlyIgnored() {
        when(userRepository.findByEmail("ghost@b.com")).thenReturn(Optional.empty());

        // 不暴露邮箱是否注册，也不落库验证码
        assertDoesNotThrow(() -> authService.sendResetCode("ghost@b.com"));
        verify(emailCodeRepository, never()).save(any());
    }

    @Test
    void sendResetCode_knownEmail_usesResetPurpose() {
        when(userRepository.findByEmail("a@b.com")).thenReturn(Optional.of(
                SysUser.builder().id(1L).email("a@b.com").status("ACTIVE").role("USER").build()));

        authService.sendResetCode("a@b.com");

        verify(emailCodeRepository).save(argThat(code -> "RESET".equals(code.getPurpose())));
    }

    @Test
    void resetPassword_updatesHashAndRevokesTokens() {
        when(userRepository.findByEmail("a@b.com")).thenReturn(Optional.of(
                SysUser.builder().id(1L).email("a@b.com").status("ACTIVE").role("USER").build()));
        when(emailCodeRepository.findLatestByEmailAndNotExpired(eq("a@b.com"), eq("RESET"), any()))
                .thenReturn(Optional.of(EmailCode.builder()
                        .id(7L).email("a@b.com").code("654321").purpose("RESET")
                        .used(false).createdAt(LocalDateTime.now())
                        .expiredAt(LocalDateTime.now().plusMinutes(5))
                        .build()));

        authService.resetPassword("a@b.com", "654321", "new-password-1");

        verify(emailCodeRepository).markAsUsed(7L);
        verify(userRepository).updatePassword(eq(1L), argThat(hash -> ENCODER.matches("new-password-1", hash)));
        verify(loginTokenService).revokeAllForUser(1L);
    }

    @Test
    void resetPassword_wrongCode_rejected() {
        when(userRepository.findByEmail("a@b.com")).thenReturn(Optional.of(
                SysUser.builder().id(1L).email("a@b.com").status("ACTIVE").role("USER").build()));
        when(emailCodeRepository.findLatestByEmailAndNotExpired(eq("a@b.com"), eq("RESET"), any()))
                .thenReturn(Optional.of(EmailCode.builder()
                        .id(7L).email("a@b.com").code("654321").purpose("RESET")
                        .used(false).createdAt(LocalDateTime.now())
                        .expiredAt(LocalDateTime.now().plusMinutes(5))
                        .build()));

        assertThrows(IllegalArgumentException.class,
                () -> authService.resetPassword("a@b.com", "000000", "new-password-1"));
        verify(userRepository, never()).updatePassword(any(), any());
        verify(loginTokenService, never()).revokeAllForUser(any());
    }

    @Test
    void register_invalidUsernameFormat_rejectedBeforeAnyWrite() {
        assertThrows(IllegalArgumentException.class,
                () -> authService.register("alice@b.com", "a@b.com", "pwd-12345", "123456"));
        assertThrows(IllegalArgumentException.class,
                () -> authService.register("ali ce", "a@b.com", "pwd-12345", "123456"));
        assertThrows(IllegalArgumentException.class,
                () -> authService.register("a".repeat(33), "a@b.com", "pwd-12345", "123456"));
        verify(userRepository, never()).save(any());
    }

    @Test
    void adminUnlockUser_clearsEmailChangeLockoutCaseInsensitively() {
        when(userRepository.findById(5L)).thenReturn(Optional.of(
                SysUser.builder().id(5L).username("alice").email("Alice@Example.com").status("ACTIVE").role("USER").build()));
        when(emailCodeRepository.findLatestByEmailAndNotExpired(eq("Alice@Example.com"), eq(AuthService.PURPOSE_EMAIL_CHANGE), any()))
                .thenReturn(Optional.of(EmailCode.builder()
                        .id(9L).email("Alice@Example.com").code("654321").purpose(AuthService.PURPOSE_EMAIL_CHANGE)
                        .used(false).createdAt(LocalDateTime.now()).expiredAt(LocalDateTime.now().plusMinutes(5)).build()));

        // 连续 4 次输错换绑验证码（小写邮箱传入）
        for (int i = 0; i < 4; i++) {
            assertThrows(IllegalArgumentException.class,
                    () -> authService.changeEmail(5L, "alice@example.com", "000000"));
        }

        // 管理员解锁后应一并清零换绑验证码失败计数，再次输错不会立刻作废（而是重新计数）
        authService.adminUnlockUser(5L);
        assertThrows(IllegalArgumentException.class,
                () -> authService.changeEmail(5L, "alice@example.com", "000000"));
        verify(emailCodeRepository, never()).markAsUsed(9L);
    }
}

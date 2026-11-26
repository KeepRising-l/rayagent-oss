package cn.ray.domain.identity.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 密码强度策略单测（与前端强度提示共用同一套规则）
 */
class PasswordPolicyTest {

    @Test
    void acceptsCompliantPassword() {
        assertDoesNotThrow(() -> PasswordPolicy.validate("rayagent2026"));
        assertDoesNotThrow(() -> PasswordPolicy.validate("Abc-12345"));
    }

    @Test
    void rejectsTooShort() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validate("abc123"));
        assertTrue(ex.getMessage().contains("至少 8 位"));
    }

    @Test
    void rejectsTooLong() {
        assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validate("a1".repeat(20)));
    }

    @Test
    void rejectsMissingLetterOrDigit() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validate("123456789")).getMessage().contains("字母和数字"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validate("abcdefghij")).getMessage().contains("字母和数字"));
    }

    @Test
    void rejectsPaddedWhitespace() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validate(" abc12345")).getMessage().contains("空格"));
    }

    @Test
    void rejectsCommonPassword() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validate("password123")).getMessage().contains("常见"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validate("qwerty123")).getMessage().contains("常见"));
    }

    @Test
    void strengthScoreMatchesRules() {
        assertEquals(0, PasswordPolicy.strength("abc"));
        assertEquals(1, PasswordPolicy.strength("password123"), "弱口令固定为 1 分");
        assertEquals(2, PasswordPolicy.strength("kite9231"), "字母+数字 8 位 = 2 分");
        assertTrue(PasswordPolicy.strength("Kite-9231") > 2, "带符号加分");
        assertEquals(4, PasswordPolicy.strength("Abc-123456789"));
    }
}

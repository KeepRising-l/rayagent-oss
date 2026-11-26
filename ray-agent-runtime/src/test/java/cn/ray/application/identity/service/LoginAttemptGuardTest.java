package cn.ray.application.identity.service;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 登录失败限流单测：阈值触发验证码、达上限锁定、成功清零
 */
class LoginAttemptGuardTest {

    private static final String EMAIL = "a@b.com";
    private static final String IP = "127.0.0.1";

    private LoginAttemptGuard newGuard(int maxFailures, int captchaAfter, int lockMinutes) throws Exception {
        LoginAttemptGuard guard = new LoginAttemptGuard();
        set(guard, "maxFailures", maxFailures);
        set(guard, "captchaAfterFailures", captchaAfter);
        set(guard, "lockMinutes", lockMinutes);
        set(guard, "failureWindowMinutes", 30);
        return guard;
    }

    private void set(Object target, String name, int value) throws Exception {
        Field f = LoginAttemptGuard.class.getDeclaredField(name);
        f.setAccessible(true);
        f.setInt(target, value);
    }

    @Test
    void captchaRequiredOnlyAfterThreshold() throws Exception {
        LoginAttemptGuard guard = newGuard(5, 3, 15);

        assertFalse(guard.isCaptchaRequired(EMAIL, IP));
        guard.onFailure(EMAIL, IP);
        guard.onFailure(EMAIL, IP);
        assertFalse(guard.isCaptchaRequired(EMAIL, IP), "2 次失败还不要求验证码");
        guard.onFailure(EMAIL, IP);
        assertTrue(guard.isCaptchaRequired(EMAIL, IP), "第 3 次失败后要求验证码");
    }

    @Test
    void locksAfterMaxFailuresAndRejectsFurtherAttempts() throws Exception {
        LoginAttemptGuard guard = newGuard(5, 3, 15);

        for (int i = 0; i < 5; i++) {
            guard.assertAllowed(EMAIL, IP);
            guard.onFailure(EMAIL, IP);
        }

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> guard.assertAllowed(EMAIL, IP));
        assertTrue(ex.getMessage().contains("分钟后再试"));
        assertEquals(0, guard.remainingAttempts(EMAIL, IP));
    }

    @Test
    void successResetsCounter() throws Exception {
        LoginAttemptGuard guard = newGuard(5, 3, 15);
        guard.onFailure(EMAIL, IP);
        guard.onFailure(EMAIL, IP);
        guard.onFailure(EMAIL, IP);
        assertTrue(guard.isCaptchaRequired(EMAIL, IP));

        guard.onSuccess(EMAIL, IP);

        assertFalse(guard.isCaptchaRequired(EMAIL, IP), "登录成功应清零");
        assertEquals(5, guard.remainingAttempts(EMAIL, IP));
        assertDoesNotThrow(() -> guard.assertAllowed(EMAIL, IP));
    }

    @Test
    void countersAreIsolatedByEmailAndIp() throws Exception {
        LoginAttemptGuard guard = newGuard(5, 3, 15);
        for (int i = 0; i < 5; i++) {
            guard.onFailure(EMAIL, IP);
        }

        assertDoesNotThrow(() -> guard.assertAllowed(EMAIL, "10.0.0.2"), "换 IP 不受影响");
        assertDoesNotThrow(() -> guard.assertAllowed("other@b.com", IP), "换邮箱不受影响");
        assertThrows(IllegalArgumentException.class, () -> guard.assertAllowed(EMAIL, IP));
    }
}

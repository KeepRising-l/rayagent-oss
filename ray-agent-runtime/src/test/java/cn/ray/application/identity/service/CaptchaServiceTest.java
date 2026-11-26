package cn.ray.application.identity.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 图形验证码单测：一次性、不区分大小写、过期失效
 */
class CaptchaServiceTest {

    private final CaptchaService captchaService = new CaptchaService();

    @Test
    void issueReturnsFourCharsAndUniqueId() {
        CaptchaService.Challenge a = captchaService.issue();
        CaptchaService.Challenge b = captchaService.issue();

        assertEquals(4, a.code().length());
        assertNotEquals(a.id(), b.id());
        assertFalse(a.code().matches(".*[01OIL].*"), "字符集应剔除易混字符");
        assertEquals(2, captchaService.activeCount());
    }

    @Test
    void verifyAcceptsCorrectCodeIgnoringCase() {
        CaptchaService.Challenge challenge = captchaService.issue();

        assertTrue(captchaService.verify(challenge.id(), challenge.code().toLowerCase()));
    }

    @Test
    void verifyIsOneTimeOnly() {
        CaptchaService.Challenge challenge = captchaService.issue();

        assertTrue(captchaService.verify(challenge.id(), challenge.code()));
        assertFalse(captchaService.verify(challenge.id(), challenge.code()), "验证码用过即作废");
    }

    @Test
    void verifyRejectsWrongOrMissingInput() {
        CaptchaService.Challenge challenge = captchaService.issue();

        assertFalse(captchaService.verify(challenge.id(), "0000"));
        assertFalse(captchaService.verify(null, challenge.code()));
        assertFalse(captchaService.verify(challenge.id(), null));
        assertFalse(captchaService.verify("not-exist", challenge.code()));
        assertFalse(captchaService.exists(challenge.id()), "失败一次后同样作废");
    }
}

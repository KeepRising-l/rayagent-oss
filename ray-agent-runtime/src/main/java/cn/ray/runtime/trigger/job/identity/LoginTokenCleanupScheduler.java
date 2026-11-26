package cn.ray.runtime.trigger.job.identity;

import cn.ray.application.identity.port.EmailCodeRepository;
import cn.ray.application.identity.service.LoginTokenService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 认证凭据定期清理（纯调度薄层）：
 * <ul>
 *   <li>通过 {@link LoginTokenService#purgeExpired()} 清理已过期的登录令牌（{@code login_token}）</li>
 *   <li>通过 {@link EmailCodeRepository#cleanupExpired(LocalDateTime)} 清理过期超 1 天的邮箱验证码（{@code sys_email_code}）</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LoginTokenCleanupScheduler {

    private final LoginTokenService loginTokenService;

    @Autowired(required = false)
    private EmailCodeRepository emailCodeRepository;

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 300_000)
    public void purge() {
        int removedTokens = loginTokenService.purgeExpired();
        int removedCodes = emailCodeRepository == null
                ? 0
                : emailCodeRepository.cleanupExpired(LocalDateTime.now().minusDays(1));
        if (removedTokens > 0 || removedCodes > 0) {
            log.info("[Auth] 已清理过期登录令牌 {} 条、过期邮箱验证码 {} 条", removedTokens, removedCodes);
        }
    }
}

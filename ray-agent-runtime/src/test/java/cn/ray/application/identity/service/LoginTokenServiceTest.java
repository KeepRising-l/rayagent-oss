package cn.ray.application.identity.service;

import cn.ray.application.identity.port.LoginTokenRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 登录令牌服务单测：用内存假仓储 + 可拨动的时钟，覆盖签发/解析/过期/续期/吊销。
 */
class LoginTokenServiceTest {

    /** 可手动拨动时间的时钟 */
    static class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-10-15T00:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** 内存假仓储：记录写入次数，用来断言"续期不是每次都写库" */
    static class FakeRepo implements LoginTokenRepository {
        final Map<String, TokenRecord> rows = new HashMap<>();
        int updateCount = 0;

        @Override
        public void save(String tokenHash, Long userId, LocalDateTime expiresAt) {
            rows.put(tokenHash, new TokenRecord(userId, expiresAt));
        }

        @Override
        public Optional<TokenRecord> findByHash(String tokenHash) {
            return Optional.ofNullable(rows.get(tokenHash));
        }

        @Override
        public void updateExpiry(String tokenHash, LocalDateTime expiresAt) {
            updateCount++;
            TokenRecord old = rows.get(tokenHash);
            if (old != null) {
                rows.put(tokenHash, new TokenRecord(old.userId(), expiresAt));
            }
        }

        @Override
        public void deleteByHash(String tokenHash) {
            rows.remove(tokenHash);
        }

        @Override
        public int deleteByUserId(Long userId) {
            int before = rows.size();
            rows.values().removeIf(r -> r.userId().equals(userId));
            return before - rows.size();
        }

        @Override
        public int deleteExpired(LocalDateTime now) {
            int before = rows.size();
            rows.values().removeIf(r -> !r.expiresAt().isAfter(now));
            return before - rows.size();
        }
    }

    private MutableClock clock;
    private FakeRepo repo;
    private LoginTokenService service;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        repo = new FakeRepo();
        service = new LoginTokenService(repo, clock);
    }

    @Test
    void issuedTokenResolvesToUser() {
        String token = service.issue(7L);

        assertEquals(Optional.of(7L), service.resolve(token));
    }

    @Test
    void databaseNeverStoresRawToken() {
        String token = service.issue(7L);

        assertFalse(repo.rows.containsKey(token), "库里只能存哈希，不能存令牌原文");
        assertEquals(1, repo.rows.size());
        assertEquals(64, repo.rows.keySet().iterator().next().length(), "SHA-256 十六进制为 64 位");
    }

    @Test
    void unknownBlankAndNullTokensResolveToEmpty() {
        assertTrue(service.resolve("not-a-token").isEmpty());
        assertTrue(service.resolve("  ").isEmpty());
        assertTrue(service.resolve(null).isEmpty());
    }

    @Test
    void tokenIsTrimmedBeforeLookup() {
        String token = service.issue(7L);

        assertEquals(Optional.of(7L), service.resolve("  " + token + " "));
    }

    @Test
    void expiredTokenIsRejectedAndRemoved() {
        String token = service.issue(7L);

        clock.advance(Duration.ofMillis(LoginTokenService.TTL_MILLIS).plusSeconds(1));

        assertTrue(service.resolve(token).isEmpty());
        assertTrue(repo.rows.isEmpty(), "过期令牌被访问时应顺手清掉");
    }

    @Test
    void freshTokenIsNotRewrittenOnEveryRequest() {
        String token = service.issue(7L);

        clock.advance(Duration.ofHours(1));
        service.resolve(token);
        service.resolve(token);

        assertEquals(0, repo.updateCount, "剩余有效期仍超过一半时不应写库续期");
    }

    @Test
    void tokenPastHalfLifeIsSlidingRenewed() {
        String token = service.issue(7L);

        // 过 5 天：剩余 2 天，不足一半（3.5 天）
        clock.advance(Duration.ofDays(5));
        assertEquals(Optional.of(7L), service.resolve(token));
        assertEquals(1, repo.updateCount);

        // 续期后再过 5 天仍然有效（若没续期，总共 10 天早已过期）
        clock.advance(Duration.ofDays(5));
        assertEquals(Optional.of(7L), service.resolve(token));
    }

    @Test
    void remainingSecondsReflectsTtlAndIsZeroForInvalidToken() {
        String token = service.issue(7L);

        assertEquals(LoginTokenService.TTL_MILLIS / 1000, service.remainingSeconds(token));

        clock.advance(Duration.ofDays(1));
        assertEquals(6L * 24 * 3600, service.remainingSeconds(token));

        assertEquals(0, service.remainingSeconds("not-a-token"));
        assertEquals(0, service.remainingSeconds(null));
    }

    @Test
    void revokeInvalidatesOnlyThatToken() {
        String a = service.issue(7L);
        String b = service.issue(7L);

        service.revoke(a);

        assertTrue(service.resolve(a).isEmpty());
        assertEquals(Optional.of(7L), service.resolve(b));
    }

    @Test
    void revokeNullIsHarmless() {
        service.issue(7L);

        assertDoesNotThrow(() -> service.revoke(null));
        assertEquals(1, repo.rows.size());
    }

    @Test
    void revokeAllForUserKicksEveryDeviceButNotOthers() {
        String a = service.issue(7L);
        String b = service.issue(7L);
        String other = service.issue(8L);

        int removed = service.revokeAllForUser(7L);

        assertEquals(2, removed);
        assertTrue(service.resolve(a).isEmpty());
        assertTrue(service.resolve(b).isEmpty());
        assertEquals(Optional.of(8L), service.resolve(other));
        assertEquals(0, service.revokeAllForUser(null));
    }

    @Test
    void purgeExpiredRemovesOnlyExpiredRows() {
        service.issue(7L);
        clock.advance(Duration.ofDays(6));
        service.issue(8L);
        clock.advance(Duration.ofDays(2)); // 第一枚已过期，第二枚还剩 5 天

        int purged = service.purgeExpired();

        assertEquals(1, purged);
        assertEquals(1, repo.rows.size());
    }

    @Test
    void cleanupSchedulerPurgesBothTokensAndExpiredEmailCodes() {
        service.issue(7L);
        clock.advance(Duration.ofDays(8));
        var codeRepo = org.mockito.Mockito.mock(cn.ray.application.identity.port.EmailCodeRepository.class);
        org.mockito.Mockito.when(codeRepo.cleanupExpired(org.mockito.ArgumentMatchers.any())).thenReturn(3);

        var scheduler = new cn.ray.runtime.trigger.job.identity.LoginTokenCleanupScheduler(service);
        org.springframework.test.util.ReflectionTestUtils.setField(scheduler, "emailCodeRepository", codeRepo);
        scheduler.purge();

        assertEquals(0, repo.rows.size());
        org.mockito.Mockito.verify(codeRepo).cleanupExpired(org.mockito.ArgumentMatchers.any());
    }
}

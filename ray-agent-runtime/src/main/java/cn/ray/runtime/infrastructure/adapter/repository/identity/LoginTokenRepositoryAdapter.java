package cn.ray.runtime.infrastructure.adapter.repository.identity;

import cn.ray.application.identity.port.LoginTokenRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 登录令牌仓储实现（JDBC，表 {@code login_token}）
 */
@Repository
@RequiredArgsConstructor
public class LoginTokenRepositoryAdapter implements LoginTokenRepository {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void save(String tokenHash, Long userId, LocalDateTime expiresAt) {
        jdbcTemplate.update(
                "INSERT INTO login_token (token_hash, user_id, expires_at, created_at) VALUES (?, ?, ?, ?)",
                tokenHash, userId, Timestamp.valueOf(expiresAt), Timestamp.valueOf(LocalDateTime.now()));
    }

    @Override
    public Optional<TokenRecord> findByHash(String tokenHash) {
        return jdbcTemplate.query(
                        "SELECT user_id, expires_at FROM login_token WHERE token_hash = ?",
                        (rs, rowNum) -> new TokenRecord(
                                rs.getLong("user_id"),
                                rs.getTimestamp("expires_at").toLocalDateTime()),
                        tokenHash)
                .stream().findFirst();
    }

    @Override
    public void updateExpiry(String tokenHash, LocalDateTime expiresAt) {
        jdbcTemplate.update(
                "UPDATE login_token SET expires_at = ? WHERE token_hash = ?",
                Timestamp.valueOf(expiresAt), tokenHash);
    }

    @Override
    public void deleteByHash(String tokenHash) {
        jdbcTemplate.update("DELETE FROM login_token WHERE token_hash = ?", tokenHash);
    }

    @Override
    public int deleteByUserId(Long userId) {
        return jdbcTemplate.update("DELETE FROM login_token WHERE user_id = ?", userId);
    }

    @Override
    public int deleteExpired(LocalDateTime now) {
        return jdbcTemplate.update("DELETE FROM login_token WHERE expires_at <= ?", Timestamp.valueOf(now));
    }
}

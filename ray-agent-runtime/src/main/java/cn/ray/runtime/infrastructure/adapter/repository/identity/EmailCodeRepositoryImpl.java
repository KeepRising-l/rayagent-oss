package cn.ray.runtime.infrastructure.adapter.repository.identity;

import cn.ray.domain.identity.model.EmailCode;
import cn.ray.application.identity.port.EmailCodeRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 邮箱验证码仓储实现
 */
@Repository
@RequiredArgsConstructor
public class EmailCodeRepositoryImpl implements EmailCodeRepository {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public EmailCode save(EmailCode code) {
        String sql = """
            INSERT INTO sys_email_code (email, code, purpose, used, created_at, expired_at)
            VALUES (?, ?, ?, FALSE, ?, ?) RETURNING id
            """;
        Long id = jdbcTemplate.queryForObject(sql, Long.class,
                code.getEmail(),
                code.getCode(),
                code.getPurpose() == null ? "REGISTER" : code.getPurpose(),
                LocalDateTime.now(),
                code.getExpiredAt());
        code.setId(id);
        code.setUsed(false);
        return code;
    }

    @Override
    public Optional<EmailCode> findById(Long id) {
        return jdbcTemplate.query(
                "SELECT * FROM sys_email_code WHERE id = ?", EmailCodeRepositoryImpl::map, id)
                .stream().findFirst();
    }

    @Override
    public Optional<EmailCode> findLatestByEmailAndNotExpired(String email, String purpose, LocalDateTime now) {
        return jdbcTemplate.query("""
            SELECT * FROM sys_email_code
            WHERE email = ? AND purpose = ? AND used = FALSE AND expired_at > ?
            ORDER BY id DESC LIMIT 1
            """, EmailCodeRepositoryImpl::map, email,
                purpose == null ? "REGISTER" : purpose, now).stream().findFirst();
    }

    @Override
    public void markAsUsed(Long codeId) {
        jdbcTemplate.update("UPDATE sys_email_code SET used = TRUE WHERE id = ?", codeId);
    }

    @Override
    public void invalidatePrevious(String email, String purpose, Long keepId) {
        jdbcTemplate.update("""
                UPDATE sys_email_code SET used = TRUE
                WHERE email = ? AND purpose = ? AND id < ? AND used = FALSE
                """, email, purpose, keepId);
    }

    @Override
    public int cleanupExpired(LocalDateTime expiredTime) {
        return jdbcTemplate.update("DELETE FROM sys_email_code WHERE expired_at < ?", expiredTime);
    }

    private static EmailCode map(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return EmailCode.builder()
                .id(rs.getLong("id"))
                .email(rs.getString("email"))
                .code(rs.getString("code"))
                .purpose(rs.getString("purpose"))
                .used(rs.getBoolean("used"))
                .createdAt(rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toLocalDateTime())
                .expiredAt(rs.getTimestamp("expired_at") == null ? null : rs.getTimestamp("expired_at").toLocalDateTime())
                .build();
    }
}

package cn.ray.runtime.infrastructure.adapter.repository.identity;

import cn.ray.domain.identity.model.SysUser;
import cn.ray.application.identity.port.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 用户仓储实现
 */
@Repository
@RequiredArgsConstructor
public class UserRepositoryImpl implements UserRepository {

    private final JdbcTemplate jdbcTemplate;

    private static final RowMapper<SysUser> MAPPER = (rs, rowNum) -> SysUser.builder()
            .id(rs.getLong("id"))
            .username(rs.getString("username"))
            .email(rs.getString("email"))
            .passwordHash(rs.getString("password_hash"))
            .status(rs.getString("status"))
            .role(rs.getString("role"))
            .nickname(rs.getString("nickname"))
            .avatar(rs.getString("avatar"))
            .createdAt(rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toLocalDateTime())
            .updatedAt(rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toLocalDateTime())
            .lastLoginAt(rs.getTimestamp("last_login_at") == null ? null : rs.getTimestamp("last_login_at").toLocalDateTime())
            .llmBaseUrl(rs.getString("llm_base_url"))
            .llmApiKey(rs.getString("llm_api_key"))
            .llmModel(rs.getString("llm_model"))
            .build();

    @Override
    public SysUser save(SysUser user) {
        if (user.getId() == null) {
            // 新增用户
            String sql = """
                INSERT INTO sys_user (username, email, password_hash, status, role, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id
                """;
            Long id = jdbcTemplate.queryForObject(sql, Long.class,
                    user.getUsername(),
                    user.getEmail(),
                    user.getPasswordHash(),
                    user.getStatus(),
                    user.getRole(),
                    LocalDateTime.now(),
                    LocalDateTime.now());
            return SysUser.builder()
                    .id(id)
                    .username(user.getUsername())
                    .email(user.getEmail())
                    .passwordHash(user.getPasswordHash())
                    .status(user.getStatus())
                    .role(user.getRole())
                    .createdAt(LocalDateTime.now())
                    .updatedAt(LocalDateTime.now())
                    .build();
        } else {
            // 更新用户
            String sql = """
                UPDATE sys_user 
                SET username = ?, email = ?, password_hash = ?, status = ?, role = ?, updated_at = ?
                WHERE id = ?
                """;
            jdbcTemplate.update(sql,
                    user.getUsername(),
                    user.getEmail(),
                    user.getPasswordHash(),
                    user.getStatus(),
                    user.getRole(),
                    LocalDateTime.now(),
                    user.getId());
            return user;
        }
    }

    @Override
    public Optional<SysUser> findById(Long id) {
        return findBySql("WHERE id = ?", id);
    }

    @Override
    public Optional<SysUser> findByEmail(String email) {
        return findBySql("WHERE email = ?", email);
    }

    @Override
    public Optional<SysUser> findByUsername(String username) {
        return findBySql("WHERE username = ?", username);
    }

    @Override
    public boolean existsByEmail(String email) {
        String sql = "SELECT EXISTS(SELECT 1 FROM sys_user WHERE email = ?)";
        Boolean exists = jdbcTemplate.queryForObject(sql, Boolean.class, email);
        return Boolean.TRUE.equals(exists);
    }

    @Override
    public boolean existsByUsername(String username) {
        String sql = "SELECT EXISTS(SELECT 1 FROM sys_user WHERE username = ?)";
        Boolean exists = jdbcTemplate.queryForObject(sql, Boolean.class, username);
        return Boolean.TRUE.equals(exists);
    }

    @Override
    public void updateLastLoginAt(Long userId) {
        String sql = "UPDATE sys_user SET last_login_at = ? WHERE id = ?";
        jdbcTemplate.update(sql, LocalDateTime.now(), userId);
    }

    @Override
    public void updatePassword(Long userId, String passwordHash) {
        String sql = "UPDATE sys_user SET password_hash = ?, updated_at = ? WHERE id = ?";
        jdbcTemplate.update(sql, passwordHash, LocalDateTime.now(), userId);
    }

    @Override
    public void updateProfile(Long userId, String nickname, String avatar) {
        // null 表示不改这一项，避免「只想改头像」把昵称清空
        String sql = """
            UPDATE sys_user
            SET nickname = COALESCE(?, nickname),
                avatar = COALESCE(?, avatar),
                updated_at = ?
            WHERE id = ?
            """;
        jdbcTemplate.update(sql, nickname, avatar, LocalDateTime.now(), userId);
    }

    @Override
    public void updateEmail(Long userId, String email) {
        String sql = "UPDATE sys_user SET email = ?, updated_at = ? WHERE id = ?";
        jdbcTemplate.update(sql, email, LocalDateTime.now(), userId);
    }

    @Override
    public void updateLlmConfig(Long userId, String baseUrl, String apiKey, String model) {
        String sql = """
            UPDATE sys_user
            SET llm_base_url = ?, llm_api_key = ?, llm_model = ?, updated_at = ?
            WHERE id = ?
            """;
        jdbcTemplate.update(sql, baseUrl, apiKey, model, LocalDateTime.now(), userId);
    }

    private Optional<SysUser> findBySql(String whereClause, Object param) {
        String sql = "SELECT * FROM sys_user " + whereClause;
        return jdbcTemplate.query(sql, MAPPER, param).stream().findFirst();
    }
}

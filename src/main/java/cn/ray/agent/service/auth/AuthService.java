package cn.ray.agent.service.auth;

import cn.ray.agent.common.BizException;
import cn.ray.agent.entity.SysUser;
import cn.ray.agent.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.UUID;

/**
 * 极简认证服务：只保留核心的 BCrypt 密码校验与 SHA-256 哈希令牌签发。
 */
@Service
@RequiredArgsConstructor
public class AuthService {

    private static final int TOKEN_TTL_DAYS = 7;
    private final UserMapper userMapper;
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    public record LoginResult(SysUser user, String token, long expiresInSeconds) {}

    public LoginResult login(String account, String password) {
        if (account == null || account.isBlank() || password == null || password.isEmpty()) {
            throw new BizException(400, "请输入账号和密码");
        }
        SysUser user = userMapper.findByAccount(account.trim());
        if (user == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
            throw new BizException(401, "账号或密码错误");
        }
        if (!"ACTIVE".equalsIgnoreCase(user.getStatus())) {
            throw new BizException(403, "账号已被禁用");
        }
        String rawToken = UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "");
        LocalDateTime expiresAt = LocalDateTime.now().plusDays(TOKEN_TTL_DAYS);
        // 数据库只存 SHA-256 摘要，哪怕脱库攻击者也无法反推原始登录 Token
        userMapper.insertToken(sha256Hex(rawToken), user.getId(), expiresAt);
        return new LoginResult(user, rawToken, TOKEN_TTL_DAYS * 86400L);
    }

    public Long resolveUserIdByToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return null;
        }
        return userMapper.findValidUserIdByTokenHash(sha256Hex(rawToken.trim()), LocalDateTime.now());
    }

    public void logout(String rawToken) {
        if (rawToken != null && !rawToken.isBlank()) {
            userMapper.deleteToken(sha256Hex(rawToken.trim()));
        }
    }

    public SysUser getById(Long userId) {
        SysUser user = userMapper.findById(userId);
        if (user == null) {
            throw new BizException(404, "用户不存在");
        }
        return user;
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}

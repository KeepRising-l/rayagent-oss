package cn.ray.application.identity.service;

import cn.ray.domain.identity.model.EmailCode;
import cn.ray.domain.identity.model.SysUser;
import cn.ray.domain.identity.service.PasswordPolicy;
import cn.ray.application.identity.port.EmailCodeRepository;
import cn.ray.application.identity.port.UserRepository;
import cn.ray.application.security.OutboundUrlPolicy;
import cn.ray.application.security.SecretCipher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户认证服务
 *
 * <p>覆盖：注册发码 / 注册 / 登录（邮箱或用户名）/ 重置密码发码 / 重置密码。
 * 验证码按用途（REGISTER / RESET）隔离，两类码不能互相顶替。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AuthService {

    /** 注册用途验证码 */
    public static final String PURPOSE_REGISTER = "REGISTER";

    /** 重置密码用途验证码 */
    public static final String PURPOSE_RESET = "RESET";

    /** 换绑邮箱用途验证码（发给新邮箱） */
    public static final String PURPOSE_EMAIL_CHANGE = "EMAIL_CHANGE";

    /** BCrypt 自动加盐，抗彩虹表 */
    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder();

    /** 验证码生成用加密随机数（java.util.Random 可预测，6 位码会被缩小猜测面） */
    private static final SecureRandom CODE_RANDOM = new SecureRandom();

    /** 单枚验证码允许的最大连续校验失败次数：达到即作废，防 6 位码在有效期内被暴力枚举 */
    private static final int CODE_MAX_ATTEMPTS = 5;

    /**
     * 验证码连续校验失败计数（email|purpose → 次数）。
     * 内存实现（与 LoginAttemptGuard 同一口径，单实例部署够用）；
     * 计满后同时把验证码 markAsUsed 持久作废，重启也不会复活。
     */
    private final Map<String, Integer> codeFailures = new ConcurrentHashMap<>();

    private final UserRepository userRepository;
    private final EmailCodeRepository emailCodeRepository;
    private final MailService mailService;
    private final LoginTokenService loginTokenService;
    private final SecretCipher secretCipher;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LoginAttemptGuard loginAttemptGuard;

    @Value("${email.verification-code-expiration-minutes:5}")
    private int codeExpirationMinutes;

    @Value("${auth.email-code.console-fallback:false}")
    private boolean consoleCodeFallback;

    @Value("${llm.allow-private-endpoints:false}")
    private boolean allowPrivateLlmEndpoints;

    @Value("${llm.allowed-hosts:}")
    private String allowedLlmHosts;

    @Value("${llm.allowed-ports:}")
    private String allowedLlmPorts;

    // ─────────────────────────── 注册 ───────────────────────────

    public void sendRegisterCode(String email) {
        if (userRepository.existsByEmail(email)) {
            throw new IllegalArgumentException("该邮箱已被注册");
        }
        String code = issueCode(email, PURPOSE_REGISTER,
                "Ray-Agent 注册验证码", "您的注册验证码是 ");
        log.info("[Auth] 注册验证码已下发 {}（{} 分钟内有效）", maskEmail(email), codeExpirationMinutes);
    }

    public SysUser register(String username, String email, String password, String code) {
        username = validateUsername(username);
        PasswordPolicy.validate(password);
        if (userRepository.existsByEmail(email)) {
            throw new IllegalArgumentException("该邮箱已被注册");
        }
        if (userRepository.existsByUsername(username)) {
            throw new IllegalArgumentException("该用户名已被使用");
        }

        EmailCode emailCode = requireValidCode(email, PURPOSE_REGISTER, code);

        SysUser user = SysUser.builder()
                .username(username)
                .email(email)
                .passwordHash(ENCODER.encode(password))
                .status("ACTIVE")
                .role("USER")
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
        SysUser saved = userRepository.save(user);
        emailCodeRepository.markAsUsed(emailCode.getId());
        return saved;
    }

    /**
     * 用户名规则：1~32 个字符，不含 @（登录时含 @ 的账号按邮箱查询）、空白与控制字符。
     */
    static String validateUsername(String username) {
        String name = username == null ? "" : username.trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("请输入用户名");
        }
        if (name.length() > 32) {
            throw new IllegalArgumentException("用户名最多 32 个字符");
        }
        if (name.indexOf('@') >= 0) {
            throw new IllegalArgumentException("用户名不能包含 @");
        }
        if (name.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            throw new IllegalArgumentException("用户名不能包含空白或控制字符");
        }
        return name;
    }

    /** 验证码失败计数 key：邮箱大小写不敏感，避免换个大小写绕过错误次数上限 */
    private static String attemptKey(String email, String purpose) {
        return (email == null ? "" : email.trim().toLowerCase(java.util.Locale.ROOT)) + "|" + purpose;
    }

    // ─────────────────────────── 登录 ───────────────────────────

    /**
     * 登录：账号可以是邮箱，也可以是用户名
     *
     * <p>分流规则与前端一致：含 {@code @} 当邮箱查，否则当用户名查。
     */
    public SysUser login(String account, String password) {
        Optional<SysUser> userOpt = findByAccount(account);
        if (userOpt.isEmpty()) {
            throw new IllegalArgumentException("账号或密码错误");
        }
        SysUser user = userOpt.get();
        if ("DISABLED".equals(user.getStatus())) {
            throw new IllegalArgumentException("账号已被禁用，请联系管理员");
        }
        if (!matches(password, user.getPasswordHash())) {
            throw new IllegalArgumentException("账号或密码错误");
        }
        userRepository.updateLastLoginAt(user.getId());
        return user;
    }

    /** 按账号定位用户：邮箱走 findByEmail，用户名走 findByUsername；查不到回空 */
    private Optional<SysUser> findByAccount(String account) {
        if (account == null || account.isBlank()) {
            return Optional.empty();
        }
        String trimmed = account.trim();
        return trimmed.contains("@")
                ? userRepository.findByEmail(trimmed)
                : userRepository.findByUsername(trimmed);
    }

    public SysUser getCurrentUser(Long userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("用户不存在"));
    }

    /** 被禁用则 true（提问前拦截） */
    public boolean isDisabled(Long userId) {
        return userRepository.findById(userId)
                .map(u -> "DISABLED".equals(u.getStatus()))
                .orElse(false);
    }

    // ─────────────────────── 忘记密码 / 重置 ───────────────────────

    /**
     * 发送重置密码验证码
     *
     * <p>不暴露邮箱是否已注册：未注册时静默返回，接口一律回成功文案，避免邮箱枚举。
     */
    public void sendResetCode(String email) {
        ensureCodeDeliveryAvailable();
        Optional<SysUser> userOpt = userRepository.findByEmail(email);
        if (userOpt.isEmpty()) {
            log.info("[Auth] 重置验证码请求未命中账号，静默忽略：{}", maskEmail(email));
            return;
        }
        String code = issueCode(email, PURPOSE_RESET,
                "Ray-Agent 密码重置验证码", "您的密码重置验证码是 ");
        log.info("[Auth] 重置验证码已下发 {}（{} 分钟内有效）", maskEmail(email), codeExpirationMinutes);
    }

    /**
     * 用验证码重置密码；成功后吊销该用户全部登录令牌
     */
    public void resetPassword(String email, String code, String newPassword) {
        PasswordPolicy.validate(newPassword);
        SysUser user = userRepository.findByEmail(email)
                .orElseThrow(() -> new IllegalArgumentException("验证码错误或已过期"));

        EmailCode emailCode = requireValidCode(email, PURPOSE_RESET, code);
        emailCodeRepository.markAsUsed(emailCode.getId());
        userRepository.updatePassword(user.getId(), ENCODER.encode(newPassword));
        // 改密后旧会话全部失效，防止被盗令牌继续可用
        loginTokenService.revokeAllForUser(user.getId());
    }

    /**
     * 已登录用户修改自身密码：校验当前密码与新密码策略。
     */
    public void changePassword(Long userId, String currentPassword, String newPassword) {
        if (currentPassword == null || currentPassword.isBlank()) {
            throw new IllegalArgumentException("请填写当前密码");
        }
        PasswordPolicy.validate(newPassword);
        SysUser user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("用户不存在"));
        if (!matches(currentPassword, user.getPasswordHash())) {
            throw new IllegalArgumentException("当前密码错误");
        }
        if (matches(newPassword, user.getPasswordHash())) {
            throw new IllegalArgumentException("新密码不能与当前密码相同");
        }
        userRepository.updatePassword(user.getId(), ENCODER.encode(newPassword));
        if (loginAttemptGuard != null) {
            loginAttemptGuard.clearForAccount(user.getUsername());
            loginAttemptGuard.clearForAccount(user.getEmail());
        }
        log.info("[Auth] 用户 #{} ({}) 已修改登录密码", user.getId(), user.getUsername());
    }

    /**
     * 管理员直接重置指定用户密码：校验密码策略、更新 BCrypt 哈希、吊销全部登录令牌并解除登录失败锁定。
     */
    public void adminResetPassword(Long userId, String newPassword) {
        PasswordPolicy.validate(newPassword);
        SysUser user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("用户不存在"));
        userRepository.updatePassword(user.getId(), ENCODER.encode(newPassword));
        loginTokenService.revokeAllForUser(user.getId());
        if (loginAttemptGuard != null) {
            loginAttemptGuard.clearForAccount(user.getUsername());
            loginAttemptGuard.clearForAccount(user.getEmail());
        }
        log.info("[Auth] 管理员已重置用户 #{} ({}) 的密码并吊销旧会话", user.getId(), user.getUsername());
    }

    /**
     * 管理员解除指定用户的登录失败锁定与验证码计数。
     */
    public void adminUnlockUser(Long userId) {
        SysUser user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("用户不存在"));
        if (loginAttemptGuard != null) {
            loginAttemptGuard.clearForAccount(user.getUsername());
            loginAttemptGuard.clearForAccount(user.getEmail());
        }
        if (user.getEmail() != null) {
            codeFailures.remove(attemptKey(user.getEmail(), PURPOSE_RESET));
            codeFailures.remove(attemptKey(user.getEmail(), PURPOSE_REGISTER));
            codeFailures.remove(attemptKey(user.getEmail(), PURPOSE_EMAIL_CHANGE));
        }
    }

    /**
     * 管理员强制吊销指定用户的全部持久化登录令牌（例如禁用账号时）。
     */
    public void adminRevokeTokens(Long userId) {
        loginTokenService.revokeAllForUser(userId);
    }

    // ─────────────────────── 资料与换绑邮箱 ───────────────────────

    /**
     * 更新昵称 / 头像；null 字段表示不改动，昵称传空串表示清空（回退显示用户名）
     */
    public SysUser updateProfile(Long userId, String nickname, String avatar) {
        if (nickname != null) {
            String trimmed = nickname.trim();
            if (trimmed.length() > 20) {
                throw new IllegalArgumentException("昵称最长 20 个字符");
            }
            nickname = trimmed;
        }
        if (avatar != null && !avatar.isBlank() && !UserAvatarService.ALLOWED_PRESETS.contains(avatar)) {
            throw new IllegalArgumentException("头像不在候选列表中");
        }
        if (avatar != null && avatar.isBlank()) {
            avatar = null;
        }
        userRepository.updateProfile(userId, nickname, avatar);
        return getCurrentUser(userId);
    }

    /**
     * 给新邮箱发换绑验证码：要求登录态（controller 层保证），新邮箱不得已被他人占用
     */
    public void sendEmailChangeCode(String newEmail) {
        if (newEmail == null || newEmail.isBlank() || !newEmail.contains("@")) {
            throw new IllegalArgumentException("请填写有效邮箱");
        }
        if (userRepository.existsByEmail(newEmail.trim())) {
            throw new IllegalArgumentException("该邮箱已被其他账号绑定");
        }
        issueCode(newEmail.trim(), PURPOSE_EMAIL_CHANGE,
                "Ray-Agent 邮箱换绑验证码", "您的新邮箱验证码是 ");
        log.info("[Auth] 换绑验证码已下发 {}（{} 分钟内有效）", maskEmail(newEmail), codeExpirationMinutes);
    }

    /**
     * 校验新邮箱验证码并完成换绑
     */
    public SysUser changeEmail(Long userId, String newEmail, String code) {
        if (newEmail == null || newEmail.isBlank() || code == null || code.isBlank()) {
            throw new IllegalArgumentException("请填写新邮箱与验证码");
        }
        String email = newEmail.trim();
        if (userRepository.existsByEmail(email)) {
            throw new IllegalArgumentException("该邮箱已被其他账号绑定");
        }
        EmailCode emailCode = requireValidCode(email, PURPOSE_EMAIL_CHANGE, code.trim());
        emailCodeRepository.markAsUsed(emailCode.getId());
        userRepository.updateEmail(userId, email);
        return getCurrentUser(userId);
    }

    // ─────────────────────── BYOK 模型配置（用户自带对话模型 url/key/模型名） ───────────────────────

    /**
     * 保存用户自带的对话模型配置。
     *
     * <p>规则：reset=true 清空三项；否则 baseUrl、apiKey、model 必须形成完整配置。
     * apiKey 留空表示沿用已存的 key（首次配置必须给 key）。
     */
    public void saveLlmConfig(Long userId, String baseUrl, String apiKey, String model, boolean reset) {
        if (reset) {
            userRepository.updateLlmConfig(userId, null, null, null);
            return;
        }
        String rawUrl = baseUrl == null ? "" : baseUrl.trim();
        if (rawUrl.isEmpty()) {
            throw new IllegalArgumentException("请填写 API URL");
        }
        String url = OutboundUrlPolicy.requireAllowed(
                rawUrl, allowPrivateLlmEndpoints, allowedLlmHosts, allowedLlmPorts);
        String trimmedKey = apiKey == null ? "" : apiKey.trim();
        SysUser user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("用户不存在"));
        String effectiveKey = trimmedKey;
        if (effectiveKey.isEmpty()) {
            if (user.getLlmApiKey() == null || user.getLlmApiKey().isBlank()) {
                throw new IllegalArgumentException("请填写 API Key");
            }
            effectiveKey = user.getLlmApiKey();
        } else {
            if (!secretCipher.isConfigured()) {
                throw new IllegalArgumentException("服务端未配置加密密钥（APP_CRYPTO_SECRET），无法保存新的 API Key");
            }
            effectiveKey = secretCipher.encrypt(effectiveKey);
        }
        String trimmedModel = model == null ? "" : model.trim();
        if (trimmedModel.isEmpty()) {
            throw new IllegalArgumentException("请填写模型名");
        }
        userRepository.updateLlmConfig(userId, url, effectiveKey, trimmedModel);
    }

    /**
     * 设置页视图：key 只回脱敏值，明文永不外流。
     */
    public Map<String, Object> getLlmConfigView(Long userId) {
        SysUser user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("用户不存在"));
        String decryptedKey = null;
        if (hasText(user.getLlmApiKey())) {
            try {
                decryptedKey = secretCipher.decrypt(user.getLlmApiKey());
            } catch (Exception e) {
                log.warn("[Auth] 解密用户 {} 的 API Key 失败: {}", userId, e.getMessage());
            }
        }
        boolean configured = hasText(user.getLlmBaseUrl())
                && hasText(decryptedKey)
                && hasText(user.getLlmModel());
        Map<String, Object> view = new java.util.LinkedHashMap<>();
        view.put("configured", configured);
        view.put("baseUrl", configured ? user.getLlmBaseUrl() : null);
        view.put("model", user.getLlmModel());
        view.put("apiKeyMasked", maskKey(decryptedKey));
        return view;
    }

    /** 对话链路用的原始配置（仅服务端内部使用，不出控制器；解密异常安全降级为空） */
    public LlmConfig getLlmConfigRaw(Long userId) {
        return userRepository.findById(userId)
                .map(u -> {
                    String decryptedKey = null;
                    if (hasText(u.getLlmApiKey())) {
                        try {
                            decryptedKey = secretCipher.decrypt(u.getLlmApiKey());
                        } catch (Exception e) {
                            log.warn("[Auth] 解密用户 {} 的 API Key 失败，已安全降级: {}", userId, e.getMessage());
                        }
                    }
                    return new LlmConfig(u.getLlmBaseUrl(), decryptedKey, u.getLlmModel());
                })
                .orElse(null);
    }

    /** sk-ab****mnop：保留前 5 后 4；过短或缺失一律 **** */
    static String maskKey(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        String trimmed = key.trim();
        if (trimmed.length() <= 8) {
            return "****";
        }
        return trimmed.substring(0, 5) + "****" + trimmed.substring(trimmed.length() - 4);
    }

    public record LlmConfig(String baseUrl, String apiKey, String model) {
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    // ─────────────────────────── 内部 ───────────────────────────

    /** 生成并落库一枚验证码；仅本地显式开启时允许降级到控制台输出。 */
    private String issueCode(String email, String purpose, String subject, String prefix) {
        ensureCodeDeliveryAvailable();
        String code = generateVerificationCode();
        EmailCode emailCode = EmailCode.builder()
                .email(email)
                .code(code)
                .purpose(purpose)
                .used(false)
                .createdAt(LocalDateTime.now())
                .expiredAt(LocalDateTime.now().plusMinutes(codeExpirationMinutes))
                .build();
        emailCodeRepository.save(emailCode);

        try {
            mailService.sendText(email, subject,
                    prefix + code + "，" + codeExpirationMinutes + " 分钟内有效。");
        } catch (Exception e) {
            if (mailService.isConfigured()) {
                emailCodeRepository.markAsUsed(emailCode.getId());
                log.warn("[Auth] SMTP 发送失败，purpose={}, email={}, code={}",
                        purpose, maskEmail(email), mask(code));
                throw new IllegalStateException("验证码发送失败，请稍后重试");
            }
            // 只有本地显式开启 console-fallback 才允许输出完整验证码。
            log.warn("[Auth] 本地验证码回退，purpose={}, email={}, code={}",
                    purpose, maskEmail(email), code);
        }
        emailCodeRepository.invalidatePrevious(email, purpose, emailCode.getId());
        // 新码确认投递后才清零旧失败计数；发送失败不能恢复旧码的猜测次数。
        codeFailures.remove(attemptKey(email, purpose));
        return code;
    }

    private void ensureCodeDeliveryAvailable() {
        if (!mailService.isConfigured() && !consoleCodeFallback) {
            throw new IllegalStateException("验证码发送服务暂不可用，请稍后重试");
        }
    }

    private static String mask(String code) {
        return code.length() <= 2 ? "****" : code.substring(0, 2) + "****";
    }

    private static String maskEmail(String email) {
        if (email == null || email.isBlank()) return "***";
        int at = email.indexOf('@');
        if (at <= 0) return "***";
        return email.substring(0, 1) + "***" + email.substring(at);
    }

    /**
     * 校验验证码：不存在 / 已过期 / 不匹配 / 已使用 / 错满上限 均抛可展示原因
     *
     * <p>审计 P1-4：错满 {@link #CODE_MAX_ATTEMPTS} 次立即把验证码 markAsUsed 持久作废
     * 并要求重新获取——否则 6 位码在有效期内可被无限次枚举（注册码可刷注册、重置码
     * 命中即接管账号）。
     */
    private EmailCode requireValidCode(String email, String purpose, String code) {
        EmailCode emailCode = emailCodeRepository
                .findLatestByEmailAndNotExpired(email, purpose, LocalDateTime.now())
                .orElseThrow(() -> new IllegalArgumentException("验证码已过期或不存在"));
        String attemptKey = attemptKey(email, purpose);
        int failures = codeFailures.getOrDefault(attemptKey, 0);
        String exhaustedMessage = "验证码错误次数过多，已失效，请重新获取";
        if (failures >= CODE_MAX_ATTEMPTS) {
            emailCodeRepository.markAsUsed(emailCode.getId());
            codeFailures.remove(attemptKey);
            throw new IllegalArgumentException(exhaustedMessage);
        }
        if (!emailCode.getCode().equals(code)) {
            if (failures + 1 >= CODE_MAX_ATTEMPTS) {
                emailCodeRepository.markAsUsed(emailCode.getId());
                codeFailures.remove(attemptKey);
                throw new IllegalArgumentException(exhaustedMessage);
            }
            codeFailures.put(attemptKey, failures + 1);
            throw new IllegalArgumentException("验证码错误");
        }
        if (Boolean.TRUE.equals(emailCode.getUsed())) {
            throw new IllegalArgumentException("验证码已被使用");
        }
        // 校验通过，清零失败计数
        codeFailures.remove(attemptKey);
        return emailCode;
    }

    private String generateVerificationCode() {
        return String.valueOf(100000 + CODE_RANDOM.nextInt(900000));
    }

    private boolean matches(String raw, String stored) {
        if (stored == null) {
            return false;
        }
        // 兼容旧 sha256: 演示哈希
        if (stored.startsWith("sha256:")) {
            try {
                java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
                byte[] hash = digest.digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return stored.equals("sha256:" + java.util.HexFormat.of().formatHex(hash));
            } catch (Exception e) {
                return false;
            }
        }
        return ENCODER.matches(raw, stored);
    }
}

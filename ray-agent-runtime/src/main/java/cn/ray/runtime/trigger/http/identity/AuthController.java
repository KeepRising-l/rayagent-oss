package cn.ray.runtime.trigger.http.identity;

import cn.ray.application.identity.service.AuthService;
import cn.ray.application.identity.service.CaptchaService;
import cn.ray.application.identity.service.LoginAttemptGuard;
import cn.ray.application.identity.service.LoginTokenService;
import cn.ray.domain.identity.model.SysUser;
import cn.ray.runtime.trigger.http.identity.dto.EmailRequest;
import cn.ray.runtime.trigger.http.identity.dto.LoginRequest;
import cn.ray.runtime.trigger.http.identity.dto.RegisterRequest;
import cn.ray.runtime.trigger.http.identity.dto.ResetPasswordRequest;
import cn.ray.domain.types.result.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 用户认证控制器
 *
 * <p>C 方案安全改造：
 * <ul>
 *   <li>登录 / 注册 / 重置密码一律 JSON body，密码不进 URL；</li>
 *   <li>连续失败触发图形验证码，超过阈值锁定；</li>
 *   <li>注册码与重置码按用途隔离，重置成功吊销该用户全部令牌；</li>
 *   <li>CORS 收敛到配置白名单（原为 {@code origins = "*"}）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final LoginAttemptGuard loginAttemptGuard;
    private final CaptchaService captchaService;
    private final LoginTokenService loginTokenService;

    /**
     * 是否信任 X-Forwarded-For / X-Real-IP 头。
     * 仅当部署在可信反向代理（nginx 等，会覆盖而非追加该头）之后时才可开启：
     * 服务直连暴露时这两个头客户端可任意伪造，轮换伪造 IP 即可绕过登录锁定与验证码门槛
     * （审计 P1-4）。
     */
    @org.springframework.beans.factory.annotation.Value("${auth.trust-forwarded-headers:false}")
    private boolean trustForwardedHeaders;

    // ─────────────────────── 图形验证码 ───────────────────────

    /** 生成图形验证码，返回 ID 与 PNG base64（内容不下发） */
    @PostMapping("/captcha")
    public Result<Map<String, Object>> captcha() {
        CaptchaService.Challenge challenge = captchaService.issue();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("captchaId", challenge.id());
        data.put("image", "data:image/png;base64," + renderCaptcha(challenge.code()));
        return Result.success(data);
    }

    // ─────────────────────────── 登录 ───────────────────────────

    @PostMapping("/login")
    public Result<Map<String, Object>> login(@RequestBody LoginRequest req, jakarta.servlet.http.HttpServletRequest http) {
        // account 为正式字段；旧客户端只传 email 时按邮箱登录
        String account = trim(req.account());
        if (account.isEmpty()) {
            account = trim(req.email());
        }
        String password = req.password();
        if (account.isEmpty() || password == null || password.isEmpty()) {
            return Result.fail(400, "请输入邮箱或用户名，以及密码");
        }
        String ip = clientIp(http);

        // 锁定中：直接拒绝，且不续锁
        try {
            loginAttemptGuard.assertAllowed(account, ip);
        } catch (IllegalArgumentException locked) {
            return Result.fail(429, locked.getMessage());
        }

        // 连续失败后必须过图形验证码
        if (loginAttemptGuard.isCaptchaRequired(account, ip)
                && !captchaService.verify(req.captchaId(), req.captchaCode())) {
            loginAttemptGuard.onFailure(account, ip);
            return failWithMeta(401, "图形验证码错误或已过期", true, account, ip);
        }

        try {
            SysUser user = authService.login(account, password);
            loginAttemptGuard.onSuccess(account, ip);
            String token = loginTokenService.issue(user.getId());

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("userId", user.getId());
            data.put("username", user.getUsername());
            data.put("email", user.getEmail());
            data.put("nickname", user.getNickname());
            data.put("avatar", user.getAvatar());
            data.put("role", user.getRole());
            data.put("token", token);
            data.put("expiresIn", loginTokenService.remainingSeconds(token));
            return Result.success(data);
        } catch (IllegalArgumentException e) {
            loginAttemptGuard.onFailure(account, ip);
            return failWithMeta(401, e.getMessage(),
                    loginAttemptGuard.isCaptchaRequired(account, ip), account, ip);
        }
    }

    /** 退出登录：吊销当前令牌 */
    @PostMapping("/logout")
    public Result<Void> logout(@RequestHeader(value = "X-User-Token", required = false) String headerToken,
                               @RequestHeader(value = "Authorization", required = false) String authorization) {
        loginTokenService.revoke(resolveToken(headerToken, authorization));
        return Result.success();
    }

    // ─────────────────────────── 注册 ───────────────────────────

    @PostMapping("/register/code")
    public Result<Void> sendRegisterCode(@RequestBody EmailRequest req) {
        String email = trim(req.email());
        if (email.isEmpty() || !email.contains("@")) {
            return Result.fail(400, "请填写有效邮箱");
        }
        try {
            authService.sendRegisterCode(email);
            return Result.success();
        } catch (IllegalStateException e) {
            return Result.fail(503, e.getMessage());
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @PostMapping("/register")
    public Result<Map<String, Object>> register(@RequestBody RegisterRequest req) {
        String username = trim(req.username());
        String email = trim(req.email());
        String code = trim(req.code());
        if (username.isEmpty() || email.isEmpty() || code.isEmpty()
                || req.password() == null || req.password().isEmpty()) {
            return Result.fail(400, "请填写完整注册信息");
        }
        try {
            SysUser user = authService.register(username, email, req.password(), code);
            // 注册成功直接登录，省掉前端二次请求
            String token = loginTokenService.issue(user.getId());
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("userId", user.getId());
            data.put("username", user.getUsername());
            data.put("email", user.getEmail());
            data.put("nickname", user.getNickname());
            data.put("avatar", user.getAvatar());
            data.put("role", user.getRole());
            data.put("token", token);
            data.put("expiresIn", loginTokenService.remainingSeconds(token));
            return Result.success(data);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    // ─────────────────────── 忘记密码 / 重置 ───────────────────────

    /**
     * 发送重置验证码；无论邮箱是否注册都回同一句，避免邮箱枚举
     */
    @PostMapping("/forgot/code")
    public Result<Void> sendResetCode(@RequestBody EmailRequest req) {
        String email = trim(req.email());
        if (email.isEmpty() || !email.contains("@")) {
            return Result.fail(400, "请填写有效邮箱");
        }
        try {
            authService.sendResetCode(email);
            return Result.success();
        } catch (IllegalStateException e) {
            // 忘记密码接口始终返回同一结果，避免通过 SMTP 状态枚举邮箱是否已注册。
            return Result.success();
        }
    }

    @PostMapping("/forgot/reset")
    public Result<Void> resetPassword(@RequestBody ResetPasswordRequest req) {
        String email = trim(req.email());
        String code = trim(req.code());
        if (email.isEmpty() || code.isEmpty() || req.password() == null || req.password().isEmpty()) {
            return Result.fail(400, "请填写完整信息");
        }
        try {
            authService.resetPassword(email, code, req.password());
            return Result.success();
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    // ─────────────────────────── 当前用户 ───────────────────────────

    /**
     * 获取当前用户：只认令牌。
     *
     * <p>审计 P1-3：本接口虽在 {@code /api/auth/**} 白名单内，但不再接受
     * {@code ?userId=} 兜底——否则未登录者可枚举 userId 拖走任意用户的
     * 邮箱/用户名/角色（PII 泄露与邮箱枚举面）。
     */
    @GetMapping("/me")
    public Result<Map<String, Object>> getCurrentUser(
            @RequestHeader(value = "X-User-Token", required = false) String headerToken,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        Long resolved = loginTokenService.resolve(resolveToken(headerToken, authorization)).orElse(null);
        if (resolved == null) {
            return Result.fail(401, "未登录");
        }
        try {
            SysUser user = authService.getCurrentUser(resolved);
            if ("DISABLED".equals(user.getStatus())) {
                return Result.fail(403, "账号已被禁用，请联系管理员");
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("userId", user.getId());
            data.put("username", user.getUsername());
            data.put("email", user.getEmail());
            data.put("nickname", user.getNickname());
            data.put("avatar", user.getAvatar());
            data.put("role", user.getRole());
            return Result.success(data);
        } catch (IllegalArgumentException e) {
            return Result.fail(401, e.getMessage());
        }
    }

    // ─────────────────────────── 内部 ───────────────────────────

    private Result<Map<String, Object>> failWithMeta(int code, String message, boolean captchaRequired,
                                                     String account, String ip) {
        Result<Map<String, Object>> result = Result.fail(code, message);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("captchaRequired", captchaRequired);
        meta.put("remainingAttempts", loginAttemptGuard.remainingAttempts(account, ip));
        result.setData(meta);
        return result;
    }

    /** 兼容 X-User-Token 与 Authorization: Bearer 两种携带方式 */
    public static String resolveToken(String headerToken, String authorization) {
        if (headerToken != null && !headerToken.isBlank()) {
            return headerToken.trim();
        }
        if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return authorization.substring(7).trim();
        }
        return null;
    }

    private String clientIp(jakarta.servlet.http.HttpServletRequest request) {
        // 默认只信 TCP 对端地址；仅在可信反代之后（auth.trust-forwarded-headers=true）才读转发头
        if (trustForwardedHeaders) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                return forwarded.split(",")[0].trim();
            }
            String realIp = request.getHeader("X-Real-IP");
            if (realIp != null && !realIp.isBlank()) {
                return realIp.trim();
            }
        }
        return request.getRemoteAddr();
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    /** 用 Java2D 直接画一张验证码图，避免引入额外依赖 */
    private static String renderCaptcha(String code) {
        int width = 120;
        int height = 40;
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            // 背景（与浅色主题的中性白对齐）
            g.setPaint(new GradientPaint(0, 0, new Color(0xFA, 0xFA, 0xFB),
                    width, height, new Color(0xF0, 0xF0, 0xF3)));
            g.fillRect(0, 0, width, height);

            // 干扰线
            ThreadLocalRandom random = ThreadLocalRandom.current();
            g.setStroke(new BasicStroke(1.2f));
            for (int i = 0; i < 6; i++) {
                g.setColor(new Color(random.nextInt(150, 210), random.nextInt(120, 190), random.nextInt(90, 170), 150));
                g.drawLine(random.nextInt(width), random.nextInt(height),
                        random.nextInt(width), random.nextInt(height));
            }
            // 噪点
            for (int i = 0; i < 60; i++) {
                g.setColor(new Color(random.nextInt(256), random.nextInt(256), random.nextInt(256), 60));
                g.fillOval(random.nextInt(width), random.nextInt(height), 2, 2);
            }

            // 字符逐个旋转绘制
            g.setFont(new Font("SansSerif", Font.BOLD, 26));
            int step = width / (code.length() + 1);
            for (int i = 0; i < code.length(); i++) {
                AffineTransform saved = g.getTransform();
                double angle = Math.toRadians(random.nextInt(-22, 22));
                int x = step * (i + 1) - 8;
                int y = height / 2 + 9 + random.nextInt(-4, 5);
                g.rotate(angle, x, y);
                g.setColor(new Color(random.nextInt(90, 150), random.nextInt(60, 110), random.nextInt(20, 70)));
                g.drawString(String.valueOf(code.charAt(i)), x, y);
                g.setTransform(saved);
            }
        } finally {
            g.dispose();
        }
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", out);
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (Exception e) {
            throw new IllegalStateException("验证码生成失败: " + e.getMessage(), e);
        }
    }
}

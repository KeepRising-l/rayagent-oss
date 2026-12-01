package cn.ray.agent.common;

import cn.ray.agent.service.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 极简登录态拦截器：
 * 统一从请求头解析 Token 并把真实 userId 写入 request attribute，
 * 杜绝业务接口直接信任前端传来的 userId 参数导致越权读别人会话或文档。
 */
@Component
@RequiredArgsConstructor
public class AuthInterceptor implements HandlerInterceptor {

    public static final String ATTR_USER_ID = "AUTH_USER_ID";

    private final AuthService authService;

    @Value("${auth.token-required:true}")
    private boolean tokenRequired;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        if (HttpMethod.OPTIONS.matches(request.getMethod())) {
            return true;
        }
        String rawToken = resolveRawToken(request);
        Long userId = authService.resolveUserIdByToken(rawToken);
        if (userId != null) {
            request.setAttribute(ATTR_USER_ID, userId);
            return true;
        }
        // 本地免登录联调模式：仅允许本机回环请求默认归属 userId=1L
        if (!tokenRequired && isLoopback(request.getRemoteAddr())) {
            request.setAttribute(ATTR_USER_ID, 1L);
            return true;
        }
        response.setStatus(401);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"code\":401,\"message\":\"未登录或登录已过期，请先登录\"}");
        return false;
    }

    public static long currentUserId(HttpServletRequest request) {
        Object attr = request.getAttribute(ATTR_USER_ID);
        if (attr instanceof Number n) {
            return n.longValue();
        }
        throw new BizException(401, "未获取到登录用户身份");
    }

    public static String resolveRawToken(HttpServletRequest request) {
        String custom = request.getHeader("X-User-Token");
        if (custom != null && !custom.isBlank()) {
            return custom.trim();
        }
        String bearer = request.getHeader("Authorization");
        if (bearer != null && bearer.startsWith("Bearer ")) {
            return bearer.substring(7).trim();
        }
        return null;
    }

    private static boolean isLoopback(String addr) {
        return "127.0.0.1".equals(addr) || "::1".equals(addr) || "0:0:0:0:0:0:0:1".equals(addr);
    }
}

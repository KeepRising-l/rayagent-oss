package cn.ray.runtime.trigger.http.common.auth;

import cn.ray.application.identity.port.UserRepository;
import cn.ray.application.identity.service.LoginTokenService;
import cn.ray.domain.identity.model.SysUser;
import cn.ray.runtime.trigger.http.identity.AuthController;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

@Component
@RequiredArgsConstructor
public class AuthTokenInterceptor implements HandlerInterceptor {

    private final UserRepository userRepository;
    private final LoginTokenService loginTokenService;

    /** 是否强制登录；本地纯前端调试可设为 false */
    @Value("${auth.token.required:true}")
    private boolean tokenRequired;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        if (HttpMethod.OPTIONS.matches(request.getMethod())) {
            return true;
        }
        String token = AuthController.resolveToken(
                request.getHeader("X-User-Token"), request.getHeader("Authorization"));

        Object authenticated = request.getAttribute(AuthAttributes.AUTH_USER_ID);
        Optional<Long> userId = authenticated instanceof Number number
                ? Optional.of(number.longValue())
                : loginTokenService.resolve(token);
        if (userId.isEmpty()) {
            if (tokenRequired || isAdminPath(request)) {
                writeUnauthorized(response, 401, "未登录或登录已过期，请重新登录");
                return false;
            }
            if (!isLoopback(request.getRemoteAddr())) {
                writeUnauthorized(response, 403, "免登录调试仅允许本机访问");
                return false;
            }
            return true;
        }

        Long uid = userId.get();
        Optional<SysUser> userOpt = userRepository.findById(uid);
        if (userOpt.isEmpty()) {
            loginTokenService.revoke(token);
            writeUnauthorized(response, 401, "账号不存在，请重新登录");
            return false;
        }
        SysUser user = userOpt.get();
        if ("DISABLED".equals(user.getStatus())) {
            loginTokenService.revokeAllForUser(uid);
            writeUnauthorized(response, 403, "账号已被禁用，请联系管理员");
            return false;
        }

        request.setAttribute(AuthAttributes.AUTH_USER_ID, uid);
        request.setAttribute(AuthAttributes.AUTH_USER_ROLE, user.getRole());
        request.setAttribute(AuthAttributes.AUTH_TOKEN, token);

        if (isAdminPath(request) && !"ADMIN".equals(user.getRole())) {
            writeUnauthorized(response, 403, "需要管理员权限");
            return false;
        }
        if ("ADMIN".equals(user.getRole()) && isUserBusinessPath(request)) {
            writeUnauthorized(response, 403, "管理员账号不能使用问答、知识库和面试功能");
            return false;
        }
        return true;
    }

    private boolean isAdminPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri != null && uri.startsWith("/api/admin");
    }

    private boolean isUserBusinessPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri != null && (uri.startsWith("/api/chat")
                || uri.startsWith("/api/kb")
                || uri.startsWith("/api/interviews")
                || uri.startsWith("/api/memory")
                || uri.startsWith("/api/sessions"));
    }

    private static boolean isLoopback(String address) {
        return "127.0.0.1".equals(address)
                || "0:0:0:0:0:0:0:1".equals(address)
                || "::1".equals(address);
    }

    private void writeUnauthorized(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"code\":" + status + ",\"message\":\"" + message + "\"}");
    }
}

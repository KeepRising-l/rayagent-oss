package cn.ray.runtime.trigger.http.common.auth;

import cn.ray.application.identity.service.LoginTokenService;
import cn.ray.runtime.trigger.http.identity.AuthController;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;

/**
 * 强制 userId 归位过滤器
 *
 * <p>在已登录请求上将令牌所属用户写入 {@link AuthAttributes#AUTH_USER_ID} 并覆盖 query/form 中的 userId 参数。
 * 各 Controller 均通过 {@link AuthAttributes#currentUserId(HttpServletRequest, Long)} 以请求属性为准，
 * 无需将 JSON 请求体全量读入内存做二次反序列化与重写。
 */
@Component
public class UserIdEnforcingFilter extends OncePerRequestFilter {

    private static final String USER_ID = "userId";

    private final LoginTokenService loginTokenService;

    public UserIdEnforcingFilter(LoginTokenService loginTokenService) {
        this.loginTokenService = loginTokenService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String token = AuthController.resolveToken(
                request.getHeader("X-User-Token"), request.getHeader("Authorization"));
        Optional<Long> authUserId = loginTokenService.resolve(token);
        if (authUserId.isEmpty()) {
            chain.doFilter(request, response);
            return;
        }
        long uid = authUserId.get();
        request.setAttribute(AuthAttributes.AUTH_USER_ID, uid);
        request.setAttribute(AuthAttributes.AUTH_TOKEN, token);
        chain.doFilter(new UserIdOverridingRequest(request, uid), response);
    }

    /**
     * 覆盖 userId query/form 参数的请求包装器
     */
    private static final class UserIdOverridingRequest extends HttpServletRequestWrapper {

        private final long userId;

        UserIdOverridingRequest(HttpServletRequest request, long userId) {
            super(request);
            this.userId = userId;
        }

        @Override
        public String getParameter(String name) {
            if (USER_ID.equals(name)) {
                return String.valueOf(userId);
            }
            return super.getParameter(name);
        }

        @Override
        public String[] getParameterValues(String name) {
            if (USER_ID.equals(name)) {
                return new String[]{String.valueOf(userId)};
            }
            return super.getParameterValues(name);
        }
    }
}

package cn.ray.runtime.config.web;

import cn.ray.runtime.trigger.http.common.auth.AuthTokenInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import jakarta.annotation.PostConstruct;
import java.util.Arrays;

/**
 * Web 层配置：鉴权拦截器 + CORS 白名单 + SPA 前端路由转发
 *
 * <p>C 方案改造：原先各 Controller 上的 {@code @CrossOrigin(origins = "*")} 已移除，
 * 统一收敛到 {@code app.cors.allowed-origins} 白名单，避免任意站点携带用户令牌调用接口。
 */
@Configuration
@RequiredArgsConstructor
public class WebMvcConfig implements WebMvcConfigurer {

    private final AuthTokenInterceptor authTokenInterceptor;

    /** 允许的前端来源，逗号分隔；默认放行 Vite 开发服务器 */
    @Value("${app.cors.allowed-origins:http://localhost:5173,http://127.0.0.1:5173}")
    private String allowedOrigins;

    @Value("${auth.token.required:true}")
    private boolean tokenRequired;

    @Value("${auth.token.allow-insecure-local-debug:false}")
    private boolean allowInsecureLocalDebug;

    @Value("${server.address:}")
    private String serverAddress;

    @PostConstruct
    void validateAuthConfiguration() {
        if (!tokenRequired && !allowInsecureLocalDebug) {
            throw new IllegalStateException(
                    "auth.token.required=false 仅允许本地调试；如确有需要，请同时显式设置 "
                            + "auth.token.allow-insecure-local-debug=true");
        }
        if (!tokenRequired && !isLoopbackBinding(serverAddress)) {
            throw new IllegalStateException(
                    "免登录调试必须设置 server.address=127.0.0.1（或 ::1），禁止监听外部网卡");
        }
    }

    private static boolean isLoopbackBinding(String address) {
        if (address == null) return false;
        String value = address.trim();
        return "127.0.0.1".equals(value) || "localhost".equalsIgnoreCase(value)
                || "::1".equals(value) || "0:0:0:0:0:0:0:1".equals(value);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authTokenInterceptor)
                .addPathPatterns("/api/**")
                // 认证接口本身无需登录；error/health 放行避免二次报错
                .excludePathPatterns("/api/auth/**", "/api/health/**", "/error");
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        String[] origins = Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);
        registry.addMapping("/api/**")
                .allowedOrigins(origins)
                .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("X-User-Token")
                .allowCredentials(true)
                .maxAge(3600);
    }

    /**
     * SSE 断连时的 IOException 不能写 Result 信封，放到解析链最前面截住；
     * 其余异常仍由 {@link cn.ray.runtime.trigger.http.common.GlobalExceptionHandler} 处理。
     */
    @Override
    public void extendHandlerExceptionResolvers(java.util.List<org.springframework.web.servlet.HandlerExceptionResolver> resolvers) {
        resolvers.add(0, new cn.ray.runtime.trigger.http.chat.sse.SseExceptionResolver());
    }
}

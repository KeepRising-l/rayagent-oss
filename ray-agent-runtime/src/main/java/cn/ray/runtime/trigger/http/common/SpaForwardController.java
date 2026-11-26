package cn.ray.runtime.trigger.http.common;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * SPA 前端路由转发（history 模式）
 *
 * <p>⚠️ 这里的路由清单必须与 {@code ray-agent-fronted/src/router/index.js} 的顶层路由保持一致。
 * 使用显式清单而不是 {@code /**} 通配，避免把 {@code /api/**} 与静态资源一起吞掉。
 */
@Controller
public class SpaForwardController {

    @GetMapping({
            "/",
            "/login",
            "/register",
            "/forgot",
            "/chat",
            "/chat/**",
            "/kb",
            "/kb/**",
            "/interview",
            "/interview/**",
            "/admin",
            "/admin/**",
            "/settings",
            "/settings/**"
    })
    public String forwardToIndex() {
        return "forward:/index.html";
    }
}

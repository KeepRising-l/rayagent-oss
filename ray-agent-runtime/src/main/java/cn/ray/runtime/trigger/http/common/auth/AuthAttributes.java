package cn.ray.runtime.trigger.http.common.auth;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 认证相关的请求属性 key
 */
public final class AuthAttributes {

    /** 已认证用户 ID（由 AuthTokenInterceptor 写入） */
    public static final String AUTH_USER_ID = "cn.ray.authUserId";

    /** 已认证用户角色（USER / ADMIN） */
    public static final String AUTH_USER_ROLE = "cn.ray.authUserRole";

    /** 当前请求携带的原始令牌 */
    public static final String AUTH_TOKEN = "cn.ray.authToken";

    private AuthAttributes() {
    }

    /**
     * 当前用户 ID：一律以令牌写入的 {@link #AUTH_USER_ID} 为准。
     *
     * <p>仅在 {@code auth.token.required=false}（本地纯前端调试）时拦截器不写属性，
     * 此时回退 fallback（请求自报的 userId，缺省 1=演示账号）。正常鉴权开启时
     * 客户端传什么 userId 都不会生效——防止「缺省回退到用户 1」被拿来越权。
     *
     * @param request  当前请求（拦截器保证鉴权开启时已写入 AUTH_USER_ID）
     * @param fallback 令牌缺席时的回退值；传 null 则回退演示账号 1
     */
    public static long currentUserId(HttpServletRequest request, Long fallback) {
        Object uid = request.getAttribute(AUTH_USER_ID);
        if (uid instanceof Number number) {
            return number.longValue();
        }
        if (uid != null) {
            return Long.parseLong(String.valueOf(uid));
        }
        return fallback == null ? 1L : fallback;
    }
}

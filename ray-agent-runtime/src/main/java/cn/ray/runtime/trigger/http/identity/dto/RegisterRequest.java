package cn.ray.runtime.trigger.http.identity.dto;

/**
 * 注册请求体
 */
public record RegisterRequest(String username, String email, String password, String code) {
}

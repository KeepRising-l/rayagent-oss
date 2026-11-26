package cn.ray.runtime.trigger.http.identity.dto;

/**
 * 重置密码请求体
 */
public record ResetPasswordRequest(String email, String code, String password) {
}

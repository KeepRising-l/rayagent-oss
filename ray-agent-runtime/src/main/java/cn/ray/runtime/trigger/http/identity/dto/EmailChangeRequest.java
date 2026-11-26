package cn.ray.runtime.trigger.http.identity.dto;

/**
 * 换绑邮箱请求（新邮箱 + 发往新邮箱的验证码）
 */
public record EmailChangeRequest(String email, String code) {
}

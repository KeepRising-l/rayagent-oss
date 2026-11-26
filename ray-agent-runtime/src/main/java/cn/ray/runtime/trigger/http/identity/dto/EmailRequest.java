package cn.ray.runtime.trigger.http.identity.dto;

/**
 * 仅需邮箱的请求体（发送注册 / 重置验证码）
 */
public record EmailRequest(String email) {
}

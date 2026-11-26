package cn.ray.runtime.trigger.http.identity.dto;

/**
 * 登录请求体（密码走 body，不再放 URL）
 *
 * @param account     登录账号：邮箱或用户名（二者皆可，服务端按是否含 @ 分流）
 * @param email       旧字段名，仅作兼容：account 为空时回退取它
 * @param password    原始密码
 * @param captchaId   图形验证码 ID（连续失败后必填）
 * @param captchaCode 图形验证码内容
 * @param rememberMe  是否记住登录（前端据此决定持久化位置）
 */
public record LoginRequest(String account, String email, String password, String captchaId, String captchaCode, Boolean rememberMe) {
}

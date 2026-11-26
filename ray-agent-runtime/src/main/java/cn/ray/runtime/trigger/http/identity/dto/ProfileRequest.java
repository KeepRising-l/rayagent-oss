package cn.ray.runtime.trigger.http.identity.dto;

/**
 * 更新资料请求（昵称 / 头像；null 字段表示不改）
 */
public record ProfileRequest(String nickname, String avatar) {
}

package cn.ray.application.security;

/**
 * 敏感字符串对称加密组件。
 *
 * <p>当前用于保护用户自带的对话模型 API Key（{@code sys_user.llm_api_key}）。
 * 密文格式统一为 {@code enc:v1:<base64(iv+ciphertext+tag)>}；
 * 兼容未带前缀的历史明文（读时直接原样返回，不影响存量用户使用）。
 */
public interface SecretCipher {

    /** 密文版本前缀 */
    String V1_PREFIX = "enc:v1:";

    /** 是否已配置主密钥 */
    boolean isConfigured();

    /**
     * 加密明文，返回带 {@link #V1_PREFIX} 前缀的密文。
     *
     * @param plainText 待加密字符串；若为 null 或空串直接返回原值
     * @return 格式为 {@code enc:v1:<base64>} 的密文
     * @throws IllegalStateException 若未配置主密钥
     */
    String encrypt(String plainText);

    /**
     * 解密密文；若是历史明文（不含前缀）则原样返回。
     *
     * @param cipherOrPlain 密文或旧明文
     * @return 解密后的明文（或原旧明文）
     * @throws IllegalStateException 若为密文但未配置主密钥，或密文被篡改/解密失败
     */
    String decrypt(String cipherOrPlain);
}

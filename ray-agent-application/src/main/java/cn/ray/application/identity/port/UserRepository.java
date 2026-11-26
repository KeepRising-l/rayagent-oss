package cn.ray.application.identity.port;

import cn.ray.domain.identity.model.SysUser;

import java.util.Optional;

/**
 * 用户仓储接口
 */
public interface UserRepository {

    SysUser save(SysUser user);

    Optional<SysUser> findById(Long id);

    Optional<SysUser> findByEmail(String email);

    Optional<SysUser> findByUsername(String username);

    boolean existsByEmail(String email);

    boolean existsByUsername(String username);

    void updateLastLoginAt(Long userId);

    /**
     * 重置密码（忘记密码流程）
     */
    void updatePassword(Long userId, String passwordHash);

    /**
     * 更新资料（昵称 / 头像；null 字段不改动）
     */
    void updateProfile(Long userId, String nickname, String avatar);

    /**
     * 换绑邮箱
     */
    void updateEmail(Long userId, String email);

    /**
     * 保存用户自带的对话模型配置（BYOK）。参数传 null 表示清除该项。
     */
    void updateLlmConfig(Long userId, String baseUrl, String apiKey, String model);
}

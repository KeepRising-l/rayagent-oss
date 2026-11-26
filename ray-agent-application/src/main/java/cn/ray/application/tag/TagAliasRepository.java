package cn.ray.application.tag;

import java.util.List;
import java.util.Optional;

/**
 * 标签别名仓储
 */
public interface TagAliasRepository {

    void upsert(Long userId, String groupName, String tagName);

    /**
     * 与 tagName 同组的其它标签名（不含自身）
     */
    List<String> findAliasesInSameGroup(Long userId, String tagName);

    Optional<String> findGroup(Long userId, String tagName);

    /**
     * 用户全部别名映射：tag_name → group_name（listTags 用，替代逐标签 N+1 查询）
     */
    java.util.Map<String, String> findGroupMap(Long userId);
}

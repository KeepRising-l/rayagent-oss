package cn.ray.runtime.infrastructure.adapter.repository.tag;

import cn.ray.application.tag.TagAliasRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 标签别名仓储适配器
 */
@Repository
@RequiredArgsConstructor
public class TagAliasRepositoryAdapter implements TagAliasRepository {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void upsert(Long userId, String groupName, String tagName) {
        // ON CONFLICT：同一用户下 tag_name 唯一，重复合并则改组名
        jdbcTemplate.update("""
            INSERT INTO tag_alias (user_id, group_name, tag_name)
            VALUES (?, ?, ?)
            ON CONFLICT (user_id, tag_name) DO UPDATE SET group_name = EXCLUDED.group_name
            """, userId, groupName, tagName);
    }

    @Override
    public List<String> findAliasesInSameGroup(Long userId, String tagName) {
        return jdbcTemplate.queryForList("""
            SELECT a2.tag_name FROM tag_alias a1
            JOIN tag_alias a2 ON a1.user_id = a2.user_id AND a1.group_name = a2.group_name
            WHERE a1.user_id = ? AND a1.tag_name = ? AND a2.tag_name <> a1.tag_name
            """, String.class, userId, tagName);
    }

    @Override
    public Optional<String> findGroup(Long userId, String tagName) {
        List<String> list = jdbcTemplate.queryForList(
                "SELECT group_name FROM tag_alias WHERE user_id = ? AND tag_name = ?",
                String.class, userId, tagName);
        return list.stream().findFirst();
    }

    @Override
    public java.util.Map<String, String> findGroupMap(Long userId) {
        java.util.Map<String, String> map = new java.util.HashMap<>();
        jdbcTemplate.query(
                "SELECT tag_name, group_name FROM tag_alias WHERE user_id = ?",
                (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                        map.put(rs.getString("tag_name"), rs.getString("group_name")),
                userId);
        return map;
    }
}

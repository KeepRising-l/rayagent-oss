package cn.ray.runtime.infrastructure.adapter.repository.tag;

import cn.ray.application.tag.DocumentTagRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 文档标签仓储适配器
 */
@Repository
@RequiredArgsConstructor
public class DocumentTagRepositoryAdapter implements DocumentTagRepository {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public List<String> listUserTags(Long userId) {
        return jdbcTemplate.queryForList("""
            SELECT DISTINCT tag FROM document
            WHERE user_id = ? AND is_deleted = FALSE AND tag IS NOT NULL AND tag <> ''
            ORDER BY tag
            """, String.class, userId);
    }
}

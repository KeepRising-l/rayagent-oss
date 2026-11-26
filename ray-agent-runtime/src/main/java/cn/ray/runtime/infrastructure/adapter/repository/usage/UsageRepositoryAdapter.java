package cn.ray.runtime.infrastructure.adapter.repository.usage;

import cn.ray.application.usage.model.UsageRecordEntity;
import cn.ray.application.usage.port.UsageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * 用量仓储适配器
 */
@Repository
@RequiredArgsConstructor
public class UsageRepositoryAdapter implements UsageRepository {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void insert(UsageRecordEntity r) {
        jdbcTemplate.update("""
            INSERT INTO usage_record (user_id, session_id, mode, prompt_tokens, completion_tokens, total_tokens)
            VALUES (?, ?, ?, ?, ?, ?)
            """,
                r.getUserId(), r.getSessionId(), r.getMode(),
                r.getPromptTokens(), r.getCompletionTokens(), r.getTotalTokens());
    }

    @Override
    public List<Map<String, Object>> dailyAggregate(int days) {
        return jdbcTemplate.queryForList("""
            SELECT to_char(created_at, 'YYYY-MM-DD') AS day,
                   SUM(prompt_tokens) AS prompt_tokens,
                   SUM(completion_tokens) AS completion_tokens,
                   SUM(total_tokens) AS total_tokens,
                   COUNT(*) AS call_count
            FROM usage_record
            WHERE created_at >= CURRENT_DATE - (? - 1)
              AND created_at < CURRENT_DATE + 1
            GROUP BY 1
            ORDER BY 1 DESC
            """, Math.max(days, 1));
    }

    @Override
    public List<Map<String, Object>> byUser(int days) {
        // 关联 sys_user 取用户名：管理端排行只显示 ID 没有可读性，
        // 用 LEFT JOIN 保证已删除用户的历史用量仍然统计得到
        return jdbcTemplate.queryForList("""
            SELECT r.user_id,
                   COALESCE(u.username, '用户#' || r.user_id) AS username,
                   SUM(r.total_tokens) AS total_tokens,
                   SUM(r.prompt_tokens) AS prompt_tokens,
                   SUM(r.completion_tokens) AS completion_tokens,
                   COUNT(*) AS call_count
            FROM usage_record r
            LEFT JOIN sys_user u ON u.id = r.user_id
            WHERE r.created_at >= CURRENT_DATE - (? - 1)
              AND r.created_at < CURRENT_DATE + 1
            GROUP BY r.user_id, u.username
            ORDER BY total_tokens DESC
            """, Math.max(days, 1));
    }

    @Override
    public Map<String, Object> summary(int days) {
        // 一次查出总消耗 + 问答次数 + 活跃用户（去重）
        return jdbcTemplate.queryForMap("""
            SELECT COALESCE(SUM(total_tokens), 0)::bigint AS total_tokens,
                   COALESCE(SUM(prompt_tokens), 0)::bigint AS prompt_tokens,
                   COALESCE(SUM(completion_tokens), 0)::bigint AS completion_tokens,
                   COUNT(*)::bigint AS call_count,
                   COUNT(DISTINCT user_id)::bigint AS active_users
            FROM usage_record
            WHERE created_at >= CURRENT_DATE - (? - 1)
              AND created_at < CURRENT_DATE + 1
            """, Math.max(days, 1));
    }
}

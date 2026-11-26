package cn.ray.runtime.infrastructure.adapter.repository.identity;

import cn.ray.application.assistant.AssistantProfile;
import cn.ray.application.assistant.AssistantProfileRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class AssistantProfileRepositoryAdapter implements AssistantProfileRepository {
    private final JdbcTemplate jdbc;
    @Override public AssistantProfile find(long userId) {
        return jdbc.query("SELECT assistant_name, assistant_avatar FROM sys_user WHERE id = ?",
                (rs, row) -> new AssistantProfile(rs.getString("assistant_name"), rs.getString("assistant_avatar")), userId)
                .stream().findFirst().orElseThrow(() -> new IllegalArgumentException("账号不存在"));
    }
    @Override public void saveName(long userId, String name) {
        check(jdbc.update("UPDATE sys_user SET assistant_name = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?", name, userId));
    }
    @Override public void saveAvatar(long userId, String id) {
        check(jdbc.update("UPDATE sys_user SET assistant_avatar = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?", id, userId));
    }
    private void check(int count) { if (count != 1) throw new IllegalArgumentException("账号不存在"); }
}

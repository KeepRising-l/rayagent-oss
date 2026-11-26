package cn.ray.runtime.infrastructure.adapter.repository.identity;
import cn.ray.application.identity.port.LlmKeyMigrationPort;

import cn.ray.application.security.SecretCipher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 启动时存量用户明文 LLM API Key 加密迁移任务。
 *
 * <p>幂等安全：
 * <ul>
 *   <li>仅扫描尚未以 {@code enc:v1:} 开头的非空 API Key；</li>
 *   <li>若已配置主密钥（{@code APP_CRYPTO_SECRET}），执行就地加密回写并记录日志；</li>
 *   <li>若未配置主密钥，发出警告日志并跳过，不阻断系统启动。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LlmKeyMigrationAdapter implements LlmKeyMigrationPort {

    private final JdbcTemplate jdbcTemplate;
    private final SecretCipher secretCipher;

    record PlaintextUser(Long id, String plainKey) {
    }



    @Override
    public void migratePlaintextKeys() {
        String querySql = """
            SELECT id, llm_api_key FROM sys_user
            WHERE llm_api_key IS NOT NULL
              AND trim(llm_api_key) <> ''
              AND NOT (llm_api_key LIKE 'enc:v1:%')
            """;
        List<PlaintextUser> users = jdbcTemplate.query(
                querySql,
                (rs, rowNum) -> new PlaintextUser(rs.getLong("id"), rs.getString("llm_api_key")));

        if (users.isEmpty()) {
            return;
        }

        if (!secretCipher.isConfigured()) {
            log.warn("[Migration] 检测到 {} 个账号存有明文 API Key，但未设置 APP_CRYPTO_SECRET，跳过加密迁移",
                    users.size());
            return;
        }

        int migrated = 0;
        for (PlaintextUser u : users) {
            try {
                String encrypted = secretCipher.encrypt(u.plainKey().trim());
                jdbcTemplate.update("UPDATE sys_user SET llm_api_key = ? WHERE id = ?", encrypted, u.id());
                migrated++;
            } catch (Exception ex) {
                log.error("[Migration] 账号 ID={} 的 API Key 加密迁移失败: {}", u.id(), ex.getMessage());
            }
        }
        log.info("[Migration] 存量 API Key 加密迁移完成：共 {} 个账号成功转为密文存储", migrated);
    }
}

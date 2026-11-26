package cn.ray.runtime.trigger.runner.identity;

import cn.ray.application.identity.port.LlmKeyMigrationPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** 启动入口：具体扫描、加密与回写由基础设施端口负责。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LlmKeyMigrationRunner implements ApplicationRunner {
    private final LlmKeyMigrationPort migration;
    @Override public void run(ApplicationArguments args) {
        try { migration.migratePlaintextKeys(); }
        catch (Exception e) {
            log.error("[Migration] 存量 LLM API Key 加密迁移执行异常: {}", e.getMessage(), e);
        }
    }
}

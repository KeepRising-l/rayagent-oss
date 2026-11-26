package cn.ray.runtime.trigger.runner.common;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动期核心依赖配置摘要输出，便于快速发现缺失的 Key 或连接配置。
 */
@Slf4j
@Component
public class StartupDependencySummaryRunner implements ApplicationRunner {

    @Value("${spring.datasource.url:}")
    private String datasourceUrl;

    @Value("${spring.rabbitmq.host:localhost}")
    private String rabbitHost;

    @Value("${spring.rabbitmq.port:5672}")
    private int rabbitPort;

    @Value("${embedding.api.key:${embedding.api-key:}}")
    private String embeddingApiKey;

    @Value("${embedding.model:BAAI/bge-m3}")
    private String embeddingModel;

    @Override
    public void run(ApplicationArguments args) {
        try {
            boolean hasEmbeddingKey = embeddingApiKey != null && !embeddingApiKey.isBlank();
            log.info("[StartupCheck] 依赖配置摘要 => DB={}, RabbitMQ={}:{}, Embedding={} (model={})",
                    datasourceUrl,
                    rabbitHost,
                    rabbitPort,
                    hasEmbeddingKey ? "已配置" : "未配置(知识库入库将不可用)",
                    embeddingModel);
        } catch (Exception e) {
            log.debug("[StartupCheck] 输出依赖配置摘要异常: {}", e.getMessage());
        }
    }
}

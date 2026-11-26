package cn.ray.runtime.config.knowledge;

import cn.ray.application.kb.service.DocumentIngestService;
import cn.ray.application.kb.ingestion.SourceFileStore;
import cn.ray.application.kb.ingestion.IngestionTaskRepository;
import cn.ray.application.kb.ingestion.IngestionService;
import cn.ray.application.kb.ingestion.IngestionMessagePublisher;
import cn.ray.application.kb.ingestion.IngestionDispatcher;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.kb.port.DocumentChunkRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;

@Configuration

public class IngestionConfig {

    /** 默认定时调度池（用于 Outbox 投递与常规后台清理），避免 Spring 默认单线程池互相串行阻塞。 */
    @Bean
    @Primary
    public TaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("scheduled-job-");
        scheduler.setDaemon(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }

    /** 独立入库租约续期心跳调度器：与 RabbitMQ 投递线程物理隔离，Broker 网络抖动或阻塞时绝不饿死续租心跳。 */
    @Bean(name = "ingestionHeartbeatScheduler")
    public TaskScheduler ingestionHeartbeatScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("ingestion-heartbeat-");
        scheduler.setDaemon(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }


    @Bean
    public IngestionService ingestionService(DocumentIngestService ingest,
            DocumentRepository<DocumentEntity> documents, DocumentChunkRepository<DocumentChunkEntity> chunks,
            IngestionTaskRepository tasks, SourceFileStore files, TransactionTemplate transactions,
            @Value("${kb.ingestion.max-attempts:3}") int attempts,
            @Value("${kb.ingestion.lease-seconds:900}") long leaseSeconds,
            @Value("${kb.ingestion.retry-delay-seconds:30}") long retrySeconds) {
        return new IngestionService(ingest, documents, chunks, tasks, files, transactions,
                attempts, Duration.ofSeconds(leaseSeconds), Duration.ofSeconds(retrySeconds));
    }

    @Bean
    public IngestionDispatcher ingestionDispatcher(IngestionTaskRepository tasks, IngestionMessagePublisher publisher) {
        return new IngestionDispatcher(tasks, publisher);
    }
}

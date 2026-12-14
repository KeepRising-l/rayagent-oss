package cn.ray.agent.service.kb.ingestion;

import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 定时补偿调度器：负责扫描本地 Outbox 表投递 MQ 消息，以及回收宕机消费者的过期租约。
 */
@Component
@RequiredArgsConstructor
public class IngestionScheduler {

    private final IngestionService ingestionService;

    @Scheduled(initialDelayString = "${kb.ingestion.initial-delay-ms:3000}",
               fixedDelayString = "${kb.ingestion.dispatch-interval-ms:3000}")
    public void recoverAndDispatch() {
        ingestionService.recoverExpiredLeases();
        ingestionService.dispatchOutbox();
    }
}

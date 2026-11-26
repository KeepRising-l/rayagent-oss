package cn.ray.runtime.trigger.job.knowledge;

import cn.ray.application.kb.ingestion.IngestionDispatcher;
import cn.ray.application.kb.ingestion.IngestionService;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 任务恢复、投递和续租分别调度；不再按文档年龄把正常排队任务清扫为 FAILED。 */
@Component
@RequiredArgsConstructor
public class IngestionScheduler {
    private final IngestionDispatcher dispatcher;
    private final IngestionService ingestion;

    @Scheduled(fixedDelayString = "${kb.ingestion.dispatch-interval-ms:3000}")
    public void dispatch() {
        ingestion.recoverExpired();
        dispatcher.dispatch();
    }

    @Scheduled(fixedDelayString = "${kb.ingestion.heartbeat-interval-ms:30000}", scheduler = "ingestionHeartbeatScheduler")
    public void heartbeat() { ingestion.heartbeat(); }
}

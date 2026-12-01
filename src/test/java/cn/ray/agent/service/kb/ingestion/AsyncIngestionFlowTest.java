package cn.ray.agent.service.kb.ingestion;

import cn.ray.agent.entity.DocumentEntity;
import cn.ray.agent.entity.IngestionTaskEntity;
import cn.ray.agent.mapper.DocumentChunkMapper;
import cn.ray.agent.mapper.DocumentMapper;
import cn.ray.agent.mapper.IngestionTaskMapper;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest
@ActiveProfiles("test")
class AsyncIngestionFlowTest {

    @Autowired
    private IngestionService ingestionService;

    @Autowired
    private DocumentMapper documentMapper;

    @Autowired
    private IngestionTaskMapper taskMapper;

    @Autowired
    private DocumentChunkMapper chunkMapper;

    @MockBean
    private RabbitTemplate rabbitTemplate;

    @Test
    void outboxDispatchOptimisticLeaseBatchInsertAndDuplicateMessageIdempotency() {
        // 模拟 RabbitMQ Broker 返回 Publisher Confirm ACK
        doAnswer(invocation -> {
            CorrelationData cd = invocation.getArgument(3);
            if (cd != null) {
                cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            }
            return null;
        }).when(rabbitTemplate).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        String mdContent = """
                # RabbitMQ 死信队列设计
                当消费端调用 basicReject 且设置 requeue=false 时，消息不会无限重回原队列，而是路由到 DLX 死信交换机。

                # 数据库连接池保护
                文档 Tika 解析与远程 Embedding 向量化耗时较长，必须放在数据库事务之外执行，仅在最后批量写入时开启短事务。
                """;

        // 1. 提交上传：写入本地文件 + 短事务写 document 和 Outbox 表，并自动触发投递标为 PUBLISHED
        IngestionService.SubmitResult accepted = ingestionService.submitUpload(
                "mq-notes.md", "mq-notes",
                new ByteArrayInputStream(mdContent.getBytes(StandardCharsets.UTF_8)),
                10L, "中间件", null);

        IngestionTaskEntity publishedTask = taskMapper.findById(accepted.taskId());
        assertEquals("PUBLISHED", publishedTask.getStatus());

        // 2. 消费者首次消费：抢占租约 -> 解析分块 -> 向量化 -> 批量入库分块与 BM25 词项 -> 标为 SUCCEEDED / READY
        IngestionTaskEntity.TaskMessage msg = new IngestionTaskEntity.TaskMessage(accepted.taskId(), accepted.documentVersion());
        ingestionService.processTask(msg);

        IngestionTaskEntity finishedTask = taskMapper.findById(accepted.taskId());
        assertEquals("SUCCEEDED", finishedTask.getStatus());

        DocumentEntity readyDoc = documentMapper.findById(accepted.documentId());
        assertEquals("READY", readyDoc.getStatus());
        long chunkCount = chunkMapper.countByDocumentId(accepted.documentId());
        assertEquals(2L, chunkCount, "两个 Markdown 章节应切分为 2 个独立分块");

        // 3. 模拟 MQ 网络重投相同消息：claimTask 返回 0 行，必须幂等跳过且分块数绝不翻倍
        ingestionService.processTask(msg);
        assertEquals(2L, chunkMapper.countByDocumentId(accepted.documentId()));

        // 4. 模拟同名覆盖上传：ingest_version 自增为 2，旧任务作废，完成前旧分块仍保持 READY 可读
        String updatedMd = "# 新版笔记\n只保留全新的一段核心总结内容。";
        IngestionService.SubmitResult overwriteAccepted = ingestionService.submitUpload(
                "mq-notes.md", "mq-notes",
                new ByteArrayInputStream(updatedMd.getBytes(StandardCharsets.UTF_8)),
                10L, "中间件", accepted.documentId());
        assertEquals(2L, overwriteAccepted.documentVersion());
        assertEquals("READY", documentMapper.findById(accepted.documentId()).getStatus());

        ingestionService.processTask(new IngestionTaskEntity.TaskMessage(overwriteAccepted.taskId(), 2L));
        assertEquals(1L, chunkMapper.countByDocumentId(accepted.documentId()), "覆盖提交后旧分块已被原子替换为 1 个新分块");
    }

    @Test
    void expiredProcessingLeaseIsRecoveredToPendingByScheduler() {
        String taskId = java.util.UUID.randomUUID().toString();
        DocumentEntity doc = DocumentEntity.builder()
                .userId(11L).title("crash-doc").fileName("crash.txt").tag("test")
                .status("PENDING").ingestVersion(1L).build();
        documentMapper.insertDocument(doc);

        IngestionTaskEntity task = IngestionTaskEntity.builder()
                .id(taskId).documentId(doc.getId()).userId(11L).documentVersion(1L)
                .storageKey("dummy.bin").fileName("crash.txt").tag("test")
                .nextAttemptAt(LocalDateTime.now().minusMinutes(20)).build();
        taskMapper.insertTask(task);

        // 模拟消费者抢占租约后宕机，租约已于 5 分钟前过期
        int claimed = taskMapper.claimTask(taskId, java.util.UUID.randomUUID().toString(),
                LocalDateTime.now().minusMinutes(5), LocalDateTime.now());
        assertEquals(1, claimed);
        assertEquals("PROCESSING", taskMapper.findById(taskId).getStatus());

        ingestionService.recoverExpiredLeases();
        assertEquals("PENDING", taskMapper.findById(taskId).getStatus(), "过期租约应被自动重置回 PENDING 重新调度");
    }
}

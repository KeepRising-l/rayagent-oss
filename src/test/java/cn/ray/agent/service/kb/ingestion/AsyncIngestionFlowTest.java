package cn.ray.agent.service.kb.ingestion;

import cn.ray.agent.common.BizException;
import cn.ray.agent.common.PageResult;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {
        "kb.ingestion.initial-delay-ms=3600000",
        "kb.ingestion.dispatch-interval-ms=3600000"
})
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

    @Autowired
    private TransactionTemplate transactionTemplate;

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
                IngestionService.UploadRequest.of(
                        "mq-notes.md", "mq-notes",
                        new ByteArrayInputStream(mdContent.getBytes(StandardCharsets.UTF_8)),
                        10L, "中间件", false));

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

        // 4. 模拟同名覆盖上传：未传 overwrite=true 必须报 409 冲突；传 overwrite=true 则 ingest_version 自增为 2
        String updatedMd = "# 新版笔记\n只保留全新的一段核心总结内容。";
        BizException conflict = assertThrows(BizException.class, () -> ingestionService.submitUpload(
                IngestionService.UploadRequest.of(
                        "mq-notes.md", "mq-notes",
                        new ByteArrayInputStream(updatedMd.getBytes(StandardCharsets.UTF_8)),
                        10L, "中间件", false)));
        assertEquals(409, conflict.getCode());

        IngestionService.SubmitResult overwriteAccepted = ingestionService.submitUpload(
                IngestionService.UploadRequest.of(
                        "mq-notes.md", "mq-notes",
                        new ByteArrayInputStream(updatedMd.getBytes(StandardCharsets.UTF_8)),
                        10L, "中间件", true));
        assertEquals(2L, overwriteAccepted.documentVersion());
        assertEquals("READY", documentMapper.findById(accepted.documentId()).getStatus());

        ingestionService.processTask(new IngestionTaskEntity.TaskMessage(overwriteAccepted.taskId(), 2L));
        assertEquals(1L, chunkMapper.countByDocumentId(accepted.documentId()), "覆盖提交后旧分块已被原子替换为 1 个新分块");
    }

    @Test
    void uploadAdmissionEnforcesFormatSizeQuotaAndBatchedDocumentListing() {
        doAnswer(invocation -> {
            CorrelationData cd = invocation.getArgument(3);
            if (cd != null) {
                cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            }
            return null;
        }).when(rabbitTemplate).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        Long userId = 77L;

        // 1. 拒绝不支持的扩展名与超限文件大小
        BizException badExt = assertThrows(BizException.class, () -> ingestionService.submitUpload(
                IngestionService.UploadRequest.fromHttp("malware.exe", 128L,
                        new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)), userId, null, false)));
        assertEquals(400, badExt.getCode());

        BizException tooLarge = assertThrows(BizException.class, () -> ingestionService.submitUpload(
                IngestionService.UploadRequest.fromHttp("big.md", 25_000_000L,
                        new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)), userId, null, false)));
        assertEquals(400, tooLarge.getCode());

        // 2. 正常上传 2 篇文档并入库，验证分页列表批量回填 chunkCount + 最新 taskId/taskStatus 及标签列表
        var d1 = ingestionService.submitUpload(IngestionService.UploadRequest.fromHttp(
                "redis-guide.md", 64L,
                new ByteArrayInputStream("# Redis\n跳表与压缩列表结构说明。".getBytes(StandardCharsets.UTF_8)),
                userId, "缓存", false));
        ingestionService.processTask(new IngestionTaskEntity.TaskMessage(d1.taskId(), d1.documentVersion()));

        var d2 = ingestionService.submitUpload(IngestionService.UploadRequest.fromHttp(
                "mysql-lock.md", 64L,
                new ByteArrayInputStream("# MySQL\n临键锁防止幻读原理。".getBytes(StandardCharsets.UTF_8)),
                userId, "数据库", false));
        ingestionService.processTask(new IngestionTaskEntity.TaskMessage(d2.taskId(), d2.documentVersion()));

        PageResult<IngestionService.DocumentSummary> page = ingestionService.listDocuments(userId, 1, 10, null);
        assertEquals(2L, page.getTotal());
        assertEquals(2, page.getRecords().size());
        IngestionService.DocumentSummary mysqlDoc = page.getRecords().stream()
                .filter(r -> "mysql-lock".equals(r.title())).findFirst().orElseThrow();
        assertEquals(1, mysqlDoc.chunkCount(), "应直接读取预存 chunk_count");
        assertEquals(d2.taskId(), mysqlDoc.taskId(), "应批量回填最新 taskId");
        assertEquals("SUCCEEDED", mysqlDoc.taskStatus());

        PageResult<IngestionService.DocumentSummary> filtered = ingestionService.listDocuments(userId, 1, 10, "redis");
        assertEquals(1L, filtered.getTotal());
        assertEquals("redis-guide", filtered.getRecords().get(0).title());
        assertEquals(List.of("数据库", "缓存"), ingestionService.listTags(userId));

        // 3. 验证每人最大文档配额限制（默认 20 篇：已有 2 篇，再插 18 篇后第 21 篇必须报 400）
        for (int i = 0; i < 18; i++) {
            documentMapper.insertDocument(DocumentEntity.builder()
                    .userId(userId).title("quota-doc-" + i).fileName("q" + i + ".md").tag("配额")
                    .status("READY").ingestVersion(1L).build());
        }
        BizException quotaExceeded = assertThrows(BizException.class, () -> ingestionService.submitUpload(
                IngestionService.UploadRequest.fromHttp("overflow.md", 32L,
                        new ByteArrayInputStream("# Overflow\n超出配额。".getBytes(StandardCharsets.UTF_8)),
                        userId, "配额", false)));
        assertEquals(400, quotaExceeded.getCode());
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

    @Test
    void concurrentOutboxPollersSkipLockedAndNeverDoublePublish() throws Exception {
        // 先清空前面测试遗留任务，构造 6 条同一时刻可投递任务
        List<String> expectedTaskIds = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String tid = java.util.UUID.randomUUID().toString();
            DocumentEntity doc = DocumentEntity.builder()
                    .userId(99L).title("concurrent-doc-" + i).fileName("c" + i + ".txt").tag("并发")
                    .status("PENDING").ingestVersion(1L).build();
            documentMapper.insertDocument(doc);
            IngestionTaskEntity task = IngestionTaskEntity.builder()
                    .id(tid).documentId(doc.getId()).userId(99L).documentVersion(1L)
                    .storageKey("k-" + i).fileName("c" + i + ".txt").tag("并发")
                    .nextAttemptAt(LocalDateTime.now().minusSeconds(10)).build();
            taskMapper.insertTask(task);
            expectedTaskIds.add(tid);
        }

        List<String> deliveredTaskIds = Collections.synchronizedList(new ArrayList<>());
        doAnswer(invocation -> {
            Message msg = invocation.getArgument(2);
            String body = new String(msg.getBody(), StandardCharsets.UTF_8);
            String tid = body.replaceAll(".*\"taskId\":\"([^\"]+)\".*", "$1");
            deliveredTaskIds.add(tid);
            // 故意拉长发 MQ I/O，制造并发投递窗口冲突
            Thread.sleep(25);
            CorrelationData cd = invocation.getArgument(3);
            if (cd != null) {
                cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            }
            return null;
        }).when(rabbitTemplate).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<Integer> f1 = pool.submit(() -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            return ingestionService.dispatchOutbox();
        });
        Future<Integer> f2 = pool.submit(() -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            return ingestionService.dispatchOutbox();
        });

        assertTrue(ready.await(5, TimeUnit.SECONDS));
        go.countDown();
        int totalSent = f1.get(10, TimeUnit.SECONDS) + f2.get(10, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertEquals(6, totalSent, "并发两个 Outbox 实例合计只能投递 6 次");
        Set<String> uniqueDelivered = new HashSet<>(deliveredTaskIds);
        assertEquals(6, deliveredTaskIds.size());
        assertTrue(uniqueDelivered.containsAll(expectedTaskIds), "6 条任务必须不重不漏各投递一次");
    }

    @Test
    void forUpdateSkipLockedInConcurrentTransactionsSkipsAlreadyLockedRow() throws Exception {
        String taskA = java.util.UUID.randomUUID().toString();
        String taskB = java.util.UUID.randomUUID().toString();
        for (int i = 0; i < 2; i++) {
            String tid = (i == 0) ? taskA : taskB;
            DocumentEntity doc = DocumentEntity.builder()
                    .userId(100L).title("lock-doc-" + i).fileName("l" + i + ".txt").tag("锁")
                    .status("PENDING").ingestVersion(1L).build();
            documentMapper.insertDocument(doc);
            taskMapper.insertTask(IngestionTaskEntity.builder()
                    .id(tid).documentId(doc.getId()).userId(100L).documentVersion(1L)
                    .storageKey("lk-" + i).fileName("l" + i + ".txt").tag("锁")
                    .nextAttemptAt(LocalDateTime.now().minusSeconds(10)).build());
        }

        CountDownLatch tx1Locked = new CountDownLatch(1);
        CountDownLatch releaseTx1 = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        Future<String> holderFuture = pool.submit(() -> transactionTemplate.execute(status -> {
            List<IngestionTaskEntity> picked = taskMapper.findPublishableTasks(
                    LocalDateTime.now().plusSeconds(1), LocalDateTime.now().minusMinutes(3), 1);
            tx1Locked.countDown();
            try {
                releaseTx1.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return picked.isEmpty() ? null : picked.get(0).getId();
        }));

        assertTrue(tx1Locked.await(5, TimeUnit.SECONDS));
        long startNs = System.nanoTime();
        String secondPicked = pool.submit(() -> transactionTemplate.execute(status -> {
            List<IngestionTaskEntity> picked = taskMapper.findPublishableTasks(
                    LocalDateTime.now().plusSeconds(1), LocalDateTime.now().minusMinutes(3), 1);
            return picked.isEmpty() ? null : picked.get(0).getId();
        })).get(5, TimeUnit.SECONDS);
        long waitMs = (System.nanoTime() - startNs) / 1_000_000;

        releaseTx1.countDown();
        String firstPicked = holderFuture.get(5, TimeUnit.SECONDS);

        // H2 MVStore 下无排序索引的 FOR UPDATE 可能提前对候选扫描行加锁导致 TX2 返回空集（PostgreSQL 会精准返回 taskB）；
        // 两种引擎下都必须满足：TX2 绝不阻塞等待 TX1 且绝不会重复拿到 firstPicked；TX1 释放后仍可被继续捡起。
        assertNotNull(firstPicked);
        assertNotEquals(firstPicked, secondPicked, "TX2 不得在 TX1 未提交前重复拿走同一条已锁行");
        assertTrue(waitMs < 1000, "SKIP LOCKED 不得阻塞等待 TX1 释放锁，实际耗时ms=" + waitMs);

        String afterCommitPicked = pool.submit(() -> transactionTemplate.execute(status -> {
            List<IngestionTaskEntity> picked = taskMapper.findPublishableTasks(
                    LocalDateTime.now().plusSeconds(1), LocalDateTime.now().minusMinutes(3), 1);
            return picked.isEmpty() ? null : picked.get(0).getId();
        })).get(5, TimeUnit.SECONDS);
        pool.shutdownNow();
        assertNotNull(afterCommitPicked, "TX1 无变更提交后，任务应立即可被后续轮询重新拾取");
    }
}

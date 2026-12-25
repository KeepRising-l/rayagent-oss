package cn.ray.agent.service.wiki;

import cn.ray.agent.client.LlmClient;
import cn.ray.agent.common.StreamCancelToken;
import cn.ray.agent.entity.ChatSession;
import cn.ray.agent.entity.DailyReviewReportEntity;
import cn.ray.agent.entity.EvolutionTaskEntity;
import cn.ray.agent.entity.IngestionTaskEntity;
import cn.ray.agent.entity.KnowledgeGapEntity;
import cn.ray.agent.entity.WikiPageEntity;
import cn.ray.agent.mapper.SessionMessageMapper;
import cn.ray.agent.service.chat.tool.AgentToolContext;
import cn.ray.agent.service.chat.tool.WikiBrowseTool;
import cn.ray.agent.service.evolution.EvolutionGuardService;
import cn.ray.agent.service.evolution.EvolutionService;
import cn.ray.agent.service.evolution.ReviewRuleFilter;
import cn.ray.agent.service.kb.ingestion.IngestionService;
import cn.ray.agent.service.kb.rag.RagChatService;
import cn.ray.agent.service.session.SessionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/**
 * 覆盖一体化融合方案 Phase 1 ~ Phase 4 核心闭环：
 * 1. 自进化 Wiki 自动生效（CAS 乐观锁）+ 完整快照一键回滚；
 * 2. 上层 Wiki + 底层 RAG 双层召回、零命中知识缺口记录与用户纠偏反哺；
 * 3. WikiBrowseTool 多租户隔离；
 * 4. 网页剪藏入库 -> DOC_COMPILE 编译 & 0-Token 规则快筛 -> 异步复盘合并盲区 + 每日 3 题日报；
 * 5. 0-Token 规则断链/孤页体检与后台每日 Token 预算护栏。
 */
@SpringBootTest
@ActiveProfiles("test")
class WikiAndEvolutionFlowTest {

    @Autowired
    private WikiService wikiService;

    @Autowired
    private WikiBrowseTool wikiBrowseTool;

    @Autowired
    private RagChatService ragChatService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private SessionMessageMapper sessionMessageMapper;

    @Autowired
    private IngestionService ingestionService;

    @Autowired
    private EvolutionService evolutionService;

    @Autowired
    private ReviewRuleFilter reviewRuleFilter;

    @Autowired
    private EvolutionGuardService guardService;

    @MockBean
    private LlmClient llmClient;

    @Test
    void autoApplyCreateMergeAndOneClickRollbackRestoresSnapshot() {
        long userId = 9001L;
        var created = wikiService.createOrProposePage(
                userId, "RabbitMQ 死信队列", "中间件",
                "死信队列用于承接消费失败或过期消息",
                "# RabbitMQ 死信队列\n绑定 x-dead-letter-exchange 即可兜底。关联 [[Outbox 模式]]",
                List.of("rabbitmq"), List.of(10L), List.of(),
                "DOC_INGEST", "首次创建", null);

        assertTrue(created.applied());
        assertNotNull(created.page());
        assertEquals(1, created.page().getVersion());
        assertEquals("APPLIED", created.revision().getStatus());

        var merged = wikiService.mergeOrProposePage(
                userId, created.page().getId(),
                "RabbitMQ 死信队列与重试策略", "中间件",
                "补充手动 ACK 与有限次延迟重试规范",
                "# RabbitMQ 死信队列与重试策略\n手动 ACK + basicReject(requeue=false) 进入 DLQ。",
                List.of("dlq"), List.of(11L), List.of(100L),
                "SESSION_REVIEW", "复盘合并盲区", "旧方案未强调 requeue=false", 1);

        assertTrue(merged.applied());
        assertEquals(2, merged.page().getVersion());
        assertEquals(2, merged.page().getAskCount());
        assertEquals("RabbitMQ 死信队列", merged.revision().getPreviousTitle());

        // 一键回滚至合并前快照
        WikiPageEntity restored = wikiService.rollbackRevision(userId, merged.revision().getId());
        assertNotNull(restored);
        assertEquals("RabbitMQ 死信队列", restored.getTitle());
        assertTrue(restored.getContentMd().contains("x-dead-letter-exchange"));
        assertEquals(3, restored.getVersion());
    }

    @Test
    void dualLayerRagReturnsWikiHitsAndRecordsAndResolvesKnowledgeGap() {
        long userId = 9002L;
        wikiService.createOrProposePage(
                userId, "CAS 乐观锁并发更新", "数据库",
                "通过 WHERE id=? AND version=? 防止并发写覆盖",
                "# CAS 乐观锁\n更新时附带期望版本号并自增 version。",
                List.of("sql"), List.of(), List.of(),
                "DOC_INGEST", "初始化", null);

        when(llmClient.streamChat(anyString(), anyList(), anyList(), anyDouble(), any(), any(StreamCancelToken.class)))
                .thenAnswer(inv -> {
                    String sysPrompt = inv.getArgument(0);
                    assertTrue(sysPrompt.contains("CAS 乐观锁"), "上层 Wiki 综述应注入系统提示词");
                    @SuppressWarnings("unchecked")
                    Consumer<String> onDelta = inv.getArgument(4);
                    String ans = "使用 WHERE id=? AND version=? 即可实现 CAS 乐观锁防并发覆盖。";
                    if (onDelta != null) onDelta.accept(ans);
                    return new LlmClient.StreamResult(ans, List.of(), "stop", new LlmClient.TokenUsage(80, 40, 120));
                });

        var reply = ragChatService.answer(userId, null, null, "ALL", "CAS 乐观锁怎么防并发覆盖", d -> {}, new StreamCancelToken());
        assertFalse(reply.missed());
        assertFalse(reply.wikiHits().isEmpty());
        assertEquals("CAS 乐观锁并发更新", reply.wikiHits().get(0).title());

        // 零命中问题 -> 静默记录缺口 -> 用户一句纠偏直接反哺 Wiki 并关闭缺口
        var missReply = ragChatService.answer(userId, null, null, "ALL", "量子退火超导比特校准参数", d -> {}, new StreamCancelToken());
        assertTrue(missReply.missed());
        KnowledgeGapEntity gap = wikiService.recordGapQuietly(userId, 55L, "量子退火超导比特校准参数", null, "ZERO_HIT");
        assertNotNull(gap);
        var resolved = wikiService.resolveGapWithFeedback(userId, gap.getId(), "这是物理计算专用参数，后端业务不涉及。", null, "量子退火参数说明");
        assertTrue(resolved.applied());
        assertTrue(wikiService.listGaps(userId, "OPEN", 10).isEmpty());
        assertEquals(1, wikiService.listGaps(userId, "RESOLVED", 10).size());
    }

    @Test
    void wikiBrowseToolEnforcesTenantIsolation() {
        long userA = 9003L;
        long userB = 9004L;
        var pageA = wikiService.createOrProposePage(
                userA, "JVM 逃逸分析与标量替换", "Java后端",
                "栈上分配减少 GC 压力", "# JVM 逃逸分析\nJIT 编译器将未逃逸对象拆为标量。",
                List.of("jvm"), List.of(), List.of(), "DOC_INGEST", "建页", null).page();

        String resA = wikiBrowseTool.execute("{\"action\":\"read\",\"pageId\":" + pageA.getId() + "}",
                new AgentToolContext(userA, 1L, "ALL")).contentForModel();
        assertTrue(resA.contains("JVM 逃逸分析"));

        String resB = wikiBrowseTool.execute("{\"action\":\"search\",\"query\":\"逃逸分析\"}",
                new AgentToolContext(userB, 2L, "ALL")).contentForModel();
        assertTrue(resB.contains("\"hits\":0"), "租户 B 绝不能搜到租户 A 的私有 Wiki");
    }

    @Test
    void docClipCompileAndNightlySessionReviewWithRuleFilterAndDailyQuizReport() {
        long userId = 9005L;

        // 1. 模拟网页剪藏上传入库 -> 自动派发 DOC_COMPILE 任务 -> LLM 编译为 Wiki 页
        when(llmClient.chat(anyString(), anyList())).thenReturn(
                "{\"action\":\"CREATE\",\"targetPageId\":null,\"title\":\"Redis 分布式锁与 Lua 解锁\",\"domain\":\"中间件\","
                        + "\"summary\":\"SET NX EX 加锁 + Lua 脚本校验 token 原子解锁\",\"contentMd\":\"# Redis 分布式锁\\n使用 SET NX EX 避免死锁，用 Lua 原子解锁避免误删他人锁。\","
                        + "\"diffSummary\":\"网页剪藏自动编译\",\"conflictNote\":null}"
        );

        var upload = ingestionService.submitUpload(IngestionService.UploadRequest.of(
                "redis-lock-clip.md", "Redis 分布式锁剪藏",
                new ByteArrayInputStream("# Redis 分布式锁\n使用 SET NX EX 加锁，并用 Lua 脚本原子解锁。".getBytes(StandardCharsets.UTF_8)),
                userId, "web-clip", false));
        ingestionService.processTask(new IngestionTaskEntity.TaskMessage(upload.taskId(), upload.documentVersion()));

        List<EvolutionTaskEntity> tasksAfterUpload = evolutionService.listTasks(userId, 10);
        EvolutionTaskEntity compileTask = tasksAfterUpload.stream()
                .filter(t -> "DOC_COMPILE".equals(t.getTaskType()))
                .findFirst().orElseThrow();
        evolutionService.processTask(new EvolutionTaskEntity.TaskMessage(compileTask.getId(), compileTask.getTaskType()));

        List<WikiPageEntity> pagesAfterCompile = wikiService.listPages(userId, null, "Redis", "ask_count", 10);
        assertEquals(1, pagesAfterCompile.size());
        Long redisPageId = pagesAfterCompile.get(0).getId();

        // 2. 构造两条待复盘的浏览器划词会话：一条纯单词翻译（应 0-Token 规则忽略），一条 Redis 锁疑难追问（应合并盲区 askCount+1）
        ChatSession translateSession = sessionService.createSession(
                userId, "agent", "ALL", "翻译成中文", "EXTENSION", "idempotent", "https://docs.example.com");
        sessionService.saveMessage(translateSession.getId(), userId, "USER", "翻译成中文", "DONE", null);
        sessionService.saveMessage(translateSession.getId(), userId, "ASSISTANT", "idempotent 的中文意思是幂等的，即多次执行结果一致。", "DONE", null);

        ChatSession deepSession = sessionService.createSession(
                userId, "agent", "ALL", "为什么解锁必须用 Lua 脚本？", "EXTENSION",
                "redisTemplate.execute(UNLOCK_SCRIPT, keys, token)", "https://github.com/example/repo");
        sessionService.saveMessage(deepSession.getId(), userId, "USER", "为什么 Redis 解锁必须用 Lua 脚本而不能先 get 再 del？", "DONE", null);
        sessionService.saveMessage(deepSession.getId(), userId, "ASSISTANT",
                "先 get 再 del 不是原子操作，如果刚判断完相等锁就过期并被其他线程获取，就会误删别人的锁。", "DONE", null);

        assertFalse(reviewRuleFilter.evaluate(translateSession, sessionMessageMapper.listMessagesBySession(translateSession.getId())).keep());
        assertTrue(reviewRuleFilter.evaluate(deepSession, sessionMessageMapper.listMessagesBySession(deepSession.getId())).keep());

        when(llmClient.chat(anyString(), anyList())).thenReturn(
                "{\"createPages\":[],\"mergePages\":[{\"pageId\":" + redisPageId + ",\"title\":\"Redis 分布式锁与 Lua 解锁\","
                        + "\"domain\":\"中间件\",\"summary\":\"SET NX EX + Lua 原子校验解锁，防止误删他人锁\","
                        + "\"contentMd\":\"# Redis 分布式锁\\n先 get 再 del 非原子，必须用 Lua 脚本打包执行。关联 [[Redisson 看门狗]]\","
                        + "\"tags\":[\"redis\",\"lock\"],\"sessionIds\":[" + deepSession.getId() + "],\"conflictNote\":null}],"
                        + "\"ignoreSessionIds\":[],\"dailySummaryMd\":\"## 今日复盘\\n攻克 Redis 分布式锁原子解锁盲区。\","
                        + "\"quizzes\":[{\"question\":\"为什么不能先 GET 再 DEL 释放 Redis 锁？\",\"options\":[\"A. 非原子操作会误删他人锁\",\"B. 语法报错\"],\"answer\":\"A\",\"explanation\":\"锁过期窗口内存在并发竞态\"}]}"
        );

        EvolutionTaskEntity reviewTask = evolutionService.triggerSessionReview(userId, "SCHEDULED");
        evolutionService.processTask(new EvolutionTaskEntity.TaskMessage(reviewTask.getId(), reviewTask.getTaskType()));

        WikiPageEntity updatedPage = wikiService.requirePage(userId, redisPageId);
        assertEquals(2, updatedPage.getAskCount(), "合并老盲区后 askCount 必须 +1");
        assertEquals("IGNORED", sessionMessageMapper.findSessionByIdAndUserId(translateSession.getId(), userId).getReviewStatus());
        assertEquals("REVIEWED", sessionMessageMapper.findSessionByIdAndUserId(deepSession.getId(), userId).getReviewStatus());

        DailyReviewReportEntity report = evolutionService.getDailyReport(userId, LocalDate.now());
        assertNotNull(report);
        assertEquals(1, report.getMergedWikiCount());
        assertTrue(report.getQuizJson().contains("为什么不能先 GET 再 DEL"));
    }

    @Test
    void ruleBasedLintDetectsBrokenLinksAndOrphansAndGuardEnforcesLockAndBudget() {
        long userId = 9006L;
        wikiService.createOrProposePage(
                userId, "主题A", "通用", "摘要A", "引用了 [[不存在的主题B]]",
                List.of(), List.of(), List.of(), "DOC_INGEST", "建A", null);
        wikiService.createOrProposePage(
                userId, "孤立主题C", "通用", "摘要C", "没有任何内外链接的正文",
                List.of(), List.of(), List.of(), "DOC_INGEST", "建C", null);

        WikiService.LintReport lint = wikiService.runRuleBasedLint(userId);
        assertEquals(2, lint.totalPages());
        assertEquals(1, lint.brokenLinkCount());
        assertEquals(1, lint.orphanPageCount());

        String lock1 = guardService.tryAcquireUserLock(userId, "SESSION_REVIEW", Duration.ofSeconds(30));
        assertNotNull(lock1);
        assertNull(guardService.tryAcquireUserLock(userId, "SESSION_REVIEW", Duration.ofSeconds(30)), "同用户并发锁应互斥");
        guardService.releaseUserLock(userId, "SESSION_REVIEW", lock1);

        int after = guardService.recordTokensUsed(userId, 1200);
        assertTrue(after >= 1200);
        assertTrue(guardService.hasRemainingBudget(userId));
    }
}

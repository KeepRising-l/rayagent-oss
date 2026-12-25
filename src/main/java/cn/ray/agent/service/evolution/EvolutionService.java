package cn.ray.agent.service.evolution;

import cn.ray.agent.client.LlmClient;
import cn.ray.agent.client.LlmRuntimeContext;
import cn.ray.agent.common.BizException;
import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.entity.ChatSession;
import cn.ray.agent.entity.DailyReviewReportEntity;
import cn.ray.agent.entity.DocumentEntity;
import cn.ray.agent.entity.EvolutionTaskEntity;
import cn.ray.agent.entity.KnowledgeGapEntity;
import cn.ray.agent.entity.WikiPageEntity;
import cn.ray.agent.mapper.DailyReviewReportMapper;
import cn.ray.agent.mapper.DocumentMapper;
import cn.ray.agent.mapper.EvolutionTaskMapper;
import cn.ray.agent.mapper.KnowledgeGapMapper;
import cn.ray.agent.mapper.SessionMessageMapper;
import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.service.llm.UserLlmConfigService;
import cn.ray.agent.service.wiki.WikiService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;

/**
 * 统一后台自进化与异步复盘核心引擎：
 * 1. DOC_COMPILE：文档/网页剪藏入库 READY 后，自动增量编译合订至自进化 Wiki（保留冲突说明与一键回滚快照）；
 * 2. SESSION_REVIEW：凌晨定时或手动触发，先走 0-Token 规则快筛过滤纯翻译/水词，再由禁外网读写逻辑聚类沉淀进 Wiki（顽固盲区 ask_count+1）并生成每日复盘日报与 3 道自测题；
 * 3. WIKI_LINT：定期巡检断链、孤页与重复主题页，生成体检报告。
 */
@Slf4j
@Service
public class EvolutionService {

    private static final int MAX_ATTEMPTS = 3;
    private static final DateTimeFormatter MINUTE_BUCKET = DateTimeFormatter.ofPattern("yyyyMMddHHmm");

    private final EvolutionTaskMapper taskMapper;
    private final DocumentMapper documentMapper;
    private final SessionMessageMapper sessionMessageMapper;
    private final KnowledgeGapMapper knowledgeGapMapper;
    private final DailyReviewReportMapper reportMapper;
    private final WikiService wikiService;
    private final ReviewRuleFilter ruleFilter;
    private final EvolutionGuardService guardService;
    private final LlmClient llmClient;
    private final UserLlmConfigService userLlmConfigService;
    private final TransactionTemplate transactionTemplate;
    private final ObjectProvider<EvolutionTaskDispatcher> dispatcherProvider;
    private final Executor asyncExecutor;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    public EvolutionService(EvolutionTaskMapper taskMapper,
                            DocumentMapper documentMapper,
                            SessionMessageMapper sessionMessageMapper,
                            KnowledgeGapMapper knowledgeGapMapper,
                            DailyReviewReportMapper reportMapper,
                            WikiService wikiService,
                            ReviewRuleFilter ruleFilter,
                            EvolutionGuardService guardService,
                            LlmClient llmClient,
                            UserLlmConfigService userLlmConfigService,
                            TransactionTemplate transactionTemplate,
                            ObjectProvider<EvolutionTaskDispatcher> dispatcherProvider,
                            @Qualifier("chatExecutor") Executor asyncExecutor) {
        this.taskMapper = taskMapper;
        this.documentMapper = documentMapper;
        this.sessionMessageMapper = sessionMessageMapper;
        this.knowledgeGapMapper = knowledgeGapMapper;
        this.reportMapper = reportMapper;
        this.wikiService = wikiService;
        this.ruleFilter = ruleFilter;
        this.guardService = guardService;
        this.llmClient = llmClient;
        this.userLlmConfigService = userLlmConfigService;
        this.transactionTemplate = transactionTemplate;
        this.dispatcherProvider = dispatcherProvider;
        this.asyncExecutor = asyncExecutor;
    }

    /**
     * 文档或网页剪藏入库 READY 后异步派发 Wiki 增量编译任务（幂等键绑定 docId + version）。
     */
    public EvolutionTaskEntity submitDocumentCompile(Long userId, Long documentId, long documentVersion) {
        String idempotentKey = "DOC_COMPILE:" + userId + ":" + documentId + ":" + documentVersion;
        String payload = toJson(Map.of("documentId", documentId, "documentVersion", documentVersion));
        return submitTask(userId, "DOC_COMPILE", LocalDate.now(), "AUTO", idempotentKey, payload);
    }

    /**
     * 手动或定时触发后台异步复盘（同一用户 1 分钟内幂等防抖，避免连点重复入队）。
     */
    public EvolutionTaskEntity triggerSessionReview(Long userId, String triggerSource) {
        LocalDate today = LocalDate.now();
        String bucket = "SCHEDULED".equalsIgnoreCase(triggerSource)
                ? today.toString()
                : LocalDateTime.now().format(MINUTE_BUCKET);
        String idempotentKey = "SESSION_REVIEW:" + userId + ":" + triggerSource + ":" + bucket;
        return submitTask(userId, "SESSION_REVIEW", today, triggerSource, idempotentKey, "{}");
    }

    /**
     * 触发 Wiki 健康体检任务。
     */
    public EvolutionTaskEntity triggerWikiLint(Long userId, String triggerSource) {
        LocalDate today = LocalDate.now();
        String bucket = "SCHEDULED".equalsIgnoreCase(triggerSource)
                ? today.toString()
                : LocalDateTime.now().format(MINUTE_BUCKET);
        String idempotentKey = "WIKI_LINT:" + userId + ":" + triggerSource + ":" + bucket;
        return submitTask(userId, "WIKI_LINT", today, triggerSource, idempotentKey, "{}");
    }

    private EvolutionTaskEntity submitTask(Long userId,
                                           String taskType,
                                           LocalDate bizDate,
                                           String triggerSource,
                                           String idempotentKey,
                                           String payloadJson) {
        EvolutionTaskEntity existing = taskMapper.findByIdempotentKey(idempotentKey);
        if (existing != null) {
            return existing;
        }
        String taskId = UUID.randomUUID().toString();
        EvolutionTaskEntity task = EvolutionTaskEntity.builder()
                .id(taskId)
                .userId(userId)
                .taskType(taskType)
                .bizDate(bizDate)
                .triggerSource(triggerSource)
                .idempotentKey(idempotentKey)
                .payloadJson(payloadJson)
                .status("PENDING")
                .attempts(0)
                .nextAttemptAt(LocalDateTime.now().minusSeconds(1))
                .build();
        try {
            taskMapper.insertTask(task);
        } catch (Exception duplicate) {
            EvolutionTaskEntity raced = taskMapper.findByIdempotentKey(idempotentKey);
            if (raced != null) {
                return raced;
            }
            throw duplicate;
        }
        dispatchTaskBestEffort(task);
        return taskMapper.findById(taskId);
    }

    private void dispatchTaskBestEffort(EvolutionTaskEntity task) {
        EvolutionTaskDispatcher dispatcher = dispatcherProvider == null ? null : dispatcherProvider.getIfAvailable();
        if (dispatcher != null) {
            try {
                dispatcher.publish(new EvolutionTaskEntity.TaskMessage(task.getId(), task.getTaskType()));
                taskMapper.markPublished(task.getId());
                return;
            } catch (Exception e) {
                log.warn("[Evolution] 投递 MQ 失败，等待定时补偿或本地降级 taskId={}: {}", task.getId(), e.getMessage());
                return;
            }
        }
        // 单机无 RabbitMQ 时直接投递本地异步池执行（测试环境可显式调用 processTask 验证）
        if (asyncExecutor != null && "MANUAL".equalsIgnoreCase(task.getTriggerSource())) {
            asyncExecutor.execute(() -> processTask(new EvolutionTaskEntity.TaskMessage(task.getId(), task.getTaskType())));
        }
    }

    /**
     * 凌晨定时复盘所有存在待复盘会话的用户。
     */
    @Scheduled(cron = "${evolution.review-cron:0 30 2 * * ?}")
    public void scheduledNightlyReview() {
        List<Long> userIds = sessionMessageMapper.listUsersWithPendingReviewSessions(100);
        if (userIds == null || userIds.isEmpty()) {
            return;
        }
        for (Long userId : userIds) {
            try {
                triggerSessionReview(userId, "SCHEDULED");
            } catch (Exception e) {
                log.warn("[Evolution] 定时复盘派发失败 userId={}: {}", userId, e.getMessage());
            }
        }
    }

    /**
     * 定时补偿投递处于 PENDING 状态的 Outbox 进化任务。
     */
    @Scheduled(initialDelayString = "${evolution.dispatch-interval-ms:5000}",
               fixedDelayString = "${evolution.dispatch-interval-ms:10000}")
    public void dispatchPendingTasks() {
        EvolutionTaskDispatcher dispatcher = dispatcherProvider == null ? null : dispatcherProvider.getIfAvailable();
        if (dispatcher == null) {
            return;
        }
        List<EvolutionTaskEntity> pending = taskMapper.findPendingTasks(LocalDateTime.now(), 20);
        for (EvolutionTaskEntity task : pending) {
            try {
                dispatcher.publish(new EvolutionTaskEntity.TaskMessage(task.getId(), task.getTaskType()));
                taskMapper.markPublished(task.getId());
            } catch (Exception e) {
                log.warn("[Evolution] Outbox 定时投递失败 taskId={}: {}", task.getId(), e.getMessage());
                break;
            }
        }
    }

    /**
     * 核心消费入口（MQ 消费者或测试直接调用）：抢租约 -> 抢用户分布式锁 -> 分发执行 -> 标记终态。
     */
    public void processTask(EvolutionTaskEntity.TaskMessage msg) {
        if (msg == null || msg.taskId() == null || msg.taskId().isBlank()) {
            return;
        }
        String leaseToken = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        int claimed = taskMapper.claimTask(msg.taskId(), leaseToken, now.plusMinutes(10), now);
        if (claimed == 0) {
            return;
        }
        EvolutionTaskEntity task = taskMapper.findById(msg.taskId());
        if (task == null) {
            return;
        }

        String lockToken = guardService.tryAcquireUserLock(task.getUserId(), task.getTaskType(), Duration.ofMinutes(5));
        if (lockToken == null) {
            taskMapper.scheduleRetry(task.getId(), leaseToken, LocalDateTime.now().plusSeconds(15), "同用户同类任务正在执行，延迟重试");
            return;
        }

        try {
            // 绑定任务归属用户的 BYOK 模型配置，Wiki 编译与每日复盘走该用户自己的模型
            LlmRuntimeContext.set(userLlmConfigService == null ? null : userLlmConfigService.resolveOverride(task.getUserId()));
            String summary = switch (task.getTaskType()) {
                case "DOC_COMPILE" -> executeDocumentCompile(task);
                case "SESSION_REVIEW" -> executeSessionReview(task);
                case "WIKI_LINT" -> executeWikiLint(task);
                default -> "未知任务类型：" + task.getTaskType();
            };
            taskMapper.markSucceeded(task.getId(), leaseToken, summary);
            log.info("[Evolution] 任务完成 taskId={} type={} summary={}", task.getId(), task.getTaskType(), summary);
        } catch (Exception e) {
            String err = truncate(e.getMessage(), 450);
            if (task.getAttempts() < MAX_ATTEMPTS) {
                taskMapper.scheduleRetry(task.getId(), leaseToken, LocalDateTime.now().plusSeconds(20), err);
                log.warn("[Evolution] 任务异常，已安排重试 taskId={}: {}", task.getId(), err);
            } else {
                taskMapper.markFailed(task.getId(), leaseToken, err);
                log.error("[Evolution] 任务最终失败 taskId={}", task.getId(), e);
            }
        } finally {
            LlmRuntimeContext.clear();
            guardService.releaseUserLock(task.getUserId(), task.getTaskType(), lockToken);
        }
    }

    /**
     * 闭环 1：新上传文档 / 网页剪藏 -> 增量合订进自进化 Wiki（自动生效 + 快照可回滚）。
     */
    private String executeDocumentCompile(EvolutionTaskEntity task) throws Exception {
        JsonNode payload = objectMapper.readTree(task.getPayloadJson() == null ? "{}" : task.getPayloadJson());
        long docId = payload.path("documentId").asLong(0L);
        DocumentEntity doc = documentMapper.findById(docId);
        if (doc == null || !doc.getUserId().equals(task.getUserId()) || doc.getFullText() == null || doc.getFullText().isBlank()) {
            return "源文档不存在或正文为空，跳过编译";
        }

        List<WikiService.WikiHit> related = wikiService.searchRelevantPages(
                task.getUserId(), doc.getTitle() + " " + truncate(doc.getFullText(), 200), 3);

        // 检查后台每日 Token 预算；超预算或 LLM 不可用时降级为确定性结构化合订（0 Token）
        if (guardService.hasRemainingBudget(task.getUserId())) {
            try {
                String llmJson = askLlmForDocCompile(doc, related);
                if (llmJson != null && !llmJson.isBlank()) {
                    return applyDocCompileJson(task.getUserId(), doc, llmJson);
                }
            } catch (Exception e) {
                log.warn("[Evolution] DOC_COMPILE 调 LLM 失败，降级为规则直编译 docId={}: {}", docId, e.getMessage());
            }
        }

        // 0-Token 确定性兜底：把新文档摘要直接沉淀为结构化 Wiki 主题页
        String body = "# " + doc.getTitle() + "\n\n"
                + "> 来源文档：`#" + doc.getId() + "`（标签：" + (doc.getTag() == null ? "通用" : doc.getTag()) + "）\n\n"
                + truncate(doc.getFullText(), 1800);
        WikiService.UpsertOutcome outcome = wikiService.createOrProposePage(
                task.getUserId(), doc.getTitle(),
                doc.getTag() == null || doc.getTag().isBlank() ? "通用" : doc.getTag(),
                truncate(doc.getFullText(), 160), body,
                doc.getTag() == null ? List.of() : List.of(doc.getTag()),
                List.of(doc.getId()), List.of(),
                "DOC_INGEST", "文档《" + doc.getTitle() + "》入库自动编译", null);
        return "规则编译完成：revision#" + outcome.revision().getId();
    }

    private String askLlmForDocCompile(DocumentEntity doc, List<WikiService.WikiHit> related) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("请把下面新入库的文档增量合订到用户的自进化知识百科（Wiki）中。\n");
        prompt.append("【新文档】\n标题：").append(doc.getTitle())
                .append("\n标签：").append(doc.getTag())
                .append("\n正文摘录：\n").append(truncate(doc.getFullText(), 2800)).append("\n\n");
        if (!related.isEmpty()) {
            prompt.append("【已有相关 Wiki 主题页】\n");
            for (WikiService.WikiHit hit : related) {
                prompt.append("- pageId=").append(hit.id()).append(" 标题：《").append(hit.title())
                        .append("》 摘要：").append(hit.summary()).append("\n");
            }
        }
        prompt.append("\n严格输出纯 JSON（不要 markdown 代码块包裹），格式如下：\n")
                .append("{\"action\":\"CREATE或MERGE\",\"targetPageId\":null或数字,\"title\":\"主题标题\",\"domain\":\"如Java后端/中间件/AI工程/通用\",\"summary\":\"120字以内核心摘要\",\"contentMd\":\"结构化Markdown正文，可包含[[相关主题]]链接\",\"diffSummary\":\"一句话改动说明\",\"conflictNote\":\"若与旧认知冲突则说明，否则null\"}");

        String raw = llmClient.chat(
                "你是严谨的知识库编译架构师，擅长提炼结构化技术 Wiki 并识别新旧方案演进冲突。只输出合法 JSON。",
                List.of(LlmMessage.user(prompt.toString()))
        );
        guardService.recordTokensUsed(doc.getUserId(), estimateTokens(prompt.length() + (raw == null ? 0 : raw.length())));
        return stripJsonFence(raw);
    }

    private String applyDocCompileJson(Long userId, DocumentEntity doc, String jsonText) throws Exception {
        JsonNode node = objectMapper.readTree(jsonText);
        String action = node.path("action").asText("CREATE");
        long targetPageId = node.path("targetPageId").asLong(0L);
        String title = node.path("title").asText(doc.getTitle());
        String domain = node.path("domain").asText(doc.getTag() == null ? "通用" : doc.getTag());
        String summary = node.path("summary").asText(truncate(doc.getFullText(), 160));
        String contentMd = node.path("contentMd").asText(truncate(doc.getFullText(), 1800));
        String diffSummary = node.path("diffSummary").asText("文档《" + doc.getTitle() + "》增量合订");
        String conflictNote = node.path("conflictNote").isNull() ? null : node.path("conflictNote").asText(null);
        List<String> tags = doc.getTag() == null ? List.of() : List.of(doc.getTag());

        WikiService.UpsertOutcome outcome;
        if ("MERGE".equalsIgnoreCase(action) && targetPageId > 0) {
            outcome = wikiService.mergeOrProposePage(
                    userId, targetPageId, title, domain, summary, contentMd,
                    tags, List.of(doc.getId()), List.of(),
                    "DOC_INGEST", diffSummary, conflictNote, 0);
        } else {
            outcome = wikiService.createOrProposePage(
                    userId, title, domain, summary, contentMd,
                    tags, List.of(doc.getId()), List.of(),
                    "DOC_INGEST", diffSummary, conflictNote);
        }
        return "LLM 增量编译完成（" + outcome.revision().getAction() + "）：revision#" + outcome.revision().getId();
    }

    /**
     * 闭环 2：后台异步复盘（0-Token 规则快筛 -> 禁外网隔离综合 -> 建/合并 Wiki 与顽固盲区 ask_count+1 -> 幂等生成今日日报 + 3 道自测题）。
     */
    private String executeSessionReview(EvolutionTaskEntity task) throws Exception {
        Long userId = task.getUserId();
        LocalDate reportDate = task.getBizDate() == null ? LocalDate.now() : task.getBizDate();
        List<ChatSession> pendingSessions = sessionMessageMapper.listPendingReviewSessions(userId, 20);
        List<KnowledgeGapEntity> openGaps = knowledgeGapMapper.listByUser(userId, "OPEN", 10);

        if (pendingSessions.isEmpty() && openGaps.isEmpty()) {
            return "当前没有待复盘的会话或知识缺口";
        }

        // 第 1 步：0-Token 规则快筛，过滤纯翻译、闲聊水词与无效会话
        List<Long> ruleIgnoredIds = new ArrayList<>();
        List<SessionBundle> keptBundles = new ArrayList<>();
        for (ChatSession session : pendingSessions) {
            List<ChatMessageEntity> msgs = sessionMessageMapper.listMessagesBySession(session.getId());
            ReviewRuleFilter.FilterDecision decision = ruleFilter.evaluate(session, msgs);
            if (!decision.keep()) {
                ruleIgnoredIds.add(session.getId());
            } else {
                keptBundles.add(new SessionBundle(session, msgs));
            }
        }
        if (!ruleIgnoredIds.isEmpty()) {
            sessionMessageMapper.updateReviewStatus(ruleIgnoredIds, userId, "IGNORED");
        }

        if (keptBundles.isEmpty() && openGaps.isEmpty()) {
            return "规则快筛完成：忽略 " + ruleIgnoredIds.size() + " 条低价值/纯翻译会话（0 Token）";
        }

        List<WikiPageEntity> existingPages = wikiService.listPages(userId, null, null, "ask_count", 30);
        int createdCount = 0;
        int mergedCount = 0;
        int blindSpotHits = 0;
        String dailySummaryMd;
        String quizJson;
        List<Long> llmIgnoredIds = new ArrayList<>();

        if (guardService.hasRemainingBudget(userId)) {
            try {
                String llmJson = askLlmForSessionReview(userId, keptBundles, existingPages, openGaps);
                JsonNode root = objectMapper.readTree(llmJson);

                for (JsonNode item : root.path("createPages")) {
                    List<Long> sids = parseLongArray(item.path("sessionIds"));
                    wikiService.createOrProposePage(
                            userId,
                            item.path("title").asText("技术复盘笔记"),
                            item.path("domain").asText("通用"),
                            item.path("summary").asText(""),
                            item.path("contentMd").asText(""),
                            parseStringArray(item.path("tags")),
                            List.of(), sids,
                            "SESSION_REVIEW", "后台复盘新建主题页", null);
                    createdCount++;
                }

                for (JsonNode item : root.path("mergePages")) {
                    long pageId = item.path("pageId").asLong(0L);
                    if (pageId <= 0) continue;
                    List<Long> sids = parseLongArray(item.path("sessionIds"));
                    wikiService.mergeOrProposePage(
                            userId, pageId,
                            item.path("title").asText(null),
                            item.path("domain").asText(null),
                            item.path("summary").asText(null),
                            item.path("contentMd").asText(null),
                            parseStringArray(item.path("tags")),
                            List.of(), sids,
                            "SESSION_REVIEW", "后台复盘合并老盲区（ask_count+1）",
                            item.path("conflictNote").isNull() ? null : item.path("conflictNote").asText(null),
                            1);
                    mergedCount++;
                    blindSpotHits++;
                }

                llmIgnoredIds.addAll(parseLongArray(root.path("ignoreSessionIds")));
                dailySummaryMd = root.path("dailySummaryMd").asText("");
                JsonNode quizzesNode = root.path("quizzes");
                quizJson = quizzesNode.isArray() ? objectMapper.writeValueAsString(quizzesNode) : "[]";
            } catch (Exception e) {
                log.warn("[Evolution] SESSION_REVIEW 调 LLM 失败，降级为结构化摘要 userId={}: {}", userId, e.getMessage());
                FallbackReviewResult fallback = buildDeterministicReviewFallback(userId, keptBundles);
                createdCount += fallback.createdCount();
                dailySummaryMd = fallback.summaryMd();
                quizJson = fallback.quizJson();
            }
        } else {
            FallbackReviewResult fallback = buildDeterministicReviewFallback(userId, keptBundles);
            createdCount += fallback.createdCount();
            dailySummaryMd = fallback.summaryMd();
            quizJson = fallback.quizJson();
        }

        if (!llmIgnoredIds.isEmpty()) {
            sessionMessageMapper.updateReviewStatus(llmIgnoredIds, userId, "IGNORED");
        }
        List<Long> reviewedIds = keptBundles.stream()
                .map(b -> b.session().getId())
                .filter(id -> !llmIgnoredIds.contains(id))
                .toList();
        if (!reviewedIds.isEmpty()) {
            sessionMessageMapper.updateReviewStatus(reviewedIds, userId, "REVIEWED");
        }

        if (dailySummaryMd == null || dailySummaryMd.isBlank()) {
            dailySummaryMd = "## 今日学习复盘\n- 处理高价值会话：" + reviewedIds.size() + " 条\n- 规则忽略纯翻译/水词："
                    + ruleIgnoredIds.size() + " 条\n- 新建 Wiki：" + createdCount + " 篇，合并老盲区：" + mergedCount + " 篇";
        }

        upsertDailyReport(userId, reportDate, pendingSessions.size(), createdCount, mergedCount, blindSpotHits, 0,
                dailySummaryMd, quizJson);

        return String.format("复盘完成：处理 %d 条会话（规则快筛忽略 %d 条），新建 Wiki %d 篇，合并盲区 %d 篇",
                pendingSessions.size(), ruleIgnoredIds.size(), createdCount, mergedCount);
    }

    private String askLlmForSessionReview(Long userId,
                                          List<SessionBundle> bundles,
                                          List<WikiPageEntity> existingPages,
                                          List<KnowledgeGapEntity> openGaps) {
        StringBuilder sb = new StringBuilder();
        sb.append("请作为后台离线复盘 Agent（禁止编造外部信息），对用户今日的高价值问答会话进行聚类、查重、合并顽固盲区，并产出复盘日报与 3 道自测题。\n\n");
        if (!existingPages.isEmpty()) {
            sb.append("【用户已有 Wiki 主题页/老盲区清单】\n");
            for (WikiPageEntity p : existingPages) {
                sb.append("- pageId=").append(p.getId())
                        .append(" 《").append(p.getTitle()).append("》 domain=").append(p.getDomain())
                        .append(" askCount=").append(p.getAskCount())
                        .append(" summary=").append(truncate(p.getSummary(), 100)).append("\n");
            }
            sb.append("\n");
        }
        sb.append("【待复盘会话草稿】\n");
        for (SessionBundle b : bundles) {
            ChatSession s = b.session();
            sb.append("### sessionId=").append(s.getId()).append(" 渠道=").append(s.getSourceChannel());
            if (s.getSourceUrl() != null && !s.getSourceUrl().isBlank()) {
                sb.append(" 来源=").append(s.getSourceUrl());
            }
            sb.append("\n");
            if (s.getSelectedText() != null && !s.getSelectedText().isBlank()) {
                sb.append("划选原文：").append(truncate(s.getSelectedText(), 300)).append("\n");
            }
            for (ChatMessageEntity m : b.messages()) {
                sb.append(m.getRole()).append(": ").append(truncate(m.getContent(), 400)).append("\n");
            }
            sb.append("\n");
        }
        if (!openGaps.isEmpty()) {
            sb.append("【待补全的知识缺口】\n");
            for (KnowledgeGapEntity g : openGaps) {
                sb.append("- gapId=").append(g.getId()).append(" 问题：").append(g.getQuestion()).append("\n");
            }
        }
        sb.append("\n严格输出纯 JSON（无 markdown 代码块），结构如下：\n")
                .append("{\"createPages\":[{\"title\":\"\",\"domain\":\"Java后端/数据库/中间件/AI工程/前端/通用\",\"summary\":\"\",\"contentMd\":\"\",\"tags\":[],\"sessionIds\":[]}],")
                .append("\"mergePages\":[{\"pageId\":1,\"title\":\"\",\"domain\":\"\",\"summary\":\"\",\"contentMd\":\"\",\"tags\":[],\"sessionIds\":[],\"conflictNote\":null}],")
                .append("\"ignoreSessionIds\":[],")
                .append("\"dailySummaryMd\":\"Markdown格式今日复盘总结\",")
                .append("\"quizzes\":[{\"question\":\"问题1\",\"options\":[\"A. ...\",\"B. ...\",\"C. ...\",\"D. ...\"],\"answer\":\"A\",\"explanation\":\"解析\"}]}");

        String raw = llmClient.chat(
                "你是严谨的后台知识复盘与自进化 Wiki 编排专家。若某会话与已有 Wiki 主题高度相关，必须放入 mergePages 合并老盲区；仅输出合法 JSON。",
                List.of(LlmMessage.user(sb.toString()))
        );
        guardService.recordTokensUsed(userId, estimateTokens(sb.length() + (raw == null ? 0 : raw.length())));
        return stripJsonFence(raw);
    }

    private FallbackReviewResult buildDeterministicReviewFallback(Long userId, List<SessionBundle> bundles) {
        int created = 0;
        StringBuilder summary = new StringBuilder("## 今日学习复盘（规则兜底模式）\n\n");
        List<Map<String, Object>> quizzes = new ArrayList<>();
        for (SessionBundle b : bundles) {
            ChatSession s = b.session();
            String firstQ = b.messages().stream()
                    .filter(m -> "USER".equalsIgnoreCase(m.getRole()))
                    .map(ChatMessageEntity::getContent)
                    .findFirst().orElse(s.getTitle());
            String firstA = b.messages().stream()
                    .filter(m -> "ASSISTANT".equalsIgnoreCase(m.getRole()))
                    .map(ChatMessageEntity::getContent)
                    .findFirst().orElse("");
            String contentMd = "# " + truncate(firstQ, 60) + "\n\n"
                    + (s.getSelectedText() == null ? "" : "> 划选原文：" + truncate(s.getSelectedText(), 300) + "\n\n")
                    + firstA;
            wikiService.createOrProposePage(
                    userId, truncate(firstQ, 60), "通用", truncate(firstA, 140), contentMd,
                    List.of("review"), List.of(), List.of(s.getId()),
                    "SESSION_REVIEW", "复盘沉淀会话 #" + s.getId(), null);
            created++;
            summary.append("- 沉淀主题：《").append(truncate(firstQ, 40)).append("》\n");
            if (quizzes.size() < 3) {
                quizzes.add(Map.of(
                        "question", "回顾今日问题：" + truncate(firstQ, 80) + "，核心结论是什么？",
                        "options", List.of("A. 结合已沉淀 Wiki 核心要点作答", "B. 跳过复习"),
                        "answer", "A",
                        "explanation", truncate(firstA, 160)
                ));
            }
        }
        return new FallbackReviewResult(created, summary.toString(), toJson(quizzes));
    }

    private String executeWikiLint(EvolutionTaskEntity task) {
        WikiService.LintReport report = wikiService.runRuleBasedLint(task.getUserId());
        return String.format("体检完成：共 %d 篇 Wiki，断链 %d 处，孤页 %d 篇，同名候选 %d 组",
                report.totalPages(), report.brokenLinkCount(), report.orphanPageCount(), report.duplicateTitleCount());
    }

    private void upsertDailyReport(Long userId,
                                   LocalDate date,
                                   int totalSessions,
                                   int newWikiCount,
                                   int mergedWikiCount,
                                   int blindSpotHits,
                                   int gapResolvedCount,
                                   String summaryMd,
                                   String quizJson) {
        transactionTemplate.executeWithoutResult(status -> {
            DailyReviewReportEntity existing = reportMapper.findByUserAndDate(userId, date);
            if (existing == null) {
                DailyReviewReportEntity report = DailyReviewReportEntity.builder()
                        .userId(userId)
                        .reportDate(date)
                        .totalSessions(totalSessions)
                        .newWikiCount(newWikiCount)
                        .mergedWikiCount(mergedWikiCount)
                        .blindSpotHitCount(blindSpotHits)
                        .gapResolvedCount(gapResolvedCount)
                        .summaryMd(summaryMd)
                        .quizJson(quizJson == null || quizJson.isBlank() ? "[]" : quizJson)
                        .build();
                reportMapper.insertReport(report);
            } else {
                existing.setTotalSessions(existing.getTotalSessions() + totalSessions);
                existing.setNewWikiCount(existing.getNewWikiCount() + newWikiCount);
                existing.setMergedWikiCount(existing.getMergedWikiCount() + mergedWikiCount);
                existing.setBlindSpotHitCount(existing.getBlindSpotHitCount() + blindSpotHits);
                existing.setGapResolvedCount(existing.getGapResolvedCount() + gapResolvedCount);
                existing.setSummaryMd(summaryMd);
                existing.setQuizJson(quizJson == null || quizJson.isBlank() ? "[]" : quizJson);
                reportMapper.updateReport(existing);
            }
        });
    }

    public List<EvolutionTaskEntity> listTasks(Long userId, int limit) {
        return taskMapper.listByUser(userId, Math.min(50, Math.max(1, limit)));
    }

    public EvolutionTaskEntity requireTask(Long userId, String taskId) {
        EvolutionTaskEntity task = taskMapper.findById(taskId);
        if (task == null || !task.getUserId().equals(userId)) {
            throw new BizException(404, "进化任务不存在");
        }
        return task;
    }

    public DailyReviewReportEntity getDailyReport(Long userId, LocalDate date) {
        return reportMapper.findByUserAndDate(userId, date == null ? LocalDate.now() : date);
    }

    public List<DailyReviewReportEntity> listRecentReports(Long userId, int limit) {
        return reportMapper.listRecentByUser(userId, Math.min(30, Math.max(1, limit)));
    }

    public Map<String, Object> getBudgetStatus(Long userId) {
        int limit = guardService.getDailyTokenBudget();
        int used = guardService.getUsedTokensToday(userId);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("dailyBudget", limit);
        map.put("usedToday", used);
        map.put("remaining", Math.max(0, limit - used));
        map.put("autoApply", wikiService.isAutoApply());
        return map;
    }

    private record SessionBundle(ChatSession session, List<ChatMessageEntity> messages) {}

    private record FallbackReviewResult(int createdCount, String summaryMd, String quizJson) {}

    private static List<Long> parseLongArray(JsonNode node) {
        List<Long> res = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode n : node) {
                if (n.canConvertToLong()) res.add(n.asLong());
            }
        }
        return res;
    }

    private static List<String> parseStringArray(JsonNode node) {
        List<String> res = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode n : node) {
                String v = n.asText("").trim();
                if (!v.isEmpty()) res.add(v);
            }
        }
        return res;
    }

    private static String stripJsonFence(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.startsWith("```")) {
            int firstNl = t.indexOf('\n');
            if (firstNl > 0) t = t.substring(firstNl + 1);
            if (t.endsWith("```")) t = t.substring(0, t.length() - 3);
        }
        return t.trim();
    }

    private static int estimateTokens(int charCount) {
        return Math.max(100, charCount / 2);
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }
}

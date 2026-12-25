package cn.ray.agent.service.wiki;

import cn.ray.agent.client.EmbeddingClient;
import cn.ray.agent.common.BizException;
import cn.ray.agent.entity.KnowledgeGapEntity;
import cn.ray.agent.entity.WikiPageEntity;
import cn.ray.agent.entity.WikiRevisionEntity;
import cn.ray.agent.mapper.DocumentChunkMapper;
import cn.ray.agent.mapper.KnowledgeGapMapper;
import cn.ray.agent.mapper.WikiPageMapper;
import cn.ray.agent.mapper.WikiRevisionMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 统一自进化 Wiki 与盲区记忆核心服务：
 * 1. 将“结构化主题 Wiki”与“顽固盲区卡片（ask_count）”合二为一，消除双知识库分裂；
 * 2. 支持用户选定的默认策略：wiki.auto-apply=true 自动 CAS 生效，同时在 wiki_revision 留存完整前后快照，支持一键回滚；
 * 3. 提供双路检索（pgvector 语义 + 关键词降级）、知识缺口静默记录与用户纠偏反哺、0-Token 断链/孤页体检。
 */
@Slf4j
@Service
public class WikiService {

    private static final Pattern WIKILINK_PATTERN = Pattern.compile("\\[\\[([^\\]\\n]{1,80})]]");
    private static final Pattern TOKEN_SPLIT = Pattern.compile("[\\s,，。；;：:！？!?()（）【】\\[\\]/\\\\<>\"'`]+");
    private static final int MAX_CAS_RETRIES = 3;

    private final WikiPageMapper wikiPageMapper;
    private final WikiRevisionMapper wikiRevisionMapper;
    private final KnowledgeGapMapper knowledgeGapMapper;
    private final EmbeddingClient embeddingClient;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${wiki.auto-apply:true}")
    private boolean autoApply = true;

    @Autowired
    public WikiService(WikiPageMapper wikiPageMapper,
                       WikiRevisionMapper wikiRevisionMapper,
                       KnowledgeGapMapper knowledgeGapMapper,
                       EmbeddingClient embeddingClient,
                       TransactionTemplate transactionTemplate) {
        this.wikiPageMapper = wikiPageMapper;
        this.wikiRevisionMapper = wikiRevisionMapper;
        this.knowledgeGapMapper = knowledgeGapMapper;
        this.embeddingClient = embeddingClient;
        this.transactionTemplate = transactionTemplate;
    }

    public record WikiHit(Long id, String slug, String title, String domain, String summary, Integer askCount, Double score) {}

    public record UpsertOutcome(WikiPageEntity page, WikiRevisionEntity revision, boolean applied) {}

    public record LintFinding(String type, Long pageId, String pageTitle, String detail) {}

    public record LintReport(int totalPages, int brokenLinkCount, int orphanPageCount, int duplicateTitleCount, List<LintFinding> findings) {}

    public boolean isAutoApply() {
        return autoApply;
    }

    public List<WikiPageEntity> listPages(Long userId, String domain, String keyword, String sortBy, int limit) {
        int safeLimit = Math.min(200, Math.max(1, limit));
        return wikiPageMapper.listByUser(userId, domain, keyword, sortBy, safeLimit);
    }

    public WikiPageEntity requirePage(Long userId, Long pageId) {
        WikiPageEntity page = wikiPageMapper.findByIdAndUser(pageId, userId);
        if (page == null) {
            throw new BizException(404, "Wiki 主题页不存在");
        }
        return page;
    }

    public WikiPageEntity patchPage(Long userId, Long pageId, String title, String domain, String contentMd, String masteryStatus) {
        requirePage(userId, pageId);
        String normalizedMastery = null;
        if (masteryStatus != null && !masteryStatus.isBlank()) {
            normalizedMastery = "MASTERED".equalsIgnoreCase(masteryStatus) ? "MASTERED" : "LEARNING";
        }
        wikiPageMapper.patchUserMetadata(pageId, userId,
                title == null ? null : title.trim(),
                domain == null ? null : domain.trim(),
                contentMd,
                normalizedMastery);
        return requirePage(userId, pageId);
    }

    public void deletePage(Long userId, Long pageId) {
        requirePage(userId, pageId);
        wikiPageMapper.softDelete(pageId, userId);
    }

    public List<WikiRevisionEntity> listRevisions(Long userId, Long pageId, String status, int limit) {
        return wikiRevisionMapper.listByUser(userId, pageId, status, Math.min(100, Math.max(1, limit)));
    }

    public List<KnowledgeGapEntity> listGaps(Long userId, String status, int limit) {
        return knowledgeGapMapper.listByUser(userId, status, Math.min(100, Math.max(1, limit)));
    }

    /**
     * 检索与当前问题最相关的 Top-K 自进化 Wiki 主题页（向量检索优先，H2/异常时平滑降级到关键词检索）。
     */
    public List<WikiHit> searchRelevantPages(Long userId, String query, int topK) {
        if (userId == null || query == null || query.isBlank() || topK <= 0) {
            return List.of();
        }
        int fetchLimit = Math.max(topK * 3, 6);
        Map<Long, WikiPageEntity> candidateById = new LinkedHashMap<>();
        Map<Long, Double> scoreById = new HashMap<>();

        // 1. 向量检索路（pgvector 可用时生效，H2 测试库自动降级不报错）
        try {
            float[] queryVec = embeddingClient.embed(query);
            if (queryVec != null && queryVec.length > 0) {
                List<WikiPageEntity> vectorHits = wikiPageMapper.searchByVector(
                        userId, DocumentChunkMapper.toVectorLiteral(queryVec), fetchLimit);
                for (WikiPageEntity p : vectorHits) {
                    double sim = p.getSimilarity() == null ? 0.0 : p.getSimilarity();
                    if (sim >= 0.42) {
                        candidateById.put(p.getId(), p);
                        scoreById.merge(p.getId(), sim * 0.75, Double::sum);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("[Wiki] 向量检索路降级为关键词检索: {}", e.getMessage());
        }

        // 2. 关键词检索路（PG & H2 通用）
        List<String> tokens = extractSearchTokens(query);
        if (!tokens.isEmpty()) {
            List<WikiPageEntity> kwHits = wikiPageMapper.searchByKeywords(userId, tokens, fetchLimit);
            String lowerQ = query.toLowerCase(Locale.ROOT);
            for (WikiPageEntity p : kwHits) {
                candidateById.putIfAbsent(p.getId(), p);
                double kwScore = computeKeywordScore(p, tokens, lowerQ);
                scoreById.merge(p.getId(), kwScore, Double::sum);
            }
        }

        if (candidateById.isEmpty()) {
            return List.of();
        }

        // 3. 综合相关性与顽固盲区频次（轻度加权）排序
        return candidateById.values().stream()
                .map(p -> {
                    double base = scoreById.getOrDefault(p.getId(), 0.0);
                    int ask = p.getAskCount() == null ? 1 : p.getAskCount();
                    double boost = Math.min(0.12, Math.log1p(ask) * 0.04);
                    return new WikiHit(p.getId(), p.getSlug(), p.getTitle(), p.getDomain(),
                            p.getSummary(), ask, base + boost);
                })
                .filter(h -> h.score() >= 0.25)
                .sorted(Comparator.comparingDouble(WikiHit::score).reversed())
                .limit(topK)
                .toList();
    }

    /**
     * 创建新 Wiki 主题页（或当 autoApply=false 时仅生成 PENDING 修订草案）。
     */
    public UpsertOutcome createOrProposePage(Long userId,
                                             String title,
                                             String domain,
                                             String summary,
                                             String contentMd,
                                             List<String> tags,
                                             List<Long> sourceDocIds,
                                             List<Long> sourceSessionIds,
                                             String triggerType,
                                             String diffSummary,
                                             String conflictNote) {
        String cleanTitle = sanitizeTitle(title);
        String cleanDomain = (domain == null || domain.isBlank()) ? "通用" : domain.trim();
        String cleanSummary = (summary == null || summary.isBlank()) ? excerpt(contentMd, 160) : summary.trim();
        String cleanContent = contentMd == null ? "" : contentMd.trim();
        String slug = buildUniqueSlug(userId, cleanTitle);

        // 若同 slug 已有活跃页，自动转为合并更新避免唯一约束冲突
        WikiPageEntity existing = wikiPageMapper.findByUserAndSlug(userId, slug);
        if (existing != null) {
            return mergeOrProposePage(userId, existing.getId(), cleanTitle, cleanDomain, cleanSummary,
                    cleanContent, tags, sourceDocIds, sourceSessionIds, triggerType, diffSummary, conflictNote, 1);
        }

        String linksJson = toJson(extractWikiLinks(cleanContent));
        String tagsJson = toJson(tags == null ? List.of() : tags);
        String docsJson = toJson(sourceDocIds == null ? List.of() : sourceDocIds);
        String sessionsJson = toJson(sourceSessionIds == null ? List.of() : sourceSessionIds);
        String embeddingText = tryEmbedSummary(cleanTitle + "\n" + cleanSummary);
        String sourceRefJson = toJson(Map.of(
                "docIds", sourceDocIds == null ? List.of() : sourceDocIds,
                "sessionIds", sourceSessionIds == null ? List.of() : sourceSessionIds
        ));

        return transactionTemplate.execute(status -> {
            WikiPageEntity savedPage = null;
            String revStatus = autoApply ? "APPLIED" : "PENDING";
            if (autoApply) {
                WikiPageEntity page = WikiPageEntity.builder()
                        .userId(userId)
                        .slug(slug)
                        .title(cleanTitle)
                        .domain(cleanDomain)
                        .summary(cleanSummary)
                        .contentMd(cleanContent)
                        .summaryEmbeddingText(embeddingText)
                        .linksJson(linksJson)
                        .tagsJson(tagsJson)
                        .version(1)
                        .askCount(1)
                        .masteryStatus("LEARNING")
                        .sourceDocIds(docsJson)
                        .sourceSessionIds(sessionsJson)
                        .lastAskedAt(LocalDateTime.now())
                        .lastReviewedAt(LocalDateTime.now())
                        .build();
                wikiPageMapper.insertPage(page);
                savedPage = wikiPageMapper.findByIdAndUser(page.getId(), userId);
            }

            WikiRevisionEntity revision = WikiRevisionEntity.builder()
                    .userId(userId)
                    .pageId(savedPage == null ? null : savedPage.getId())
                    .baseVersion(0)
                    .targetVersion(1)
                    .triggerType(triggerType)
                    .action("CREATE")
                    .proposedTitle(cleanTitle)
                    .proposedSummary(cleanSummary)
                    .proposedContent(cleanContent)
                    .diffSummary(diffSummary == null || diffSummary.isBlank() ? "新建 Wiki 主题页：" + cleanTitle : diffSummary)
                    .conflictNote(conflictNote)
                    .sourceRefJson(sourceRefJson)
                    .status(revStatus)
                    .build();
            wikiRevisionMapper.insertRevision(revision);
            return new UpsertOutcome(savedPage, revision, autoApply);
        });
    }

    /**
     * 合并更新已有 Wiki 主题页（带 CAS 乐观锁重试 + 完整前后快照留痕，确保随时可一键回滚）。
     */
    public UpsertOutcome mergeOrProposePage(Long userId,
                                            Long pageId,
                                            String newTitle,
                                            String newDomain,
                                            String newSummary,
                                            String mergedContentMd,
                                            List<String> addTags,
                                            List<Long> addDocIds,
                                            List<Long> addSessionIds,
                                            String triggerType,
                                            String diffSummary,
                                            String conflictNote,
                                            int askIncrement) {
        String embeddingText = tryEmbedSummary((newTitle == null ? "" : newTitle) + "\n" + (newSummary == null ? "" : newSummary));
        String sourceRefJson = toJson(Map.of(
                "docIds", addDocIds == null ? List.of() : addDocIds,
                "sessionIds", addSessionIds == null ? List.of() : addSessionIds
        ));

        for (int attempt = 1; attempt <= MAX_CAS_RETRIES; attempt++) {
            UpsertOutcome outcome = transactionTemplate.execute(status -> {
                WikiPageEntity current = requirePage(userId, pageId);
                String finalTitle = (newTitle == null || newTitle.isBlank()) ? current.getTitle() : sanitizeTitle(newTitle);
                String finalDomain = (newDomain == null || newDomain.isBlank()) ? current.getDomain() : newDomain.trim();
                String finalContent = (mergedContentMd == null || mergedContentMd.isBlank()) ? current.getContentMd() : mergedContentMd.trim();
                String finalSummary = (newSummary == null || newSummary.isBlank()) ? excerpt(finalContent, 160) : newSummary.trim();

                String mergedLinks = toJson(extractWikiLinks(finalContent));
                String mergedTags = toJson(mergeStringList(parseStringList(current.getTagsJson()), addTags));
                String mergedDocs = toJson(mergeLongList(parseLongList(current.getSourceDocIds()), addDocIds));
                String mergedSessions = toJson(mergeLongList(parseLongList(current.getSourceSessionIds()), addSessionIds));

                int expectedVersion = current.getVersion() == null ? 1 : current.getVersion();
                int targetVersion = expectedVersion + 1;

                if (autoApply) {
                    int updated = wikiPageMapper.updatePageWithCas(
                            pageId, userId, expectedVersion,
                            finalTitle, finalDomain, finalSummary, finalContent,
                            embeddingText, mergedLinks, mergedTags, mergedDocs, mergedSessions,
                            Math.max(0, askIncrement));
                    if (updated == 0) {
                        return null; // CAS 版本冲突，触发外层重试
                    }
                }

                WikiRevisionEntity revision = WikiRevisionEntity.builder()
                        .userId(userId)
                        .pageId(pageId)
                        .baseVersion(expectedVersion)
                        .targetVersion(targetVersion)
                        .triggerType(triggerType)
                        .action("MERGE")
                        .proposedTitle(finalTitle)
                        .proposedSummary(finalSummary)
                        .proposedContent(finalContent)
                        .previousTitle(current.getTitle())
                        .previousSummary(current.getSummary())
                        .previousContent(current.getContentMd())
                        .diffSummary(diffSummary == null || diffSummary.isBlank() ? "合订更新主题页：" + finalTitle : diffSummary)
                        .conflictNote(conflictNote)
                        .sourceRefJson(sourceRefJson)
                        .status(autoApply ? "APPLIED" : "PENDING")
                        .build();
                wikiRevisionMapper.insertRevision(revision);
                WikiPageEntity latest = wikiPageMapper.findByIdAndUser(pageId, userId);
                return new UpsertOutcome(latest, revision, autoApply);
            });
            if (outcome != null) {
                return outcome;
            }
            log.warn("[Wiki] CAS 乐观锁冲突，重试第 {}/{} 次 pageId={}", attempt, MAX_CAS_RETRIES, pageId);
        }
        throw new BizException(409, "Wiki 并发修改冲突，请稍后重试");
    }

    /**
     * 手动确认合入一条 PENDING 状态的修订草案。
     */
    public WikiPageEntity applyRevision(Long userId, Long revisionId) {
        WikiRevisionEntity rev = wikiRevisionMapper.findByIdAndUser(revisionId, userId);
        if (rev == null) {
            throw new BizException(404, "修订记录不存在");
        }
        if (!"PENDING".equalsIgnoreCase(rev.getStatus())) {
            throw new BizException(400, "该修订当前状态为 " + rev.getStatus() + "，不可重复合入");
        }
        String embeddingText = tryEmbedSummary(rev.getProposedTitle() + "\n" + rev.getProposedSummary());
        String linksJson = toJson(extractWikiLinks(rev.getProposedContent()));

        return transactionTemplate.execute(status -> {
            if ("CREATE".equalsIgnoreCase(rev.getAction()) && rev.getPageId() == null) {
                WikiPageEntity page = WikiPageEntity.builder()
                        .userId(userId)
                        .slug(buildUniqueSlug(userId, rev.getProposedTitle()))
                        .title(rev.getProposedTitle())
                        .domain("通用")
                        .summary(rev.getProposedSummary())
                        .contentMd(rev.getProposedContent())
                        .summaryEmbeddingText(embeddingText)
                        .linksJson(linksJson)
                        .version(1)
                        .askCount(1)
                        .masteryStatus("LEARNING")
                        .lastAskedAt(LocalDateTime.now())
                        .lastReviewedAt(LocalDateTime.now())
                        .build();
                wikiPageMapper.insertPage(page);
                wikiRevisionMapper.updateStatus(revisionId, userId, "APPLIED", page.getId(), 1);
                return wikiPageMapper.findByIdAndUser(page.getId(), userId);
            }

            WikiPageEntity current = requirePage(userId, rev.getPageId());
            int expectedVersion = current.getVersion() == null ? 1 : current.getVersion();
            int updated = wikiPageMapper.updatePageWithCas(
                    current.getId(), userId, expectedVersion,
                    rev.getProposedTitle(), current.getDomain(), rev.getProposedSummary(), rev.getProposedContent(),
                    embeddingText, linksJson, null, null, null, 0);
            if (updated == 0) {
                throw new BizException(409, "Wiki 已被其他操作更新，请刷新后重试");
            }
            wikiRevisionMapper.updateStatus(revisionId, userId, "APPLIED", current.getId(), expectedVersion + 1);
            return wikiPageMapper.findByIdAndUser(current.getId(), userId);
        });
    }

    /**
     * 一键回滚：将已生效的 AI 修订（CREATE 或 MERGE）安全恢复到修改前快照。
     */
    public WikiPageEntity rollbackRevision(Long userId, Long revisionId) {
        WikiRevisionEntity rev = wikiRevisionMapper.findByIdAndUser(revisionId, userId);
        if (rev == null) {
            throw new BizException(404, "修订记录不存在");
        }
        if (!"APPLIED".equalsIgnoreCase(rev.getStatus())) {
            throw new BizException(400, "仅已生效（APPLIED）的修订支持回滚");
        }

        return transactionTemplate.execute(status -> {
            if ("CREATE".equalsIgnoreCase(rev.getAction())) {
                if (rev.getPageId() != null) {
                    wikiPageMapper.softDelete(rev.getPageId(), userId);
                }
                wikiRevisionMapper.updateStatus(revisionId, userId, "ROLLED_BACK", rev.getPageId(), rev.getTargetVersion());
                return null;
            }

            WikiPageEntity current = requirePage(userId, rev.getPageId());
            String prevTitle = rev.getPreviousTitle() != null ? rev.getPreviousTitle() : current.getTitle();
            String prevSummary = rev.getPreviousSummary() != null ? rev.getPreviousSummary() : "";
            String prevContent = rev.getPreviousContent() != null ? rev.getPreviousContent() : "";
            String embeddingText = tryEmbedSummary(prevTitle + "\n" + prevSummary);
            String linksJson = toJson(extractWikiLinks(prevContent));

            int expectedVersion = current.getVersion() == null ? 1 : current.getVersion();
            int updated = wikiPageMapper.updatePageWithCas(
                    current.getId(), userId, expectedVersion,
                    prevTitle, current.getDomain(), prevSummary, prevContent,
                    embeddingText, linksJson, null, null, null, 0);
            if (updated == 0) {
                throw new BizException(409, "回滚时发生并发修改冲突，请重试");
            }
            wikiRevisionMapper.updateStatus(revisionId, userId, "ROLLED_BACK", current.getId(), expectedVersion + 1);
            return wikiPageMapper.findByIdAndUser(current.getId(), userId);
        });
    }

    /**
     * 静默记录知识缺口（RAG 零命中、模型拒答或用户纠偏），绝不阻断在线对话流。
     */
    public KnowledgeGapEntity recordGapQuietly(Long userId, Long sessionId, String question, String selectedText, String triggerReason) {
        if (userId == null || question == null || question.isBlank()) {
            return null;
        }
        try {
            KnowledgeGapEntity gap = KnowledgeGapEntity.builder()
                    .userId(userId)
                    .sessionId(sessionId)
                    .question(question.trim())
                    .selectedText(selectedText == null || selectedText.isBlank() ? null : excerpt(selectedText.trim(), 1000))
                    .triggerReason(triggerReason == null ? "ZERO_HIT" : triggerReason)
                    .status("OPEN")
                    .build();
            knowledgeGapMapper.insertGap(gap);
            return gap;
        } catch (Exception e) {
            log.warn("[Wiki] 静默记录知识缺口失败（忽略不影响主链路）: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 用户补充一句解答或纠偏，直接反哺生成 Wiki FAQ/勘误修订并关闭该缺口。
     */
    public UpsertOutcome resolveGapWithFeedback(Long userId, Long gapId, String userFeedback, Long targetPageId, String newPageTitle) {
        KnowledgeGapEntity gap = knowledgeGapMapper.findByIdAndUser(gapId, userId);
        if (gap == null) {
            throw new BizException(404, "知识缺口不存在");
        }
        if (userFeedback == null || userFeedback.isBlank()) {
            throw new BizException(400, "补充内容不能为空");
        }

        String appendix = "\n\n### 盲区补全与纠偏\n- **问题**：" + gap.getQuestion() + "\n- **结论**：" + userFeedback.trim();
        UpsertOutcome outcome;
        if (targetPageId != null) {
            WikiPageEntity target = requirePage(userId, targetPageId);
            outcome = mergeOrProposePage(
                    userId, target.getId(), target.getTitle(), target.getDomain(),
                    target.getSummary(), target.getContentMd() + appendix,
                    List.of("gap-fix"), List.of(), gap.getSessionId() == null ? List.of() : List.of(gap.getSessionId()),
                    "GAP_FEEDBACK", "基于知识缺口 #" + gapId + " 补充勘误", null, 1);
        } else {
            String title = (newPageTitle != null && !newPageTitle.isBlank())
                    ? newPageTitle.trim()
                    : sanitizeTitle(gap.getQuestion());
            String content = "# " + title + "\n\n" + userFeedback.trim() + appendix;
            outcome = createOrProposePage(
                    userId, title, "通用", excerpt(userFeedback.trim(), 140), content,
                    List.of("gap-fix"), List.of(), gap.getSessionId() == null ? List.of() : List.of(gap.getSessionId()),
                    "GAP_FEEDBACK", "基于知识缺口 #" + gapId + " 新建 Wiki 主题页", null);
        }
        knowledgeGapMapper.markResolved(gapId, userId, userFeedback.trim(), outcome.revision().getId());
        return outcome;
    }

    /**
     * 0-Token 规则层 Wiki 健康体检：扫描断链 [[链接]]、孤立页面、重复标题候选。
     */
    public LintReport runRuleBasedLint(Long userId) {
        List<WikiPageEntity> pages = wikiPageMapper.listByUser(userId, null, null, "updated_at", 500);
        Set<String> existingTitlesLower = new HashSet<>();
        Set<String> existingSlugs = new HashSet<>();
        Map<String, List<WikiPageEntity>> byNormalizedTitle = new HashMap<>();
        Map<String, Integer> incomingLinkCounts = new HashMap<>();

        for (WikiPageEntity p : pages) {
            String lowerTitle = p.getTitle().trim().toLowerCase(Locale.ROOT);
            existingTitlesLower.add(lowerTitle);
            existingSlugs.add(p.getSlug());
            byNormalizedTitle.computeIfAbsent(lowerTitle, k -> new ArrayList<>()).add(p);
        }

        List<LintFinding> findings = new ArrayList<>();
        int brokenLinks = 0;
        for (WikiPageEntity p : pages) {
            List<String> links = extractWikiLinks(p.getContentMd());
            for (String link : links) {
                String key = link.trim().toLowerCase(Locale.ROOT);
                if (existingTitlesLower.contains(key) || existingSlugs.contains(key)) {
                    incomingLinkCounts.merge(key, 1, Integer::sum);
                } else {
                    brokenLinks++;
                    findings.add(new LintFinding("BROKEN_LINK", p.getId(), p.getTitle(),
                            "存在失效内部链接 [[" + link + "]]，对应主题页尚未创建"));
                }
            }
        }

        int orphanPages = 0;
        if (pages.size() > 1) {
            for (WikiPageEntity p : pages) {
                String lowerTitle = p.getTitle().trim().toLowerCase(Locale.ROOT);
                List<String> outLinks = extractWikiLinks(p.getContentMd());
                int incoming = incomingLinkCounts.getOrDefault(lowerTitle, 0)
                        + incomingLinkCounts.getOrDefault(p.getSlug(), 0);
                if (incoming == 0 && outLinks.isEmpty()) {
                    orphanPages++;
                    findings.add(new LintFinding("ORPHAN_PAGE", p.getId(), p.getTitle(),
                            "孤立主题页（无入链且无出链），建议补充 [[相关主题]] 交叉引用"));
                }
            }
        }

        int duplicateTitles = 0;
        for (var entry : byNormalizedTitle.entrySet()) {
            if (entry.getValue().size() > 1) {
                duplicateTitles++;
                WikiPageEntity first = entry.getValue().get(0);
                findings.add(new LintFinding("DUPLICATE_TITLE", first.getId(), first.getTitle(),
                        "存在 " + entry.getValue().size() + " 篇同名主题页，建议合并消重"));
            }
        }

        return new LintReport(pages.size(), brokenLinks, orphanPages, duplicateTitles, findings);
    }

    public static List<String> extractWikiLinks(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return List.of();
        }
        Set<String> links = new LinkedHashSet<>();
        Matcher matcher = WIKILINK_PATTERN.matcher(markdown);
        while (matcher.find()) {
            String target = matcher.group(1).trim();
            if (!target.isEmpty()) {
                links.add(target);
            }
        }
        return new ArrayList<>(links);
    }

    public static String buildUniqueSlug(Long userId, String title) {
        String ascii = title.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9\\u4e00-\\u9fa5]+", "-")
                .replaceAll("-+", "-")
                .replaceAll("^-|-$", "");
        if (ascii.length() > 64) {
            ascii = ascii.substring(0, 64);
        }
        if (ascii.isBlank()) {
            return "wiki-" + shortHash(userId + ":" + title);
        }
        return ascii;
    }

    private String tryEmbedSummary(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            float[] vec = embeddingClient.embed(text);
            return vec == null ? null : DocumentChunkMapper.toVectorLiteral(vec);
        } catch (Exception e) {
            log.debug("[Wiki] 摘要向量化跳过（不影响主链路）: {}", e.getMessage());
            return null;
        }
    }

    private static List<String> extractSearchTokens(String query) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String part : TOKEN_SPLIT.split(query.trim())) {
            String clean = part.trim();
            if (clean.length() >= 2) {
                tokens.add(clean);
                // 对较长中文短语按 2~4 字切词辅助命中
                if (clean.length() >= 6 && clean.codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF)) {
                    tokens.add(clean.substring(0, 4));
                    tokens.add(clean.substring(clean.length() - 4));
                }
            }
            if (tokens.size() >= 8) {
                break;
            }
        }
        if (tokens.isEmpty() && !query.isBlank()) {
            tokens.add(query.trim());
        }
        return new ArrayList<>(tokens);
    }

    private static double computeKeywordScore(WikiPageEntity p, List<String> tokens, String lowerQuery) {
        String title = p.getTitle() == null ? "" : p.getTitle().toLowerCase(Locale.ROOT);
        String summary = p.getSummary() == null ? "" : p.getSummary().toLowerCase(Locale.ROOT);
        String content = p.getContentMd() == null ? "" : p.getContentMd().toLowerCase(Locale.ROOT);
        if (!title.isEmpty() && (lowerQuery.contains(title) || title.contains(lowerQuery))) {
            return 0.85;
        }
        int matched = 0;
        double score = 0.0;
        for (String tok : tokens) {
            String lt = tok.toLowerCase(Locale.ROOT);
            if (title.contains(lt)) {
                score += 0.40;
                matched++;
            } else if (summary.contains(lt)) {
                score += 0.25;
                matched++;
            } else if (content.contains(lt)) {
                score += 0.15;
                matched++;
            }
        }
        return matched == 0 ? 0.0 : Math.min(0.85, score);
    }

    private List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<Long> parseLongList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<String> mergeStringList(List<String> base, List<String> added) {
        Set<String> set = new LinkedHashSet<>(base);
        if (added != null) {
            for (String s : added) {
                if (s != null && !s.isBlank()) set.add(s.trim());
            }
        }
        return new ArrayList<>(set);
    }

    private static List<Long> mergeLongList(List<Long> base, List<Long> added) {
        Set<Long> set = new LinkedHashSet<>(base);
        if (added != null) {
            for (Long id : added) {
                if (id != null) set.add(id);
            }
        }
        return new ArrayList<>(set);
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static String sanitizeTitle(String title) {
        if (title == null || title.isBlank()) return "未命名主题";
        String clean = title.trim().replaceAll("\\s+", " ");
        return clean.length() <= 120 ? clean : clean.substring(0, 120);
    }

    private static String excerpt(String text, int maxLen) {
        if (text == null) return "";
        String flat = text.replaceAll("[#*`>\\-]+", " ").replaceAll("\\s+", " ").trim();
        return flat.length() <= maxLen ? flat : flat.substring(0, maxLen) + "...";
    }

    private static String shortHash(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 10);
        } catch (Exception e) {
            return String.valueOf(Math.abs(input.hashCode()));
        }
    }
}

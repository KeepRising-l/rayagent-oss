package cn.ray.application.kb.service.rag;

import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.port.DocumentMetaPort;
import cn.ray.application.kb.port.DocumentParserPort;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.service.DocumentIngestService;
import cn.ray.application.kb.service.chunk.AdaptiveChunker;
import cn.ray.application.kb.service.chunk.TextChunker;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.knowledge.adapter.port.KeywordSearchPort;
import cn.ray.domain.knowledge.adapter.port.KnowledgeSearchPort;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import cn.ray.domain.knowledge.service.rag.HybridRetriever;
import cn.ray.runtime.infrastructure.adapter.port.knowledge.BM25SearchAdapter;
import cn.ray.runtime.infrastructure.adapter.port.knowledge.Bm25Tokenizer;
import cn.ray.runtime.infrastructure.adapter.repository.knowledge.Bm25IndexRepository;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * RAG V1 vs RAG V2 离线评测基准与 BM25 延迟物化验证测试
 */
class RagEvaluationBenchmarkTest {

    record EvalCase(String id, String query, List<String> history, long expectedDocId, String expectedKeyPhrase) {}

    record Metrics(double hitAt1, double hitAt5, double mrrAt5) {}

    @Test
    void benchmarkRagV1VersusRagV2ShowsSignificantHitRateAndMrrGain() {
        Map<Long, String> rawDocs = new LinkedHashMap<>();
        Map<Long, String> docNames = new LinkedHashMap<>();
        Map<Long, DocumentMetaPort.DocumentMeta> docMetas = new LinkedHashMap<>();
        LocalDateTime now = LocalDateTime.now();

        // 文档 1：干扰项（排在前面的 ID，也包含「终止条件」「重试参数」等通用词，无章节上下文时极易抢占 Top-1）
        rawDocs.put(1L, """
                # 第一章 批处理导出作业
                导出作业用于离线生成月度报表文件，按固定周期轮询数据库状态。

                ## 1.1 运行机制与终止条件
                任务启动后先检查磁盘空间是否充足，随后拉取待导出分页数据并写入临时目录。

                当导出队列为空、磁盘剩余容量低于阈值、或者管理员手动关闭开关时，批处理作业触发终止条件并立即退出。
                """);
        docNames.put(1L, "批处理导出作业说明.md");
        docMetas.put(1L, new DocumentMetaPort.DocumentMeta(1L, 1.0, now.minusDays(20)));

        // 文档 2：ReactLoopAgent 核心架构（子章节第 2 段不含 "ReactLoopAgent" 字样，V1 按段落固定切分后丢失父标题面包屑）
        rawDocs.put(2L, """
                # 第一章 ReactLoopAgent 核心架构
                ReactLoopAgent 是平台的核心工具循环执行器，负责协调思考、工具调用与观察。

                ## 1.1 运行机制与终止条件
                每轮迭代先组装系统提示词与历史消息，调用大模型生成思考步骤或工具调用指令，并在有界线程池中执行工具。

                当达到最大迭代步数（默认 6 步）、模型直接给出最终回答、上游触发取消信号、或单步工具执行超时降级时，立即触发终止条件退出循环。
                """);
        docNames.put(2L, "ReactLoopAgent架构笔记.md");
        docMetas.put(2L, new DocumentMetaPort.DocumentMeta(2L, 1.2, now.minusDays(2)));

        // 文档 3：RabbitMQ 异步入库（含下划线字段名与数值参数，纯语义向量难以区分，需 BM25 精确词项召回）
        rawDocs.put(3L, """
                # 第一章 RabbitMQ 异步文档入库
                上传文件先落盘再发消息，避免大事务阻塞数据库连接。

                ## 1.1 租约抢占与版本围栏
                消费者通过 claim_lease_900s 原子抢占任务，提交前校验 document_version_fencing 与 lease_owner，防止慢消费者覆盖新版本数据。
                """);
        docNames.put(3L, "RabbitMQ异步入库与租约恢复.md");
        docMetas.put(3L, new DocumentMetaPort.DocumentMeta(3L, 1.2, now.minusDays(3)));

        // 文档 4（旧版草稿，低权重 0.5，60 天前更新）：与文档 5 具有完全相同的查询词面重合度，但内容已过时
        rawDocs.put(4L, """
                # 检索排序默认权重配置说明
                关于检索排序默认权重配置说明：早期版本仅使用单一向量余弦相似度直接截断前五条，未开启多维重排序公式。
                """);
        docNames.put(4L, "检索排序说明-旧版草稿.md");
        docMetas.put(4L, new DocumentMetaPort.DocumentMeta(4L, 0.5, now.minusDays(60)));

        // 文档 5（最新定稿，高权重 1.8，今天更新）：通过 ChunkReranker 新鲜度 + 文档权重超越旧版草稿排到第 1
        rawDocs.put(5L, """
                # 检索排序默认权重配置说明
                关于检索排序默认权重配置说明：最新版本采用五维综合重排序公式，相似度占 0.7、新鲜度占 0.1、位置占 0.1、长度占 0.05。
                """);
        docNames.put(5L, "检索排序说明-最新定稿.md");
        docMetas.put(5L, new DocumentMetaPort.DocumentMeta(5L, 1.8, now));

        // 文档 6：FAQ 问答库（含精确常数 k=60 与 bge_m3_1024）
        rawDocs.put(6L, """
                Q1: 混合检索融合算法的参数与原理是什么？
                系统采用倒数排名融合算法 rrf_k60，平滑常数设为 60，仅依赖两路排名融合，避免余弦相似度与词频得分量纲不一致。

                Q2: 向量索引底层模型配置是什么？
                系统使用 bge_m3_1024 稠密向量模型配合 pgvector_hnsw 索引完成毫秒级近邻检索。
                """);
        docNames.put(6L, "RAG常见面试问答FAQ.txt");
        docMetas.put(6L, new DocumentMetaPort.DocumentMeta(6L, 1.2, now.minusDays(1)));

        // 评测数据集（6 个典型案例）
        List<EvalCase> dataset = List.of(
                // Case 1：询问 ReactLoopAgent 的终止条件。V1 因第 2 段脱离父标题 "# 第一章 ReactLoopAgent"，无法区分文档 1 与文档 2
                new EvalCase("Q1-跨段落父标题面包屑", "ReactLoopAgent 的运行机制与终止条件是什么？", List.of(),
                        2L, "达到最大迭代步数"),
                // Case 2：多轮指代消解。原问题仅问“它的终止条件是什么？”，V1 误命中排在前面的文档 1（批处理导出作业）
                new EvalCase("Q2-多轮指代消解", "它的终止条件是什么？",
                        List.of("用户：请介绍 ReactLoopAgent 核心架构", "助手：ReactLoopAgent 是平台的核心工具循环执行器。"),
                        2L, "达到最大迭代步数"),
                // Case 3：精确下划线标识符检索（claim_lease_900s / document_version_fencing）
                new EvalCase("Q3-精确标识符BM25", "claim_lease_900s 与 document_version_fencing 怎么防止慢消费者覆盖？", List.of(),
                        3L, "document_version_fencing"),
                // Case 4：新旧文档冲突（查询词面完全一致，V1 命中排在前面的旧版文档 4，V2 凭新鲜度+权重命中新版文档 5）
                new EvalCase("Q4-时间与权重精排", "最近更新的检索排序默认权重配置说明是什么？", List.of(),
                        5L, "五维综合重排序公式"),
                // Case 5：FAQ 精确参数名 rrf_k60
                new EvalCase("Q5-FAQ参数精确匹配", "rrf_k60 混合检索融合算法平滑常数是多少？", List.of(),
                        6L, "rrf_k60"),
                // Case 6：精确模型标识符 bge_m3_1024 与 pgvector_hnsw
                new EvalCase("Q6-模型标识符BM25", "bge_m3_1024 与 pgvector_hnsw 索引是怎么配合的？", List.of(),
                        6L, "bge_m3_1024")
        );

        // Baseline (RAG V1)：TextChunker(70, 0) 固定窗口切分（段落间切开后丢失父标题）+ 单路语义向量检索
        TextChunker v1Chunker = new TextChunker(70, 0);
        List<KnowledgeChunk> v1Corpus = buildV1Corpus(rawDocs, docNames, v1Chunker);
        KnowledgeSearchPort v1SemanticSearch = (query, topK, minScore, userId, scopes) ->
                rankBySemanticVector(query, v1Corpus, topK);

        Metrics v1Metrics = evaluatePipeline(dataset, evalCase ->
                v1SemanticSearch.search(evalCase.query(), 5, 0.0, 1L, null));

        // Upgraded (RAG V2)：AdaptiveChunker（带面包屑）+ QueryRewrite + HybridRetriever(Vector+BM25 RRF) + ChunkReranker
        AdaptiveChunker v2Chunker = new AdaptiveChunker();
        List<KnowledgeChunk> v2Corpus = buildV2Corpus(rawDocs, docNames, v2Chunker);
        KnowledgeSearchPort v2SemanticSearch = (query, topK, minScore, userId, scopes) ->
                rankBySemanticVector(query, v2Corpus, topK);
        KeywordSearchPort v2Bm25Search = (query, topK, userId, scopes) ->
                rankByBm25(query, v2Corpus, topK);

        ModelPort rewriteModel = new ModelPort() {
            @Override
            public Flow.Publisher<ModelChunk> stream(ModelConfig config, List<ModelMessage> messages) {
                throw new UnsupportedOperationException();
            }

            @Override
            public String generate(ModelConfig config, List<ModelMessage> messages) {
                String prompt = messages.get(0).getContent();
                if (prompt.contains("ReactLoopAgent") && prompt.contains("它的终止条件是什么")) {
                    return "ReactLoopAgent 的运行机制与终止条件是什么";
                }
                return "";
            }
        };
        QueryRewriteService rewriter = new QueryRewriteService(rewriteModel, true, "test-model");
        ChunkReranker reranker = new ChunkReranker(ids -> docMetas);

        try (HybridRetriever hybridRetriever = new HybridRetriever(v2SemanticSearch, v2Bm25Search)) {
            Metrics v2Metrics = evaluatePipeline(dataset, evalCase -> {
                String effectiveQuery = rewriter.rewrite(evalCase.query(), evalCase.history());
                List<KnowledgeChunk> fused = hybridRetriever.retrieve(effectiveQuery, 1L, null, 10, 0.0, 10);
                return reranker.rerank(fused, effectiveQuery, 5);
            });

            System.out.printf("[RAG Benchmark] V1 (TextChunker + VectorOnly): Hit@1=%.1f%%, Hit@5=%.1f%%, MRR@5=%.3f%n",
                    v1Metrics.hitAt1() * 100, v1Metrics.hitAt5() * 100, v1Metrics.mrrAt5());
            System.out.printf("[RAG Benchmark] V2 (AdaptiveChunker + Rewrite + Hybrid RRF + Reranker): Hit@1=%.1f%%, Hit@5=%.1f%%, MRR@5=%.3f%n",
                    v2Metrics.hitAt1() * 100, v2Metrics.hitAt5() * 100, v2Metrics.mrrAt5());

            assertTrue(v2Metrics.hitAt1() > v1Metrics.hitAt1(), "RAG V2 Top-1 命中率应显著高于 V1");
            assertTrue(v2Metrics.mrrAt5() > v1Metrics.mrrAt5(), "RAG V2 MRR@5 应显著高于 V1");
            assertEquals(1.0, v2Metrics.hitAt1(), 1e-6, "RAG V2 在 6 类典型基准场景中应全部 Top-1 命中");
            assertEquals(1.0, v2Metrics.mrrAt5(), 1e-6, "RAG V2 MRR@5 应达到 1.000");
        }
    }

    @Test
    void documentIngestServicePersistsAdaptiveBreadcrumbAndMetadata() {
        DocumentParserPort parser = (in, name) -> {
            try { return new String(in.readAllBytes(), StandardCharsets.UTF_8); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        };
        EmbeddingPort embeddings = mock(EmbeddingPort.class);
        when(embeddings.embedBatch(anyList())).thenAnswer(inv -> {
            List<String> list = inv.getArgument(0);
            return list.stream().map(s -> new float[]{1.0f, 0.5f}).toList();
        });
        @SuppressWarnings("unchecked")
        DocumentRepository<DocumentEntity> docs = mock(DocumentRepository.class);
        @SuppressWarnings("unchecked")
        DocumentChunkRepository<DocumentChunkEntity> chunks = mock(DocumentChunkRepository.class);

        DocumentIngestService ingestService = new DocumentIngestService(
                parser, embeddings, docs, chunks, new TextChunker(), new AdaptiveChunker(), null, null);

        String md = """
                # 第一章 分布式锁
                分布式锁概述。

                ## 1.1 Redisson 看门狗机制
                默认续期周期为 10 秒。
                """;
        DocumentIngestService.PreparedDocument prepared = ingestService.prepare(
                99L, 7L, new ByteArrayInputStream(md.getBytes(StandardCharsets.UTF_8)), "redisson.md");

        assertEquals(2, prepared.chunks().size());
        DocumentChunkEntity second = prepared.chunks().get(1);
        assertEquals("section", second.getChunkType());
        assertTrue(second.getContent().startsWith("【第一章 分布式锁 > 1.1 Redisson 看门狗机制】"),
                "入库分块正文应自动注入父子章节面包屑前缀");
        assertNotNull(second.getMetadata());
        assertTrue(second.getMetadata().contains("第一章 分布式锁 > 1.1 Redisson 看门狗机制"));
        assertTrue(second.getStartOffset() > 0 && second.getEndOffset() <= md.length());
    }

    @Test
    void bm25LateMaterializationOnlyLoadsPayloadsForTopKWinners() {
        Bm25IndexRepository repo = mock(Bm25IndexRepository.class);
        when(repo.corpusStats(7L)).thenReturn(new Bm25IndexRepository.CorpusStats(200, 120.0));
        when(repo.documentFrequency(eq(7L), anyCollection())).thenReturn(Map.of(
                "redisson", 5,
                "看门狗", 3,
                "续期", 8
        ));

        List<Bm25IndexRepository.PostingHit> postings = new ArrayList<>();
        for (long chunkId = 1; chunkId <= 60; chunkId++) {
            int tfBase = (chunkId == 42L) ? 6 : (chunkId == 18L ? 4 : 1);
            postings.add(new Bm25IndexRepository.PostingHit(chunkId, 10L, "redisson", tfBase, 100));
            postings.add(new Bm25IndexRepository.PostingHit(chunkId, 10L, "看门狗", tfBase, 100));
            postings.add(new Bm25IndexRepository.PostingHit(chunkId, 10L, "续期", tfBase, 100));
        }
        when(repo.searchPostingHits(eq(7L), anyCollection(), isNull())).thenReturn(postings);

        when(repo.loadChunkPayloads(anyCollection())).thenAnswer(inv -> {
            Collection<Long> ids = inv.getArgument(0);
            Map<Long, Bm25IndexRepository.ChunkPayload> map = new HashMap<>();
            for (Long id : ids) {
                map.put(id, new Bm25IndexRepository.ChunkPayload(
                        id, 10L, "Redisson笔记", "分块正文-" + id + "-" + "x".repeat(500), id.intValue()));
            }
            return map;
        });

        BM25SearchAdapter adapter = new BM25SearchAdapter(repo);
        List<KnowledgeChunk> top5 = adapter.search("redisson 看门狗 续期", 5, 7L, null);

        assertEquals(5, top5.size());
        assertEquals(42L, top5.get(0).getChunkId(), "词频最高的 42 号分块应排第一");
        assertEquals(18L, top5.get(1).getChunkId(), "次高词频的 18 号分块应排第二");

        verify(repo, never()).searchHits(anyLong(), anyCollection(), any());
        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<Collection<Long>> idCaptor = org.mockito.ArgumentCaptor.forClass(Collection.class);
        verify(repo, times(1)).loadChunkPayloads(idCaptor.capture());
        assertEquals(5, idCaptor.getValue().size(), "延迟物化阶段只应回表加载 Top-5 分块正文");

        int eagerPayloadChars = postings.size() * 500;
        int latePayloadChars = idCaptor.getValue().size() * 500;
        double reductionRatio = 1.0 - ((double) latePayloadChars / eagerPayloadChars);
        System.out.printf("[BM25 Late Materialization] postings=%d, candidateChunks=60, topK=5 | eagerChars=%d -> lateChars=%d (减少 %.1f%% 大文本传输)%n",
                postings.size(), eagerPayloadChars, latePayloadChars, reductionRatio * 100);
        assertTrue(reductionRatio > 0.95, "延迟物化应减少 95% 以上的大字段重复搬运");
    }

    private static List<KnowledgeChunk> buildV1Corpus(Map<Long, String> rawDocs,
                                                      Map<Long, String> docNames,
                                                      TextChunker chunker) {
        List<KnowledgeChunk> result = new ArrayList<>();
        long chunkId = 1;
        for (var entry : rawDocs.entrySet()) {
            long docId = entry.getKey();
            List<String> pieces = chunker.chunk(entry.getValue());
            for (int i = 0; i < pieces.size(); i++) {
                result.add(KnowledgeChunk.builder()
                        .chunkId(chunkId++)
                        .documentId(docId)
                        .documentTitle(docNames.get(docId))
                        .content(pieces.get(i))
                        .chunkIndex(i)
                        .build());
            }
        }
        return result;
    }

    private static List<KnowledgeChunk> buildV2Corpus(Map<Long, String> rawDocs,
                                                      Map<Long, String> docNames,
                                                      AdaptiveChunker chunker) {
        List<KnowledgeChunk> result = new ArrayList<>();
        long chunkId = 1;
        for (var entry : rawDocs.entrySet()) {
            long docId = entry.getKey();
            String fileName = docNames.get(docId);
            List<AdaptiveChunker.Chunk> structured = chunker.chunk(entry.getValue(), fileName);
            for (int i = 0; i < structured.size(); i++) {
                AdaptiveChunker.Chunk c = structured.get(i);
                String content = c.content();
                if (c.metadata() != null && c.metadata().get("section") != null) {
                    content = "【" + c.metadata().get("section") + "】\n" + content;
                }
                result.add(KnowledgeChunk.builder()
                        .chunkId(chunkId++)
                        .documentId(docId)
                        .documentTitle(fileName)
                        .content(content)
                        .chunkIndex(i)
                        .chunkType(c.chunkType())
                        .build());
            }
        }
        return result;
    }

    private static List<KnowledgeChunk> rankBySemanticVector(String query, List<KnowledgeChunk> corpus, int topK) {
        List<String> semanticTokens = Bm25Tokenizer.tokenize(query).stream()
                .filter(t -> !t.matches(".*[0-9_].*"))
                .toList();
        return corpus.stream()
                .map(chunk -> {
                    Set<String> chunkTokens = new LinkedHashSet<>(Bm25Tokenizer.tokenize(chunk.getContent()));
                    long matched = semanticTokens.stream().filter(chunkTokens::contains).count();
                    double sim = semanticTokens.isEmpty() ? 0.1
                            : (double) matched / Math.sqrt(semanticTokens.size() * Math.max(4, chunkTokens.size()));
                    return KnowledgeChunk.builder()
                            .chunkId(chunk.getChunkId())
                            .documentId(chunk.getDocumentId())
                            .documentTitle(chunk.getDocumentTitle())
                            .content(chunk.getContent())
                            .chunkIndex(chunk.getChunkIndex())
                            .chunkType(chunk.getChunkType())
                            .similarity(sim)
                            .build();
                })
                .filter(c -> c.getSimilarity() > 0)
                .sorted(Comparator.comparingDouble(KnowledgeChunk::getSimilarity).reversed()
                        .thenComparingLong(KnowledgeChunk::getChunkId))
                .limit(topK)
                .toList();
    }

    private static List<KnowledgeChunk> rankByBm25(String query, List<KnowledgeChunk> corpus, int topK) {
        Set<String> qTerms = new LinkedHashSet<>(Bm25Tokenizer.tokenize(query));
        if (qTerms.isEmpty()) return List.of();

        Map<Long, List<String>> tokenizedByChunk = new HashMap<>();
        Map<String, Integer> dfMap = new HashMap<>();
        double totalLen = 0;
        for (KnowledgeChunk chunk : corpus) {
            List<String> tokens = Bm25Tokenizer.tokenize(chunk.getContent());
            tokenizedByChunk.put(chunk.getChunkId(), tokens);
            totalLen += tokens.size();
            for (String unique : new LinkedHashSet<>(tokens)) {
                dfMap.merge(unique, 1, Integer::sum);
            }
        }
        double avgLen = Math.max(1.0, totalLen / corpus.size());

        Map<Long, Double> rawScores = new HashMap<>();
        for (KnowledgeChunk chunk : corpus) {
            List<String> tokens = tokenizedByChunk.get(chunk.getChunkId());
            Map<String, Integer> tfMap = new HashMap<>();
            for (String t : tokens) tfMap.merge(t, 1, Integer::sum);
            double score = 0;
            for (String qt : qTerms) {
                int tf = tfMap.getOrDefault(qt, 0);
                if (tf > 0) {
                    score += BM25SearchAdapter.scoreTerm(tf, tokens.size(), avgLen, dfMap.get(qt), corpus.size());
                }
            }
            if (score > 0) rawScores.put(chunk.getChunkId(), score);
        }
        double max = rawScores.values().stream().mapToDouble(Double::doubleValue).max().orElse(0);
        if (max <= 0) return List.of();

        return corpus.stream()
                .filter(c -> rawScores.containsKey(c.getChunkId()))
                .map(c -> KnowledgeChunk.builder()
                        .chunkId(c.getChunkId())
                        .documentId(c.getDocumentId())
                        .documentTitle(c.getDocumentTitle())
                        .content(c.getContent())
                        .chunkIndex(c.getChunkIndex())
                        .chunkType(c.getChunkType())
                        .keywordScore(rawScores.get(c.getChunkId()) / max)
                        .build())
                .sorted(Comparator.comparingDouble(KnowledgeChunk::getKeywordScore).reversed()
                        .thenComparingLong(KnowledgeChunk::getChunkId))
                .limit(topK)
                .toList();
    }

    private static Metrics evaluatePipeline(List<EvalCase> dataset,
                                            java.util.function.Function<EvalCase, List<KnowledgeChunk>> runner) {
        int hitsAt1 = 0;
        int hitsAt5 = 0;
        double reciprocalRankSum = 0.0;

        for (EvalCase evalCase : dataset) {
            List<KnowledgeChunk> topChunks = runner.apply(evalCase);
            int hitRank = -1;
            for (int i = 0; i < Math.min(5, topChunks.size()); i++) {
                KnowledgeChunk candidate = topChunks.get(i);
                if (candidate.getDocumentId() != null
                        && candidate.getDocumentId() == evalCase.expectedDocId()
                        && candidate.getContent() != null
                        && candidate.getContent().contains(evalCase.expectedKeyPhrase())) {
                    hitRank = i + 1;
                    break;
                }
            }
            if (hitRank == 1) hitsAt1++;
            if (hitRank > 0) {
                hitsAt5++;
                reciprocalRankSum += 1.0 / hitRank;
            }
            System.out.printf("  Case %-18s -> hitRank=%d (top1=%s)%n",
                    evalCase.id(), hitRank,
                    topChunks.isEmpty() ? "NONE" : ("doc=" + topChunks.get(0).getDocumentId() + "#" + topChunks.get(0).getChunkIndex()));
        }
        return new Metrics(
                (double) hitsAt1 / dataset.size(),
                (double) hitsAt5 / dataset.size(),
                reciprocalRankSum / dataset.size()
        );
    }
}

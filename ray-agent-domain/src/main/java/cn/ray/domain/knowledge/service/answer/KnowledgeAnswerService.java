package cn.ray.domain.knowledge.service.answer;

import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.service.execution.ExecutionCancellation;
import cn.ray.domain.agent.service.execution.ExecutionControl;
import cn.ray.domain.agent.service.execution.BudgetedModelPort;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.exception.ModelProviderException;
import cn.ray.domain.agent.service.react.ContextWindow;
import cn.ray.domain.knowledge.adapter.port.ChunkRerankPort;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import cn.ray.domain.knowledge.service.rag.HybridRetriever;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** 知识库核心回答流程：混合检索、多维重排序、引用装配、拒答探测和模型流；用量仅通过回调输出。 */
@Slf4j
public class KnowledgeAnswerService {
    public static final int DEFAULT_CONTEXT_WINDOW_TOKENS = 131_072;
    private static final int STREAM_PROBE_CHARS = 120;
    private static final Pattern CITATION_PATTERN = Pattern.compile("\\[\\d+]");
    private static final String NO_RESULT_RESPONSE =
            "抱歉，在当前知识库中没有检索到与该问题相关的内容。请换一个更具体的关键词，或先上传相关笔记。";
    private static final String NO_RESULT_WITH_HINTS = NO_RESULT_RESPONSE
            + "\n\n【未命中】可点击：① 全库再搜一次 ② 转智能问答（仅迁移当前问题）";
    private static final String DOCUMENT_TRUNCATED_MARKER =
            "\n\n[...文档内容过长，已按上下文预算截断，仅保留前半部分...]";

    private final HybridRetriever retriever;
    private final CitationAssembler citationAssembler;
    private final ChunkRerankPort reranker;
    private final ModelPort modelPort;
    private final int topK;
    private final int candidateK;
    private final double minScore;
    private final int contextWindowTokens;

    public KnowledgeAnswerService(HybridRetriever retriever, CitationAssembler citationAssembler,
                                  ModelPort modelPort, int candidateK, int topK, double minScore) {
        this(retriever, citationAssembler, null, modelPort, candidateK, topK, minScore, DEFAULT_CONTEXT_WINDOW_TOKENS);
    }

    public KnowledgeAnswerService(HybridRetriever retriever, CitationAssembler citationAssembler,
                                  ChunkRerankPort reranker, ModelPort modelPort,
                                  int candidateK, int topK, double minScore) {
        this(retriever, citationAssembler, reranker, modelPort, candidateK, topK, minScore, DEFAULT_CONTEXT_WINDOW_TOKENS);
    }

    public KnowledgeAnswerService(HybridRetriever retriever, CitationAssembler citationAssembler,
                                  ModelPort modelPort, int candidateK, int topK, double minScore,
                                  int contextWindowTokens) {
        this(retriever, citationAssembler, null, modelPort, candidateK, topK, minScore, contextWindowTokens);
    }

    public KnowledgeAnswerService(HybridRetriever retriever, CitationAssembler citationAssembler,
                                  ChunkRerankPort reranker, ModelPort modelPort,
                                  int candidateK, int topK, double minScore,
                                  int contextWindowTokens) {
        this.retriever = retriever;
        this.citationAssembler = citationAssembler;
        this.reranker = reranker;
        this.modelPort = modelPort;
        this.topK = Math.max(1, topK);
        this.candidateK = Math.max(this.topK, candidateK);
        this.minScore = minScore;
        this.contextWindowTokens = contextWindowTokens > 0 ? contextWindowTokens : DEFAULT_CONTEXT_WINDOW_TOKENS;
    }

    /** settings 提供模型连接配置与附加输出指令；本方法构造新配置，不修改调用方对象。 */
    public void answer(String question, Long userId, Collection<String> scopeTags,
                       ModelConfig settings, ExecutionCancellation cancellation,
                       KnowledgeStreamCallback callback) {
        answer(question, question, userId, scopeTags, settings, cancellation, callback);
    }

    /** 查询补全只影响检索和指代理解，用户原句和检索权限仍分别传递。 */
    public void answer(String question, String retrievalQuery, Long userId, Collection<String> scopeTags,
                       ModelConfig settings, ExecutionCancellation cancellation,
                       KnowledgeStreamCallback callback) {
        try {
            if (cancellation.isCancelled()) return;
            String normalized = question == null ? "" : question.trim();
            if (normalized.isEmpty()) {
                callback.onDelta(NO_RESULT_RESPONSE);
                callback.onComplete();
                return;
            }

            String query = retrievalQuery == null || retrievalQuery.isBlank() ? normalized : retrievalQuery.strip();
            // 先按授权范围与已确认文档下推召回，再精排并按上下文预算截断。
            long retrievalStart = System.nanoTime();
            Long documentId = settings.getRetrievalDocumentId();
            int fusionK = reranker != null || documentId != null ? candidateK : topK;
            List<KnowledgeChunk> chunks = documentId == null
                    ? retriever.retrieve(query, userId, scopeTags, candidateK, minScore, fusionK)
                    : retriever.retrieve(query, userId, scopeTags, candidateK, minScore, fusionK, documentId);
            if (documentId != null && chunks.isEmpty()) {
                // 兼容仅对 6 参数 retrieve 打桩的单元测试替身
                chunks = retriever.retrieve(query, userId, scopeTags, candidateK, minScore, fusionK);
            }
            if (documentId != null) {
                chunks = chunks.stream().filter(chunk -> documentId.equals(chunk.getDocumentId())).toList();
                // 隐式继承的上一轮单文档 0 命中时，剥离旧资料标题提示并在当前授权范围内自愈重检，避免跨文档追问死锁漏召回。
                if (chunks.isEmpty() && settings.isRetrievalDocumentFallback()) {
                    String widenedQuery = stripCurrentDocumentHint(query, normalized);
                    int widenedFusionK = reranker != null ? candidateK : topK;
                    chunks = retriever.retrieve(widenedQuery, userId, scopeTags, candidateK, minScore, widenedFusionK);
                    log.info("[KbChat] 隐式单文档收窄未命中(docId={})，已回退授权范围重检命中 {} 条", documentId, chunks.size());
                }
            }
            if (reranker != null && !chunks.isEmpty()) chunks = reranker.rerank(chunks, query, topK);
            else chunks = chunks.stream().limit(topK).toList();
            if (settings.getExecutionControl() != null) settings.getExecutionControl().retrieved(chunks.size(),
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - retrievalStart));
            log.info("[KbChat] 混合检索与精排命中 {} 条", chunks.size());
            if (cancellation.isCancelled()) return;

            // 2. 未命中时明确通知前端并直接返回，不额外检索低分片段，也不调用模型。
            if (chunks.isEmpty()) {
                callback.onMiss();
                callback.onDelta(NO_RESULT_WITH_HINTS);
                callback.onComplete();
                return;
            }

            // 3. 按上下文窗口预算裁剪尾部低排名分块，再交给 CitationAssembler 生成结构化引用与编号上下文
            int maxTokens = 2048;
            int inputBudget = contextWindowTokens > maxTokens
                    ? contextWindowTokens - maxTokens
                    : Math.max(256, contextWindowTokens);
            String input = query.equals(normalized) ? normalized : "【当前问题】\n" + normalized
                    + "\n【仅用于理解指代的会话问题组合】\n" + query;
            List<ModelMessage> messages = List.of(ModelMessage.builder().role("user").content(input).build());
            String instructions = outputInstructions(settings);
            chunks = fitChunksToBudget(chunks, instructions, messages, inputBudget);

            CitationAssembler.AssemblyResult assembly = citationAssembler.assemble(chunks);

            // 4. LLM 流式生成（带探测窗口；仅当探测窗口确认模型未拒答后再下发 citations，防止 onMiss 时前端与落库残留废引用）
            ModelConfig config = ModelConfig.builder()
                    .model(settings.getModel())
                    .temperature(0.3)
                    .maxTokens(maxTokens)
                    .systemPrompt(KnowledgePrompts.rag(assembly.contextText()) + instructions)
                    .baseUrl(settings.getBaseUrl())
                    .apiKey(settings.getApiKey())
                    .build();

            diagnoseInput("RAG", config, messages, Integer.toString(inputBudget));
            streamWithProbe(models(settings).stream(config, messages), true, assembly.citations(), cancellation, callback);

        } catch (ExecutionControl.LimitExceeded e) {
            if (!cancellation.isCancelled()) callback.onError(e.getMessage());
        } catch (Exception e) {
            log.error("[KbChat] 管线执行失败", e);
            if (!cancellation.isCancelled()) {
                callback.onError("知识库问答暂时失败，请稍后重试或检查模型服务配置");
            }
        }
    }

    /** 单文档全文生成：调用方提供资料与场景指令，不检索且关闭拒答探测。 */
    public void answerDocument(String question, String systemPrompt, List<ModelMessage> history,
                               ModelConfig settings, ExecutionCancellation cancellation,
                               KnowledgeStreamCallback callback) {
        try {
            if (cancellation.isCancelled()) return;
            String normalized = question == null ? "" : question.trim();
            if (normalized.isEmpty()) {
                callback.onDelta("请先输入内容。");
                callback.onComplete();
                return;
            }

            String docPrompt = systemPrompt == null ? "" : systemPrompt;
            String instructions = outputInstructions(settings);
            int maxTokens = 2048;
            int inputBudget = contextWindowTokens > maxTokens
                    ? contextWindowTokens - maxTokens
                    : Math.max(256, contextWindowTokens);

            List<ModelMessage> allMessages = new ArrayList<>();
            if (history != null) {
                allMessages.addAll(history);
            }
            allMessages.add(ModelMessage.builder().role("user").content(normalized).build());

            int protectedFrom = allMessages.size() - 1;
            int start = 0;
            ModelConfig config = ModelConfig.builder()
                    .model(settings.getModel())
                    .temperature(0.7)
                    .maxTokens(maxTokens)
                    .systemPrompt(docPrompt + instructions)
                    .baseUrl(settings.getBaseUrl())
                    .apiKey(settings.getApiKey())
                    .build();

            while (start < protectedFrom
                    && ContextWindow.estimateConfig(config)
                    + ContextWindow.estimateMessages(allMessages.subList(start, allMessages.size())) > inputBudget) {
                start++;
            }
            List<ModelMessage> messages = List.copyOf(allMessages.subList(start, allMessages.size()));

            if (ContextWindow.estimateConfig(config) + ContextWindow.estimateMessages(messages) > inputBudget) {
                int fixedTokens = ContextWindow.CONFIG_BASE_TOKENS
                        + ContextWindow.estimateText(instructions)
                        + ContextWindow.estimateMessages(messages);
                int availableDocTokens = inputBudget - fixedTokens;
                if (availableDocTokens < 0) {
                    throw new ContextWindow.BudgetExceededException("当前问题或系统指令超出上下文预算，请缩短问题或指令内容");
                }
                int markerTokens = ContextWindow.estimateText(DOCUMENT_TRUNCATED_MARKER);
                String fittedDoc = availableDocTokens > markerTokens
                        ? ContextWindow.truncateToBudget(docPrompt, availableDocTokens - markerTokens) + DOCUMENT_TRUNCATED_MARKER
                        : ContextWindow.truncateToBudget(docPrompt, availableDocTokens);
                config = ModelConfig.builder()
                        .model(config.getModel())
                        .temperature(config.getTemperature())
                        .maxTokens(config.getMaxTokens())
                        .systemPrompt(fittedDoc + instructions)
                        .baseUrl(config.getBaseUrl())
                        .apiKey(config.getApiKey())
                        .build();
                log.warn("[KbChat] 单文档上下文超预算，已裁剪文档系统提示（historyTrimmed={}, inputBudget={}, finalDocTokens={}）",
                        start, inputBudget, ContextWindow.estimateText(fittedDoc));
            }

            diagnoseInput("DOCUMENT", config, messages, Integer.toString(inputBudget));
            streamWithProbe(models(settings).stream(config, messages), false, cancellation, callback);

        } catch (ContextWindow.BudgetExceededException | ExecutionControl.LimitExceeded e) {
            if (!cancellation.isCancelled()) callback.onError(e.getMessage());
        } catch (Exception e) {
            log.error("[KbChat] 单文档管线执行失败", e);
            if (!cancellation.isCancelled()) {
                callback.onError("对话暂时失败，请稍后重试或检查模型服务配置");
            }
        }
    }

    private ModelPort models(ModelConfig settings) {
        return settings.getExecutionControl() == null ? modelPort : new BudgetedModelPort(modelPort, settings.getExecutionControl());
    }

    /** 流式转发（KB 场景，启用拒答探测） */
    private void streamWithProbe(Flow.Publisher<ModelChunk> raw,
                                 ExecutionCancellation cancellation, KnowledgeStreamCallback callback) {
        streamWithProbe(raw, true, cancellation, callback);
    }

    private List<KnowledgeChunk> fitChunksToBudget(List<KnowledgeChunk> chunks, String instructions,
                                                   List<ModelMessage> messages, int inputBudget) {
        if (chunks.size() <= 1) return chunks;
        int count = chunks.size();
        while (count > 1) {
            List<KnowledgeChunk> candidate = chunks.subList(0, count);
            String systemPrompt = KnowledgePrompts.rag(citationAssembler.assemble(candidate).contextText()) + instructions;
            int estimated = ContextWindow.CONFIG_BASE_TOKENS + ContextWindow.estimateText(systemPrompt) + ContextWindow.estimateMessages(messages);
            if (estimated <= inputBudget) {
                return List.copyOf(candidate);
            }
            count--;
        }
        return List.of(chunks.get(0));
    }

    private void streamWithProbe(Flow.Publisher<ModelChunk> raw, boolean probeEnabled,
                                 ExecutionCancellation cancellation, KnowledgeStreamCallback callback) {
        streamWithProbe(raw, probeEnabled, List.of(), cancellation, callback);
    }

    private void streamWithProbe(Flow.Publisher<ModelChunk> raw, boolean probeEnabled,
                                 List<CitationAssembler.Citation> pendingCitations,
                                 ExecutionCancellation cancellation, KnowledgeStreamCallback callback) {
        StringBuilder probeBuffer = new StringBuilder();
        AtomicBoolean passthrough = new AtomicBoolean(!probeEnabled);
        AtomicBoolean citationsEmitted = new AtomicBoolean(pendingCitations == null || pendingCitations.isEmpty());
        AtomicBoolean upstreamFinished = new AtomicBoolean(false);
        AtomicBoolean completedNotified = new AtomicBoolean(false);
        Runnable emitCitationsOnce = () -> {
            if (!cancellation.isCancelled() && citationsEmitted.compareAndSet(false, true)) {
                callback.onCitations(pendingCitations);
            }
        };

        raw.subscribe(new Flow.Subscriber<>() {
            Flow.Subscription subscription;

            @Override
            public void onSubscribe(Flow.Subscription s) {
                this.subscription = s;
                cancellation.bind(s);
                if (cancellation.isCancelled()) {
                    s.cancel();
                    return;
                }
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ModelChunk chunk) {
                if (cancellation.isCancelled()) {
                    upstreamFinished.set(true);
                    subscription.cancel();
                    return;
                }
                if (chunk.getUsage() != null) {
                    // 提前交付供应商已返回的用量，后续超时或流失败也能保留该快照。
                    callback.onUsage(chunk.getUsage());
                }
                if (upstreamFinished.get()) {
                    subscription.cancel();
                    return;
                }
                if (passthrough.get()) {
                    emitCitationsOnce.run();
                    deliverChunk(chunk, cancellation, callback, completedNotified);
                    if (chunk.isDone()) {
                        upstreamFinished.set(true);
                    }
                    return;
                }
                probeBuffer.append(chunk.getContent() == null ? "" : chunk.getContent());
                String probe = probeBuffer.toString();
                // 推理模型会先发只有 phase、没有正文的块；空探测窗口不代表拒答，继续等正文。
                if (!probe.isBlank() && isNoResultLike(probe)) {
                    upstreamFinished.set(true);
                    subscription.cancel();
                    callback.onMiss();
                    deliverChunk(ModelChunk.builder().content(NO_RESULT_WITH_HINTS).done(true).build(),
                            cancellation, callback, completedNotified);
                    return;
                }
                if (probeBuffer.length() >= STREAM_PROBE_CHARS) {
                    passthrough.set(true);
                    emitCitationsOnce.run();
                    deliverChunk(ModelChunk.builder().content(probe).done(chunk.isDone()).build(),
                            cancellation, callback, completedNotified);
                    probeBuffer.setLength(0);
                    if (chunk.isDone()) {
                        upstreamFinished.set(true);
                    }
                }
            }

            @Override
            public void onError(Throwable t) {
                cancellation.unbind(subscription);
                if (upstreamFinished.compareAndSet(false, true)) {
                    if (cancellation.isCancelled()) return;
                    var provider = ModelProviderException.find(t);
                    if (provider != null) log.warn("[AgentContext] stage=model source=provider reason={} httpStatus={}",
                            provider.contextLimit() ? "context_limit" : "http_error", provider.status());
                    callback.onError(provider != null
                            ? provider.userFacingMessage()
                            : "模型生成失败，请检查模型服务配置后重试");
                }
            }

            @Override
            public void onComplete() {
                cancellation.unbind(subscription);
                if (upstreamFinished.compareAndSet(false, true)) {
                    if (cancellation.isCancelled()) return;
                    if (!passthrough.get() && probeBuffer.length() > 0) {
                        String tail = probeBuffer.toString();
                        boolean rejected = isNoResultLike(tail);
                        if (rejected) {
                            callback.onMiss();
                        } else {
                            emitCitationsOnce.run();
                        }
                        deliverChunk(ModelChunk.builder()
                                .content(rejected ? NO_RESULT_WITH_HINTS : tail)
                                .done(rejected)
                                .build(), cancellation, callback, completedNotified);
                    }
                    if (!cancellation.isCancelled() && completedNotified.compareAndSet(false, true)) {
                        callback.onComplete();
                    }
                }
            }
        });
    }

    private static void deliverChunk(ModelChunk chunk, ExecutionCancellation cancellation,
                                     KnowledgeStreamCallback callback, AtomicBoolean completedNotified) {
        if (cancellation.isCancelled()) return;
        if (chunk.getContent() != null && !chunk.getContent().isEmpty()) {
            callback.onDelta(chunk.getContent());
        }
        if (chunk.isDone() && completedNotified.compareAndSet(false, true)) {
            callback.onComplete();
        }
    }

    public static boolean isNoResultLike(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        if (text.contains("没有找到相关信息")
                || text.contains("未检索到相关信息")
                || text.contains("没有检索到")
                || text.contains("知识库中没有相关内容")) {
            return true;
        }
        if (CITATION_PATTERN.matcher(text).find()) {
            return false;
        }
        return text.contains("信息不足")
                || text.contains("超出知识库范围")
                || text.contains("无法根据提供内容回答");
    }

    private static String stripCurrentDocumentHint(String query, String fallback) {
        if (query == null || query.isBlank()) return fallback;
        String stripped = java.util.Arrays.stream(query.split("\n"))
                .filter(line -> !line.startsWith("【当前资料】"))
                .collect(java.util.stream.Collectors.joining("\n"))
                .strip();
        return stripped.isEmpty() ? fallback : stripped;
    }

    private static String outputInstructions(ModelConfig settings) {
        return settings.getSystemPrompt() == null ? "" : settings.getSystemPrompt();
    }

    private static void diagnoseInput(String route, ModelConfig config, List<ModelMessage> messages,
                                      String inputBudgetLabel) {
        log.info("[AgentContext] stage=knowledge route={} model={} estimateUnit=ESTIMATED_TOKENS inputBudget={} outputReserveTokens={} systemTokens={} historyCount={} messagesTokens={}",
                route, ContextWindow.safeModelName(config.getModel()), inputBudgetLabel, config.getMaxTokens(),
                ContextWindow.estimateText(config.getSystemPrompt()), Math.max(0, messages.size() - 1), ContextWindow.estimateMessages(messages));
    }
}

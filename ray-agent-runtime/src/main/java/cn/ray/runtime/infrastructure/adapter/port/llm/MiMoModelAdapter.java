package cn.ray.runtime.infrastructure.adapter.port.llm;

import cn.ray.domain.agent.model.valobj.ToolSchema;
import cn.ray.domain.agent.model.exception.ModelProviderException;

import cn.ray.application.security.OutboundUrlPolicy;
import cn.ray.domain.agent.model.message.ChatMessage;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.service.execution.CancellationSignal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * OpenAI 兼容对话适配器 - 实现 ModelPort
 *
 * <p>协议为 OpenAI Chat Completions（含流式 tool_calls），请求地址、Key 和模型由用户 BYOK 配置提供。
 */
@Component
public class MiMoModelAdapter implements ModelPort {

    @Value("${llm.api.url:}")
    private String apiUrl;

    @Value("${llm.api.key:}")
    private String apiKey;

    @Value("${llm.model:}")
    private String defaultModel;

    @Value("${llm.allow-private-endpoints:false}")
    private boolean allowPrivateEndpoints;

    @Value("${llm.allowed-hosts:}")
    private String allowedHosts;

    @Value("${llm.allowed-ports:}")
    private String allowedPorts;

    /** auto 对 DeepSeek 模型关闭思考；deepseek 强制该协议；none 适配不支持扩展的中转。 */
    @Value("${llm.fast-thinking-protocol:auto}")
    private String fastThinkingProtocol = "auto";

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private cn.ray.application.admin.service.SystemConfigService systemConfigService;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();

    /**
     * 流式读取线程池：旧实现每次调用裸建 new Thread，无法复用也阻碍 JVM 退出。
     * 有界 + daemon：超过上限时由提交线程降级执行。
     */
    private static final java.util.concurrent.ExecutorService STREAM_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    8, 64, 60L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.SynchronousQueue<>(),
                    r -> {
                        Thread t = new Thread(r, "llm-stream");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * BYOK：请求级覆写优先，回落到全局配置。
     *
     * <p>必须过一遍 {@link LlmEndpoint#chatCompletions}：用户填的是 <b>base URL</b>
     * （设置页厂商预设给的就是 base URL），原样拿去当完整 URL 会 POST 到裸域名 → 404，
     * 表现为「设置页测试能过、一发消息就 (没有返回内容)」。
     */
    private String resolveUrl(ModelConfig config) {
        String base = config.getBaseUrl() != null && !config.getBaseUrl().isBlank()
                ? config.getBaseUrl()
                : (systemConfigService != null && !systemConfigService.getDefaultLlmBaseUrl().isBlank()
                        ? systemConfigService.getDefaultLlmBaseUrl()
                        : apiUrl);
        return LlmEndpoint.chatCompletions(
                OutboundUrlPolicy.requireAllowed(base, allowPrivateEndpoints, allowedHosts, allowedPorts));
    }

    private String resolveKey(ModelConfig config) {
        String resolved = config.getApiKey() != null && !config.getApiKey().isBlank()
                ? config.getApiKey().trim()
                : (systemConfigService != null && !systemConfigService.getDefaultLlmApiKey().isBlank()
                        ? systemConfigService.getDefaultLlmApiKey()
                        : apiKey);
        if (resolved == null || resolved.isBlank()) {
            throw new IllegalArgumentException("请先配置模型服务 API Key");
        }
        return resolved;
    }

    private String resolveModel(ModelConfig config) {
        String resolved = config.getModel() != null && !config.getModel().isBlank()
                ? config.getModel().trim()
                : (systemConfigService != null && !systemConfigService.getDefaultLlmModel().isBlank()
                        ? systemConfigService.getDefaultLlmModel()
                        : defaultModel);
        if (resolved == null || resolved.isBlank()) {
            throw new IllegalArgumentException("请先配置对话模型名");
        }
        return resolved;
    }

    @Override
    public Flow.Publisher<ModelChunk> stream(ModelConfig config, List<ModelMessage> messages) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(messages, "messages");
        return downstream -> {
            Objects.requireNonNull(downstream, "subscriber");
            ModelStreamSubscription subscription =
                    new ModelStreamSubscription(downstream, config, messages);
            downstream.onSubscribe(subscription);
        };
    }

    /** 单订阅流：cancel() 同时取消 sendAsync Future 并关闭响应行流。 */
    private final class ModelStreamSubscription implements Flow.Subscription, Runnable {
        private final Flow.Subscriber<? super ModelChunk> downstream;
        private final ModelConfig config;
        private final List<ModelMessage> messages;
        private final AtomicBoolean started = new AtomicBoolean(false);
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean terminated = new AtomicBoolean(false);
        private final AtomicLong demand = new AtomicLong(0);
        private final Object demandMonitor = new Object();
        private final AtomicReference<CompletableFuture<HttpResponse<Stream<String>>>> requestFuture =
                new AtomicReference<>();
        private final AtomicReference<Stream<String>> responseLines = new AtomicReference<>();

        private ModelStreamSubscription(Flow.Subscriber<? super ModelChunk> downstream,
                                        ModelConfig config, List<ModelMessage> messages) {
            this.downstream = downstream;
            this.config = config;
            this.messages = messages;
        }

        @Override
        public void request(long n) {
            if (n <= 0) {
                fail(new IllegalArgumentException("subscription request 必须大于 0"));
                return;
            }
            demand.getAndUpdate(current -> {
                long next = current + n;
                return next < 0 ? Long.MAX_VALUE : next;
            });
            synchronized (demandMonitor) {
                demandMonitor.notifyAll();
            }
            if (started.compareAndSet(false, true)) {
                STREAM_EXECUTOR.execute(this);
            }
        }

        @Override
        public void cancel() {
            if (!cancelled.compareAndSet(false, true)) return;
            CompletableFuture<?> future = requestFuture.getAndSet(null);
            if (future != null) future.cancel(true);
            closeResponseLines();
            synchronized (demandMonitor) {
                demandMonitor.notifyAll();
            }
        }

        @Override
        public void run() {
            try {
                String requestBody = buildRequestBody(config, messages, true);
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(resolveUrl(config)))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + resolveKey(config))
                        .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                        .timeout(Duration.ofSeconds(120))
                        .build();

                CompletableFuture<HttpResponse<Stream<String>>> future =
                        httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofLines());
                requestFuture.set(future);
                if (cancelled.get()) {
                    future.cancel(true);
                    return;
                }
                HttpResponse<Stream<String>> response = future.join();
                requestFuture.compareAndSet(future, null);
                Stream<String> lines = response.body();
                responseLines.set(lines);
                if (cancelled.get()) return;
                if (response.statusCode() != 200) {
                    String errorBody = lines.limit(16).map(line -> line.substring(0, Math.min(4096, line.length())))
                            .collect(java.util.stream.Collectors.joining("\n"));
                    throw providerFailure(response.statusCode(), errorBody);
                }
                consumeLines(lines.iterator());
                complete();
            } catch (Throwable error) {
                if (!cancelled.get()) fail(unwrap(error));
            } finally {
                closeResponseLines();
                CompletableFuture<?> future = requestFuture.getAndSet(null);
                if (cancelled.get() && future != null) future.cancel(true);
            }
        }

        private void consumeLines(Iterator<String> lines) throws Exception {
            java.util.Map<Integer, ChatMessage.ToolCall> toolCallBuffer = new java.util.LinkedHashMap<>();
            java.util.Map<Integer, StringBuilder> argumentBuffer = new java.util.LinkedHashMap<>();
            AtomicReference<String> finishReason = new AtomicReference<>();
            boolean thinkingAnnounced = false;
            boolean answeringAnnounced = false;
            boolean toolsAnnounced = false;
            while (!cancelled.get() && lines.hasNext()) {
                String line = lines.next();
                // SSE 规范允许 "data:" 后不带空格，部分兼容网关就是这样输出的
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if ("[DONE]".equals(data)) {
                    flushFinal(toolCallBuffer, argumentBuffer, finishReason.get());
                    return;
                }
                JsonNode json;
                try {
                    json = objectMapper.readTree(data);
                } catch (Exception ignored) {
                    continue;
                }
                JsonNode delta = json.at("/choices/0/delta");
                if (json.hasNonNull("error")) throw providerFailure(200, data);
                String content = delta.at("/content").asText("");
                if (!thinkingAnnounced && !delta.path("reasoning_content").asText("").isEmpty()) {
                    thinkingAnnounced = true;
                    emit(ModelChunk.builder().phase("thinking").build());
                }
                JsonNode finishNode = json.at("/choices/0/finish_reason");
                if (finishNode.isTextual()) finishReason.set(finishNode.asText());

                JsonNode toolCallsNode = delta.at("/tool_calls");
                if (toolCallsNode.isArray()) {
                    if (!toolsAnnounced && !toolCallsNode.isEmpty()) {
                        toolsAnnounced = true;
                        emit(ModelChunk.builder().phase("tool_preparing").build());
                    }
                    for (JsonNode tc : toolCallsNode) {
                        int index = tc.at("/index").asInt(0);
                        JsonNode function = tc.at("/function");
                        if (!toolCallBuffer.containsKey(index)) {
                            toolCallBuffer.put(index, ChatMessage.ToolCall.builder()
                                    .id(tc.at("/id").asText())
                                    .name(function.at("/name").asText())
                                    .arguments("").build());
                            argumentBuffer.put(index, new StringBuilder());
                        }
                        String argDelta = function.at("/arguments").asText("");
                        if (!argDelta.isEmpty()) argumentBuffer.get(index).append(argDelta);
                    }
                }
                if (!content.isEmpty()) {
                    emit(ModelChunk.builder().done(false).content(content)
                            .phase(answeringAnnounced ? null : "answering").build());
                    answeringAnnounced = true;
                }

                JsonNode usageNode = json.at("/usage");
                if (usageNode.isObject() && !usageNode.at("/prompt_tokens").isMissingNode()) {
                    emit(ModelChunk.builder().done(false)
                            .usage(ModelChunk.TokenUsage.builder()
                                    .promptTokens(usageNode.at("/prompt_tokens").asInt(0))
                                    .completionTokens(usageNode.at("/completion_tokens").asInt(0))
                                    .totalTokens(usageNode.at("/total_tokens").asInt(0))
                                    .build()).build());
                }
            }
            // 上游已给出 finish_reason 但直接关闭连接、省略 [DONE]：仍要交付尾部工具调用与结束事件
            if (!cancelled.get() && finishReason.get() != null) {
                flushFinal(toolCallBuffer, argumentBuffer, finishReason.get());
            }
        }

        private void flushFinal(java.util.Map<Integer, ChatMessage.ToolCall> toolCallBuffer,
                                java.util.Map<Integer, StringBuilder> argumentBuffer,
                                String finishReason) throws InterruptedException {
            if (!toolCallBuffer.isEmpty()) {
                toolCallBuffer.forEach((idx, call) ->
                        call.setArguments(argumentBuffer.get(idx).toString()));
                emit(ModelChunk.builder().done(false)
                        .toolCalls(new ArrayList<>(toolCallBuffer.values())).build());
            }
            emit(ModelChunk.builder().done(true).finishReason(finishReason).build());
        }

        private void emit(ModelChunk chunk) throws InterruptedException {
            synchronized (demandMonitor) {
                while (!cancelled.get() && demand.get() == 0) demandMonitor.wait();
            }
            if (cancelled.get()) return;
            downstream.onNext(chunk);
            demand.getAndUpdate(current -> current == Long.MAX_VALUE ? current : current - 1);
        }

        private void complete() {
            if (!cancelled.get() && terminated.compareAndSet(false, true)) downstream.onComplete();
        }

        private void fail(Throwable error) {
            if (!cancelled.get() && terminated.compareAndSet(false, true)) downstream.onError(error);
            cancel();
        }

        private void closeResponseLines() {
            Stream<String> lines = responseLines.getAndSet(null);
            if (lines != null) {
                try { lines.close(); } catch (Exception ignored) { }
            }
        }

        private Throwable unwrap(Throwable error) {
            if (error instanceof java.util.concurrent.CompletionException && error.getCause() != null) {
                return error.getCause();
            }
            return error;
        }
    }

    @Override
    public String generate(ModelConfig config, List<ModelMessage> messages) {
        return generate(config, messages, CancellationSignal.none());
    }

    @Override
    public String generate(ModelConfig config, List<ModelMessage> messages,
                           CancellationSignal cancellation) {
        return generateWithUsage(config, messages, cancellation).content();
    }

    @Override
    public Generation generateWithUsage(ModelConfig config, List<ModelMessage> messages,
                                        CancellationSignal cancellation) {
        try {
            if (cancellation.isCancelled()) {
                throw new java.util.concurrent.CancellationException("模型请求已取消");
            }
            long timeoutMs = 30_000L;
            if (cancellation.executionControl() != null) {
                timeoutMs = Math.max(1_000L, Math.min(timeoutMs, cancellation.executionControl().remainingTimeoutMillis()));
            }
            String requestBody = buildRequestBody(config, messages, false);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(resolveUrl(config)))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + resolveKey(config))
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .build();

            CompletableFuture<HttpResponse<String>> future =
                    httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            cancellation.onCancel(() -> future.cancel(true));
            HttpResponse<String> response = future.join();
            if (response.statusCode() != 200) {
                throw providerFailure(response.statusCode(), response.body());
            }
            JsonNode json = objectMapper.readTree(response.body());
            if (json.hasNonNull("error")) throw providerFailure(200, response.body());
            ModelChunk.TokenUsage usage = null;
            JsonNode usageNode = json.path("usage");
            if (usageNode.isObject() && usageNode.has("total_tokens")) {
                usage = ModelChunk.TokenUsage.builder()
                        .promptTokens(usageNode.path("prompt_tokens").asInt(0))
                        .completionTokens(usageNode.path("completion_tokens").asInt(0))
                        .totalTokens(usageNode.path("total_tokens").asInt(0))
                        .build();
            }
            return new Generation(json.at("/choices/0/message/content").asText(""), usage);
        } catch (Exception e) {
            if (e instanceof java.util.concurrent.CancellationException || cancellation.isCancelled()) {
                throw new java.util.concurrent.CancellationException("模型请求已取消");
            }
            throw new RuntimeException("MiMo API call failed", e);
        }
    }

    /** 只提取错误类别，不把供应商可能回显的聊天、Key 或请求参数带入异常。 */
    private ModelProviderException providerFailure(int status, String body) {
        boolean contextLimit = false;
        try {
            JsonNode json = objectMapper.readTree(body);
            JsonNode error = json.path("error");
            String code = error.path("code").asText("").toLowerCase(java.util.Locale.ROOT);
            String type = error.path("type").asText("").toLowerCase(java.util.Locale.ROOT);
            String message = error.path("message").asText("").toLowerCase(java.util.Locale.ROOT);
            var known = java.util.Set.of("context_length_exceeded", "context_window_exceeded", "max_context_length_exceeded", "input_too_long", "prompt_too_long");
            contextLimit = known.contains(code) || known.contains(type)
                    || message.contains("maximum context length") || message.contains("context length exceeded")
                    || message.contains("context window exceeded");
        } catch (Exception ignored) { /* 未知响应只报告 HTTP 状态，不根据 HTTP 400 猜测上下文超限。 */ }
        return new ModelProviderException(status, contextLimit);
    }

    private String buildRequestBody(ModelConfig config, List<ModelMessage> messages, boolean stream) {
        String resolvedModel = resolveModel(config);
        try {
            var root = objectMapper.createObjectNode();
            root.put("model", resolvedModel);
            root.put("temperature", config.getTemperature());
            root.put("max_tokens", config.getMaxTokens());
            root.put("stream", stream);
            // DeepSeek 官方支持 thinking.type=disabled。未知模型保持兼容，不猜测厂商参数。
            if (config.isFastReply() && ("deepseek".equalsIgnoreCase(fastThinkingProtocol)
                    || ("auto".equalsIgnoreCase(fastThinkingProtocol)
                        && resolvedModel.toLowerCase(java.util.Locale.ROOT).startsWith("deepseek")))) {
                root.putObject("thinking").put("type", "disabled");
            }

            // 工具定义（OpenAI 格式）：不传 tools 时模型只会输出文本形式的调用意图，无法结构化解析
            if (config.getTools() != null && !config.getTools().isEmpty()) {
                var toolsNode = root.putArray("tools");
                for (cn.ray.domain.agent.model.valobj.ToolSchema schema : config.getTools()) {
                    var toolNode = toolsNode.addObject();
                    toolNode.put("type", "function");
                    var fn = toolNode.putObject("function");
                    fn.put("name", schema.getName());
                    fn.put("description", schema.getDescription());
                    fn.putPOJO("parameters", schema.getParameters());
                }
            }

            var messagesNode = root.putArray("messages");
            if (config.getSystemPrompt() != null) {
                var sysMsg = messagesNode.addObject();
                sysMsg.put("role", "system");
                sysMsg.put("content", config.getSystemPrompt());
            }
            for (ModelMessage msg : messages) {
                var msgNode = messagesNode.addObject();
                msgNode.put("role", msg.getRole());
                // assistant 消息可能带工具调用（无正文）
                if ("assistant".equals(msg.getRole()) && msg.getToolCalls() != null && !msg.getToolCalls().isEmpty()) {
                    if (msg.getContent() != null && !msg.getContent().isEmpty()) {
                        msgNode.put("content", msg.getContent());
                    } else {
                        msgNode.putNull("content");
                    }
                    var callsNode = msgNode.putArray("tool_calls");
                    for (ChatMessage.ToolCall call : msg.getToolCalls()) {
                        var callNode = callsNode.addObject();
                        callNode.put("id", call.getId() != null ? call.getId() : "call_" + System.nanoTime());
                        callNode.put("type", "function");
                        var fn = callNode.putObject("function");
                        fn.put("name", call.getName());
                        fn.put("arguments", call.getArguments() == null ? "{}" : call.getArguments());
                    }
                    continue;
                }
                // tool 结果消息：OpenAI 协议要求 tool_call_id
                if ("tool".equals(msg.getRole())) {
                    if (msg.getToolCallId() != null) {
                        msgNode.put("tool_call_id", msg.getToolCallId());
                    }
                    msgNode.put("content", msg.getContent());
                    continue;
                }
                if ("user".equals(msg.getRole()) && msg.getImageUrls() != null && !msg.getImageUrls().isEmpty()) {
                    var content = msgNode.putArray("content");
                    content.addObject().put("type", "text").put("text", msg.getContent() == null ? "" : msg.getContent());
                    for (String image : msg.getImageUrls()) {
                        content.addObject().put("type", "image_url").putObject("image_url").put("url", image);
                    }
                } else msgNode.put("content", msg.getContent());
            }

            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            throw new RuntimeException("Failed to build request body", e);
        }
    }
}

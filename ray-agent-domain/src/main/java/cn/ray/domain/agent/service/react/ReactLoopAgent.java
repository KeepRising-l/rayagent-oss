package cn.ray.domain.agent.service.react;

import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.model.exception.ModelProviderException;
import cn.ray.domain.agent.model.message.ChatMessage;
import cn.ray.domain.agent.model.valobj.AgentOptions;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.valobj.ToolContext;
import cn.ray.domain.agent.model.valobj.TurnEndReason;
import cn.ray.domain.agent.service.tool.Tool;
import cn.ray.domain.agent.service.tool.ToolRegistry;
import cn.ray.domain.agent.service.execution.ExecutionControl;
import cn.ray.domain.agent.service.execution.BudgetedModelPort;

import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ReAct 内核：send 调度执行，turn 控制循环，step 调用模型并执行工具。
 * AgentHistory 管理消息，ModelStreamCall 管理一次模型流。
 * 同一实例允许顺序发送，不允许并发发送；取消后需要创建新实例。
 */
@Slf4j
public class ReactLoopAgent implements AutoCloseable {

    private static final int MAX_TOKEN_CONTINUATIONS = 4;
    private final String id;
    private final AgentOptions options;
    private final Long userId;
    private final ModelPort modelPort;
    private final ToolRegistry toolRegistry;
    private final AgentHistory history = new AgentHistory();
    private final Object lifecycle = new Object();
    //多线程之间取消的标记
    private final AtomicBoolean aborted = new AtomicBoolean(false);
    private final AtomicReference<ModelStreamCall> activeCall = new AtomicReference<>();
    private final Executor executor;
    private final ThreadPoolExecutor toolExecutor;
    private final Duration modelTimeout;
    private final Duration toolTimeout;
    /** 与 lifecycle 同锁登记，取消时同时终止正在运行和排队的工具任务。 */
    private final Set<ToolExecution> activeTools = new HashSet<>();
    private boolean running;
    private boolean closed;
    //回调，数据产生后交给外部处理
    private volatile Consumer<String> streamDeltaSink;
    private volatile Consumer<String> streamPhaseSink;
    //回调
    private volatile Consumer<ChatMessage.ToolCall> streamToolCallSink;
    private volatile ExecutionControl executionControl;

    /** 共享先扩容有界执行器；并发先扩容至最大线程再入队，队列满明确拒绝。 */
    private static final ExecutorService EXECUTOR = new ScalingThreadPoolExecutor(
            4, 32, 60L, TimeUnit.SECONDS,
            64,
            ReactLoopAgent::newAgentThread,
            new ThreadPoolExecutor.AbortPolicy());

    /** 工具与 turn 使用独立先扩容有界池，超过核心线程时立即扩容，避免排队耗尽 15s 工具超时。 */
    private static final ThreadPoolExecutor TOOL_EXECUTOR = new ScalingThreadPoolExecutor(
            8, 32, 60L, TimeUnit.SECONDS, 64,
            task -> daemonThread(task, "react-tool"), new ThreadPoolExecutor.AbortPolicy());
    private static final ScheduledThreadPoolExecutor TOOL_DEADLINES = toolDeadlines();

    private static Thread daemonThread(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    private static ScheduledThreadPoolExecutor toolDeadlines() {
        var deadlines = new ScheduledThreadPoolExecutor(1, task -> daemonThread(task, "react-tool-deadline"));
        deadlines.setRemoveOnCancelPolicy(true);
        return deadlines;
    }

    private static Thread newAgentThread(Runnable r) {
        Thread thread = new Thread(r, "react-agent");
        thread.setDaemon(true);
        return thread;
    }

    public ReactLoopAgent(String id, AgentOptions options, Long userId,
                          ModelPort modelPort, ToolRegistry toolRegistry) {
        this(id, options, userId, modelPort, toolRegistry, EXECUTOR, Duration.ofSeconds(60));
    }

    /** 注入执行器和超时以验证排队、拒绝和取消，不改变现有公开构造入口。 */
    ReactLoopAgent(String id, AgentOptions options, Long userId,
                   ModelPort modelPort, ToolRegistry toolRegistry,
                   Executor executor, Duration modelTimeout) {
        this(id, options, userId, modelPort, toolRegistry, executor, modelTimeout, Duration.ofSeconds(15));
    }

    ReactLoopAgent(String id, AgentOptions options, Long userId,
                   ModelPort modelPort, ToolRegistry toolRegistry,
                   Executor executor, Duration modelTimeout, Duration toolTimeout) {
        this(id, options, userId, modelPort, toolRegistry, executor, TOOL_EXECUTOR, modelTimeout, toolTimeout);
    }

    ReactLoopAgent(String id, AgentOptions options, Long userId,
                   ModelPort modelPort, ToolRegistry toolRegistry,
                   Executor executor, ThreadPoolExecutor toolExecutor,
                   Duration modelTimeout, Duration toolTimeout) {
        this.id = Objects.requireNonNull(id, "id");
        this.options = Objects.requireNonNull(options, "options");
        this.userId = userId;
        this.modelPort = Objects.requireNonNull(modelPort, "modelPort");
        this.toolRegistry = Objects.requireNonNull(toolRegistry, "toolRegistry");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.toolExecutor = Objects.requireNonNull(toolExecutor, "toolExecutor");
        this.modelTimeout = Objects.requireNonNull(modelTimeout, "modelTimeout");
        this.toolTimeout = Objects.requireNonNull(toolTimeout, "toolTimeout");
        if (options.getMaxStepsPerTurn() < 1 || modelTimeout.toMillis() < 1
                || toolTimeout.toMillis() < 1
                || options.getContextWindowTokens() <= options.getMaxTokens()) {
            throw new IllegalArgumentException("执行步数、模型超时与工具超时必须为正数，上下文预算必须大于输出预算");
        }
    }

    public CompletableFuture<String> send(String userMessage) {
        return send(userMessage, List.of());
    }

    public CompletableFuture<String> send(String userMessage, List<String> imageUrls) {
        Objects.requireNonNull(userMessage, "userMessage");
        synchronized (lifecycle) {
            if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Agent 已关闭"));
            if (aborted.get()) return CompletableFuture.completedFuture("对话已被中止");
            if (running) return CompletableFuture.failedFuture(new IllegalStateException("Agent 正在执行"));
            running = true;
        }
        //将来才能完成的字符传结果
        CompletableFuture<String> result = new CompletableFuture<>();
        result.whenComplete((answer, failure) -> {
            if (result.isCancelled()) cancel();
        });
        try {
            var images = imageUrls == null ? List.<String>of() : List.copyOf(imageUrls);
            executor.execute(() -> runTurn(userMessage, images, result));
        } catch (RuntimeException e) {
            synchronized (lifecycle) {
                running = false;
            }
            result.completeExceptionally(e);
        }
        return result;
    }

    private void runTurn(String userMessage, List<String> imageUrls, CompletableFuture<String> result) {
        String response = null;
        Throwable failure = null;
        try {
            if (beginTurn(userMessage, imageUrls)) {
                response = turn();
            } else {
                response = "对话已被中止";
            }
        } catch (Throwable e) {
            log.error("[Agent] 执行失败", e);
            failure = e;
        } finally {
            synchronized (lifecycle) {
                running = false;
            }
        }
        if (failure == null) result.complete(response);
        else result.completeExceptionally(failure);
    }

    public void cancel() {
        List<ToolExecution> tools;
        synchronized (lifecycle) {
            aborted.set(true);
            tools = List.copyOf(activeTools);
        }
        tools.forEach(task -> task.cancel(true));
        ModelStreamCall call = activeCall.getAndSet(null);
        if (call != null) call.cancel();
    }

    public List<ChatMessage> getHistory() { return history.snapshot(); }

    /** 仅在开始执行前恢复已授权的历史；数据库消息由应用层校验和提供。 */
    public void restoreHistory(List<ChatMessage> previous) {
        synchronized (lifecycle) {
            if (running || closed || aborted.get()) throw new IllegalStateException("当前状态不能恢复历史");
            history.restore(List.copyOf(previous));
        }
    }

    private boolean beginTurn(String message, List<String> imageUrls) {
        synchronized (lifecycle) {
            if (closed || aborted.get()) return false;
            history.beginTurn(ChatMessage.builder().id(UUID.randomUUID().toString())
                    .role("user").content(message).imageUrls(imageUrls).build());
            return true;
        }
    }

    public void clearHistory() {
        synchronized (lifecycle) {
            if (running) throw new IllegalStateException("执行中不能清空消息历史");
            history.clear();
        }
    }

    public void setStreamDeltaSink(Consumer<String> sink) { this.streamDeltaSink = sink; }
    public void setStreamPhaseSink(Consumer<String> sink) { this.streamPhaseSink = sink; }
    public void setStreamToolCallSink(Consumer<ChatMessage.ToolCall> sink) { this.streamToolCallSink = sink; }
    public void setExecutionControl(ExecutionControl control) { this.executionControl = control; }

    @Override
    public void close() {
        synchronized (lifecycle) {
            closed = true;
            aborted.set(true);
            history.clear();
        }
        cancel();
    }

    /** 与 close 使用同一把锁，取消或关闭后的迟到结果不能重新填充历史。 */
    private boolean addHistory(ChatMessage message) {
        synchronized (lifecycle) {
            if (closed || aborted.get()) return false;
            history.add(message);
            return true;
        }
    }

    private String turn() {
        StringBuilder answer = new StringBuilder();
        int tokenContinuations = 0;
        boolean separateAfterToolStep = false;
        for (int stepNumber = 1; stepNumber <= options.getMaxStepsPerTurn(); stepNumber++) {
            if (aborted.get()) return "对话已被中止";
            log.info("[turn] Agent={} Step#{}", id, stepNumber);
            TurnEndReason result = step(answer, separateAfterToolStep);
            if (result instanceof TurnEndReason.ToolsCompleted) {
                separateAfterToolStep = true;
                continue;
            }
            if (result instanceof TurnEndReason.Completed) return answer.toString();
            if (result instanceof TurnEndReason.MaxTokens) {
                separateAfterToolStep = false;
                if (++tokenContinuations > MAX_TOKEN_CONTINUATIONS) return answer.toString();
                addHistory(ChatMessage.builder()
                        .id(UUID.randomUUID().toString())
                        .role("user")
                        .content("请继续完成之前的回答，不要重复已完成的内容。")
                        .build());
                continue;
            }
            if (result instanceof TurnEndReason.Aborted) return "对话已被中止";
            if (result instanceof TurnEndReason.Error error) {
                if (executionControl != null) executionControl.failure(error.code());
                return "错误: " + error.message();
            }
            return "错误: 不支持的步骤结果";
        }
        log.warn("[turn] Agent={} 达到最大执行步数", id);
        return answer.length() == 0 ? "无响应" : answer.toString();
    }

    private TurnEndReason step(StringBuilder answer, boolean separateAfterToolStep) {
        Consumer<String> rawDeltaSink = streamDeltaSink;
        boolean canSeparate = separateAfterToolStep && answer.length() > 0 && answer.charAt(answer.length() - 1) != '\n';
        AtomicBoolean separated = new AtomicBoolean(false);
        Consumer<String> stepDeltaSink = !canSeparate ? rawDeltaSink : delta -> {
            if (delta != null && !delta.isEmpty() && separated.compareAndSet(false, true) && !delta.startsWith("\n")) {
                if (rawDeltaSink != null) rawDeltaSink.accept("\n\n");
            }
            if (rawDeltaSink != null) rawDeltaSink.accept(delta);
        };
        ModelStreamCall call = new ModelStreamCall(stepDeltaSink, streamPhaseSink);
        activeCall.set(call);
        try {
            if (aborted.get()) return new TurnEndReason.Aborted("用户取消");
            ModelConfig config = ModelConfig.builder()
                    .model(options.getModel())
                    .temperature(options.getTemperature())
                    .maxTokens(options.getMaxTokens())
                    .systemPrompt(options.getSystemPrompt())
                    .baseUrl(options.getBaseUrl())
                    .apiKey(options.getApiKey())
                    .fastReply(options.isFastReply())
                    .tools(toolRegistry.schemas())
                    .build();
            ModelPort models = executionControl == null ? modelPort : new BudgetedModelPort(modelPort, executionControl);
            models.stream(config, history.modelMessages(Math.max(1, options.getHistoryMessageLimit()), config,
                    options.getContextWindowTokens() - options.getMaxTokens())).subscribe(call);
            if (!call.await(modelTimeout)) {
                return new TurnEndReason.Error("LLM调用超时", "TIMEOUT");
            }
            if (aborted.get()) return new TurnEndReason.Aborted("用户取消");
            ModelStreamCall.Result response = call.result();
            if (response.failure() != null) {
                return new TurnEndReason.Error(describeLlmFailure(response.failure()), "STREAM_ERROR");
            }
            if (canSeparate && !response.content().isEmpty() && !response.content().startsWith("\n")) {
                answer.append("\n\n");
            }
            answer.append(response.content());
            if (!addHistory(ChatMessage.builder()
                    .id(UUID.randomUUID().toString())
                    .role("assistant")
                    .content(response.content())
                    .toolCalls(response.toolCalls().isEmpty() ? null : response.toolCalls())
                    .build())) {
                return new TurnEndReason.Aborted("用户取消");
            }
            if (response.toolCalls().isEmpty()) {
                return "length".equals(response.finishReason())
                        ? new TurnEndReason.MaxTokens() : new TurnEndReason.Completed();
            }
            return executeTools(response.toolCalls());
        } catch (ExecutionControl.LimitExceeded e) {
            return new TurnEndReason.Error(e.getMessage(), e.reason().name());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new TurnEndReason.Aborted("中断");
        } catch (ContextWindow.BudgetExceededException e) {
            return new TurnEndReason.Error(e.getMessage(), "CONTEXT_LIMIT");
        } catch (Exception e) {
            log.error("[step] 执行异常", e);
            return new TurnEndReason.Error(describeLlmFailure(e), "STEP_ERROR");
        } finally {
            // 正常、超时、异常和取消都清理；迟到回调只属于本次 call。
            call.cancel();
            activeCall.compareAndSet(call, null);
        }
    }

    private TurnEndReason executeTools(List<ChatMessage.ToolCall> toolCalls) throws InterruptedException, ExecutionException {
        // 通知保持原调用顺序，所有通知完成后才开始产生工具副作用。
        for (ChatMessage.ToolCall toolCall : toolCalls) {
            if (aborted.get()) return new TurnEndReason.Aborted("用户取消");
            Consumer<ChatMessage.ToolCall> sink = streamToolCallSink;
            if (sink != null) {
                try {
                    sink.accept(toolCall);
                } catch (RuntimeException e) {
                    log.debug("工具回调失败", e);
                }
            }
        }
        List<ToolExecution> tasks = new ArrayList<>();
        try {
            if (aborted.get()) return new TurnEndReason.Aborted("用户取消");
            ExecutionControl.LimitExceeded exhausted = null;
            if (toolCalls.size() == 1) {
                tasks.add(startTool(toolCalls.get(0)));
            } else {
                for (var toolCall : toolCalls) {
                    if (aborted.get()) return new TurnEndReason.Aborted("用户取消");
                    try { tasks.add(startTool(toolCall)); }
                    catch (ExecutionControl.LimitExceeded limit) {
                        if (limit.reason() != ExecutionControl.Reason.TOOL_CALL_LIMIT) throw limit;
                        // 已预占额度的调用先结算，超限调用不会提交到线程池。
                        exhausted = limit;
                        break;
                    }
                }
            }
            // 任务已并行发出，仅由 turn 线程按原始顺序写历史。
            for (var task : tasks) {
                String result = task.result.get();
                if (!addHistory(ChatMessage.builder().id(UUID.randomUUID().toString())
                        .role("tool").content(result).toolCallId(task.toolCall.getId())
                        .toolName(task.toolCall.getName()).build())) return new TurnEndReason.Aborted("用户取消");
            }
            if (exhausted != null) throw exhausted;
            return new TurnEndReason.ToolsCompleted();
        } catch (CancellationException cancelled) {
            return new TurnEndReason.Aborted("用户取消");
        } finally {
            tasks.forEach(task -> task.cancel(true));
        }
    }

    private ToolExecution startTool(ChatMessage.ToolCall toolCall) {
        Optional<Tool> tool = toolRegistry.lookup(toolCall.getName());
        var call = executionControl == null ? null : executionControl.beginTool(tool.isPresent() ? tool.get().name() : "unregistered");
        var task = new ToolExecution(toolCall, tool, call);
        synchronized (lifecycle) {
            if (aborted.get()) {
                task.cancel(true);
                return task;
            }
            activeTools.add(task);
        }
        try {
            // 超时覆盖排队时间，取消 FutureTask 会尝试中断底层工具线程。
            task.deadline = TOOL_DEADLINES.schedule(() -> {
                task.timedOut.set(true);
                task.cancel(true);
            }, toolTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (task.isDone()) task.deadline.cancel(false);
            toolExecutor.execute(task);
            if (task.isCancelled()) toolExecutor.remove(task);
        } catch (RejectedExecutionException rejected) {
            task.reject(rejected);
        }
        return task;
    }

    /** FutureTask 负责实际线程中断，CompletableFuture 负责独立交付结果与有序汇总。 */
    private final class ToolExecution extends FutureTask<String> {
        private final ChatMessage.ToolCall toolCall;
        private final boolean registered;
        private final ExecutionControl.Call observation;
        private final CompletableFuture<String> result = new CompletableFuture<>();
        private final AtomicBoolean timedOut = new AtomicBoolean();
        private volatile ScheduledFuture<?> deadline;

        private ToolExecution(ChatMessage.ToolCall toolCall, Optional<Tool> tool, ExecutionControl.Call observation) {
            super(() -> {
                if (aborted.get()) throw new CancellationException("工具调用已取消");
                if (tool.isEmpty()) return "错误: 工具 '" + toolCall.getName() + "' 不存在";
                return tool.get().execute(toolCall.getArguments(), ToolContext.builder().userId(userId).build());
            });
            this.toolCall = toolCall;
            this.registered = tool.isPresent();
            this.observation = observation;
        }

        private void reject(RejectedExecutionException failure) { setException(failure); }

        @Override protected void done() {
            ScheduledFuture<?> alarm = deadline;
            if (alarm != null) alarm.cancel(false);
            if (isCancelled()) toolExecutor.remove(this);
            synchronized (lifecycle) { activeTools.remove(this); }
            String value;
            ExecutionControl.Outcome outcome;
            try {
                value = get();
                outcome = registered ? ExecutionControl.Outcome.RETURNED : ExecutionControl.Outcome.FAILED;
            } catch (CancellationException cancelled) {
                if (!timedOut.get()) {
                    if (observation != null) observation.end(ExecutionControl.Outcome.CANCELLED, null);
                    result.cancel(false);
                    return;
                }
                value = "工具执行超时: " + toolCall.getName();
                outcome = ExecutionControl.Outcome.FAILED;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                if (observation != null) observation.end(ExecutionControl.Outcome.CANCELLED, null);
                result.cancel(false);
                return;
            } catch (ExecutionException failure) {
                log.error("[tool] 工具执行失败: {}", toolCall.getName(), failure.getCause());
                value = "工具执行失败: " + failure.getCause().getMessage();
                outcome = ExecutionControl.Outcome.FAILED;
            }
            if (observation != null) observation.end(outcome, null);
            result.complete(value);
        }
    }

    /** 将上游 HTTP 错误转换为可以直接展示给用户的提示，避免错误被误当成空回答。 */
    private static String describeLlmFailure(Throwable failure) {
        ModelProviderException provider = ModelProviderException.find(failure);
        if (provider != null) {
            log.warn("[AgentContext] stage=model source=provider reason={} httpStatus={}",
                    provider.contextLimit() ? "context_limit" : "http_error", provider.status());
            return provider.userFacingMessage();
        }
        String raw = failure == null ? "" : failure.getMessage();
        Throwable cause = failure;
        while ((raw == null || raw.isBlank()) && cause != null && cause.getCause() != cause) {
            cause = cause.getCause();
            raw = cause == null ? "" : cause.getMessage();
        }
        raw = raw == null ? "" : raw.trim();

        Matcher statusMatcher = Pattern.compile("(?i)(?:返回|response)\\s+(\\d{3})").matcher(raw);
        if (statusMatcher.find()) {
            return ModelProviderException.formatStatusMessage(Integer.parseInt(statusMatcher.group(1)));
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.contains("timed out") || lower.contains("timeout")) {
            return "模型服务响应超时，请稍后重试。";
        }
        if (lower.contains("connect") || lower.contains("unknown host")) {
            return "无法连接模型服务，请检查 API URL 与网络。";
        }
        return "模型服务调用失败，请检查设置中的 API URL、API Key 和模型名。";
    }

}

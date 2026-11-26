package cn.ray.application.agent.lifecycle;

import cn.ray.application.agent.service.AgentChatService;
import cn.ray.application.agent.model.ChatCommand;
import cn.ray.application.agent.model.ChatEvent;
import cn.ray.application.agent.context.ConversationState;
import cn.ray.application.agent.port.ChatOutput;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.domain.agent.model.event.ExecutionEvent;
import cn.ray.domain.agent.model.valobj.ExecutionResult;
import cn.ray.domain.agent.service.execution.ExecutionCancellation;
import cn.ray.domain.agent.service.execution.ExecutionControl;
import cn.ray.domain.agent.service.execution.ExecutionLimits;
import lombok.extern.slf4j.Slf4j;

/** 一次用例的状态；在唯一终态中调用 FinalizeNode，取消后不重新落库。 */
@Slf4j
public final class ChatRunContext {
    private final ChatCommand command;
    private final SessionEntity session;
    private final long currentMessageId;
    private final ChatOutput output;
    private final ExecutionCancellation cancellation;
    private final FinalizeNode finalizer;
    private final ChatLatency latency;
    private final ExecutionControl control;
    private boolean executing;
    private boolean finished;
    private java.util.concurrent.ScheduledFuture<?> preparationDeadline;
    private Runnable unregister = () -> {};
    private volatile AgentChatService.Prepared chat;
    private volatile String usageMode = "AGENT";
    private volatile ConversationState conversationState;

    public ChatRunContext(ChatCommand command, SessionEntity session, long currentMessageId,
                          ChatOutput output, ExecutionCancellation cancellation, FinalizeNode finalizer, ChatLatency latency) {
        this(command, session, currentMessageId, output, cancellation, finalizer, latency,
                new ExecutionControl(ExecutionLimits.defaults()));
    }
    public ChatRunContext(ChatCommand command, SessionEntity session, long currentMessageId,
                          ChatOutput output, ExecutionCancellation cancellation, FinalizeNode finalizer,
                          ChatLatency latency, ExecutionControl control) {
        this.command = command;
        this.session = session;
        this.currentMessageId = currentMessageId;
        this.output = output;
        this.cancellation = cancellation;
        this.finalizer = finalizer;
        this.latency = latency;
        this.control = control;
        cancellation.attachControl(control);
        control.accepted(session.getId(), currentMessageId);
    }
    public void watchCancellation() {
        Runnable remove = cancellation.register(() -> {
            boolean beforeExecution;
            synchronized (this) { beforeExecution = !executing && !finished; }
            if (beforeExecution && control.stopReason() != ExecutionControl.Reason.TIME_LIMIT) {
                finish(ExecutionResult.cancelled());
            }
        });
        synchronized (this) { unregister = remove; if (finished) remove.run(); }
    }
    public synchronized void beginPreparation(cn.ray.domain.agent.service.execution.AgentExecutionService executions) {
        if (finished || cancellation.isCancelled()) return;
        cancelPreparationDeadline();
        preparationDeadline = executions.armDeadline(control, this::timeout);
    }
    private void cancelPreparationDeadline() {
        var alarm = preparationDeadline;
        preparationDeadline = null;
        if (alarm != null) alarm.cancel(false);
    }
    public void timeout() {
        ExecutionResult timeoutResult;
        synchronized (this) {
            if (finished || executing) return;
            finished = true;
            var limit = new ExecutionControl.LimitExceeded(ExecutionControl.Reason.TIME_LIMIT);
            control.noteLimit(ExecutionControl.Reason.TIME_LIMIT);
            timeoutResult = new ExecutionResult(cn.ray.domain.agent.model.enums.ExecutionStatus.FAILED,
                    "", java.util.List.of(), null, limit.getMessage(), limit);
        }
        cancelPreparationDeadline();
        unregister.run();
        cancellation.cancel();
        java.util.concurrent.CompletableFuture.runAsync(() -> completeRun(timeoutResult));
    }
    public ChatCommand command() { return command; }
    public SessionEntity session() { return session; }
    public long currentMessageId() { return currentMessageId; }
    public ExecutionCancellation cancellation() { return cancellation; }
    public ChatOutput output() { return output; }
    public ChatLatency latency() { return latency; }
    public ExecutionControl control() { return control; }
    public ConversationState conversationState() { return conversationState; }
    public void conversationState(ConversationState value) { conversationState = value; }
    public AgentChatService.Prepared chat() { return chat; }
    public String usageMode() { return usageMode; }
    public void usageMode(String value) { usageMode = value; }
    public synchronized boolean finished() { return finished; }
    public synchronized boolean beginExecution() {
        cancelPreparationDeadline();
        if (finished || cancellation.isCancelled()) return false;
        executing = true;
        return true;
    }
    public synchronized boolean beginExecution(AgentChatService.Prepared prepared) {
        if (!beginExecution()) return false;
        chat = prepared;
        return true;
    }
    public synchronized void publish(ChatEvent event) {
        if (!finished && !cancellation.isCancelled()) output.onEvent(event);
    }
    public void forward(ExecutionEvent event) {
        if (event instanceof ExecutionEvent.Content content) {
            if (!content.text().isEmpty()) latency.content();
            publish(new ChatEvent.Content(content.text()));
        } else if (event instanceof ExecutionEvent.Phase phase) {
            latency.modelEvent();
            publish(new ChatEvent.Status(phase.name()));
        } else if (event instanceof ExecutionEvent.ToolCall call) publish(new ChatEvent.ToolCall(call.name()));
        else if (event instanceof ExecutionEvent.Citations refs) publish(new ChatEvent.Citations(refs.values()));
        else if (event instanceof ExecutionEvent.Miss) publish(new ChatEvent.Miss());
    }
    public void finish(ExecutionResult result) {
        synchronized (this) {
            if (finished) return;
            finished = true;
        }
        cancelPreparationDeadline();
        unregister.run();
        completeRun(result);
    }
    private void completeRun(ExecutionResult result) {
        if (result.status() == cn.ray.domain.agent.model.enums.ExecutionStatus.FAILED) {
            if (result.cause() instanceof ExecutionControl.LimitExceeded limit) {
                control.noteLimit(limit.reason());
            } else if (result.cause() instanceof cn.ray.domain.agent.service.react.ContextWindow.BudgetExceededException) {
                control.failure("CONTEXT_LIMIT");
            } else {
                control.failure("EXECUTION_ERROR");
            }
        }
        control.finish(result.status());
        try { finalizer.finish(this, result); }
        finally {
            output.complete();
            log.info("[ChatLatency] requestId={} sessionId={} fastReply={} outcome={} timings={}", control.requestId(), session.getId(),
                    command.fastReply(), result.status(), latency.snapshot());
        }
    }
}

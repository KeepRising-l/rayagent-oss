package cn.ray.agent.service.chat;

import cn.ray.agent.common.StreamCancelToken;
import cn.ray.agent.model.LlmMessage;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 运行中实时引导（Mid-Turn Steering）注册中心。
 *
 * 按 userId + sessionId 追踪当前正在执行的 SSE 对话流：
 * 1. 当用户在生成中提交引导指令时，消息进入当前运行实例的队列；
 * 2. 若模型正在流式吐字，立即只中断“当前单步 LLM 流”（不关闭外层 SSE、不丢失已搜到的工具结果）；
 * 3. ReAct / RAG 循环在步间或单步中断后立即取出引导消息、通知前端并注入上下文，让模型按新方向继续生成。
 */
@Component
public class ChatSteeringRegistry {

    private final ConcurrentHashMap<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();

    public ActiveRun register(Long userId, Long sessionId, StreamCancelToken parentCancelToken) {
        ActiveRun run = new ActiveRun(parentCancelToken);
        if (userId != null && sessionId != null) {
            activeRuns.put(keyOf(userId, sessionId), run);
        }
        return run;
    }

    public void unregister(Long userId, Long sessionId, ActiveRun run) {
        if (userId != null && sessionId != null && run != null) {
            activeRuns.remove(keyOf(userId, sessionId), run);
        }
    }

    /**
     * 向正在运行的指定会话投递一条实时引导消息。
     *
     * @return true 表示命中活跃流并已受理；false 表示该会话当前未在生成中（前端可无缝降级为普通发送）
     */
    public boolean submitSteer(Long userId, Long sessionId, String message) {
        if (userId == null || sessionId == null || message == null || message.isBlank()) {
            return false;
        }
        ActiveRun run = activeRuns.get(keyOf(userId, sessionId));
        if (run == null || run.isParentCancelled()) {
            return false;
        }
        return run.enqueue(message.trim());
    }

    private static String keyOf(Long userId, Long sessionId) {
        return userId + ":" + sessionId;
    }

    /**
     * 供 ReActAgentService / RagChatService 使用的引导桥接接口。
     */
    public interface SteerBridge {
        /**
         * 为本次 LLM 调用创建子令牌（绑定父取消信号 + 引导软中断）。
         */
        StepHandle beginLlmStep();

        /**
         * 消费当前待处理的引导消息（若非空则负责落库并向 SSE 推送 steer_applied 事件）。
         */
        List<String> consumePendingSteers(String partialAssistantContent, List<LlmMessage.CitationItem> citations);
    }

    public record StepHandle(StreamCancelToken stepToken, Runnable detach) implements AutoCloseable {
        @Override
        public void close() {
            if (detach != null) {
                detach.run();
            }
        }
    }

    public static final class ActiveRun {
        private final StreamCancelToken parentCancelToken;
        private final ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>();
        private final AtomicReference<StreamCancelToken> currentStepToken = new AtomicReference<>();

        ActiveRun(StreamCancelToken parentCancelToken) {
            this.parentCancelToken = parentCancelToken == null ? new StreamCancelToken() : parentCancelToken;
        }

        public boolean isParentCancelled() {
            return parentCancelToken.isCancelled();
        }

        public boolean enqueue(String text) {
            if (parentCancelToken.isCancelled()) {
                return false;
            }
            queue.add(text);
            // 若此刻模型正在流式生成，立即软中断当前单步 LLM 请求，不中断外层 SSE 连接
            StreamCancelToken stepToken = currentStepToken.get();
            if (stepToken != null) {
                stepToken.cancel();
            }
            return true;
        }

        public StepHandle beginLlmStep() {
            StreamCancelToken stepToken = new StreamCancelToken();
            Runnable cascade = stepToken::cancel;
            parentCancelToken.addCancelListener(cascade);
            currentStepToken.set(stepToken);
            // 若在绑定瞬间队列里已有待消费的引导，直接取消本步避免发出过期 LLM 请求
            if (!queue.isEmpty() || parentCancelToken.isCancelled()) {
                stepToken.cancel();
            }
            return new StepHandle(stepToken, () -> {
                currentStepToken.compareAndSet(stepToken, null);
                parentCancelToken.removeCancelListener(cascade);
            });
        }

        public List<String> drainPending() {
            if (queue.isEmpty()) {
                return List.of();
            }
            List<String> drained = new ArrayList<>();
            String item;
            while ((item = queue.poll()) != null) {
                if (!item.isBlank()) {
                    drained.add(item);
                }
            }
            return drained;
        }
    }
}

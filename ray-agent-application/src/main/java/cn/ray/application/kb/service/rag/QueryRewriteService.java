package cn.ray.application.kb.service.rag;

import cn.ray.application.agent.model.LlmOverride;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.service.execution.BudgetedModelPort;
import cn.ray.domain.agent.service.execution.CancellationSignal;
import cn.ray.domain.agent.service.execution.ExecutionControl;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * 查询改写 - 把「依赖上下文的问题」改写成「独立可检索的查询」
 * （纯 POJO，参数由组装层注入）
 *
 * 例：用户先问「ReactLoopAgent 是什么」，再问「它的终止条件有哪些」
 *     → 直接检索「它的终止条件」命中率极低
 *     → 改写为「ReactLoopAgent 的终止条件有哪些」
 *
 * 原则：改写是增强不是依赖 —— 单轮无历史跳过改写，失败一律降级用原问题，绝不让改写成为单点故障。
 */
@Slf4j
public class QueryRewriteService {

    /**
     * 改写 prompt 中每条历史消息的最大字符数（防止 rewrite prompt 过长）
     */
    private static final int MAX_HISTORY_CHARS = 200;

    private final ModelPort modelPort;
    private final boolean enabled;
    private final String model;

    public QueryRewriteService(ModelPort modelPort, boolean enabled, String model) {
        this.modelPort = modelPort;
        this.enabled = enabled;
        this.model = model;
    }

    /**
     * @param question 规范化后的用户问题
     * @param history  最近几轮对话（每条已截断），无则为空列表
     * @return 改写后的查询；改写关闭、无上下文历史或失败时返回原问题
     */
    public String rewrite(String question, List<String> history) {
        return rewrite(question, history, null);
    }

    public String rewrite(String question, List<String> history, LlmOverride override) {
        return rewrite(question, history, override, CancellationSignal.none());
    }

    public String rewrite(String question, List<String> history, LlmOverride override,
                          CancellationSignal cancellation) {
        if (!enabled || question == null || question.isBlank()) {
            return question == null ? "" : question;
        }
        // 单轮无历史上下文时无需指代消解，直接返回原问题避免额外一次模型往返
        if (history == null || history.isEmpty()) {
            return question;
        }
        if (cancellation.isCancelled()) return question;
        try {
            String prompt = buildRewritePrompt(question, history);
            ModelPort effectiveModels = cancellation.executionControl() != null
                    ? new BudgetedModelPort(modelPort, cancellation.executionControl())
                    : modelPort;
            String rewritten = effectiveModels.generate(rewriteConfig(override),
                    List.of(ModelMessage.builder().role("user").content(prompt).build()), cancellation);
            if (rewritten == null || rewritten.isBlank()) {
                return question;
            }
            String normalized = rewritten.trim();
            // 明显异常的改写结果（过长/多行）直接弃用
            if (normalized.length() > question.length() * 3 || normalized.contains("\n")) {
                log.warn("[Rewrite] 改写结果异常，弃用: '{}'", normalized);
                return question;
            }
            log.info("[Rewrite] '{}' → '{}'", question, normalized);
            return normalized;
        } catch (ExecutionControl.LimitExceeded limit) {
            throw limit;
        } catch (Exception e) {
            log.warn("[Rewrite] 改写失败，降级用原问题: {}", e.getMessage());
            return question;
        }
    }

    private String buildRewritePrompt(String question, List<String> history) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是检索查询改写器。把用户的追问改写成不依赖上下文、可独立用于向量检索的完整查询。\n");
        if (history != null && !history.isEmpty()) {
            sb.append("\n最近对话：\n");
            for (String line : history) {
                sb.append(truncate(line)).append('\n');
            }
        }
        sb.append("\n用户问题：").append(question).append('\n');
        sb.append("要求：只输出改写后的查询本身，不要解释，不要换行，不要加引号。");
        return sb.toString();
    }

    private String truncate(String line) {
        return line.length() <= MAX_HISTORY_CHARS ? line : line.substring(0, MAX_HISTORY_CHARS) + "…";
    }

    private ModelConfig rewriteConfig(LlmOverride override) {
        return ModelConfig.builder()
                .model(override == null ? model : override.modelOrDefault(model))
                .temperature(0.0)
                .maxTokens(100)
                .systemPrompt("你是检索查询改写器，只输出改写后的查询文本。")
                .baseUrl(override == null ? null : override.baseUrl())
                .apiKey(override == null ? null : override.apiKey())
                .build();
    }
}

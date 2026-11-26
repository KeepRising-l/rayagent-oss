package cn.ray.domain.agent.service.execution;

import java.time.Duration;
import java.util.Objects;

/** 单次统一执行的调用与时间预算，模型用量仍以供应商实际返回为准。 */
public record ExecutionLimits(int maxModelCalls, int maxToolCalls, Duration timeout) {
    public ExecutionLimits {
        Objects.requireNonNull(timeout, "timeout");
        if (maxModelCalls < 1 || maxToolCalls < 0 || timeout.toMillis() < 1) {
            throw new IllegalArgumentException("模型调用上限和执行超时必须为正数，工具调用上限不能为负数");
        }
    }
    public static ExecutionLimits defaults() { return new ExecutionLimits(10, 6, Duration.ofSeconds(90)); }
}

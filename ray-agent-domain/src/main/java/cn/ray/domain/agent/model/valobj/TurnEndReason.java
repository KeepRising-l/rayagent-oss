package cn.ray.domain.agent.model.valobj;

/**
 * Agent 步骤执行结果；外层循环据此决定结束、工具续步或截断续写。
 */
public abstract class TurnEndReason {

    /** 工具结果已经写回历史，可以进入下一次模型调用。 */
    public static class ToolsCompleted extends TurnEndReason {}
    
    /**
     * 正常完成（模型无需更多工具调用）
     */
    public static class Completed extends TurnEndReason {}
    
    /**
     * 输出被 token 上限截断
     */
    public static class MaxTokens extends TurnEndReason {}
    
    /**
     * 用户取消
     */
    public static class Aborted extends TurnEndReason {
        private final String reason;
        public Aborted(String reason) { this.reason = reason; }
        public String reason() { return reason; }
    }
    
    /**
     * 执行出错
     */
    public static class Error extends TurnEndReason {
        private final String message;
        private final String code;
        public Error(String message, String code) {
            this.message = message;
            this.code = code;
        }
        public String message() { return message; }
        public String code() { return code; }
    }
    
    /**
     * 被阻塞
     */
    public static class Blocked extends TurnEndReason {
        private final String reason;
        public Blocked(String reason) { this.reason = reason; }
        public String reason() { return reason; }
    }
}

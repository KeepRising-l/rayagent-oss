package cn.ray.application.agent.model;

/** 已由入口确认身份的聊天输入，不依赖 HTTP DTO。 */
public record ChatCommand(long userId, String message, String mode, String sessionId, boolean fastReply,
                          java.util.List<String> attachmentIds) {
    public ChatCommand(long userId, String message, String mode, String sessionId, boolean fastReply) {
        this(userId, message, mode, sessionId, fastReply, java.util.List.of());
    }
    public ChatCommand { attachmentIds = attachmentIds == null ? java.util.List.of() : java.util.List.copyOf(attachmentIds); }
}

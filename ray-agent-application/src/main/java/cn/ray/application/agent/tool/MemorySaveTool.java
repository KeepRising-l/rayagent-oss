package cn.ray.application.agent.tool;

import cn.ray.application.agent.memory.MemoryRepository;
import cn.ray.application.agent.memory.MemoryService;

import cn.ray.domain.agent.model.valobj.ToolContext;
import cn.ray.domain.agent.service.tool.Tool;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 只在当前请求明确要求保存记忆时注册，内容授权来自原始用户消息。 */
public final class MemorySaveTool implements Tool {
    private static final Pattern REQUEST = Pattern.compile(
            "^(?:请帮我|请|帮我)?\\s*(?:记住|记一下|记下来|remember)[，,:：\\s]*(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final MemoryService memories;
    private final long userId;
    private final long sessionId;
    private final String authorizedContent;
    private final AtomicReference<MemoryRepository.Entry> saved = new AtomicReference<>();

    public MemorySaveTool(MemoryService memories, long userId, long sessionId, String authorizedContent) {
        this.memories = memories;
        this.userId = userId;
        this.sessionId = sessionId;
        this.authorizedContent = MemoryService.validate(authorizedContent);
    }

    public static String requestedContent(String message) {
        if (message == null) return null;
        Matcher matcher = REQUEST.matcher(message.trim());
        return matcher.matches() ? matcher.group(1).trim() : null;
    }

    public MemoryRepository.Entry saved() { return saved.get(); }
    @Override public String name() { return "memory_save"; }
    @Override public String description() { return "保存用户在本次请求中明确要求记住的内容，必须原文传入，不保存普通聊天推测"; }
    @Override public Map<String, Object> parameterSchema() {
        return Map.of("type", "object", "properties", Map.of("content", Map.of("type", "string")),
                "required", List.of("content"));
    }
    @Override public String execute(String arguments, ToolContext context) {
        try {
            if (context.getUserId() == null || context.getUserId() != userId) {
                throw new IllegalArgumentException("没有记忆操作权限");
            }
            String proposed = MemoryService.validate(JSON.readTree(arguments).path("content").asText());
            if (!authorizedContent.equals(proposed)) throw new IllegalArgumentException("只能保存用户明确授权的原文");
            MemoryRepository.Entry entry = memories.save(userId, proposed, sessionId);
            saved.set(entry);
            return JSON.writeValueAsString(Map.of("saved", true, "id", entry.id()));
        } catch (Exception e) {
            return "{\"saved\":false,\"error\":\"记忆未保存，请检查授权内容或通过记忆管理操作\"}";
        }
    }
}

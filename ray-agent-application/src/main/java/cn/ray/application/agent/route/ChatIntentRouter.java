package cn.ray.application.agent.route;

import cn.ray.application.agent.tool.MemorySaveTool;
import cn.ray.application.agent.context.ConversationState;

import cn.ray.application.agent.model.LlmOverride;
import cn.ray.domain.agent.service.execution.CancellationSignal;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** 服务端仅决定权限与私有范围；公开问题的检索需求由同一 ReAct 按语义判断。 */
public class ChatIntentRouter {
    private static final int MAX_SCOPE_LOOKBACK = 6;
    private static final Pattern SINGLE_OBJECT = Pattern.compile("(它|这个|这篇|这份|这段)");
    private static final Pattern PRIVATE_SOURCE = Pattern.compile(
            "(?is)(我的笔记|我的文档|我的知识库|已上传|上传的|本地知识库|这篇文档|这份文档|这篇笔记|这份笔记|使用知识库|用知识库|从知识库|根据知识库|切换.{0,4}知识库)");
    private static final Pattern OFFLINE = Pattern.compile(
            "(?is)(不要联网|不用联网|无需联网|不需要联网|禁止联网|不要搜索|不用搜索|无需搜索|离线回答|离线示例|离线模板|do not (?:search|browse)|without (?:web search|browsing))");
    private static final Pattern PUBLIC_SOURCE = Pattern.compile(
            "(?is)(联网|网上|上网|互联网|web search|browse the web|https?://|www\\.|官网|官方网站|官方文档|API\\s*文档|参考链接|资料来源|github|official documentation)"
                    + "|\\b(?:[a-z0-9-]+\\.)+(?:com|cn|org|net|io|dev|edu|gov)(?:[/:\\s]|$)");
    /** 识别省略式追问，避免把“这个周末”“明天帮我……”等独立问题继承为知识库范围。 */
    private static final Pattern FOLLOWUP = Pattern.compile(
            "(?is)(?:(?:那|那么)[，,\\s]*)?(?:"
                    + "(?:继续|接着)(?:(?:讲|解释|整理|展开|联网|查证).*)?"
                    + "|第[一二三四五六七八九十百零两0-9]+[章节部分份篇].*"
                    + "|(?:把)?(?:它|这个|这篇|这份|这段|上述内容|上面的内容)(?:呢|的.*|里.*|中.*|再.*|展开.*|联网.*|搜索.*|解释.*)"
                    + "|(?:它|这篇|这份|这段|上述内容|上面的内容)(?:是.*|有.*|怎么.*|如何.*|为什么.*|讲.*|说.*|提到.*|包含.*|支持.*)"
                    + "|(?:再)?(?:详细一点|展开说说|举个例子|换个例子)"
                    + "|(?:还有|然后|为什么|明天|后天)呢|还有吗|continue|tell me more)[。.!！?？\\s]*"
                    + "|(?is)(?:那|那么)[，,\\s]*[^，,。.!！?？\\n]{1,24}呢[。.!！?？\\s]*");

    public enum Route { DIRECT, AUTO, AGENT, KNOWLEDGE, CLARIFY }
    public record Decision(Route route, String reason) {}

    /** 信息来源与联网限制分别解析，禁止联网也可以继续读取已授权的知识库。 */
    private record SourceIntent(boolean knowledge, boolean online, boolean offline) {}

    private final cn.ray.application.admin.service.SystemConfigService systemConfigService;

    public ChatIntentRouter() {
        this(null);
    }

    public ChatIntentRouter(cn.ray.application.admin.service.SystemConfigService systemConfigService) {
        this.systemConfigService = systemConfigService;
    }

    public boolean isMemoryToolDisabled() {
        return systemConfigService != null && !systemConfigService.isToolEnabled("memory_save");
    }

    public Decision route(String mode, String message, LlmOverride llm, CancellationSignal cancellation) {
        return route(mode, message, llm, cancellation, List.of());
    }

    /** precedingQuestions 按新到旧排列，仅接收当前会话内已授权的用户消息。 */
    public Decision route(String mode, String message, LlmOverride llm, CancellationSignal cancellation,
                          List<String> precedingQuestions) {
        return route(mode, message, llm, cancellation, precedingQuestions, null);
    }

    public Decision route(String mode, String message, LlmOverride llm, CancellationSignal cancellation,
                          List<String> precedingQuestions, ConversationState previous) {
        if (cancellation.isCancelled()) throw new java.util.concurrent.CancellationException("请求已取消");
        String selected = mode == null ? "agent" : mode.toLowerCase(Locale.ROOT);
        if (!List.of("agent", "kb", "auto", "direct").contains(selected)) {
            throw new IllegalArgumentException("不支持的问答模式");
        }
        if (message == null || message.isBlank()) throw new IllegalArgumentException("message 不能为空");
        // 明确的保存操作独立于问答模式；仅注册记忆工具，不开放联网工具（若记忆工具被停用则按常规模式路由）。
        if (!isMemoryToolDisabled() && MemorySaveTool.requestedContent(message) != null) return new Decision(Route.AGENT, "explicit_memory");
        if (("kb".equals(selected) || "auto".equals(selected)) && previous != null
                && previous.isDocumentSelection(message)) {
            return previous.selectedDocument(message) != null ? new Decision(Route.KNOWLEDGE, "object_selected")
                    : new Decision(Route.CLARIFY, "object_ambiguous");
        }
        if (("kb".equals(selected) || "auto".equals(selected)) && previous != null
                && previous.source() == ConversationState.Source.KNOWLEDGE
                && previous.documents().size() > 1 && refersToSingleObject(message)) {
            return new Decision(Route.CLARIFY, "object_ambiguous");
        }
        if ("kb".equals(selected)) return new Decision(Route.KNOWLEDGE, "manual");
        if ("direct".equals(selected)) return new Decision(Route.DIRECT, "manual");
        SourceIntent intent = sourceIntent(message);
        if ("agent".equals(selected)) {
            // 手动 Agent 仍不自动读知识库；用户的禁止联网要求必须收紧本轮工具权限。
            return intent.offline() ? new Decision(Route.DIRECT, "explicit_offline")
                    : new Decision(Route.AGENT, "manual");
        }
        if (intent.knowledge()) {
            if (intent.online() && !intent.offline()) return new Decision(Route.CLARIFY, "scope_ambiguous");
            return new Decision(Route.KNOWLEDGE, intent.offline() ? "explicit_offline" : "explicit_knowledge");
        }
        Decision inherited = null;
        if (isFollowup(message)) {
            inherited = previous == null ? inheritedScope(precedingQuestions, intent.offline())
                    : inheritedScope(previous, intent.offline());
        }
        if (intent.online() && !intent.offline()) {
            // “继续联网查证”仍指向上一份私人材料，需确认范围；独立的来源切换可正常进入 AUTO。
            if (inherited != null && (inherited.route() == Route.KNOWLEDGE || inherited.route() == Route.CLARIFY)) {
                return new Decision(Route.CLARIFY, "scope_ambiguous");
            }
            return new Decision(Route.AUTO, "explicit_online");
        }
        if (inherited != null) return inherited;
        if (intent.offline()) return new Decision(Route.DIRECT, "explicit_offline");
        return new Decision(Route.AUTO, "semantic_auto");
    }

    private Decision inheritedScope(ConversationState previous, boolean offline) {
        return switch (previous.source()) {
            case KNOWLEDGE -> {
                if ("object_ambiguous".equals(previous.clarification())) yield new Decision(Route.CLARIFY, "object_ambiguous");
                if (previous.route() == Route.CLARIFY && !offline) yield new Decision(Route.CLARIFY, "scope_ambiguous");
                yield new Decision(Route.KNOWLEDGE, "structured_scope");
            }
            case PUBLIC -> new Decision(offline ? Route.DIRECT : Route.AUTO, "structured_scope");
            case GENERAL -> new Decision(Route.DIRECT, "structured_scope");
            case ATTACHMENT -> new Decision(Route.CLARIFY, "attachment_scope");
            case MEMORY -> null;
        };
    }

    public static boolean refersToSingleObject(String message) {
        return isFollowup(message) && SINGLE_OBJECT.matcher(message).find();
    }

    /** 只回溯同一话题中的省略追问，遇到独立问题或记忆写入即停止，不借旧话题扩大范围。 */
    private Decision inheritedScope(List<String> questions, boolean offline) {
        boolean onlineFollowup = false;
        for (String previous : questions.stream().limit(MAX_SCOPE_LOOKBACK).toList()) {
            if (previous == null || previous.isBlank() || MemorySaveTool.requestedContent(previous) != null) break;
            SourceIntent intent = sourceIntent(previous);
            // 新一轮已要求联网时，更早的离线限制不覆盖它；当前轮的离线限制始终优先。
            offline = offline || (!onlineFollowup && intent.offline());
            if (intent.knowledge()) {
                return new Decision((onlineFollowup || intent.online()) && !offline
                        ? Route.CLARIFY : Route.KNOWLEDGE, "followup_scope");
            }
            if (intent.online() && !intent.offline()) {
                if (!isFollowup(previous)) return new Decision(offline ? Route.DIRECT : Route.AUTO, "followup_scope");
                onlineFollowup = true;
            }
            if (!isFollowup(previous)) {
                return offline ? new Decision(Route.DIRECT, "followup_scope") : null;
            }
        }
        if (offline) return new Decision(Route.DIRECT, "followup_scope");
        return onlineFollowup ? new Decision(Route.AUTO, "followup_scope") : null;
    }

    private static SourceIntent sourceIntent(String message) {
        return new SourceIntent(PRIVATE_SOURCE.matcher(message).find(), PUBLIC_SOURCE.matcher(message).find(),
                OFFLINE.matcher(message).find());
    }

    /** 供范围继承和知识库查询补全共用，避免两个阶段对同一追问作出不同判断。 */
    public static boolean isFollowup(String message) {
        if (message == null || message.length() > 100) return false;
        String text = OFFLINE.matcher(message).replaceAll("").strip().replaceFirst("^[，,。.!！?？\\s]+", "");
        return FOLLOWUP.matcher(text).matches();
    }
}

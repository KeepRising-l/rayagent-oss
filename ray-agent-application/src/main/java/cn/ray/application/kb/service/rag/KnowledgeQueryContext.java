package cn.ray.application.kb.service.rag;

import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.agent.context.ConversationState;
import cn.ray.application.agent.tool.MemorySaveTool;
import cn.ray.application.session.model.MessageEntity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 为省略式追问构造检索输入。调用方提供按新到旧排序、已完成且已授权的用户问题。 */
public final class KnowledgeQueryContext {
    private static final int MAX_PRECEDING_QUESTIONS = 6;
    private static final int MAX_ANCHOR_CODE_POINTS = 512;

    /** retrievalQuery 为 null 时沿用本轮原问题，anchorMessageId 用于定位补全依据。 */
    public record Resolved(String retrievalQuery, Long anchorMessageId) {}

    private KnowledgeQueryContext() {}

    public static Resolved resolve(String question, List<MessageEntity> preceding) {
        return resolve(question, preceding, null);
    }

    public static Resolved resolve(String question, List<MessageEntity> preceding, ConversationState previous) {
        var selected = previous == null ? null : previous.selectedDocument(question);
        if (!ChatIntentRouter.isFollowup(question) && selected == null) return new Resolved(null, null);
        if (previous != null) {
            if (previous.source() != ConversationState.Source.KNOWLEDGE || previous.topic() == null) {
                return new Resolved(null, null);
            }
            var parts = new ArrayList<String>();
            parts.add(previous.topic().question());
            var document = previous.retrievalDocument(question);
            if (document != null) parts.add("【当前资料】" + document.title());
            parts.addAll(previous.topic().followups());
            parts.add(question);
            return new Resolved(String.join("\n", parts), previous.topic().messageId());
        }
        List<String> context = new ArrayList<>();
        for (MessageEntity item : preceding.stream().limit(MAX_PRECEDING_QUESTIONS).toList()) {
            String content = item.getContent();
            if (MemorySaveTool.requestedContent(content) != null) break;
            context.add(truncate(content));
            if (!ChatIntentRouter.isFollowup(content)) {
                // 保留从主题问题到当前追问的顺序，中间“第二章”等限定也参与检索。
                Collections.reverse(context);
                context.add(question);
                return new Resolved(String.join("\n", context), item.getId());
            }
        }
        // 只有“继续”等省略句时缺少可靠主题，原问题交给既有检索与未命中处理。
        return new Resolved(null, null);
    }

    private static String truncate(String text) {
        int points = text.codePointCount(0, text.length());
        return points <= MAX_ANCHOR_CODE_POINTS ? text
                : text.substring(0, text.offsetByCodePoints(0, MAX_ANCHOR_CODE_POINTS));
    }
}

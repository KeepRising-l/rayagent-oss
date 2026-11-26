package cn.ray.application.agent.context;

import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.agent.tool.MemorySaveTool;
import cn.ray.application.kb.service.rag.KnowledgeQueryContext;
import cn.ray.application.session.model.MessageEntity;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.regex.Pattern;

/** 已完成回答的来源边界与当前主题。信息由服务端生成，文档读取继续由授权端口校验。 */
public record ConversationState(int version, long userMessageId, String scopeTag, Source source,
                                ChatIntentRouter.Route route, Topic topic, List<Document> documents,
                                Document currentDocument, String clarification) {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 用户问题随写入标记新格式，失败且无回答时也能阻止旧文本回退。 */
    public static final String PENDING_MARKER = "{\"version\":1,\"status\":\"PENDING\"}";
    private static final int MAX_DOCUMENTS = 20;
    private static final Pattern DOCUMENT_SELECTION = Pattern.compile("^第([一二三四五六七八九十0-9]+)(?:份|篇)(?:文档|资料|笔记)?[。.!！?？]*$");
    private static final List<String> ORDINALS = List.of("一", "二", "三", "四", "五", "六", "七", "八", "九", "十",
            "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十");
    public enum Source { KNOWLEDGE, PUBLIC, GENERAL, ATTACHMENT, MEMORY }

    /** 主问题最多 512 字，保留最近五次追问限定，长对话无需重新从用户文本猜主题。 */
    public record Topic(long messageId, String question, List<String> followups) {
        public Topic {
            if (messageId < 1 || question == null || question.isBlank()
                    || question.codePointCount(0, question.length()) > 512 || followups == null || followups.size() > 5) {
                throw new IllegalArgumentException("主题快照不合法");
            }
            followups = List.copyOf(followups);
            if (followups.stream().anyMatch(text -> text.isBlank() || text.length() > 100)) {
                throw new IllegalArgumentException("追问快照不合法");
            }
        }
        Topic append(String question) {
            var next = new ArrayList<>(followups);
            next.add(question);
            return new Topic(messageId, this.question, next.subList(Math.max(0, next.size() - 5), next.size()));
        }
    }
    public record Document(long id, String title) {
        public Document {
            if (id < 1 || title == null || title.codePointCount(0, title.length()) > 128) {
                throw new IllegalArgumentException("资料快照不合法");
            }
        }
    }
    public ConversationState {
        if (version != 1 || userMessageId < 1 || scopeTag == null || scopeTag.length() > 512
                || source == null || route == null || documents == null || documents.size() > MAX_DOCUMENTS
                || (topic != null && topic.messageId() > userMessageId)
                || (clarification != null && !List.of("object_ambiguous", "attachment_scope", "scope_ambiguous").contains(clarification))) {
            throw new IllegalArgumentException("会话状态快照不合法");
        }
        documents = List.copyOf(documents);
    }
    public static String scope(String scopeTag) {
        return scopeTag == null || scopeTag.isBlank() ? "ALL" : scopeTag;
    }
    public static ConversationState read(String value) {
        if (value == null || value.isBlank() || value.length() > 32768) return null;
        try { return JSON.readValue(value, ConversationState.class); }
        catch (Exception invalid) { return null; }
    }
    public String json() {
        try { return JSON.writeValueAsString(this); }
        catch (Exception failure) { throw new IllegalStateException("会话状态序列化失败", failure); }
    }
    /** 澄清后支持按文档标题或“第1份 / 第一份”选择上一轮列出的对象。 */
    public Document selectedDocument(String message) {
        if (message == null || route != ChatIntentRouter.Route.CLARIFY || source != Source.KNOWLEDGE || documents.isEmpty()) return null;
        String text = selectionText(message);
        var named = documents.stream().filter(document -> document.title().equals(text)).toList();
        if (named.size() == 1) return named.get(0);
        var matcher = DOCUMENT_SELECTION.matcher(text);
        if (!matcher.matches()) return null;
        String number = matcher.group(1);
        int index = ORDINALS.indexOf(number);
        if (index < 0) {
            try { index = Integer.parseInt(number) - 1; }
            catch (NumberFormatException invalid) { return null; }
        }
        return index >= 0 && index < documents.size() ? documents.get(index) : null;
    }
    public boolean isDocumentSelection(String message) {
        if (message == null || route != ChatIntentRouter.Route.CLARIFY || source != Source.KNOWLEDGE || documents.isEmpty()) return false;
        String text = selectionText(message);
        return DOCUMENT_SELECTION.matcher(text).matches() || documents.stream().anyMatch(document -> document.title().equals(text));
    }
    private static String selectionText(String text) {
        return text.strip().replaceAll("^[《「]|[》」]$", "");
    }
    /** 确认选择或单文档追问才可收窄检索，独立问题继续使用当前知识库范围。 */
    public Document retrievalDocument(String question) {
        var selected = selectedDocument(question);
        if (selected != null) return selected;
        if (source != Source.KNOWLEDGE || !ChatIntentRouter.isFollowup(question)) return null;
        if (currentDocument != null) return currentDocument;
        return documents.size() == 1 ? documents.get(0) : null;
    }
    public ConversationState clarification(String reason) {
        return new ConversationState(version, userMessageId, scopeTag, source, route, topic, documents, currentDocument, reason);
    }

    /** 每轮显式模式与来源决定本轮边界，只有同源追问继承对象，独立问题建立新主题。 */
    public static ConversationState plan(long userMessageId, String scopeTag, String question,
                                         ChatIntentRouter.Route route, boolean attachment,
                                         ConversationState previous, List<MessageEntity> preceding) {
        Source source;
        if (MemorySaveTool.requestedContent(question) != null) source = Source.MEMORY;
        else if (attachment) source = Source.ATTACHMENT;
        else source = switch (route) {
            case KNOWLEDGE -> Source.KNOWLEDGE;
            case AUTO, AGENT -> Source.PUBLIC;
            case DIRECT -> Source.GENERAL;
            case CLARIFY -> previous != null && previous.source() == Source.ATTACHMENT
                    ? Source.ATTACHMENT : Source.KNOWLEDGE;
        };
        Topic topic = null;
        List<Document> documents = List.of();
        Document currentDocument = null;
        Document selected = previous == null ? null : previous.selectedDocument(question);
        if (source != Source.MEMORY) {
            if (previous != null && previous.isDocumentSelection(question) && source == Source.KNOWLEDGE) {
                if (previous.topic() != null) topic = previous.topic().append(truncate(question, 50));
                documents = selected == null ? previous.documents() : List.of(selected);
                currentDocument = selected == null ? previous.currentDocument() : selected;
            } else if (!ChatIntentRouter.isFollowup(question)) {
                topic = new Topic(userMessageId, truncate(question, 512), List.of());
            } else if (previous != null) {
                boolean sameTopic = source == previous.source()
                        || (publicTopic(source) && publicTopic(previous.source()));
                if (sameTopic) {
                    if (previous.topic() != null) topic = previous.topic().append(question);
                    documents = previous.documents();
                    currentDocument = previous.currentDocument();
                }
            } else {
                // 兼容尚未存快照的旧对话，使用既有有界主题定位规则完成一次迁移。
                var resolved = KnowledgeQueryContext.resolve(question, preceding);
                if (resolved.anchorMessageId() != null) {
                    var qualifiers = new ArrayList<String>();
                    for (MessageEntity item : preceding) {
                        if (Objects.equals(item.getId(), resolved.anchorMessageId())) {
                            Collections.reverse(qualifiers);
                            qualifiers.add(question);
                            topic = new Topic(item.getId(), truncate(item.getContent(), 512),
                                    qualifiers.subList(Math.max(0, qualifiers.size() - 5), qualifiers.size()));
                            break;
                        }
                        qualifiers.add(item.getContent());
                    }
                }
            }
        }
        return new ConversationState(1, userMessageId, scope(scopeTag), source, route, topic, documents, currentDocument, null);
    }

    private static boolean publicTopic(Source source) {
        return source == Source.PUBLIC || source == Source.GENERAL;
    }
    /** 引用取自本轮实际结果，检索未命中会清空上轮引用；澄清期间保留待确认对象。 */
    public ConversationState completed(List<CitationAssembler.Citation> citations) {
        if (route == ChatIntentRouter.Route.CLARIFY || scopeTag.startsWith("document:")) return this;
        var actual = new LinkedHashMap<Long, Document>();
        for (var item : citations) {
            if (item.documentId() != null && item.documentId() > 0) {
                actual.putIfAbsent(item.documentId(), new Document(item.documentId(), truncate(item.documentTitle(), 128)));
            }
            if (actual.size() == MAX_DOCUMENTS) break;
        }
        var cited = List.copyOf(actual.values());
        // 单篇命中更新当前文档；未命中保留已有锚点以便继续追问；多篇命中清空旧单篇粘滞锚点，交由多文档路由/澄清处理。
        Document current = cited.size() == 1 ? cited.get(0) : (cited.isEmpty() ? currentDocument : null);
        return new ConversationState(version, userMessageId, scopeTag, source, route, topic, cited, current, clarification);
    }
    public ConversationState document(long id, String title) {
        var document = new Document(id, truncate(title, 128));
        return new ConversationState(version, userMessageId, scopeTag, source, route, topic,
                List.of(document), document, clarification);
    }
    static String truncate(String text, int maxPoints) {
        if (text == null) return "";
        return text.codePointCount(0, text.length()) <= maxPoints ? text
                : text.substring(0, text.offsetByCodePoints(0, maxPoints));
    }
}

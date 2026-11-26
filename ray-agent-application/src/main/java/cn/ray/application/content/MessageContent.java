package cn.ray.application.content;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;

/** Explicit, versioned data protocol; never evaluates a model expression or template. */
public final class MessageContent {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern FENCE = Pattern.compile("^```ray-content[ \\t]*\\r?\\n([\\s\\S]*?)^```[ \\t]*(?:\\r?\\n|$)", Pattern.MULTILINE);
    private MessageContent() {}

    public static final String PROMPT = """

        回答展示能力：默认使用 Markdown。需要图示/交互时，可在回答中加入独立的 ```ray-content 代码围栏，
        内部必须是 JSON：{"version":1,"blocks":[...]}。最多40块，每块id为唯一英文数字下划线短横线（最多64字）。
        白名单字段示例（仅按问题需要使用，不要每次输出全部）：
        {"id":"m","type":"markdown","text":"正文 Markdown"}
        {"id":"d","type":"diagram","title":"流程","nodes":[{"id":"a","label":"开始"},{"id":"b","label":"结束"}],"edges":[{"from":"a","to":"b","label":"执行"}]}
        {"id":"p","type":"progress","label":"掌握程度","value":50,"basis":"estimate","description":"仅为主观估计"}
        {"id":"q","type":"quiz","question":"问题","options":[{"id":"a","label":"选项A"},{"id":"b","label":"选项B"}]}
        {"id":"t","type":"timeline","title":"耗时对比","basis":"estimate","phases":[{"label":"检索A","durationMs":2000},{"label":"检索B","durationMs":3000}]}
        {"id":"s","type":"slider_demo","label":"数组乘法","min":0,"max":5,"step":1,"value":1,"operation":"multiply","values":[1,2,3]}
        {"id":"h","type":"html_preview","title":"交互演示","html":"<h1>示例</h1>"}
        image字段url/alt；image_gallery字段images:[{url,alt}]；link_card字段url/title/description，可选thumbnail。
        图片、图集、缩略图只能引用用户或实际工具返回的图片URL；禁止虚构图片生成能力或图片地址。
        用户要求搜索图片时，调用web_search并设includeImages=true。只引用结果images中的真实图片；没有图片时如实说明。
        系统会从真实工具结果添加图集与折叠参考来源，不必重复生成图片块、链接卡片或摘录。
        URL仅允许绝对http/https。progress数值0到100；主观评估必须basis=estimate，确有测量数据才能measured。
        timeline为全部顺序执行与全部同时开始的对比，durationMs非负且不超过3600000。
        slider仅支持multiply/add，范围-100到100，数组最多24项、每项-1000到1000；禁止表达式。
        quiz只输出题目与选项，不输出提交状态或伪造评分。HTML仅在隔离沙箱运行，不依赖外部网络。
        """;

    public record Located(String id, ObjectNode block, int start, int end, ObjectNode envelope) {}

    public static List<Located> blocks(String source) {
        if (source == null || source.length() > 300000) return List.of();
        var matcher = FENCE.matcher(source);
        List<Located> result = new ArrayList<>();
        int part = 0;
        while (matcher.find()) {
            try {
                JsonNode root = JSON.readTree(matcher.group(1));
                if (!root.isObject() || !root.path("version").isIntegralNumber() || root.path("version").asInt() != 1
                        || !array(root.path("blocks"), 1, 40) || matcher.group(1).length() > 240000) { part++; continue; }
                Set<String> ids = new HashSet<>();
                for (JsonNode b : root.path("blocks")) {
                    if (valid(b) && ids.add(b.path("id").asText())) result.add(new Located("part" + part + "-" + b.path("id").asText(), (ObjectNode)b, matcher.start(), matcher.end(), (ObjectNode)root));
                }
            } catch (Exception ignored) { /* Keep original text on invalid JSON. */ }
            part++;
        }
        return result;
    }

    public static boolean valid(JsonNode b) {
        if (b == null || !b.isObject() || !id(b.path("id"))) return false;
        return switch (b.path("type").asText()) {
            case "markdown" -> text(b.path("text"), 60000);
            case "html_preview" -> text(b.path("html"), 60000) && optionalText(b, "title", 500);
            case "image" -> image(b);
            case "image_gallery" -> array(b.path("images"), 1, 12) && every(b.path("images"), MessageContent::image);
            case "link_card" -> url(b.path("url")) && text(b.path("title"), 500) && optionalText(b, "description", 2000) && (!b.hasNonNull("thumbnail") || url(b.path("thumbnail")))
                    && (!b.hasNonNull("source") || "web_search".equals(b.path("source").asText()));
            case "progress" -> text(b.path("label"), 500) && num(b.path("value"), 0, 100) && basis(b) && optionalText(b, "description", 2000);
            case "quiz" -> quiz(b);
            case "timeline" -> text(b.path("title"), 500) && basis(b) && array(b.path("phases"), 1, 12)
                    && every(b.path("phases"), p -> text(p.path("label"), 500) && num(p.path("durationMs"), 0, 3600000))
                    && stream(b.path("phases")).anyMatch(p -> p.path("durationMs").asDouble() > 0);
            case "slider_demo" -> text(b.path("label"), 500) && Set.of("multiply", "add").contains(b.path("operation").asText())
                    && num(b.path("min"), -100, 100) && num(b.path("max"), -100, 100) && b.path("max").asDouble() > b.path("min").asDouble()
                    && num(b.path("step"), .01, b.path("max").asDouble() - b.path("min").asDouble())
                    && num(b.path("value"), b.path("min").asDouble(), b.path("max").asDouble())
                    && array(b.path("values"), 1, 24) && every(b.path("values"), n -> num(n, -1000, 1000));
            case "diagram" -> diagram(b);
            default -> false;
        };
    }
    private static boolean quiz(JsonNode b) {
        if (!text(b.path("question"), 2000) || !array(b.path("options"), 2, 8)) return false;
        Set<String> ids = new HashSet<>();
        if (!every(b.path("options"), o -> id(o.path("id")) && text(o.path("label"), 1000) && ids.add(o.path("id").asText()))) return false;
        return (!b.hasNonNull("selectedOptionId") || ids.contains(b.path("selectedOptionId").asText()))
                && (!b.hasNonNull("submitted") || b.path("submitted").isBoolean())
                && (!b.path("submitted").asBoolean() || b.hasNonNull("selectedOptionId"));
    }
    private static boolean diagram(JsonNode b) {
        if (!text(b.path("title"), 500) || !array(b.path("nodes"), 1, 24) || !array(b.path("edges"), 0, 48)) return false;
        Set<String> ids = new HashSet<>();
        return every(b.path("nodes"), n -> id(n.path("id")) && text(n.path("label"), 120) && ids.add(n.path("id").asText()))
                && every(b.path("edges"), e -> ids.contains(e.path("from").asText()) && ids.contains(e.path("to").asText()) && optionalText(e, "label", 120));
    }
    private static boolean text(JsonNode n, int max) { return n.isTextual() && !n.asText().isEmpty() && n.asText().length() <= max; }
    private static boolean optionalText(JsonNode n, String key, int max) { return !n.hasNonNull(key) || text(n.path(key), max); }
    private static boolean id(JsonNode n) { return text(n, 64) && n.asText().matches("[a-zA-Z0-9_-]+"); }
    private static boolean num(JsonNode n, double min, double max) { return n.isNumber() && Double.isFinite(n.asDouble()) && n.asDouble() >= min && n.asDouble() <= max; }
    private static boolean basis(JsonNode n) { return Set.of("estimate", "measured").contains(n.path("basis").asText()); }
    private static boolean array(JsonNode n, int min, int max) { return n.isArray() && n.size() >= min && n.size() <= max; }
    private static boolean every(JsonNode n, java.util.function.Predicate<JsonNode> p) { return stream(n).allMatch(p); }
    private static java.util.stream.Stream<JsonNode> stream(JsonNode n) { return java.util.stream.StreamSupport.stream(n.spliterator(), false); }
    private static boolean image(JsonNode n) { return url(n.path("url")) && text(n.path("alt"), 500); }
    private static boolean url(JsonNode n) {
        if (!text(n, 2048) || n.asText().matches("(?s).*[\\s\\p{Cntrl}].*")) return false;
        try { URI uri = URI.create(n.asText()); return uri.getHost() != null && uri.getUserInfo() == null && Set.of("http", "https").contains(uri.getScheme().toLowerCase(Locale.ROOT)); }
        catch (Exception e) { return false; }
    }

    /** Generated quiz state cannot impersonate a persisted user submission. */
    public static String prepareGenerated(String source) {
        String result = source == null ? "" : source;
        var located = blocks(result);
        Set<Integer> changed = new HashSet<>();
        for (int i = located.size() - 1; i >= 0; i--) {
            var l = located.get(i);
            if (!changed.add(l.start())) continue;
            boolean dirty = false;
            for (var b : l.envelope().path("blocks")) if ("quiz".equals(b.path("type").asText()) && b.isObject()) {
                dirty |= b.has("submitted") || b.has("selectedOptionId");
                ((ObjectNode)b).remove(List.of("submitted", "selectedOptionId"));
            }
            if (dirty) result = replace(result, l);
        }
        return result;
    }
    public static String replace(String source, Located l) {
        return source.substring(0, l.start()) + "```ray-content\n" + l.envelope() + "\n```\n" + source.substring(l.end());
    }
    public static String fence(List<Map<String, Object>> blocks) {
        try { return "\n\n```ray-content\n" + JSON.writeValueAsString(Map.of("version", 1, "blocks", blocks)) + "\n```\n"; }
        catch (Exception e) { return ""; }
    }
}

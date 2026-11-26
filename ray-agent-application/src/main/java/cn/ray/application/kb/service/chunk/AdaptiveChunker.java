package cn.ray.application.kb.service.chunk;

import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 自适应分块器 - RAG V2 核心模块
 *
 * <p>根据文档类型使用不同分块策略：
 * - Markdown：按章节层级切分，保留面包屑（无标题时自动回退段落切分；超长章节二次切分并保留面包屑）
 * - FAQ：按 Q&A 对切分
 * - Code：按函数/类边界切分
 * - PlainText：动态 chunk size
 */
@Slf4j
public class AdaptiveChunker {

    // Markdown 标题
    private static final Pattern MD_HEADING = Pattern.compile("^(#+)\\s+(.+)$", Pattern.MULTILINE);
    // FAQ 问题
    private static final Pattern FAQ_QUESTION = Pattern.compile("^(?:[Qq]\\d*[:：]?|问[:：])\\s*(.+)$", Pattern.MULTILINE);
    // Markdown 单章节最大字符数阈值（超出后按段落/窗口二次切分并保留同级面包屑）
    private static final int MAX_SECTION_CHARS = 800;
    private static final int SECTION_SUB_CHUNK_CHARS = 500;

    public enum DocumentType {
        MARKDOWN, PLAIN_TEXT, CODE, FAQ
    }

    public record Chunk(String content, int startOffset, int endOffset,
                        String chunkType, Map<String, Object> metadata) {
    }

    /**
     * 自动检测文档类型并分块
     */
    public List<Chunk> chunk(String fullText, String filename) {
        if (fullText == null || fullText.isBlank()) {
            return List.of();
        }

        DocumentType type = detectType(fullText, filename);
        log.info("[AdaptiveChunker] type={} length={}", type, fullText.length());

        return switch (type) {
            case MARKDOWN -> chunkMarkdown(fullText);
            case FAQ -> chunkFAQ(fullText);
            case CODE -> chunkCode(fullText);
            case PLAIN_TEXT -> chunkPlainText(fullText);
        };
    }

    private List<Chunk> chunkMarkdown(String fullText) {
        List<HeadingInfo> headings = extractHeadings(fullText);
        if (headings.isEmpty()) {
            return chunkPlainText(fullText);
        }

        List<Chunk> chunks = new ArrayList<>();

        // 若首个标题前存在导言正文，保留为独立 section 块，避免丢失首段内容
        if (headings.get(0).offsetInText > 0) {
            int preambleEnd = headings.get(0).offsetInText;
            String preamble = fullText.substring(0, preambleEnd).trim();
            if (!preamble.isEmpty()) {
                chunks.add(new Chunk(preamble, 0, preambleEnd, "section",
                        Map.of("section", "导言", "level", 0)));
            }
        }

        for (int i = 0; i < headings.size(); i++) {
            HeadingInfo h = headings.get(i);
            int endIdx = (i + 1 < headings.size()) ? headings.get(i + 1).offsetInText : fullText.length();
            if (h.contentStart >= endIdx) {
                continue;
            }
            String content = fullText.substring(h.contentStart, endIdx).trim();
            if (content.isEmpty()) {
                continue;
            }
            Map<String, Object> meta = Map.of("section", h.breadcrumb, "level", h.level);
            if (content.length() <= MAX_SECTION_CHARS) {
                chunks.add(new Chunk(content, h.contentStart, endIdx, "section", meta));
            } else {
                for (int offset = h.contentStart; offset < endIdx; offset += SECTION_SUB_CHUNK_CHARS) {
                    int subEnd = Math.min(offset + SECTION_SUB_CHUNK_CHARS, endIdx);
                    String sub = fullText.substring(offset, subEnd).trim();
                    if (!sub.isEmpty()) {
                        chunks.add(new Chunk(sub, offset, subEnd, "section", meta));
                    }
                }
            }
        }

        if (chunks.isEmpty()) {
            return chunkPlainText(fullText);
        }

        log.info("[AdaptiveChunker] Markdown {} chunks", chunks.size());
        return chunks;
    }

    private List<Chunk> chunkFAQ(String fullText) {
        List<Chunk> chunks = new ArrayList<>();

        List<Integer> starts = new ArrayList<>();
        Matcher m = FAQ_QUESTION.matcher(fullText);
        while (m.find()) {
            starts.add(m.start());
        }
        if (starts.isEmpty()) {
            log.info("[AdaptiveChunker] FAQ 0 Q&A pairs");
            return chunks;
        }

        for (int i = 0; i < starts.size(); i++) {
            int start = starts.get(i);
            int end = (i + 1 < starts.size()) ? starts.get(i + 1) : fullText.length();
            String content = fullText.substring(start, end).trim();
            if (!content.isEmpty()) {
                chunks.add(new Chunk(content, start, end, "qa_pair", Map.of("type", "qa")));
            }
        }

        log.info("[AdaptiveChunker] FAQ {} Q&A pairs", chunks.size());
        return chunks;
    }

    private List<Chunk> chunkCode(String fullText) {
        List<Chunk> chunks = new ArrayList<>();
        for (String line : fullText.split("\n")) {
            if (!line.isBlank()) {
                chunks.add(new Chunk(line, 0, line.length(), "code_line", null));
            }
        }
        log.info("[AdaptiveChunker] Code {} lines", chunks.size());
        return chunks;
    }

    private List<Chunk> chunkPlainText(String fullText) {
        List<Chunk> chunks = new ArrayList<>();
        int chunkSize = detectOptimalChunkSize(fullText);

        for (int i = 0; i < fullText.length(); i += chunkSize) {
            int endIdx = Math.min(i + chunkSize, fullText.length());
            String content = fullText.substring(i, endIdx).trim();
            if (!content.isEmpty()) {
                chunks.add(new Chunk(content, i, endIdx, "paragraph", null));
            }
        }

        log.info("[AdaptiveChunker] PlainText chunkSize={} {} chunks", chunkSize, chunks.size());
        return chunks;
    }

    private List<HeadingInfo> extractHeadings(String fullText) {
        List<HeadingInfo> headings = new ArrayList<>();
        Matcher m = MD_HEADING.matcher(fullText);

        while (m.find()) {
            int level = m.group(1).length();
            String title = m.group(2).trim();
            int offsetInText = m.start();
            int contentStart = Math.min(fullText.length(), m.end() + 1);
            String breadcrumb = buildBreadcrumb(headings, level, title);
            headings.add(new HeadingInfo(level, title, breadcrumb, offsetInText, contentStart));
        }

        return headings;
    }

    private String buildBreadcrumb(List<HeadingInfo> previousHeadings, int level, String title) {
        for (int i = previousHeadings.size() - 1; i >= 0; i--) {
            if (previousHeadings.get(i).level < level) {
                return previousHeadings.get(i).breadcrumb + " > " + title;
            }
        }
        return title;
    }

    private int detectOptimalChunkSize(String fullText) {
        int length = fullText.length();
        if (length < 1000) return 300;
        if (length < 10000) return 400;
        if (length < 50000) return 500;
        return 600;
    }

    public static DocumentType detectType(String fullText, String filename) {
        if (filename != null) {
            String lower = filename.toLowerCase();
            if (lower.endsWith(".md") || lower.endsWith(".markdown")) return DocumentType.MARKDOWN;
            if (lower.endsWith(".java") || lower.endsWith(".py")) return DocumentType.CODE;
        }

        if (fullText == null || fullText.isBlank()) return DocumentType.PLAIN_TEXT;

        if (MD_HEADING.matcher(fullText).find()) return DocumentType.MARKDOWN;

        if (FAQ_QUESTION.matcher(fullText).find()) return DocumentType.FAQ;

        return DocumentType.PLAIN_TEXT;
    }

    public static String toJson(Map<String, Object> metadata) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(metadata);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static class HeadingInfo {
        int level;
        String title;
        String breadcrumb;
        int offsetInText;
        int contentStart;

        HeadingInfo(int level, String title, String breadcrumb, int offsetInText, int contentStart) {
            this.level = level;
            this.title = title;
            this.breadcrumb = breadcrumb;
            this.offsetInText = offsetInText;
            this.contentStart = contentStart;
        }
    }
}

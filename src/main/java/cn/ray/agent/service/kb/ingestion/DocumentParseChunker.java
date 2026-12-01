package cn.ray.agent.service.kb.ingestion;

import org.apache.tika.Tika;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 文档解析与自适应段落切分器（整合 Tika 解析与 Markdown 标题面包屑切分）。
 *
 * 切分核心动机：
 * 1. 纯按固定 500 字硬切会把一句话或一段配置劈成两半，还会丢失它所属的章节标题（比如分块只剩“默认值为 60 秒”，却丢了上面的二级标题“## Redis 锁超时配置”）。
 * 2. 这里先识别 Markdown 标题行记录当前章节路径，优先按自然空行合并段落至 ~500 字，
 *    只有遇到超长段落才按 overlap=50 滑动硬切，并把章节标题拼在向量化文本头部提升语义召回率。
 */
@Component
public class DocumentParseChunker {

    private static final int TARGET_CHUNK_SIZE = 500;
    private static final int OVERLAP_SIZE = 50;

    private final Tika tika = new Tika();

    public record ParsedChunk(String content, String textToEmbed, int chunkIndex,
                              int startOffset, int endOffset, String docType) {}

    public record ParseOutcome(String fullText, String docType, List<ParsedChunk> chunks) {}

    public ParseOutcome parseAndChunk(InputStream input, String fileName) {
        String rawText = extractText(input, fileName);
        if (rawText == null || rawText.isBlank()) {
            throw new IllegalArgumentException("文档解析正文为空，请确认不是纯扫描图片 PDF");
        }
        String normalized = rawText.replace("\r\n", "\n").replace('\r', '\n').strip();
        String lowerName = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        boolean isMarkdown = lowerName.endsWith(".md") || lowerName.endsWith(".markdown");
        String docType = isMarkdown ? "MARKDOWN" : "PLAIN_TEXT";

        List<ParsedChunk> chunks = splitIntoChunks(normalized, isMarkdown, docType);
        if (chunks.isEmpty()) {
            throw new IllegalArgumentException("文档未提取出有效文本分块");
        }
        return new ParseOutcome(normalized, docType, chunks);
    }

    private String extractText(InputStream input, String fileName) {
        try {
            String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".markdown")) {
                return new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
            Metadata metadata = new Metadata();
            if (fileName != null) {
                metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, fileName);
            }
            return tika.parseToString(input, metadata);
        } catch (Exception e) {
            throw new IllegalStateException("文档内容解析失败: " + e.getMessage(), e);
        }
    }

    List<ParsedChunk> splitIntoChunks(String text, boolean isMarkdown, String docType) {
        String[] lines = text.split("\n");
        List<SectionBlock> blocks = new ArrayList<>();
        String currentHeading = "";
        StringBuilder paragraph = new StringBuilder();
        int blockStart = 0;
        int cursor = 0;

        for (String line : lines) {
            String trimmed = line.trim();
            if (isMarkdown && trimmed.startsWith("#")) {
                flushParagraph(blocks, currentHeading, paragraph, blockStart, cursor);
                currentHeading = trimmed.replaceFirst("^#+\\s*", "").trim();
                cursor += line.length() + 1;
                blockStart = cursor;
                continue;
            }
            if (trimmed.isEmpty()) {
                flushParagraph(blocks, currentHeading, paragraph, blockStart, cursor);
                cursor += line.length() + 1;
                blockStart = cursor;
                continue;
            }
            if (!paragraph.isEmpty()) {
                paragraph.append('\n');
            } else {
                blockStart = cursor;
            }
            paragraph.append(trimmed);
            cursor += line.length() + 1;
        }
        flushParagraph(blocks, currentHeading, paragraph, blockStart, cursor);

        // 将相邻小段落合并至 ~500 字，超长单段按 overlap=50 滑动切分
        List<ParsedChunk> result = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        String bufferHeading = "";
        int chunkStart = 0;
        int chunkEnd = 0;

        for (SectionBlock block : blocks) {
            if (block.text.length() > TARGET_CHUNK_SIZE) {
                if (!buffer.isEmpty()) {
                    addChunk(result, buffer.toString(), bufferHeading, chunkStart, chunkEnd, docType);
                    buffer.setLength(0);
                }
                int step = Math.max(1, TARGET_CHUNK_SIZE - OVERLAP_SIZE);
                for (int s = 0; s < block.text.length(); s += step) {
                    int e = Math.min(s + TARGET_CHUNK_SIZE, block.text.length());
                    addChunk(result, block.text.substring(s, e), block.heading,
                            block.start + s, block.start + e, docType);
                    if (e == block.text.length()) {
                        break;
                    }
                }
                continue;
            }

            boolean headingChanged = !buffer.isEmpty() && !block.heading.equals(bufferHeading);
            boolean sizeExceeded = !buffer.isEmpty() && (buffer.length() + block.text.length() + 1 > TARGET_CHUNK_SIZE);
            if (headingChanged || sizeExceeded) {
                addChunk(result, buffer.toString(), bufferHeading, chunkStart, chunkEnd, docType);
                buffer.setLength(0);
            }
            if (buffer.isEmpty()) {
                bufferHeading = block.heading;
                chunkStart = block.start;
            } else {
                buffer.append('\n');
            }
            buffer.append(block.text);
            chunkEnd = block.end;
        }
        if (!buffer.isEmpty()) {
            addChunk(result, buffer.toString(), bufferHeading, chunkStart, chunkEnd, docType);
        }
        return result;
    }

    private static void flushParagraph(List<SectionBlock> blocks, String heading,
                                       StringBuilder paragraph, int start, int end) {
        if (!paragraph.isEmpty()) {
            blocks.add(new SectionBlock(heading, paragraph.toString(), start, end));
            paragraph.setLength(0);
        }
    }

    private static void addChunk(List<ParsedChunk> out, String content, String heading,
                                 int start, int end, String docType) {
        String clean = content.strip();
        if (clean.isEmpty()) {
            return;
        }
        String textToEmbed = (heading == null || heading.isBlank())
                ? clean
                : "【章节：" + heading + "】\n" + clean;
        out.add(new ParsedChunk(clean, textToEmbed, out.size(), start, end, docType));
    }

    private record SectionBlock(String heading, String text, int start, int end) {}
}

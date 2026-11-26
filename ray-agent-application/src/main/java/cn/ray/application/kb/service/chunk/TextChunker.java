package cn.ray.application.kb.service.chunk;

import java.util.ArrayList;
import java.util.List;

/**
 * 文本分块器（纯 POJO，由组装层注册使用）
 *
 * V1 策略（简单确定性）：
 * 1. 按空行分段（保留段落语义完整性）
 * 2. 相邻段落合并，直到达到目标块大小
 * 3. 超长单段落按固定窗口硬切，窗口间保留 overlap
 *
 * 后续可演进：按标题层级切分（Markdown 感知）、语义分块。
 */
public class TextChunker {

    /**
     * 目标块大小（字符）。bge-m3 支持长文本，500 字符左右在召回精度与上下文完整性之间较平衡。
     */
    private final int chunkSize;

    /**
     * 超长段落硬切时的重叠字符数
     */
    private final int overlap;

    public TextChunker() {
        this(500, 50);
    }

    public TextChunker(int chunkSize, int overlap) {
        this.chunkSize = chunkSize;
        this.overlap = overlap;
    }

    public List<String> chunk(String text) {
        List<String> chunks = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return chunks;
        }

        List<String> paragraphs = splitParagraphs(text);
        StringBuilder current = new StringBuilder();

        for (String paragraph : paragraphs) {
            // 超长单段落：先硬切再入列
            if (paragraph.length() > chunkSize) {
                if (!current.isEmpty()) {
                    chunks.add(current.toString().trim());
                    current.setLength(0);
                }
                chunks.addAll(splitLongParagraph(paragraph));
                continue;
            }
            if (current.length() + paragraph.length() + 1 > chunkSize && !current.isEmpty()) {
                chunks.add(current.toString().trim());
                current.setLength(0);
            }
            if (current.length() > 0) {
                current.append('\n');
            }
            current.append(paragraph);
        }
        if (!current.isEmpty()) {
            chunks.add(current.toString().trim());
        }
        return chunks.stream().filter(s -> !s.isBlank()).toList();
    }

    private List<String> splitParagraphs(String text) {
        List<String> paragraphs = new ArrayList<>();
        for (String p : text.split("\\n\\s*\\n")) {
            String trimmed = p.replaceAll("\\s+", " ").trim();
            if (!trimmed.isEmpty()) {
                paragraphs.add(trimmed);
            }
        }
        return paragraphs;
    }

    private List<String> splitLongParagraph(String paragraph) {
        List<String> parts = new ArrayList<>();
        int step = Math.max(chunkSize - overlap, 1);
        for (int start = 0; start < paragraph.length(); start += step) {
            int end = Math.min(start + chunkSize, paragraph.length());
            parts.add(paragraph.substring(start, end));
            if (end == paragraph.length()) {
                break;
            }
        }
        return parts;
    }
}

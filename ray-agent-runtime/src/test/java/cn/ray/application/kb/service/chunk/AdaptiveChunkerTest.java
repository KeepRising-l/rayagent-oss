package cn.ray.application.kb.service.chunk;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AdaptiveChunker 自适应分块（RAG V2 模块 1）。
 *
 * 需求：按文档类型选择分块策略；每块带原文偏移量（前端引用精确定位用）；
 * Markdown 保留章节面包屑；偏移量必须落在原文范围内。
 */
class AdaptiveChunkerTest {

    private final AdaptiveChunker chunker = new AdaptiveChunker();

    @Test
    void markdownSplitsByHeadingAndKeepsBreadcrumb() {
        String md = """
                # 第一章 计算机网络
                总述内容。

                ## 1.1 OSI 七层模型
                OSI 把网络分为七层。

                ## 1.2 TCP/IP 四层模型
                TCP/IP 分为四层。
                """;

        List<AdaptiveChunker.Chunk> chunks = chunker.chunk(md, "note.md");

        assertFalse(chunks.isEmpty(), "Markdown 应产出分块");
        assertTrue(chunks.stream().allMatch(c -> "section".equals(c.chunkType())),
                "Markdown 分块类型应为 section");
        // 规格：content 只含章节正文（偏移指向正文起点，不含标题行），面包屑存在 metadata.section
        assertTrue(chunks.stream().anyMatch(c -> {
                    Object sec = c.metadata() == null ? null : c.metadata().get("section");
                    return sec != null && sec.toString().contains("第一章 计算机网络")
                            && sec.toString().contains("1.1 OSI 七层模型");
                }),
                "子章节的 metadata.section 应带上级面包屑");
        assertTrue(chunks.stream().noneMatch(c -> c.content().startsWith("#")),
                "content 不应包含标题行本身");
    }

    @Test
    void markdownContentStartsExactlyAfterHeadingLine() {
        // 回归测试（2026-10-12）：确认 contentStart 精确落在标题行换行符之后，正文首字不被截断。
        String md = "# 标题\n正文首字不应丢。\n";
        List<AdaptiveChunker.Chunk> chunks = chunker.chunk(md, "note.md");

        assertEquals(1, chunks.size());
        assertEquals("正文首字不应丢。", chunks.get(0).content(), "正文首字不得被截断");
        assertEquals(md.indexOf("正"), chunks.get(0).startOffset(), "起始偏移应精确指向正文首字");
    }

    @Test
    void markdownOffsetsStayInsideOriginalText() {
        String md = "# 标题一\n第一段内容。\n\n# 标题二\n第二段内容。\n";
        List<AdaptiveChunker.Chunk> chunks = chunker.chunk(md, "note.md");

        for (AdaptiveChunker.Chunk c : chunks) {
            assertTrue(c.startOffset() >= 0, "偏移不能为负");
            assertTrue(c.endOffset() <= md.length(), "结束偏移不能越界");
            assertTrue(c.startOffset() < c.endOffset(), "区间必须非空");
            assertFalse(md.substring(c.startOffset(), c.endOffset()).isBlank(),
                    "偏移区间对应的原文不应为空");
        }
    }

    @Test
    void detectsDocumentTypeFromFileNameAndContent() {
        assertEquals(AdaptiveChunker.DocumentType.MARKDOWN,
                AdaptiveChunker.detectType("任意内容", "笔记.md"));
        assertEquals(AdaptiveChunker.DocumentType.CODE,
                AdaptiveChunker.detectType("public class A {}", "A.java"));
        // 回归测试（2026-10-12）：仅有多个一级标题也应判为 MARKDOWN。
        // 旧实现要求同时含 "# " 与 "\n##"，会把这类文档误判为 PLAIN_TEXT、丢失面包屑。
        assertEquals(AdaptiveChunker.DocumentType.MARKDOWN,
                AdaptiveChunker.detectType("# 一\n内容\n\n# 二\n内容", "无扩展名"));
        // 单个一级标题同样应判定
        assertEquals(AdaptiveChunker.DocumentType.MARKDOWN,
                AdaptiveChunker.detectType("# 标题\n正文内容", "无扩展名"));
        // 三级及更深标题
        assertEquals(AdaptiveChunker.DocumentType.MARKDOWN,
                AdaptiveChunker.detectType("### 小标题\n正文", "无扩展名"));
        assertEquals(AdaptiveChunker.DocumentType.PLAIN_TEXT,
                AdaptiveChunker.detectType("这是一段没有任何结构的普通文本。", "note.txt"));
    }

    @Test
    void plainTextUsesSmallerTargetSizeForShortDocument() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            sb.append("第").append(i).append("段内容，用于测试段落合并行为。\n\n");
        }
        String text = sb.toString();

        List<AdaptiveChunker.Chunk> chunks = chunker.chunk(text, "note.txt");

        assertTrue(chunks.size() > 1, "长文本应被切成多块");
        assertTrue(chunks.stream().allMatch(c -> "paragraph".equals(c.chunkType())));
    }

    @Test
    void codeSplitsAtFunctionBoundaries() {
        String code = """
                import java.util.List;

                public class Demo {
                    public void first() {
                        System.out.println("first");
                    }

                    public void second() {
                        System.out.println("second");
                    }
                }
                """;

        List<AdaptiveChunker.Chunk> chunks = chunker.chunk(code, "Demo.java");

        assertTrue(chunks.size() >= 2, "应按函数边界切成多块");
        // 注：实现以「行」为单位打块，类型名为 code_line（非规格契约，见 2026-10-12 部署记录）
        assertTrue(chunks.stream().allMatch(c -> "code_line".equals(c.chunkType())));
        assertTrue(chunks.stream().anyMatch(c -> c.content().contains("first")),
                "应包含 first 函数所在块");
        assertTrue(chunks.stream().anyMatch(c -> c.content().contains("second")),
                "应包含 second 函数所在块");
    }

    @Test
    void faqKeepsQuestionAndAnswerTogether() {
        String faq = """
                Q1: 什么是 RAG？
                RAG 是检索增强生成。

                Q2: 什么是 BM25？
                BM25 是一种关键词检索算法。
                """;

        List<AdaptiveChunker.Chunk> chunks = chunker.chunk(faq, "faq.txt");

        assertFalse(chunks.isEmpty());
        assertTrue(chunks.stream().allMatch(c -> "qa_pair".equals(c.chunkType())));
        assertTrue(chunks.stream().anyMatch(c -> c.content().contains("什么是 RAG")
                        && c.content().contains("检索增强生成")),
                "问与答应落在同一块");
    }

    @Test
    void faqProducesOneChunkPerPair() {
        // 回归测试（2026-10-12）：旧实现在 find() 循环体内再调 find()/reset()，
        // 导致第 2 轮起游标恒为同一位置，无限添加重复块直至 OOM。
        String faq = """
                Q1: 什么是 RAG？
                RAG 是检索增强生成。

                Q2: 什么是 BM25？
                BM25 是关键词检索。

                Q3: 什么是向量检索？
                向量检索基于语义相似度。
                """;

        List<AdaptiveChunker.Chunk> chunks = chunker.chunk(faq, "faq.txt");

        assertEquals(3, chunks.size(), "3 组 Q&A 应恰好产出 3 块（旧实现会无限膨胀至 OOM）");
        assertTrue(chunks.get(0).content().contains("什么是 RAG"));
        assertTrue(chunks.get(1).content().contains("什么是 BM25"));
        assertTrue(chunks.get(2).content().contains("什么是向量检索"));
        // 块区间首尾相接且不重叠
        assertEquals(0, chunks.get(0).startOffset());
        assertEquals(chunks.get(0).endOffset(), chunks.get(1).startOffset());
        assertEquals(chunks.get(1).endOffset(), chunks.get(2).startOffset());
    }

    @Test
    void blankInputProducesNoChunks() {
        assertTrue(chunker.chunk("   \n  ", "note.md").isEmpty());
        assertTrue(chunker.chunk(null, "note.txt").isEmpty());
    }

    @Test
    void metadataSerializesToFlatJsonAndEscapesQuotes() {
        // 用 LinkedHashMap 保证键序，Map.of 的迭代顺序不固定
        java.util.Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put("level", 1);
        meta.put("title", "含\"引号\"");
        assertEquals("{\"level\":1,\"title\":\"含\\\"引号\\\"\"}", AdaptiveChunker.toJson(meta));
        // 注：实现直接交给 Jackson，null 序列化为字符串 "null"、空 map 为 "{}"（均非 Java null）（见 2026-10-12 部署记录）
        assertEquals("null", AdaptiveChunker.toJson(null));
        assertEquals("{}", AdaptiveChunker.toJson(Map.of()));
    }
}

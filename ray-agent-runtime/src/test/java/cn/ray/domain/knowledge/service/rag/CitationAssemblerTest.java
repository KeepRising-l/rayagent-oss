package cn.ray.domain.knowledge.service.rag;

import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CitationAssembler 相邻 chunk 合并（F-50 / 审计 B-13）。
 *
 * 需求：同一文档、chunkIndex 连续的命中片段合并为一张引用卡，
 * 消除「相邻雷同卡」；不同文档或序号断开的不合并；合并后 [n] 编号仍连续。
 */
class CitationAssemblerTest {

    private static KnowledgeChunk chunk(Long docId, int chunkIndex, String content, double similarity) {
        return KnowledgeChunk.builder()
                .chunkId(docId * 100 + chunkIndex).documentId(docId).documentTitle("文档" + docId)
                .content(content).similarity(similarity).chunkIndex(chunkIndex).build();
    }

    @Test
    void mergesConsecutiveChunksOfSameDocumentIntoOneCitation() {
        CitationAssembler assembler = new CitationAssembler();

        CitationAssembler.AssemblyResult result = assembler.assemble(List.of(
                chunk(10L, 0, "片段A", 0.90),
                chunk(10L, 1, "片段B", 0.85)));

        assertEquals(1, result.citations().size(), "同文档相邻两块应合并为一张卡");
        CitationAssembler.Citation merged = result.citations().get(0);
        assertEquals(1, merged.index());
        assertEquals(Long.valueOf(10L), merged.documentId());
        assertEquals("片段A\n\n片段B", merged.content());
        assertEquals(0.90, merged.similarity(), 1e-9, "合并卡相似度取运行内最高");
        assertTrue(result.contextText().contains("片段A") && result.contextText().contains("片段B"),
                "上下文不能丢内容");
    }

    @Test
    void keepsSeparateCitationsForDifferentDocumentsEvenIfIndexesConsecutive() {
        CitationAssembler assembler = new CitationAssembler();

        CitationAssembler.AssemblyResult result = assembler.assemble(List.of(
                chunk(10L, 0, "甲文档开头", 0.9),
                chunk(20L, 1, "乙文档片段", 0.8)));

        assertEquals(2, result.citations().size(), "不同文档即使序号连续也不合并");
    }

    @Test
    void keepsSeparateCitationsWhenChunkIndexesHaveGap() {
        CitationAssembler assembler = new CitationAssembler();

        CitationAssembler.AssemblyResult result = assembler.assemble(List.of(
                chunk(10L, 0, "片段A", 0.9),
                chunk(10L, 5, "片段F", 0.8)));

        assertEquals(2, result.citations().size(), "同文档但序号断开不合并");
    }

    @Test
    void chunkWithoutIndexNeverMerges() {
        CitationAssembler assembler = new CitationAssembler();
        KnowledgeChunk noIndex = KnowledgeChunk.builder()
                .chunkId(1L).documentId(10L).documentTitle("文档10")
                .content("无序号片段").similarity(0.9).build();

        CitationAssembler.AssemblyResult result = assembler.assemble(List.of(
                noIndex,
                chunk(10L, 0, "有序号片段", 0.8)));

        assertEquals(2, result.citations().size(), "缺 chunkIndex 的来源不参与合并");
    }

    @Test
    void citationNumberingStaysSequentialAfterMerge() {
        CitationAssembler assembler = new CitationAssembler();

        CitationAssembler.AssemblyResult result = assembler.assemble(List.of(
                chunk(10L, 0, "A0", 0.9),
                chunk(10L, 1, "A1", 0.8),
                chunk(20L, 7, "B7", 0.7),
                chunk(30L, 2, "C2", 0.6),
                chunk(30L, 3, "C3", 0.55)));

        assertEquals(3, result.citations().size());
        assertEquals(List.of(1, 2, 3),
                result.citations().stream().map(CitationAssembler.Citation::index).toList());
        assertEquals("C2\n\nC3", result.citations().get(2).content());
    }
}

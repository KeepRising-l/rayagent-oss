package cn.ray.runtime.infrastructure.adapter.port.knowledge;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Bm25Tokenizer 分词（RAG V2 关键词检索基础）。
 *
 * 需求：中文按单字切分、英文按单词切分并统一小写、过滤中英停用词、保留数字。
 * 停用词粒度必须与切分粒度一致（中文单字 → 停用词也只能是单字）。
 */
class Bm25TokenizerTest {

    @Test
    void splitsCjkIntoSingleCharacters() {
        List<String> tokens = Bm25Tokenizer.tokenize("三次握手");

        assertEquals(List.of("三", "次", "握", "手"), tokens);
    }

    @Test
    void lowercasesEnglishWordsAndKeepsDigits() {
        List<String> tokens = Bm25Tokenizer.tokenize("RAG 与 BM25 模型 v2");

        assertTrue(tokens.contains("rag"), "英文应转小写");
        assertTrue(tokens.contains("bm25"), "字母数字混合词应保留");
        assertTrue(tokens.contains("v2"), "短字母数字词应保留");
        assertFalse(tokens.contains("RAG"), "不应保留原大写形式");
    }

    @Test
    void dropsChineseAndEnglishStopwords() {
        List<String> tokens = Bm25Tokenizer.tokenize("这是一个 the model 的测试");

        assertFalse(tokens.contains("这"), "中文停用词应被过滤");
        assertFalse(tokens.contains("是"), "中文停用词应被过滤");
        assertFalse(tokens.contains("the"), "英文停用词应被过滤");
        assertTrue(tokens.contains("model"), "实词应保留");
        assertTrue(tokens.contains("测"), "实词应保留");
    }

    @Test
    void termFrequencyCountsRepeatedTokens() {
        Map<String, Integer> freq = Bm25Tokenizer.termFrequency("TCP TCP 握手 握手 握手");

        assertEquals(2, freq.get("tcp"), "英文词频应累加");
        assertEquals(3, freq.get("握"), "中文单字词频应累加");
    }

    @Test
    void blankInputYieldsNoTokens() {
        assertTrue(Bm25Tokenizer.tokenize(null).isEmpty());
        assertTrue(Bm25Tokenizer.tokenize("   \n\t ").isEmpty());
        assertTrue(Bm25Tokenizer.tokenize("，。！？ —— ").isEmpty(), "纯标点不应产生词项");
    }
}

package cn.ray.agent.service.kb.rag;

import cn.ray.agent.client.LlmClient;
import cn.ray.agent.common.StreamCancelToken;
import cn.ray.agent.entity.DocumentChunkEntity;
import cn.ray.agent.entity.DocumentEntity;
import cn.ray.agent.entity.IngestionTaskEntity;
import cn.ray.agent.mapper.Bm25IndexMapper;
import cn.ray.agent.mapper.DocumentChunkMapper;
import cn.ray.agent.mapper.DocumentMapper;
import cn.ray.agent.model.RagChunk;
import cn.ray.agent.service.kb.ingestion.IngestionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
class HybridRagFlowTest {

    @Autowired
    private IngestionService ingestionService;

    @Autowired
    private Bm25Searcher bm25Searcher;

    @Autowired
    private Bm25IndexMapper bm25IndexMapper;

    @Autowired
    private DocumentChunkMapper chunkMapper;

    @Autowired
    private DocumentMapper documentMapper;

    @Autowired
    private HybridRetriever hybridRetriever;

    @MockBean
    private LlmClient llmClient;

    @Test
    void bm25LateMaterializationAndBigramRerankerRankExactPhraseFirst() {
        Long userId = 20L;
        String doc1 = "# TCP 连接管理\n客户端与服务端建立可靠连接需要经过三次握手确认序列号。";
        String doc2 = "# 杂项记录\n今天开了三次会，每次都握手致意，排在第三位。";

        var r1 = ingestionService.submitUpload(IngestionService.UploadRequest.of(
                "tcp.md", "TCP协议笔记",
                new ByteArrayInputStream(doc1.getBytes(StandardCharsets.UTF_8)), userId, "网络", false));
        ingestionService.processTask(new IngestionTaskEntity.TaskMessage(r1.taskId(), r1.documentVersion()));

        var r2 = ingestionService.submitUpload(IngestionService.UploadRequest.of(
                "misc.md", "日常杂记",
                new ByteArrayInputStream(doc2.getBytes(StandardCharsets.UTF_8)), userId, "杂谈", false));
        ingestionService.processTask(new IngestionTaskEntity.TaskMessage(r2.taskId(), r2.documentVersion()));

        // 1. 验证 MyBatis BM25 两阶段延迟物化与标签作用域隔离
        List<RagChunk> scopedHits = bm25Searcher.search("TCP 三次握手", 5, userId, List.of("网络"));
        assertEquals(1, scopedHits.size());
        assertEquals("TCP协议笔记", scopedHits.get(0).getDocumentTitle());

        // 2. 验证通过统一 HybridRetriever 入口（全库召回 + 内部 Bigram 精排 + 引用组装）把完整连续词组“三次握手”排在第 1 名
        HybridRetriever.RetrievalResult reranked = hybridRetriever.search(
                HybridRetriever.RetrievalRequest.of("三次握手序列号", userId, "ALL"));
        assertFalse(reranked.isEmpty());
        assertEquals("TCP协议笔记", reranked.chunks().get(0).getDocumentTitle());
        assertEquals(reranked.chunks().size(), reranked.citations().size());
        assertEquals(1, reranked.citations().get(0).getIndex());
        assertTrue(reranked.citations().get(0).getSimilarity() > 0);

        // 2b. 验证会话作用域安全规约：已锁定“网络”标签时，不允许模型传入 requestedTag="杂谈" 越权放宽范围
        HybridRetriever.RetrievalResult scopedResult = hybridRetriever.search(
                HybridRetriever.RetrievalRequest.of("三次握手", userId, "网络", "杂谈", 5));
        assertEquals(1, scopedResult.chunks().size());
        assertEquals("TCP协议笔记", scopedResult.chunks().get(0).getDocumentTitle());

        // 3. 验证 document_chunk.token_count 已预存，且软删文档绝不污染 getCorpusStats 与 listDocumentFrequencies
        List<DocumentChunkEntity> savedTcpChunks = chunkMapper.listByDocumentId(r1.documentId());
        assertEquals(1, savedTcpChunks.size());
        assertTrue(savedTcpChunks.get(0).getTokenCount() > 0, "入库时应在 document_chunk 预存有效 token_count");

        long beforeTotalChunks = bm25IndexMapper.getCorpusStats(userId).totalChunks();
        ingestionService.deleteDocument(r2.documentId(), userId);
        // 即使存在尚未清理的 PENDING 脏文档，也不得计入 READY 语料统计
        documentMapper.insertDocument(DocumentEntity.builder()
                .userId(userId).title("未就绪草稿").fileName("draft.md").tag("草稿")
                .status("PENDING").ingestVersion(1L).build());
        long afterTotalChunks = bm25IndexMapper.getCorpusStats(userId).totalChunks();
        assertEquals(beforeTotalChunks - 1, afterTotalChunks, "软删与非 READY 文档不得计入 BM25 语料统计");
    }

    @Test
    void hybridRetrieverDegradesGracefullyAndRagChatSuppressesCitationsOnModelRefusal() {
        // 1. 验证当向量一路抛异常时，HybridRetriever 不会崩溃，而是靠 BM25 一路无缝兜底返回 RRF 结果
        HybridRetriever resilientRetriever = new HybridRetriever(
                (q, k, min, u, scopes) -> { throw new RuntimeException("模拟远程向量服务超时"); },
                (q, k, min, u, scopes) -> List.of(RagChunk.builder()
                        .chunkId(99L).documentId(5L).documentTitle("兜底笔记")
                        .content("Redis 分布式锁需要校验唯一 UUID 防误删。").keywordScore(0.85).build()),
                Runnable::run
        );
        HybridRetriever.RetrievalResult fused = resilientRetriever.search(
                HybridRetriever.RetrievalRequest.of("Redis 分布式锁防误删", 1L, "ALL"));
        assertEquals(1, fused.chunks().size());
        assertTrue(fused.chunks().get(0).getRrfScore() > 0);
        assertTrue(fused.chunks().get(0).getRerankScore() > 0);
        assertEquals(1, fused.citations().size());

        // 2. 验证当大模型诚实拒答（“参考资料中未提及”）时，RagChatService 真正执行了大模型调用并清空废引用卡片
        RagChatService ragService = new RagChatService(resilientRetriever, llmClient, null);
        when(llmClient.streamChat(anyString(), anyList(), anyList(), anyDouble(), any(), any(StreamCancelToken.class)))
                .thenReturn(new LlmClient.StreamResult("抱歉，当前知识库参考资料中未提及火箭发动机推力参数。", List.of(), "stop"));

        RagChatService.RagReply refusedReply = ragService.answer(
                1L, null, null, "ALL", "火箭发动机推力是多少？", delta -> {}, new AtomicBoolean(false));
        assertTrue(refusedReply.missed());
        assertTrue(refusedReply.content().contains("火箭发动机推力参数"), "应真正执行大模型调用并拿到模型拒答文本，而非被零命中短路");
        assertTrue(refusedReply.citations().isEmpty(), "模型拒答时严禁向前端下发无关引用卡片");
        verify(llmClient, times(1)).streamChat(anyString(), anyList(), anyList(), anyDouble(), any(), any(StreamCancelToken.class));

        // 3. 验证检索 0 命中时直接短路返回，根本不调用大模型
        HybridRetriever emptyRetriever = new HybridRetriever(
                (q, k, min, u, scopes) -> List.of(),
                (q, k, min, u, scopes) -> List.of(),
                Runnable::run
        );
        RagChatService emptyRagService = new RagChatService(emptyRetriever, llmClient, null);
        List<String> deltas = new ArrayList<>();
        RagChatService.RagReply noHitReply = emptyRagService.answer(
                1L, null, null, "ALL", "完全不存在的内容", deltas::add, new AtomicBoolean(false));
        assertTrue(noHitReply.missed());
        assertEquals(1, deltas.size());
        verify(llmClient, times(1)).streamChat(anyString(), anyList(), anyList(), anyDouble(), any(), any(StreamCancelToken.class));
    }
}

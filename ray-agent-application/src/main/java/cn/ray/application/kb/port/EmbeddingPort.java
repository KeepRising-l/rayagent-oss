package cn.ray.application.kb.port;

import java.util.List;

/**
 * 向量化端口 - 将文本转换为向量
 */
public interface EmbeddingPort {
    
    /**
     * 单条文本向量化
     */
    float[] embed(String text);
    
    /**
     * 批量文本向量化
     */
    List<float[]> embedBatch(List<String> texts);

    /**
     * 远端向量服务连通性直连探活（不走本地特征哈希兜底，用于管理端真实检测 API Key/URL 是否有效）。
     */
    default ProbeResult probeRemoteConnectivity() {
        long start = System.currentTimeMillis();
        float[] vec = embed("RayAgent 向量连通性自检");
        long latency = System.currentTimeMillis() - start;
        int dim = vec == null ? 0 : vec.length;
        return new ProbeResult(true, false, dim, latency,
                "向量服务连通正常（维度 " + dim + "，耗时 " + latency + "ms）");
    }

    record ProbeResult(boolean remoteOk, boolean fallbackActive, int dimensions, long latencyMs, String message) {}
}
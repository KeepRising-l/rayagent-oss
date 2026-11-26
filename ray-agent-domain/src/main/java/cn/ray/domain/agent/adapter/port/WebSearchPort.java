package cn.ray.domain.agent.adapter.port;

import java.util.List;

/**
 * 联网搜索端口 - domain 定义契约，infrastructure 调 Tavily 等实现
 *
 * <p>REQ-V2：智能问答模式唯一数据源是联网搜索；搜索不可用时如实上报，不伪造结果。
 */
public interface WebSearchPort {

    /**
     * @param query      搜索词
     * @param maxResults 最多返回条数
     * @return 搜索结果列表；服务不可用时抛异常或返回空，由工具层转成 error JSON
     */
    List<WebSearchHit> search(String query, int maxResults);

    default SearchResult search(String query, int maxResults, boolean includeImages) {
        return new SearchResult(search(query, maxResults), List.of());
    }

    record SearchImage(String url, String description) {}
    record SearchResult(List<WebSearchHit> results, List<SearchImage> images) {}

    /**
     * 一条搜索结果
     *
     * @param title   标题
     * @param url     来源 URL（REQ-V2：引用列表展示 URL）
     * @param content 摘要/正文片段
     * @param score   相关性（可选，无则 0）
     */
    record WebSearchHit(String title, String url, String content, double score) {}
}

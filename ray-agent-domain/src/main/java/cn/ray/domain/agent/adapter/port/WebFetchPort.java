package cn.ray.domain.agent.adapter.port;

/**
 * 安全公开网页抓取端口 - domain 定义契约，runtime 负责 SSRF 防护与正文提取。
 */
public interface WebFetchPort {

    FetchedPage fetch(String url);

    record FetchedPage(String finalUrl, String title, String content, String contentType, boolean truncatedByBytes) {}
}

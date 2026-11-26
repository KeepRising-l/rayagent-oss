package cn.ray.application.kb.port;

import java.io.InputStream;

/**
 * 文档解析端口 - 将文件解析为 Markdown
 */
public interface DocumentParserPort {
    
    /**
     * 解析文件为 Markdown
     * 
     * @param inputStream 文件输入流
     * @param filename 文件名（用于判断文件类型）
     * @return Markdown 内容
     */
    String parse(InputStream inputStream, String filename);
}
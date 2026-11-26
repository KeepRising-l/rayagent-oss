package cn.ray.application.kb.ingestion;

import java.io.InputStream;

/** 文件必须在应用重启后可读取；key 是服务端生成的标识，不接受客户端路径。 */
public interface SourceFileStore {
    String save(InputStream input);
    InputStream open(String key);
    default void delete(String key) {}
}

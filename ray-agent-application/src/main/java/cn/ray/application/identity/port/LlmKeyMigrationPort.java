package cn.ray.application.identity.port;

/** 存量密钥加密迁移能力；入口不直接持有 JDBC 或明文密钥。 */
public interface LlmKeyMigrationPort {
    void migratePlaintextKeys();
}

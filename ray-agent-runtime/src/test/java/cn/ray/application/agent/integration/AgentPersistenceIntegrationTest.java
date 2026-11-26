package cn.ray.application.agent.integration;

import cn.ray.application.agent.context.ContextSummaryRepository;

import cn.ray.runtime.infrastructure.adapter.repository.agent.AgentStateRepositoryAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 显式开启后，仅访问本地 PostgreSQL；临时 schema 与测试数据在事务结束时全部回滚。 */
@EnabledIfSystemProperty(named = "agent.persistence.integration", matches = "true")
class AgentPersistenceIntegrationTest {
    @Test void memoryVectorIsolationAndMonotonicSummariesUseTheRealMigration() throws Exception {
        Path runtime = Files.isRegularFile(Path.of("src/main/resources/schema.sql")) ? Path.of(".") : Path.of("ray-agent-runtime");
        Properties properties = new Properties();
        Path local = runtime.resolve("src/main/resources/application-local.yml");
        if (Files.isRegularFile(local)) {
            YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
            yaml.setResources(new FileSystemResource(local));
            Properties loaded = yaml.getObject();
            if (loaded != null) properties.putAll(loaded);
        }
        // 与 Spring 运行时一致，解析 ${ENV:default}；不能把占位符字面量当作密码。
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addLast(new PropertiesPropertySource("agent-it", properties));
        String password = System.getenv("PG_PASSWORD");
        if (password == null) password = environment.getProperty("spring.datasource.password", "");
        String url = environment.getProperty("spring.datasource.url", "jdbc:postgresql://localhost:5432/ragdb");
        assertTrue(url.startsWith("jdbc:postgresql://localhost:") || url.startsWith("jdbc:postgresql://127.0.0.1:"),
                "集成测试仅允许本地数据库");
        try (Connection connection = DriverManager.getConnection(url,
                environment.getProperty("spring.datasource.username", "postgres"), password)) {
            connection.setAutoCommit(false);
            try {
                String schema = "agent_it_" + UUID.randomUUID().toString().replace("-", "");
                try (var statement = connection.createStatement()) {
                    statement.execute("CREATE SCHEMA " + schema);
                    statement.execute("SET LOCAL search_path TO " + schema + ",public");
                    statement.execute("CREATE TABLE sys_user(id BIGINT PRIMARY KEY)");
                    statement.execute("CREATE TABLE chat_session(id BIGINT PRIMARY KEY)");
                    statement.execute("INSERT INTO sys_user VALUES(1),(2)");
                    statement.execute("INSERT INTO chat_session VALUES(7),(8)");
                    String schemaSql = Files.readString(runtime.resolve("src/main/resources/schema.sql"));
                    assertTrue(schemaSql.contains("CREATE TABLE IF NOT EXISTS agent_memory"));
                    assertTrue(schemaSql.contains("CREATE TABLE IF NOT EXISTS agent_context_summary"));
                    statement.execute("""
                            CREATE TABLE IF NOT EXISTS agent_memory (
                                id BIGSERIAL PRIMARY KEY,
                                user_id BIGINT NOT NULL REFERENCES sys_user(id),
                                content TEXT NOT NULL,
                                content_hash VARCHAR(64) NOT NULL,
                                embedding VECTOR(1024),
                                source_session_id BIGINT REFERENCES chat_session(id),
                                created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                                updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                                UNIQUE(user_id, content_hash)
                            )
                            """);
                    statement.execute("CREATE INDEX IF NOT EXISTS idx_agent_memory_user ON agent_memory(user_id, updated_at DESC)");
                    statement.execute("""
                            CREATE TABLE IF NOT EXISTS agent_context_summary (
                                user_id BIGINT NOT NULL REFERENCES sys_user(id),
                                session_id BIGINT NOT NULL REFERENCES chat_session(id),
                                covered_message_id BIGINT NOT NULL,
                                content TEXT NOT NULL,
                                updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                                PRIMARY KEY(user_id, session_id)
                            )
                            """);
                }
                JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                AgentStateRepositoryAdapter repository = new AgentStateRepositoryAdapter(jdbc);
                float[] vector = new float[1024];
                vector[0] = 1;
                var first = repository.save(1, "我偏好 Java 示例", vector, 7L);
                var duplicate = repository.save(1, "我偏好 Java 示例", vector, 7L);
                repository.save(2, "另一个用户的记忆", vector, 8L);
                assertEquals(first.id(), duplicate.id());
                assertEquals(1, repository.list(1).size());
                assertEquals(first.id(), repository.search(1, vector, 4).get(0).id());
                assertFalse(repository.update(2, first.id(), "越权修改", vector));
                assertFalse(repository.delete(2, first.id()));
                assertTrue(repository.update(1, first.id(), "我偏好 Kotlin 示例", vector));

                assertTrue(repository.advance(1, 7, new ContextSummaryRepository.Summary(10, "新摘要")));
                assertFalse(repository.advance(1, 7, new ContextSummaryRepository.Summary(5, "迟到的旧摘要")));
                assertEquals(10, repository.find(1, 7).orElseThrow().coveredMessageId());
                assertEquals("新摘要", repository.find(1, 7).orElseThrow().content());
                assertTrue(repository.find(2, 7).isEmpty());
                assertTrue(repository.delete(1, first.id()));
                assertTrue(repository.search(1, vector, 4).isEmpty());
            } finally {
                connection.rollback();
            }
        }
    }
}

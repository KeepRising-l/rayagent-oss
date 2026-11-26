package cn.ray.runtime.trigger.http.usage;

import cn.ray.runtime.infrastructure.adapter.repository.usage.UsageRepositoryAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 使用真实 PostgreSQL 的会话级临时表，不修改现有用户和用量数据。 */
@EnabledIfSystemProperty(named = "usage.integration", matches = "true")
class UsageWindowPostgresTest {
    private SingleConnectionDataSource connection;
    private JdbcTemplate jdbc;
    private AdminUsageController controller;

    @BeforeEach
    void setup() throws Exception {
        Path local = runtimeDir().resolve("src/main/resources/application-local.yml");
        assumeTrue(Files.exists(local), "需要本机数据库配置");
        var yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource(local));
        Properties config = yaml.getObject();
        String url = config.getProperty("spring.datasource.url", "jdbc:postgresql://127.0.0.1:5432/ragdb");
        assumeTrue(url.matches("^jdbc:postgresql://(localhost|127\\.0\\.0\\.1)(:\\d+)?/.*"), "仅允许本机数据库");
        var environment = new StandardEnvironment();
        String password = System.getenv("PG_PASSWORD");
        if (password == null) password = environment.resolveRequiredPlaceholders(config.getProperty("spring.datasource.password", ""));
        var dataSource = new DriverManagerDataSource(url,
                environment.resolveRequiredPlaceholders(config.getProperty("spring.datasource.username", "postgres")), password);
        connection = new SingleConnectionDataSource(dataSource.getConnection(), true);
        jdbc = new JdbcTemplate(connection);
        jdbc.execute("SET TIME ZONE 'Asia/Shanghai'");
        jdbc.execute("CREATE TEMP TABLE sys_user (id bigint, username text)");
        jdbc.execute("CREATE TEMP TABLE usage_record (user_id bigint, created_at timestamp, prompt_tokens bigint, completion_tokens bigint, total_tokens bigint)");
        jdbc.execute("INSERT INTO sys_user VALUES (1, 'first'), (2, 'second'), (3, 'outside')");
        controller = new AdminUsageController(new UsageRepositoryAdapter(jdbc));
    }

    @AfterEach
    void close() {
        if (connection != null) connection.destroy();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 7, 14, 30})
    void allEndpointsUseCalendarDaysIncludingToday(int days) {
        jdbc.update("INSERT INTO usage_record VALUES (3, CURRENT_DATE - ? + interval '23 hours 59 minutes 59 seconds', 1000, 1000, 2000)", days);
        jdbc.update("INSERT INTO usage_record VALUES (1, CURRENT_DATE - (? - 1), 10, 20, 30)", days);
        jdbc.execute("INSERT INTO usage_record VALUES (2, CURRENT_DATE, 40, 50, 90)");
        jdbc.execute("INSERT INTO usage_record VALUES (3, CURRENT_DATE + 1, 1000, 1000, 2000)");

        var summary = controller.summary(days).getData();
        assertEquals(120L, summary.get("total_tokens"));
        assertEquals(50L, summary.get("prompt_tokens"));
        assertEquals(70L, summary.get("completion_tokens"));
        assertEquals(2L, summary.get("call_count"));
        assertEquals(2L, summary.get("active_users"));

        var daily = controller.daily(days).getData();
        assertEquals(days == 1 ? 1 : 2, daily.size());
        assertEquals(120L, daily.stream().mapToLong(row -> ((Number) row.get("total_tokens")).longValue()).sum());
        var ranking = controller.byUser(days).getData();
        assertEquals(2, ranking.size());
        assertEquals("second", ranking.get(0).get("username"));
        assertEquals(90L, ((Number) ranking.get(0).get("total_tokens")).longValue());
    }

    @Test void attachmentMigrationAndMessageMetadataRoundTrip() throws Exception {
        jdbc.execute("CREATE TEMP TABLE chat_session (id bigint, updated_at timestamp)");
        jdbc.execute("INSERT INTO chat_session VALUES (7, CURRENT_TIMESTAMP)");
        jdbc.execute("CREATE TEMP TABLE chat_message (id bigserial, session_id bigint, user_id bigint, role text, content text, status text, citations jsonb, created_at timestamp DEFAULT CURRENT_TIMESTAMP)");
        String schemaSql = Files.readString(runtimeDir().resolve("src/main/resources/schema.sql"));
        String alter = "ALTER TABLE chat_message ADD COLUMN IF NOT EXISTS attachments JSONB;";
        org.junit.jupiter.api.Assertions.assertTrue(schemaSql.contains(alter));
        jdbc.execute(alter); jdbc.execute(alter);
        String metadata = "[{\"id\":\"attachment-id\",\"name\":\"题目.pdf\",\"mediaType\":\"application/octet-stream\",\"size\":120}]";
        var repository = new cn.ray.runtime.infrastructure.adapter.repository.session.MessageRepositoryAdapter(jdbc);
        repository.save(cn.ray.application.session.model.MessageEntity.builder().sessionId(7L).userId(1L).role("USER")
                .content("请解题").attachmentsJson(metadata).build());
        var restored = repository.findBySessionId(7L).get(0);
        assertEquals("请解题", restored.getContent());
        var file = cn.ray.application.attachment.ChatAttachmentService.metadata(restored.getAttachmentsJson()).get(0);
        assertEquals("题目.pdf", file.name());
    }

    @Test void assistantProfileMigrationAndAccountIsolation() throws Exception {
        jdbc.execute("ALTER TABLE sys_user ADD COLUMN updated_at timestamp");
        String schemaSql = Files.readString(runtimeDir().resolve("src/main/resources/schema.sql"));
        String alterName = "ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS assistant_name VARCHAR(120) NOT NULL DEFAULT 'RayAgent';";
        String alterAvatar = "ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS assistant_avatar VARCHAR(36);";
        org.junit.jupiter.api.Assertions.assertTrue(schemaSql.contains(alterName));
        org.junit.jupiter.api.Assertions.assertTrue(schemaSql.contains(alterAvatar));
        jdbc.execute(alterName + "\n" + alterAvatar);
        jdbc.execute(alterName + "\n" + alterAvatar);
        var repository = new cn.ray.runtime.infrastructure.adapter.repository.identity.AssistantProfileRepositoryAdapter(jdbc);
        assertEquals("RayAgent", repository.find(1).name());
        repository.saveName(1, "小满");
        repository.saveAvatar(1, "11111111-1111-1111-1111-111111111111");
        assertEquals("小满", repository.find(1).name());
        assertEquals("11111111-1111-1111-1111-111111111111", repository.find(1).avatarId());
        assertEquals(cn.ray.application.assistant.AssistantProfile.defaults(), repository.find(2));
        repository.saveAvatar(1, null);
        assertNull(repository.find(1).avatarId());
        assertEquals("小满", repository.find(1).name());
    }

    private static Path runtimeDir() {
        return Files.isRegularFile(Path.of("src/main/resources/schema.sql"))
                ? Path.of(".")
                : Path.of("ray-agent-runtime");
    }
}

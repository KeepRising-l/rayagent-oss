package cn.ray.runtime.trigger.http.session;

import cn.ray.application.content.MessageContent;
import cn.ray.application.session.service.SessionService;
import cn.ray.runtime.infrastructure.adapter.repository.session.SessionRepositoryAdapter;
import cn.ray.runtime.infrastructure.adapter.repository.session.MessageRepositoryAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.*;
import org.springframework.core.env.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Local PostgreSQL only. All DDL/data live in a random schema and the entire transaction is rolled back. */
@EnabledIfSystemProperty(named = "content.integration", matches = "true")
class ContentBlocksPostgresTest {
    @Test void realMessageStorageRoundtripsBlocksAndCompareAndSetQuizState() throws Exception {
        Path app=Path.of("../ray-agent-app");
        var yaml=new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource(app.resolve("src/main/resources/application-local.yml")));
        var environment=new StandardEnvironment();
        environment.getPropertySources().addLast(new PropertiesPropertySource("content-it", Objects.requireNonNull(yaml.getObject())));
        String url=environment.getProperty("spring.datasource.url", "jdbc:postgresql://localhost:5432/ragdb");
        assertTrue(url.matches("^jdbc:postgresql://(localhost|127\\.0\\.0\\.1)(:\\d+)?/.*"), "Only local database allowed");
        String password=System.getenv("PG_PASSWORD");
        if(password==null)password=environment.getProperty("spring.datasource.password", "");
        url += (url.contains("?") ? "&" : "?") + "connectTimeout=5";
        try(var connection=DriverManager.getConnection(url,environment.getProperty("spring.datasource.username", "postgres"),password)) {
            connection.setAutoCommit(false);
            try {
                String schema="content_it_"+UUID.randomUUID().toString().replace("-", "");
                try(var statement=connection.createStatement()) {
                    statement.execute("CREATE SCHEMA "+schema);
                    statement.execute("SET LOCAL search_path TO "+schema);
                }
                String ddl=Files.readString(app.resolve("src/main/resources/schema.sql"));
                int start=ddl.indexOf("CREATE TABLE IF NOT EXISTS chat_session");
                ddl=ddl.substring(start,ddl.indexOf("-- Token 用量",start));
                new ResourceDatabasePopulator(new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8))).populate(connection);
                var jdbc=new JdbcTemplate(new SingleConnectionDataSource(connection,true));
                var repository=new MessageRepositoryAdapter(jdbc);
                var sessions=new SessionService(new SessionRepositoryAdapter(jdbc),repository);
                var session=sessions.createSession(7L,"agent",null,"内容块集成测试");
                String fixture=Files.readString(Path.of("../ray-agent-fronted/scripts/fixtures/content-blocks.json"));
                String raw="前文\n```ray-content\n"+fixture+"\n```\n后文";
                var message=sessions.saveMessage(session.getId(),7L,"ASSISTANT",raw,"DONE","[{\"documentId\":8}]");
                var loaded=sessions.listMessages(session.getId()).get(0);
                assertEquals(raw,loaded.getContent()); assertEquals(10,MessageContent.blocks(loaded.getContent()).size());
                assertTrue(loaded.getCitationsJson().contains("documentId"));
                assertThrows(IllegalArgumentException.class,()->sessions.submitQuiz(session.getId(),99L,message.getId(),"part0-quiz","b"));
                sessions.submitQuiz(session.getId(),7L,message.getId(),"part0-quiz","b");
                loaded=sessions.listMessages(session.getId()).get(0);
                var quiz=MessageContent.blocks(loaded.getContent()).stream().filter(b->b.id().equals("part0-quiz")).findFirst().orElseThrow().block();
                assertTrue(quiz.path("submitted").asBoolean()); assertEquals("b",quiz.path("selectedOptionId").asText());
                assertFalse(repository.compareAndSetContent(message.getId(),session.getId(),7L,raw,"stale overwrite"));
                assertThrows(IllegalArgumentException.class,()->sessions.submitQuiz(session.getId(),7L,message.getId(),"part0-quiz","a"));
            } finally { connection.rollback(); }
        }
    }
}

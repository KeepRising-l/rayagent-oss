package cn.ray.runtime.infrastructure.adapter.repository.session;

import cn.ray.application.session.model.MessageEntity;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MessageConversationStateTest {
    @Test void insertWritesTheAnswerAndStateTogether() {
        var jdbc = mock(JdbcTemplate.class);
        String state = "{\"version\":1}";
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(12L);
        var message = MessageEntity.builder().sessionId(7L).userId(1L).role("ASSISTANT").content("回答")
                .status("DONE").conversationStateJson(state).build();
        assertEquals(12L, new MessageRepositoryAdapter(jdbc).save(message).getId());
        verify(jdbc).queryForObject(contains("conversation_state"), eq(Long.class),
                eq(7L), eq(1L), eq("ASSISTANT"), eq("回答"), eq("DONE"), isNull(), isNull(), eq(state));
        verify(jdbc).update(contains("UPDATE chat_session"), eq(7L));
    }

    @Test void rowMappingReadsBothLegacyNullAndStructuredState() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        var adapter = new MessageRepositoryAdapter(jdbc);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(7L))).thenReturn(List.of());
        adapter.findBySessionId(7L);
        @SuppressWarnings("unchecked") ArgumentCaptor<RowMapper<MessageEntity>> mapper = ArgumentCaptor.forClass(RowMapper.class);
        verify(jdbc).query(anyString(), mapper.capture(), eq(7L));
        var row = mock(ResultSet.class);
        assertNull(mapper.getValue().mapRow(row, 0).getConversationStateJson());
        when(row.getString("conversation_state")).thenReturn("{\"version\":1}");
        assertEquals("{\"version\":1}", mapper.getValue().mapRow(row, 0).getConversationStateJson());
    }
}

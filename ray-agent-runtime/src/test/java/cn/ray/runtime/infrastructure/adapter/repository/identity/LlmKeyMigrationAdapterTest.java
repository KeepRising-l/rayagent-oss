package cn.ray.runtime.infrastructure.adapter.repository.identity;

import cn.ray.application.security.SecretCipher;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LlmKeyMigrationAdapterTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final SecretCipher cipher = mock(SecretCipher.class);
    private final LlmKeyMigrationAdapter migration = new LlmKeyMigrationAdapter(jdbc, cipher);

    @Test void unconfiguredMasterKeyDoesNotEncryptOrWriteBackLegacyRows() {
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<LlmKeyMigrationAdapter.PlaintextUser>>any()))
                .thenReturn(List.of(new LlmKeyMigrationAdapter.PlaintextUser(1L, "legacy-example")));
        when(cipher.isConfigured()).thenReturn(false);

        migration.migratePlaintextKeys();

        verify(cipher, never()).encrypt(anyString());
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test void encryptionFailureLeavesThatRowAloneAndContinuesWithOtherRows() {
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<LlmKeyMigrationAdapter.PlaintextUser>>any()))
                .thenReturn(List.of(new LlmKeyMigrationAdapter.PlaintextUser(1L, "  first-example  "),
                        new LlmKeyMigrationAdapter.PlaintextUser(2L, "second-example")));
        when(cipher.isConfigured()).thenReturn(true);
        when(cipher.encrypt("first-example")).thenThrow(new IllegalStateException("encryption unavailable"));
        when(cipher.encrypt("second-example")).thenReturn("enc:v1:example");

        assertDoesNotThrow(migration::migratePlaintextKeys);

        verify(jdbc).update("UPDATE sys_user SET llm_api_key = ? WHERE id = ?", "enc:v1:example", 2L);
        verify(jdbc, never()).update(anyString(), anyString(), eq(1L));
    }
}

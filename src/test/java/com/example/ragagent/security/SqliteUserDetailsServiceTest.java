package com.example.ragagent.security;

import com.example.ragagent.SqliteTestDatabase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SqliteUserDetailsServiceTest {

    @Test
    void bootstrapInsertDoesNotCreateAnotherAdmin(@TempDir Path temp) {
        var service = new SqliteUserDetailsService(SqliteTestDatabase.open(temp.resolve("auth.db")));
        assertThat(service.adminExists()).isFalse();
        service.createAdminUser("a", "a@example.com", "hash", null);
        service.createAdminUser("b", "b@example.com", "hash", null);
        assertThat(service.adminExists()).isTrue();
        assertThat(service.emailExists("b@example.com")).isFalse();
    }

    @Test
    @DisplayName("findFirstAdmin: users 조회 실패 시 Optional.empty로 안전 폴백")
    void findFirstAdmin_returnsEmpty_whenUserQueryFails() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        doNothing().when(jdbc).execute(anyString());
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class)))
                .thenThrow(new DataAccessResourceFailureException("no such table: users"));

        SqliteUserDetailsService service = new SqliteUserDetailsService(jdbc);

        Optional<AppUserDetails> result = service.findFirstAdmin();

        assertThat(result).isEmpty();
    }
}

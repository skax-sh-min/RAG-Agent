package com.example.ragagent.security;

import com.example.ragagent.SqliteTestDatabase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SqliteUserDetailsServiceTest {

    @Test
    void concurrentBootstrapInsertsCreateOnlyOneAdmin(@TempDir Path temp) throws Exception {
        var jdbc = SqliteTestDatabase.open(temp.resolve("auth.db"));
        var service = new SqliteUserDetailsService(jdbc);
        var gate = new CyclicBarrier(2);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> {
                assertThat(service.adminExists()).isFalse();
                gate.await(5, TimeUnit.SECONDS);
                service.createAdminUser("a", "a@example.com", "hash", null);
                return null;
            });
            var second = workers.submit(() -> {
                assertThat(service.adminExists()).isFalse();
                gate.await(5, TimeUnit.SECONDS);
                service.createAdminUser("b", "b@example.com", "hash", null);
                return null;
            });
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE role = 'ADMIN'", Integer.class))
                .isEqualTo(1);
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

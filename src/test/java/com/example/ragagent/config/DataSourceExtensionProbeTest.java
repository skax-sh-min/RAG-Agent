package com.example.ragagent.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** FIRST_RUN_SETUP_DESIGN §5.1 — 확장을 풀 밖에서 한 번 시험한다. 실패하면 사유가 돌아오고 던지지 않는다. */
class DataSourceExtensionProbeTest {

    @Test
    @DisplayName("없는 바이너리 — 사유를 돌려준다(던지지 않는다)")
    void missingBinary() {
        String problem = DataSourceConfig.probeExtension("SELECT load_extension('C:/no/such/vec0')");
        assertThat(problem).isNotBlank();
    }
}

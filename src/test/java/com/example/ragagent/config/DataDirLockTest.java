package com.example.ragagent.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** APP_HOME_DESIGN §4 — 데이터 폴더 하나를 앱 하나만 쓴다. 다른 프로세스는 진짜로 띄운다(파일 잠금은 프로세스 단위다). */
class DataDirLockTest {

    @TempDir Path dir;

    @Test
    @DisplayName("다른 프로세스가 잡고 있으면 그 프로세스 번호와 함께 거절하고, 그 프로세스가 죽으면 다시 잡힌다")
    void refusesWhileAnotherProcessHoldsIt() throws Exception {
        Process other = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Holder.class.getName(), dir.toString())
                .redirectErrorStream(true).start();
        try {
            assertThat(other.inputReader().readLine()).isEqualTo("locked");
            assertThatThrownBy(() -> DataDirLock.acquire(dir, Duration.ofMillis(300)))
                    .isInstanceOf(DataDirInUseException.class)
                    .hasMessageContaining(dir.toString()).hasMessageContaining("프로세스 " + other.pid());
        } finally {
            other.destroyForcibly().waitFor();
        }
        DataDirLock.acquire(dir, Duration.ofSeconds(5)).close();
    }

    @Test
    @DisplayName("한 프로세스 안에서는 나눠 쓰고, 마지막이 놓아야 풀린다. 두 번 닫아도 한 번만 센다")
    void sharedInsideOneProcess() throws Exception {
        DataDirLock a = DataDirLock.acquire(dir);
        DataDirLock b = DataDirLock.acquire(dir.resolve("../" + dir.getFileName()));
        a.close();
        a.close();
        assertThat(Files.readString(dir.resolve(DataDirLock.FILE))).as("잠긴 동안에도 읽을 수 있다")
                .isEqualTo(Long.toString(ProcessHandle.current().pid()));
        b.close();
        Files.delete(dir.resolve(DataDirLock.FILE));
    }

    /** 잠그고 죽을 때까지 기다린다. */
    public static class Holder {
        public static void main(String[] args) throws Exception {
            DataDirLock.acquire(Path.of(args[0]));
            System.out.println("locked");
            Thread.sleep(60_000);
        }
    }
}

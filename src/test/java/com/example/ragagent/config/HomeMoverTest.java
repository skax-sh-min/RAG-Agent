package com.example.ragagent.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** APP_HOME_DESIGN §7 — {@code --move-home}. */
class HomeMoverTest {

    @TempDir Path tmp;
    private Path work;
    private Path data;
    private Path home;
    private String output;

    @BeforeEach
    void oldFolder() throws Exception {
        work = Files.createDirectories(tmp.resolve("app"));
        data = Files.createDirectories(work.resolve("data"));
        home = tmp.resolve("home");
        try (Connection c = db(data.resolve("memory.db"))) {
            wal(c);
            try (var st = c.createStatement()) {
                st.executeUpdate("CREATE TABLE t(v)");
                st.executeUpdate("INSERT INTO t VALUES ('대화')");
            }
        }
        for (String f : new String[]{"documents/a.docx", "documents/versions/v9/b.docx", "documents/backup/old_20260101_000000.docx", "converted/a.md",
                "images/x/p.png", "db-backups/memory-20260101-000000.db", "db-backups/memory-20260101-000000.db.converted/a.md",
                "audit/audit.log", "logs/rag-agent.log", "secret.key", "native/sqlite-vec/vec0.dll", "chroma/c.bin", "rag-agent.jar"}) {
            Files.writeString(Files.createDirectories(data.resolve(f).getParent()).resolve(data.resolve(f).getFileName()), "내용 " + f);
        }
    }

    private static Connection db(Path file) throws Exception {
        return DriverManager.getConnection("jdbc:sqlite:" + file);
    }

    private static void wal(Connection c) throws Exception {
        try (var st = c.createStatement(); var r = st.executeQuery("PRAGMA journal_mode=WAL")) {
            assertThat(r.getString(1)).isEqualTo("wal");
        }
    }

    private int move(Map<String, String> env) {
        var out = new ByteArrayOutputStream();
        int code = HomeMover.run(work, home.toString(), env, new PrintStream(out, true, StandardCharsets.UTF_8));
        output = out.toString(StandardCharsets.UTF_8);
        return code;
    }

    @Test
    @DisplayName("데이터 · 백업 · 로그를 제자리로 가르고, 옛 파일은 지우지 않고 치워 둔다")
    void movesAndKeepsTheOriginals() throws Exception {
        assertThat(move(Map.of())).as(output).isZero();

        for (String f : new String[]{"data/documents/a.docx", "data/documents/versions/v9/b.docx", "data/converted/a.md", "data/images/x/p.png", "data/secret.key",
                "backup/documents/old_20260101_000000.docx", "backup/db/memory-20260101-000000.db", "backup/db/memory-20260101-000000.db.converted/a.md",
                "logs/audit/audit.log", "logs/rag-agent.log"}) {
            assertThat(home.resolve(f)).as(f).isRegularFile();
        }
        assertThat(home.resolve("data/db-backups")).doesNotExist();
        assertThat(home.resolve("data/documents/backup")).doesNotExist();
        assertThat(home.resolve(".moving")).doesNotExist();
        try (Connection c = db(home.resolve("data/memory.db")); var r = c.createStatement().executeQuery("SELECT v FROM t")) {
            assertThat(r.next()).isTrue();
            assertThat(r.getString(1)).isEqualTo("대화");
        }

        try (var s = Files.list(work)) {
            Path aside = s.filter(p -> p.getFileName().toString().startsWith("data.moved-")).findFirst().orElseThrow();
            assertThat(aside.resolve("documents/a.docx")).hasContent("내용 documents/a.docx");
            assertThat(aside.resolve("memory.db")).isRegularFile();
        }
        // Chroma 컨테이너가 붙잡은 폴더와 다시 생기는 것은 그대로 둔다
        assertThat(data.resolve("chroma/c.bin")).exists();
        assertThat(data.resolve("rag-agent.jar")).exists();
        assertThat(data.resolve("memory.db")).doesNotExist();
    }

    @Test
    @DisplayName("옮긴 뒤 DATA_DIR 이 아직 옛 폴더를 가리키면, 빈 DB 를 만들지 않고 옮긴 곳을 말하며 멈춘다")
    void theOldFolderIsRefusedAfterwards() throws Exception {
        Files.writeString(work.resolve(".env"), "SERVER_PORT=1\nDATA_DIR=./data\n");
        assertThat(move(Map.of())).as(output).isZero();
        assertThat(output).contains(".env 의 DATA_DIR 줄을 지우세요", "RAG_AGENT_HOME=" + home);

        assertThatThrownBy(() -> DataSourceConfig.refuseMovedFolder(data)).isInstanceOf(DataDirException.class).hasMessageContaining(home.toString());
        DataSourceConfig.refuseMovedFolder(home.resolve("data"));
        Files.writeString(data.resolve("memory.db"), "되돌린 DB");
        DataSourceConfig.refuseMovedFolder(data);
    }

    @Test
    @DisplayName("다른 프로그램이 DB 를 열고 있으면 아무것도 바꾸지 않고 거절한다 — 잠금 파일을 모르는 옛 버전의 앱도")
    void refusesWhileTheDatabaseIsOpen() throws Exception {
        try (Connection app = db(data.resolve("memory.db"))) {
            wal(app);
            assertThat(move(Map.of())).isEqualTo(2);
            assertThat(output).contains("앱을 끄고 다시 하세요");
        }
        assertThat(data.resolve("documents/a.docx")).exists();
        assertThat(home.resolve("data")).doesNotExist();
    }

    @Test
    @DisplayName("새 자리에 파일이 있거나, 옮길 데이터가 없거나, 새 자리가 옛 폴더 안이면 거절한다")
    void refusesUnsafeTargets() throws IOException {
        Files.writeString(Files.createDirectories(home.resolve("data")).resolve("memory.db"), "다른 앱의 DB");
        assertThat(move(Map.of())).isEqualTo(2);
        assertThat(home.resolve("data/memory.db")).hasContent("다른 앱의 DB");

        home = data.resolve("inside");
        assertThat(move(Map.of())).isEqualTo(2);
        home = tmp.resolve("h2");
        assertThat(move(Map.of("DATA_DIR", tmp.resolve("none").toString()))).isEqualTo(2);
        assertThat(output).contains("옮길 데이터가 없습니다");
        assertThat(data.resolve("memory.db")).exists();
    }

    @Test
    @DisplayName("DB 백업을 다른 곳에 두는 배포(DB_BACKUP_DIR)의 옛 백업 폴더는 건드리지 않는다")
    void leavesBackupsKeptElsewhere() {
        assertThat(move(Map.of("DB_BACKUP_DIR", tmp.resolve("b").toString()))).as(output).isZero();
        assertThat(home.resolve("backup/db")).doesNotExist();
        assertThat(data.resolve("db-backups/memory-20260101-000000.db")).exists();
    }
}

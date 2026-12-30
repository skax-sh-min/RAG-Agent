package com.example.ragagent.config;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 쓰던 데이터 폴더를 앱 홈으로 옮긴다 — {@code java -jar rag-agent.jar --move-home[=폴더]}(APP_HOME_DESIGN §7). 스프링 없이 돈다.
 *
 * <p>복사하고 글자까지 견준 뒤에야 옛 것을 {@code data.moved-<날짜>} 로 치운다. <b>지우지 않는다</b> — 되돌릴 자리다. 옛 폴더에는 옮긴 곳을 적은
 * {@link #MOVED} 를 남긴다: {@code DATA_DIR} 이 아직 그 폴더를 가리키면 앱이 빈 DB 를 새로 만드는 대신 멈추게 한다.
 */
public final class HomeMover {

    /** 옛 폴더에 남기는 표지 — 내용은 옮긴 앱 홈의 경로. */
    public static final String MOVED = "MOVED-TO.txt";
    public static final String OPTION = "--move-home";
    static final String DB = "memory.db";

    /** 옛 자리 → 새 자리. 앞엣것이 먼저다(하위 폴더를 부모보다 먼저 가른다). */
    private static final List<Map.Entry<String, String>> PLACES = List.of(
            Map.entry("db-backups", "backup/db"),
            Map.entry("documents/backup", "backup/documents"),
            Map.entry("audit", "logs/audit"),
            Map.entry("logs", "logs"));
    /** 옮기지 않는 것 — 다시 생기는 것 · 실행 파일 · Chroma 컨테이너가 붙잡고 있는 폴더. */
    private static final List<String> LEFT = List.of("native", "chroma", "updates", DataDirLock.FILE, MOVED, DB + "-wal", DB + "-shm");

    /** 할 수 없는 까닭 — 메시지를 그대로 보인다. */
    static final class Refused extends RuntimeException {
        Refused(String message) {
            super(message);
        }
    }

    private record Copy(Path from, Path to) {}

    private final Path source;
    private final Path home;
    private final boolean dbBackupsElsewhere;
    private final PrintStream out;

    HomeMover(Path source, Path home, boolean dbBackupsElsewhere, PrintStream out) {
        this.source = source;
        this.home = home;
        this.dbBackupsElsewhere = dbBackupsElsewhere;
        this.out = out;
    }

    /** 명령줄에 {@link #OPTION} 이 있으면 옮기고 종료 코드를 돌려준다. 없으면 {@code null}. */
    public static Integer runIfAsked(String[] args) {
        for (String a : args) {
            if (a.equals(OPTION) || a.startsWith(OPTION + "=")) {
                String to = a.length() > OPTION.length() ? a.substring(OPTION.length() + 1) : "";
                return run(Path.of("").toAbsolutePath(), to, System.getenv(), System.out);
            }
        }
        return null;
    }

    static int run(Path workDir, String to, Map<String, String> env, PrintStream out) {
        Map<String, String> dotEnv = readDotEnv(workDir.resolve(".env"));
        String dataDir = first(env.get("DATA_DIR"), dotEnv.get("DATA_DIR"));
        String target = first(to, env.get("RAG_AGENT_HOME"), dotEnv.get("RAG_AGENT_HOME"));
        Path source = workDir.resolve(expand(dataDir == null ? "data" : dataDir)).normalize();
        Path standard = Path.of(System.getProperty("user.home"), ".rag-agent");
        Path home = target == null ? standard : workDir.resolve(expand(target)).normalize();
        try {
            if (first(env.get("SQLITE_VEC_DB_PATH"), dotEnv.get("SQLITE_VEC_DB_PATH")) != null) {
                throw new Refused("SQLITE_VEC_DB_PATH 를 쓰는 배포입니다 — 먼저 DB 를 " + source.resolve(DB) + " 로 옮기고 그 변수를 지우세요(OPERATOR_MANUAL §6.2.1).");
            }
            Path old = new HomeMover(source, home, first(env.get("DB_BACKUP_DIR"), dotEnv.get("DB_BACKUP_DIR")) != null, out).move();
            out.println();
            out.println("옮겼습니다: " + home);
            out.println("옛 파일은 지우지 않고 여기 두었습니다: " + old);
            List<String> todo = new ArrayList<>();
            if (dotEnv.get("DATA_DIR") != null) todo.add(".env 의 DATA_DIR 줄을 지우세요.");
            else if (dataDir != null) todo.add("환경변수 DATA_DIR 을 지우세요.");
            if (!home.equals(standard) && !home.toString().equals(first(env.get("RAG_AGENT_HOME"), dotEnv.get("RAG_AGENT_HOME")))) {
                todo.add("RAG_AGENT_HOME=" + home + " 를 정하세요(기본 위치가 아닙니다).");
            }
            todo.add("app-launcher 로 띄운다면 런처 설정의 env.DATA_DIR 과 backup.paths 도 고치세요(OPERATOR_MANUAL §6.2.3).");
            out.println("다시 띄우기 전에:");
            todo.forEach(t -> out.println("  - " + t));
            return 0;
        } catch (Refused e) {
            out.println("옮기지 않았습니다: " + e.getMessage());
            return 2;
        } catch (DataDirException e) {
            out.println("옮기지 않았습니다: " + e.getMessage() + " — 앱을 끄고 다시 하세요.");
            return 2;
        } catch (IOException | SQLException | IllegalStateException e) {
            out.println("옮기다 멈췄습니다: " + e.getMessage());
            out.println("옛 폴더의 데이터는 그대로입니다: " + source);
            return 1;
        }
    }

    /** @return 옛 파일을 치워 둔 폴더 */
    Path move() throws IOException, SQLException {
        if (!Files.isRegularFile(source.resolve(DB))) throw new Refused("옮길 데이터가 없습니다 — " + source.resolve(DB) + " 가 없습니다.");
        if (home.startsWith(source)) throw new Refused("새 위치가 옛 데이터 폴더 안입니다: " + home);
        if (source.equals(home.resolve("data"))) throw new Refused("이미 새 위치에 있습니다: " + source);
        for (String d : List.of("data", "backup", "logs")) {
            if (hasFiles(home.resolve(d))) throw new Refused("새 위치에 이미 파일이 있습니다: " + home.resolve(d) + " — 다른 폴더를 정하거나 비운 뒤 다시 하세요.");
        }
        out.println("옮기는 중: " + source + " → " + home);
        try (DataDirLock lock = DataDirLock.acquire(source, Duration.ZERO)) {
            closeWal(source.resolve(DB));
            List<Path> entries = entries();
            List<Copy> copies = plan(entries);
            checkSpace(copies);
            Path staging = home.resolve(".moving");
            deleteTree(staging);   // 지난번에 멈춘 사본 — 이 명령만 만든다
            try {
                for (Copy c : copies) {
                    Path to = staging.resolve(home.relativize(c.to()));
                    Files.createDirectories(to.getParent());
                    Files.copy(c.from(), to, StandardCopyOption.COPY_ATTRIBUTES);
                    if (Files.mismatch(c.from(), to) != -1) throw new IOException("사본이 원본과 다릅니다: " + c.from());
                }
                quickCheck(staging.resolve("data").resolve(DB));
                try (Stream<Path> made = Files.list(staging)) {
                    for (Path p : made.sorted().toList()) {
                        Path to = home.resolve(p.getFileName());
                        deleteTree(to);   // 위에서 파일이 없음을 확인한 빈 폴더
                        Files.move(p, to);
                    }
                }
            } finally {
                deleteTree(staging);
            }
            out.println("파일 " + copies.size() + "개를 복사하고 원본과 같은지 확인했습니다.");
            return putAside(entries);
        }
    }

    /** 옮길 맨 위 항목 — 실행용 jar 와 {@link #LEFT} 는 뺀다. */
    private List<Path> entries() throws IOException {
        try (Stream<Path> s = Files.list(source)) {
            return s.filter(p -> !LEFT.contains(p.getFileName().toString()) && !p.getFileName().toString().endsWith(".jar"))
                    .filter(p -> !(dbBackupsElsewhere && p.getFileName().toString().equals("db-backups"))).sorted().toList();
        }
    }

    private List<Copy> plan(List<Path> entries) throws IOException {
        List<Copy> copies = new ArrayList<>();
        for (Path e : entries) {
            try (Stream<Path> files = Files.walk(e)) {
                for (Path f : files.filter(Files::isRegularFile).toList()) {
                    String rel = source.relativize(f).toString().replace('\\', '/');
                    String to = PLACES.stream().filter(m -> rel.startsWith(m.getKey() + "/")).findFirst()
                            .map(m -> m.getValue() + rel.substring(m.getKey().length())).orElse("data/" + rel);
                    copies.add(new Copy(f, home.resolve(to)));
                }
            }
        }
        return copies;
    }

    private void checkSpace(List<Copy> copies) throws IOException {
        long need = 0;
        for (Copy c : copies) need += Files.size(c.from());
        Files.createDirectories(home);
        long free = Files.getFileStore(home).getUsableSpace();
        out.println("파일 " + copies.size() + "개, " + need / (1 << 20) + "MB");
        if (free < need + need / 10 + (100L << 20)) {
            throw new Refused("빈 공간이 모자랍니다: " + need / (1 << 20) + "MB 를 복사해야 하는데 " + free / (1 << 20) + "MB 남았습니다.");
        }
    }

    /**
     * WAL 을 DB 파일에 합치고 닫는다 — 파일 하나만 복사하면 되게. 다른 프로세스가 열고 있으면 SQLite 가 거절하므로, 잠금 파일을 모르는 옛 버전의
     * 앱이 떠 있는 것도 여기서 드러난다. 앱은 다시 열 때 WAL 로 되돌린다.
     */
    private static void closeWal(Path db) throws SQLException {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout=1000");
            try (ResultSet r = st.executeQuery("PRAGMA journal_mode=DELETE")) {
                if (!r.next() || !"delete".equalsIgnoreCase(r.getString(1))) throw new Refused("DB 를 다른 프로그램이 쓰고 있습니다 — 앱을 끄고 다시 하세요: " + db);
            }
        } catch (SQLException e) {
            if (String.valueOf(e.getMessage()).contains("SQLITE_BUSY") || String.valueOf(e.getMessage()).contains("locked")) {
                throw new Refused("DB 를 다른 프로그램이 쓰고 있습니다 — 앱을 끄고 다시 하세요: " + db);
            }
            throw e;
        }
    }

    private static void quickCheck(Path db) throws SQLException, IOException {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement st = c.createStatement();
             ResultSet r = st.executeQuery("PRAGMA quick_check")) {
            String result = r.next() ? r.getString(1) : "-";
            // 벡터 표(vec0)는 확장 없이 검사할 수 없다 — 파일은 이미 원본과 글자까지 같음을 확인했다
            if (!"ok".equalsIgnoreCase(result) && !result.contains("vec0")) throw new IOException("옮긴 DB 의 검사에 실패했습니다: " + result);
        } catch (SQLException e) {
            if (!String.valueOf(e.getMessage()).contains("vec0")) throw e;
        }
    }

    private Path putAside(List<Path> entries) throws IOException {
        Path aside = source.resolveSibling(source.getFileName() + ".moved-" + LocalDate.now(java.time.ZoneId.of("Asia/Seoul")));
        for (int i = 2; Files.exists(aside); i++) aside = aside.resolveSibling(aside.getFileName().toString().replaceFirst("(_\\d+)?$", "_" + i));
        Files.writeString(source.resolve(MOVED), home.toString());
        Files.createDirectory(aside);
        for (Path e : entries) Files.move(e, aside.resolve(e.getFileName()));
        return aside;
    }

    private static boolean hasFiles(Path dir) throws IOException {
        if (!Files.exists(dir)) return false;
        try (Stream<Path> s = Files.walk(dir)) {
            return s.anyMatch(Files::isRegularFile);
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                Files.delete(f);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** {@code .env} 의 {@code 이름=값} 줄 — 실행 스크립트가 읽는 파일이라 {@code java -jar} 로 직접 부르면 환경변수에 없다. */
    private static Map<String, String> readDotEnv(Path file) {
        Map<String, String> m = new java.util.HashMap<>();
        try {
            if (Files.isRegularFile(file)) {
                for (String line : Files.readAllLines(file)) {
                    int eq = line.indexOf('=');
                    if (eq > 0 && !line.startsWith("#")) m.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip().replaceAll("^([\"'])(.*)\\1$", "$2"));
                }
            }
        } catch (IOException e) {
            // 읽지 못하면 없는 것으로 본다 — 아래에서 옮길 데이터가 없다고 말한다
        }
        m.values().removeIf(String::isBlank);
        return m;
    }

    /** 이 폴더의 데이터를 옮긴 앱 홈 — 옮긴 적이 없거나, 데이터를 되돌려 놓았으면 {@code null}. */
    public static Path movedTo(Path dataDir) {
        try {
            Path moved = dataDir.resolve(MOVED);
            return Files.isRegularFile(moved) && !Files.exists(dataDir.resolve(DB)) ? Path.of(Files.readString(moved).strip()) : null;
        } catch (IOException | java.nio.file.InvalidPathException e) {
            return null;
        }
    }

    private static String first(String... values) {
        for (String v : values) if (v != null && !v.isBlank()) return v.strip();
        return null;
    }

    private static String expand(String p) {
        return p.equals("~") || p.startsWith("~/") || p.startsWith("~\\") ? System.getProperty("user.home") + p.substring(1) : p;
    }
}

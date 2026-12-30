package com.example.ragagent.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * 데이터 폴더 하나를 앱 하나만 쓰게 하는 잠금 — {@code {data-dir}/.lock}(APP_HOME_DESIGN §4). SQLite 는 두 프로세스가 같은 파일을 열어도 막지
 * 않지만, 이 앱은 레지스트리·버전·설정을 메모리에 들고 있고 개발 중인 버전이 새 스키마를 운영 DB 에 적용할 수도 있다.
 *
 * <p>OS 의 파일 잠금이라 앱이 어떻게 죽어도 풀린다. 잠그는 자리는 파일 끝 너머의 한 바이트다 — Windows 에서는 잠근 구간을 남이 읽지 못하므로,
 * 앞에 적은 프로세스 번호를 읽고 실행 중에 폴더를 복사할 수 있게.
 */
public final class DataDirLock implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DataDirLock.class);

    static final String FILE = ".lock";
    /** 먼저 뜬 앱이 끝나는 중일 수 있다(재시작) — 이만큼 기다려 본다. */
    static final Duration WAIT = Duration.ofSeconds(5);

    /** 이 프로세스가 잡은 것 — 파일 잠금은 프로세스 단위라 한 프로세스의 컨텍스트 여럿(테스트)은 하나를 나눠 쓴다. */
    private static final Map<Path, Held> HELD = new HashMap<>();

    private static final class Held {
        FileChannel channel;
        int users;
    }

    private final Path file;
    private boolean closed;

    private DataDirLock(Path file) {
        this.file = file;
    }

    /** 잠근다. 다른 프로세스가 쓰고 있으면 {@link DataDirException}. 잠금을 지원하지 않는 파일 시스템이면 경고하고 그냥 진행한다. */
    public static DataDirLock acquire(Path dataDir) {
        return acquire(dataDir, WAIT);
    }

    static DataDirLock acquire(Path dataDir, Duration wait) {
        Path file = dataDir.toAbsolutePath().normalize().resolve(FILE);
        synchronized (HELD) {
            Held held = HELD.get(file);
            if (held == null) {
                held = new Held();
                held.channel = open(file, wait);
                HELD.put(file, held);
            }
            held.users++;
        }
        return new DataDirLock(file);
    }

    private static FileChannel open(Path file, Duration wait) {
        FileChannel channel = null;
        try {
            Files.createDirectories(file.getParent());
            channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            long deadline = System.nanoTime() + wait.toNanos();
            FileLock lock;
            while ((lock = channel.tryLock(Long.MAX_VALUE - 1, 1, false)) == null) {
                if (System.nanoTime() >= deadline) {
                    String owner = read(channel);
                    channel.close();
                    throw new DataDirException("데이터 폴더를 다른 RAG Agent 가 쓰고 있습니다: " + file.getParent()
                            + (owner.isEmpty() ? "" : " (프로세스 " + owner + ")"), "먼저 띄운 앱을 끄거나, 따로 쓰려면 환경변수 RAG_AGENT_HOME 으로 다른 폴더를 정하세요.");
                }
                Thread.sleep(200);
            }
            channel.truncate(0);
            channel.write(ByteBuffer.wrap(Long.toString(ProcessHandle.current().pid()).getBytes(StandardCharsets.US_ASCII)), 0);
            return channel;
        } catch (IOException e) {
            closeQuietly(channel);
            log.warn("[DATA-DIR] 데이터 폴더를 잠그지 못해 잠금 없이 시작합니다 — 같은 폴더로 앱을 두 개 띄우지 마세요: {} ({})", file, e.toString());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            closeQuietly(channel);
            throw new IllegalStateException("데이터 폴더의 잠금을 기다리다 멈췄습니다: " + file, e);
        }
    }

    private static String read(FileChannel channel) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(20);
        channel.read(b, 0);
        return new String(b.array(), 0, b.position(), StandardCharsets.US_ASCII).strip();
    }

    @Override
    public void close() {
        synchronized (HELD) {
            if (closed) return;
            closed = true;
            Held held = HELD.get(file);
            if (held == null || --held.users > 0) return;
            HELD.remove(file);
            closeQuietly(held.channel);
        }
    }

    private static void closeQuietly(FileChannel channel) {
        try {
            if (channel != null) channel.close();
        } catch (IOException e) {
            log.debug("[DATA-DIR] 잠금 파일을 닫지 못했다: {}", e.toString());
        }
    }
}

package com.example.ragagent.setup;

import com.example.ragagent.config.DataSourceConfig;
import com.example.ragagent.config.VecExtension;
import com.example.ragagent.llm.ContextWindowProbe;
import com.example.ragagent.llm.LenientJson;
import com.example.ragagent.llm.ModelNameResolver;
import tools.jackson.databind.JsonNode;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 마법사·설정 화면의 [연결 시험] — FIRST_RUN_SETUP_DESIGN §4.3·§5.5.
 *
 * <p><b>사용자가 준 주소로 요청을 보낸다(SSRF).</b> 그래서: {@code http}/{@code https} 만, 리다이렉트는 따라가지 않고, 짧은 타임아웃
 * (연결 3초·읽기 5초 — {@code /api/v1/llm/ping} 과 같다), 응답은 해석한 결과(모델 id · 차원 · 상태)만 돌려준다 — 앱을 내부망 페이지를
 * 읽는 프록시로 쓰지 못하게. 부르는 쪽은 확인 코드(마법사)나 관리자(설정 화면)로 막는다.
 *
 * <p>시험 요청은 <b>이 서버에서</b> 나간다 — 브라우저 PC 의 {@code localhost} 가 아니다(§5.8). 실패 사유는 셋으로 나눠 말한다:
 * 연결 거부(서버가 꺼졌거나 그 PC 안에서만 받음) · 시간 초과(방화벽) · 그 밖(HTTP 상태·모델 없음).
 */
public final class SetupProbe {

    private SetupProbe() {}

    static final Duration CONNECT = Duration.ofSeconds(3);
    static final Duration READ = Duration.ofSeconds(5);

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(CONNECT)
            .build();

    /** 결과 한 건 — {@code ok} 면 {@code data} 에 해석한 값, 아니면 {@code failure}(refused · timeout · http · model-missing · invalid · error) 와 한 줄. */
    public record Result(boolean ok, String failure, String message, Map<String, Object> data) {
        static Result ok(Map<String, Object> data) {
            return new Result(true, null, null, data);
        }

        static Result fail(String failure, String message) {
            return new Result(false, failure, message, Map.of());
        }
    }

    /** {@code .../v1} 로 다듬는다 — 사용자는 {@code http://host:1234} 만 쓰기도 한다. 틀린 주소면 {@code null}. */
    public static String normalizeBase(String raw) {
        if (raw == null) return null;
        String s = raw.strip().replaceAll("/+$", "");
        URI u;
        try {
            u = URI.create(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (u.getScheme() == null || u.getHost() == null) return null;
        String scheme = u.getScheme().toLowerCase(java.util.Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) return null;
        return s.endsWith("/v1") ? s : s + "/v1";
    }

    /** 원격 API 의 OpenAI 호환 주소 — {@code application.properties} 의 프로바이더 기본값과 같다. */
    public static String remoteBase(String service) {
        return switch (service == null ? "" : service.toLowerCase(java.util.Locale.ROOT)) {
            case "openai" -> "https://api.openai.com/v1";
            case "gemini" -> "https://generativelanguage.googleapis.com/v1beta/openai";
            default -> null;
        };
    }

    /** 원격 API — 키로 모델 목록을 받아 본다(키가 맞는가). 창은 재지 않는다. */
    public static Result remote(String service, String apiKey) {
        String base = remoteBase(service);
        if (base == null) return Result.fail("invalid", "서비스는 openai 또는 gemini 입니다");
        if (apiKey == null || apiKey.isBlank()) return Result.fail("invalid", "API 키를 넣으세요");
        try {
            List<String> ids = models(base, apiKey.strip());
            return Result.ok(Map.of("models", ids.size() > 50 ? ids.subList(0, 50) : ids, "modelCount", ids.size()));
        } catch (Exception e) {
            return classify(e);
        }
    }

    /** LLM — 닿는가, 모델 목록, 고른 모델이 있는가, 창. */
    public static Result llm(String rawBase, String model) {
        String base = normalizeBase(rawBase);
        if (base == null) return Result.fail("invalid", "http(s) 주소여야 합니다");
        List<String> ids;
        try {
            ids = models(base);
        } catch (Exception e) {
            return classify(e);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("baseUrl", base);
        data.put("models", ids);
        if (model != null && !model.isBlank()) {
            ModelNameResolver.Resolution res = ModelNameResolver.resolve(model, ids);
            if (!res.found()) {
                return Result.fail("model-missing", res.ambiguous() ? "모델 이름이 여럿에 걸립니다: " + res.candidates()
                        : "서버에 그 모델이 없습니다");
            }
            data.put("model", res.resolved());
            String apiBase = base.substring(0, base.length() - 3);
            ContextWindowProbe.probe(apiBase, res.resolved(), (int) CONNECT.toSeconds(), (int) READ.toSeconds())
                    .ifPresent(ctx -> data.put("contextTokens", ctx));
            // 목록에 있어도 답을 못 할 수 있다(모델이 로드되지 않음 · GPU 소실) — 1토큰 한 번으로 확인한다(§4.3)
            Result inference = infer(base, res.resolved());
            if (!inference.ok()) return inference;
            data.put("inferenceMs", inference.data().get("ms"));
        }
        return Result.ok(data);
    }

    /** 모델이 첫 요청에 로드되는 서버(LM Studio 의 JIT)는 몇 초가 걸린다 — 이 한 번만 길게 기다린다. */
    static final Duration INFERENCE = Duration.ofSeconds(30);

    /** {@code max_tokens=1} 로 한 번 묻는다. 200 이면 내용이 비어도 된다(생각하는 모델은 1토큰 안에 답을 못 낸다). */
    static Result infer(String base, String model) {
        try {
            String body = LenientJson.MAPPER.writeValueAsString(Map.of(
                    "model", model, "max_tokens", 1, "stream", false,
                    "messages", List.of(Map.of("role", "user", "content", "ping"))));
            long t0 = System.nanoTime();
            HttpResponse<String> r = CLIENT.send(HttpRequest.newBuilder(URI.create(base + "/chat/completions"))
                    .timeout(INFERENCE).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 != 2) {
                return Result.fail("inference", "모델이 답하지 못했습니다(HTTP " + r.statusCode() + ") — 서버에서 모델이 로드됐는지 확인하세요");
            }
            return Result.ok(Map.of("ms", (System.nanoTime() - t0) / 1_000_000));
        } catch (Exception e) {
            Result c = classify(e);
            return c.failure().equals("timeout")
                    ? Result.fail("inference", "모델이 " + INFERENCE.toSeconds() + "초 안에 답하지 않았습니다 — 서버에서 모델이 로드됐는지 확인하세요")
                    : c;
        }
    }

    /** 임베딩 — 모델 목록과 시험 임베딩 한 번(돌아온 벡터의 길이가 차원). */
    public static Result embedding(String rawBase, String model) {
        String base = normalizeBase(rawBase);
        if (base == null) return Result.fail("invalid", "http(s) 주소여야 합니다");
        try {
            List<String> ids = models(base);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("baseUrl", base);
            data.put("models", ids);
            if (model == null || model.isBlank()) return Result.ok(data);
            ModelNameResolver.Resolution res = ModelNameResolver.resolve(model, ids);
            String useModel = res.found() ? res.resolved() : model;
            String body = LenientJson.MAPPER.writeValueAsString(Map.of("model", useModel, "input", "connection test"));
            HttpResponse<String> r = CLIENT.send(HttpRequest.newBuilder(URI.create(base + "/embeddings"))
                    .timeout(READ).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 != 2) return Result.fail("http", "임베딩 요청이 HTTP " + r.statusCode() + " 로 실패했습니다");
            JsonNode vec = LenientJson.MAPPER.readTree(r.body()).path("data").path(0).path("embedding");
            if (!vec.isArray() || vec.isEmpty()) return Result.fail("error", "임베딩 응답에 벡터가 없습니다");
            data.put("model", useModel);
            data.put("dimensions", vec.size());
            return Result.ok(data);
        } catch (Exception e) {
            return classify(e);
        }
    }

    /** Chroma — {@code /api/v2/heartbeat}. */
    public static Result chroma(String host, int port) {
        String h = host == null ? "" : host.strip().replaceAll("/+$", "");
        if (!h.startsWith("http://") && !h.startsWith("https://")) h = "http://" + h;
        URI u;
        try {
            u = URI.create(h + ":" + port + "/api/v2/heartbeat");
            if (u.getHost() == null) return Result.fail("invalid", "주소가 올바르지 않습니다");
        } catch (IllegalArgumentException e) {
            return Result.fail("invalid", "주소가 올바르지 않습니다");
        }
        try {
            HttpResponse<Void> r = CLIENT.send(HttpRequest.newBuilder(u).timeout(READ).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            return r.statusCode() / 100 == 2 ? Result.ok(Map.of()) : Result.fail("http", "Chroma 가 HTTP " + r.statusCode() + " 로 답했습니다");
        } catch (Exception e) {
            return classify(e);
        }
    }

    /** 내장 sqlite-vec — jar 의 확장을 꺼내 메모리 DB 에서 한 번 올려 본다. */
    public static Result sqliteVec(Path dataDir) {
        if (!VecExtension.isBundled()) return Result.fail("error", "이 빌드에는 sqlite-vec 확장이 들어 있지 않습니다");
        try {
            Path ext = VecExtension.extractTo(dataDir.toAbsolutePath().normalize().resolve("native"));
            String problem = DataSourceConfig.probeExtension("SELECT load_extension('" + ext.toString().replace('\\', '/') + "')");
            return problem == null ? Result.ok(Map.of("platform", VecExtension.platform()))
                    : Result.fail("error", "확장을 올리지 못했습니다(" + VecExtension.platform() + "): " + problem);
        } catch (Exception e) {
            return Result.fail("error", "확장을 꺼내지 못했습니다: " + e.getMessage());
        }
    }

    private static List<String> models(String base) throws Exception {
        return models(base, null);
    }

    private static List<String> models(String base, String apiKey) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + "/models")).timeout(READ).GET();
        if (apiKey != null) b.header("Authorization", "Bearer " + apiKey);
        HttpResponse<String> r = CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() / 100 != 2) throw new HttpStatus(r.statusCode());
        JsonNode data = LenientJson.MAPPER.readTree(r.body()).path("data");
        if (!data.isArray()) throw new IllegalStateException("모델 목록이 아닌 응답입니다 — OpenAI 호환 주소(…/v1)인지 확인하세요");
        List<String> ids = new ArrayList<>();
        for (JsonNode n : data) {
            String id = n.path("id").asText(null);
            if (id != null) ids.add(id);
        }
        return ids;
    }

    private static final class HttpStatus extends Exception {
        final int status;

        HttpStatus(int status) {
            super("HTTP " + status);
            this.status = status;
        }
    }

    static Result classify(Throwable e) {
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof HttpConnectTimeoutException || c instanceof HttpTimeoutException
                    || c instanceof java.net.SocketTimeoutException) {
                return Result.fail("timeout", "시간 안에 답이 없습니다 — 방화벽이 막고 있을 수 있습니다");
            }
            if (c instanceof ConnectException) {
                return Result.fail("refused", "연결이 거부됐습니다 — 서버가 꺼져 있거나 그 PC 안에서만 받도록 되어 있습니다");
            }
            if (c instanceof HttpStatus h) {
                return Result.fail("http", h.status == 401 || h.status == 403 ? "키가 받아들여지지 않았습니다(HTTP " + h.status + ")"
                        : "서버가 HTTP " + h.status + " 로 답했습니다");
            }
        }
        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        String m = e.getMessage();
        return Result.fail("error", m == null ? e.getClass().getSimpleName() : m);
    }
}

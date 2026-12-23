package com.example.ragagent.controller;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.exception.RagException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Locale;

/**
 * RFC 9457 ProblemDetail responses for all domain + infrastructure exceptions.
 * All RagException subclasses are routed here; HTMX requests get an HX-Reswap:none header
 * so the client can handle the error body without swapping content.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final AppProperties props;

    public GlobalExceptionHandler(AppProperties props) {
        this.props = props;
    }

    @ExceptionHandler(RagException.class)
    public ResponseEntity<ProblemDetail> handleRag(RagException ex, HttpServletRequest req) {
        String traceId = MDC.get("traceId");
        if (ex.httpStatus() >= 500) log.error("[{}][{}] {}", ex.errorCode(), traceId, ex.getMessage(), ex);
        else log.warn("[{}][{}] {}", ex.errorCode(), traceId, ex.getMessage());

        ProblemDetail pd = ProblemDetail.forStatus(ex.httpStatus());
        pd.setTitle(ex.errorCode());
        pd.setDetail(ex.getMessage());
        pd.setProperty("errorCode", ex.errorCode());
        pd.setProperty("traceId", traceId);

        ResponseEntity.BodyBuilder builder = ResponseEntity.status(ex.httpStatus());
        if (ex.retryAfterSeconds() >= 0) {
            builder = builder.header("Retry-After", String.valueOf(ex.retryAfterSeconds()));
        }
        if (req.getHeader("HX-Request") != null) {
            builder = builder.header("HX-Reswap", "none");
        }
        return builder.body(pd);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ProblemDetail handleUploadSize(MaxUploadSizeExceededException ex) {
        ProblemDetail pd = ProblemDetail.forStatus(HttpStatus.PAYLOAD_TOO_LARGE);
        pd.setTitle("File Too Large");
        pd.setDetail("Upload exceeds the maximum allowed size.");
        pd.setProperty("errorCode", "RAG-UP-003");
        return pd;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail handleBadRequest(IllegalArgumentException ex) {
        ProblemDetail pd = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
        pd.setTitle("Bad Request");
        pd.setDetail(ex.getMessage());
        return pd;
    }

    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    @ExceptionHandler(AsyncRequestTimeoutException.class)
    public void handleAsyncTimeout(HttpServletRequest req) {
        // All current async endpoints are SseEmitter-based (chat stream, indexing progress) and
        // construct their emitter with props.sseTimeoutMs() — that per-emitter value governs the
        // timeout, not the global spring.mvc.async.request-timeout (set to -1/unlimited).
        log.info("[TIMEOUT:ASYNC_MVC] {} {} (app.sse-timeout-seconds={}s)",
                req.getMethod(), req.getRequestURI(), props.sseTimeoutMs() / 1000);
    }

    /**
     * 컨트롤러가 의도해서 던진 상태 코드(예: 남의 영향도 작업은 404)를 그대로 돌려준다 — 이것이 없으면 아래 {@code Exception} 처리기가 500 으로 바꾼다.
     */
    @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
    public ProblemDetail handleResponseStatus(org.springframework.web.server.ResponseStatusException ex) {
        ProblemDetail pd = ProblemDetail.forStatus(ex.getStatusCode());
        pd.setTitle(HttpStatus.valueOf(ex.getStatusCode().value()).getReasonPhrase());
        return pd;
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ProblemDetail handleNoResource(NoResourceFoundException ex) {
        ProblemDetail pd = ProblemDetail.forStatus(HttpStatus.NOT_FOUND);
        pd.setTitle("Not Found");
        pd.setDetail(ex.getMessage());
        return pd;
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<?> handleUnexpected(Exception ex, HttpServletRequest req) {
        String traceId = MDC.get("traceId");

        if (isClientAbort(ex) || (isSseRequest(req) && hasIoExceptionCause(ex))) {
            log.debug("[RAG-INT-001][{}] Client disconnected on {} {}", traceId, req.getMethod(), req.getRequestURI());
            return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
        }

        HttpStatusCode badRequest = clientErrorStatus(ex);
        if (badRequest != null) {
            log.info("[{}] {} {} → {}: {}", traceId, req.getMethod(), req.getRequestURI(), badRequest.value(), ex.getMessage());
            return clientError(ex, badRequest, req);
        }

        if (isSseRequest(req)) {
            log.warn("[RAG-INT-001][{}] SSE exception on {} {}", traceId, req.getMethod(), req.getRequestURI(), ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }

        log.error("[RAG-INT-001][{}] Unhandled exception on {} {}", traceId, req.getMethod(), req.getRequestURI(), ex);

        if (isHtmlPageRequest(req)) {
            // Full browser page navigation (not HTMX/API) — ProblemDetail has no HTML
            // message converter, so writing it here would throw a second exception
            // (HttpMessageNotWritableException) on top of the original one.
            return ResponseEntity.internalServerError().contentType(MediaType.TEXT_HTML)
                    .body(htmlPage("500 - Internal Server Error", "An unexpected error occurred. Please try again."));
        }

        ProblemDetail pd = ProblemDetail.forStatus(HttpStatus.INTERNAL_SERVER_ERROR);
        pd.setTitle("Internal Server Error");
        pd.setDetail("An unexpected error occurred. Please try again.");
        pd.setProperty("errorCode", "RAG-INT-001");
        pd.setProperty("traceId", traceId);
        return ResponseEntity.internalServerError().body(pd);
    }

    /**
     * 부른 쪽의 잘못인가 — 깨진 JSON · 모르는 값 · 빠진 파라미터(400), 틀린 메서드(405), 틀린 형식(415). 스프링이 컨트롤러에 닿기 전에 던지는 것들이라
     * 이것이 없으면 전부 500 + ERROR 로그가 되어, 호출자는 서버가 고장 난 줄 알고 로그에는 장애처럼 쌓인다.
     */
    private static HttpStatusCode clientErrorStatus(Exception ex) {
        if (ex instanceof ErrorResponse e && e.getStatusCode().is4xxClientError()) return e.getStatusCode();
        return ex instanceof HttpMessageNotReadableException || ex instanceof TypeMismatchException ? HttpStatus.BAD_REQUEST : null;
    }

    private ResponseEntity<?> clientError(Exception ex, HttpStatusCode status, HttpServletRequest req) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status);
        if (ex instanceof ErrorResponse e) response.headers(e.getHeaders());       // 405 의 Allow, 415 의 Accept
        if (isSseRequest(req) || status.value() == HttpStatus.NOT_ACCEPTABLE.value()) return response.build();  // 받겠다는 형식으로는 본문을 쓸 수 없다

        HttpStatus known = HttpStatus.resolve(status.value());
        String title = known != null ? known.getReasonPhrase() : "Bad Request";
        // 파싱 오류의 원문은 싣지 않는다 — 내부 클래스 이름이 들어 있다.
        String detail = ex instanceof ErrorResponse e && e.getBody().getDetail() != null ? e.getBody().getDetail()
                : ex instanceof MethodArgumentTypeMismatchException m ? "Invalid value for parameter '" + m.getName() + "'."
                : "The request could not be read.";
        if (isHtmlPageRequest(req)) {
            return response.contentType(MediaType.TEXT_HTML).body(htmlPage(status.value() + " - " + title, "This address cannot be opened like this."));
        }
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setTitle(title);
        return response.body(pd);
    }

    private static String htmlPage(String heading, String text) {
        return "<!DOCTYPE html><html><body><h1>" + heading + "</h1><p>" + text + "</p></body></html>";
    }

    /** Full browser page load (link click, address-bar navigation) — not HTMX (fragment swap) or API/JSON. */
    private boolean isHtmlPageRequest(HttpServletRequest req) {
        if (req.getHeader("HX-Request") != null) return false;
        String accept = req.getHeader("Accept");
        return accept != null && accept.contains(MediaType.TEXT_HTML_VALUE);
    }

    private boolean isSseRequest(HttpServletRequest req) {
        String accept = req.getHeader("Accept");
        return (accept != null && accept.contains("text/event-stream"))
                || req.getRequestURI().contains("/ui/documents/progress/")
                || req.getRequestURI().contains("/ui/chat/stream");
    }

    private boolean isClientAbort(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            String className = cur.getClass().getName();
            if (className.contains("ClientAbortException") || className.contains("AsyncRequestNotUsableException")) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String lowered = msg.toLowerCase(Locale.ROOT);
                if (lowered.contains("broken pipe")
                        || lowered.contains("connection reset")
                        || lowered.contains("forcibly closed")
                        || lowered.contains("software caused connection abort")
                        || lowered.contains("connection abort")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    /**
     * OS-localized socket abort messages (e.g. Korean Windows renders WSAECONNABORTED as
     * "현재 연결은 사용자의 호스트 시스템의 소프트웨어에 의해 중단되었습니다") don't match the English
     * substrings in {@link #isClientAbort}, so a normal client disconnect on an SSE endpoint
     * gets misreported as a server error. SSE/streaming handlers never do file I/O, so any
     * IOException surfacing from them is the socket write failing, not an application bug.
     */
    private boolean hasIoExceptionCause(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof java.io.IOException) return true;
            cur = cur.getCause();
        }
        return false;
    }
}

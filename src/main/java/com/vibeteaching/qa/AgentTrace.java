package com.vibeteaching.qa;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vibeteaching.parsing.ParseException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** Agent 问答在同一 Servlet 线程同步执行；所有事件只写白名单字段。 */
public final class AgentTrace implements AutoCloseable {
    private static final ThreadLocal<AgentTrace> CURRENT = new ThreadLocal<>();
    private static final Logger EVENTS = LoggerFactory.getLogger("videosight.agent.trace");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)\\bBearer\\s+\\S+|\\bsk-[\\w-]+|[\\w.+-]+@[\\w.-]+\\.[\\w-]+|(?<!\\d)1[3-9]\\d{9}(?!\\d)");

    private final String traceId;
    private final boolean includeText;
    private final List<JsonNode> diagnostics = new ArrayList<>();
    private List<String> plannedQuestions = List.of();
    private final String previousMdcId = MDC.get("traceId");
    private final AgentTrace previous = CURRENT.get();
    private int nextSpanId = 1;
    private Span span = new Span(1, 0, "request");
    private int subquestionIndex;
    private int round;
    private final long started = System.nanoTime();

    private record Span(int id, int parent, String name) { }

    AgentTrace(String traceId, boolean includeText) {
        this.traceId = traceId;
        this.includeText = includeText;
        MDC.put("traceId", traceId);
        CURRENT.set(this);
        event("started", Map.of());
    }

    void finishRequest(int status) {
        event(status >= 400 ? "failed" : "finished", Map.of("httpStatus", status, "durationMs", elapsed(started)));
    }

    public static AgentDiagnostics.Summary summary() {
        AgentTrace trace = CURRENT.get();
        if (trace == null) return null;
        return AgentDiagnostics.summarize(trace.traceId, elapsed(trace.started), trace.diagnostics, trace.plannedQuestions);
    }

    // 问题只保存在本次请求内存中，供成功和失败响应使用；不改变日志正文的隐私开关。
    static void plannedQuestions(List<String> questions) {
        AgentTrace trace = CURRENT.get();
        if (trace != null) trace.plannedQuestions = List.copyOf(questions);
    }

    @Override public void close() {
        if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
        if (previousMdcId == null) MDC.remove("traceId"); else MDC.put("traceId", previousMdcId);
    }

    static <T> T step(String name, Supplier<T> operation) {
        AgentTrace trace = CURRENT.get();
        if (trace == null) return operation.get();
        Span parent = trace.span;
        trace.span = new Span(++trace.nextSpanId, parent.id(), name);
        long start = System.nanoTime();
        try {
            event("started", Map.of());
            T value = operation.get();
            event("finished", Map.of("durationMs", elapsed(start)));
            return value;
        } catch (RuntimeException ex) {
            event("failed", Map.of("durationMs", elapsed(start), "errorCode", errorCode(ex)));
            throw ex;
        } finally {
            trace.span = parent;
        }
    }

    static <T> T subquestion(int index, int round, Supplier<T> operation) {
        AgentTrace trace = CURRENT.get();
        if (trace == null) return operation.get();
        int previousIndex = trace.subquestionIndex;
        int previousRound = trace.round;
        trace.subquestionIndex = index;
        trace.round = round;
        try {
            return step(round == 1 ? "firstRound" : "supplement", operation);
        } finally {
            trace.subquestionIndex = previousIndex;
            trace.round = previousRound;
        }
    }

    static void detail(String event, Supplier<Map<String, ?>> fields) {
        if (CURRENT.get() != null) event(event, fields.get());
    }

    static void debugText(String field, List<String> values) {
        debugText(field, () -> values);
    }

    static void debugText(String field, Supplier<List<String>> values) {
        AgentTrace trace = CURRENT.get();
        if (trace != null && trace.includeText) {
            event("debugText", Map.of(field, values.get().stream().map(s -> {
                String masked = SENSITIVE.matcher(s).replaceAll("[已遮盖]");
                return masked.substring(0, Math.min(masked.length(), 500));
            }).toList()));
        }
    }

    public static void event(String event, Map<String, ?> fields) {
        AgentTrace trace = CURRENT.get();
        if (trace == null) return;
        var entry = new LinkedHashMap<String, Object>();
        entry.put("timestamp", Instant.now().toString());
        entry.put("traceId", trace.traceId);
        entry.put("spanId", trace.span.id());
        if (trace.span.parent() != 0) entry.put("parentSpanId", trace.span.parent());
        entry.put("node", trace.span.name());
        entry.put("event", event);
        if (trace.subquestionIndex != 0) {
            entry.put("subquestionIndex", trace.subquestionIndex);
            entry.put("round", trace.round);
        }
        entry.putAll(fields);
        // 仅保留摘要需要的事件，调试正文不进入响应。
        switch (event) {
            case "started", "finished", "failed", "httpError", "modelRequest", "modelUsage",
                    "validationRejected", "transportTimeout", "windows", "vectorCache", "noEvidence",
                    "weightedRanking", "reranked", "firstRerankFallback", "reviewed", "subquestionResult", "fallback" ->
                    trace.diagnostics.add(JSON.valueToTree(entry));
            default -> { }
        }
        try {
            EVENTS.info(JSON.writeValueAsString(entry));
        } catch (JsonProcessingException ex) {
            LoggerFactory.getLogger(AgentTrace.class).warn("无法序列化 Agent 追踪事件 {}", event);
        }
    }

    private static String errorCode(RuntimeException ex) {
        if (ex instanceof QaException qa) return qa.code();
        if (ex instanceof ParseException parse) return parse.code();
        return ex.getClass().getSimpleName();
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }
}

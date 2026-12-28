package com.vibeteaching.qa;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 从本次请求已有的追踪事件提取摘要，父节点耗时不加入外部调用耗时。 */
public final class AgentDiagnostics {
    private AgentDiagnostics() { }

    public record Summary(String traceId, long processingMs, int modelCallCount, long modelDurationMs,
                          Long reportedTokens, int usageReportedCalls, ModelCall slowestCall,
                          List<ModelTiming> modelTimings, List<QuestionResult> subquestions,
                          Integer windowCount, Integer cacheHits, Integer cacheMisses,
                          List<Failure> failures, boolean noEvidence) { }

    public record ModelCall(String node, String model, Integer subquestionIndex, Integer round,
                            long durationMs, Long tokens) { }
    public record ModelTiming(String node, int calls, long durationMs) { }
    public record Failure(String node, Integer subquestionIndex, Integer round, String errorCode, String reason) { }
    // 兼容原有诊断字段，rerankCompleted 和 rerankRank 仍只表示补查轮。
    public record QuestionResult(int index, String question, String firstStatus, String finalStatus, String supplement,
                                 boolean supplementRanked, boolean rerankCompleted, List<EvidenceRank> evidence,
                                 boolean firstRerankCompleted, boolean firstRerankFallback) { }
    public record EvidenceRank(long startMs, List<String> citationIds, Integer firstRank, boolean firstSelected,
                               Integer supplementRank, Integer rerankRank, Integer firstRerankRank) { }

    static Summary summarize(String traceId, long elapsed, List<JsonNode> events, List<String> plannedQuestions) {
        var spans = new LinkedHashMap<Integer, JsonNode>();
        var requests = new LinkedHashMap<Integer, JsonNode>();
        var usages = new HashMap<Integer, JsonNode>();
        var terminal = new LinkedHashMap<Integer, JsonNode>();
        var rejected = new HashMap<Integer, String>();
        var fallbacks = new ArrayList<JsonNode>();
        var questions = new LinkedHashMap<Integer, QuestionEvents>();
        Integer windows = null, hits = null, misses = null;
        boolean noEvidence = false;
        for (JsonNode row : events) {
            int span = row.path("spanId").asInt();
            int index = row.path("subquestionIndex").asInt();
            String event = row.path("event").asText();
            switch (event) {
                case "started" -> spans.put(span, row);
                case "modelRequest" -> requests.put(span, row);
                case "modelUsage" -> usages.put(span, row);
                case "finished", "failed", "httpError" -> terminal.put(span, row);
                case "validationRejected", "transportTimeout" -> rejected.put(span, row.path("reason").asText());
                case "fallback" -> fallbacks.add(row);
                case "firstRerankFallback" -> {
                    fallbacks.add(row);
                    questions.computeIfAbsent(index, ignored -> new QuestionEvents()).record(row);
                }
                case "windows" -> windows = row.path("windowCount").asInt();
                case "vectorCache" -> {
                    hits = row.path("hits").asInt();
                    misses = row.path("misses").asInt();
                }
                case "noEvidence" -> noEvidence = true;
                case "weightedRanking", "reranked", "reviewed", "subquestionResult" ->
                        questions.computeIfAbsent(index, ignored -> new QuestionEvents()).record(row);
                default -> { }
            }
        }

        List<ModelCall> calls = new ArrayList<>();
        for (var entry : requests.entrySet()) {
            var end = terminal.get(entry.getKey());
            if (end == null) continue;
            JsonNode request = entry.getValue();
            calls.add(new ModelCall(request.path("node").asText(), request.path("model").asText(),
                    optionalInt(request, "subquestionIndex"), optionalInt(request, "round"),
                    end.path("durationMs").asLong(), tokens(usages.get(entry.getKey()))));
        }
        var timingGroups = new LinkedHashMap<String, List<ModelCall>>();
        long modelMs = 0;
        long reported = 0;
        int reportedCalls = 0;
        ModelCall slowest = null;
        for (ModelCall call : calls) {
            timingGroups.computeIfAbsent(call.node(), ignored -> new ArrayList<>()).add(call);
            modelMs += call.durationMs();
            if (call.tokens() != null) {
                reported += call.tokens();
                reportedCalls++;
            }
            if (slowest == null || slowest.durationMs() < call.durationMs()) slowest = call;
        }
        List<ModelTiming> timings = timingGroups.entrySet().stream()
                .map(group -> new ModelTiming(group.getKey(), group.getValue().size(),
                        group.getValue().stream().mapToLong(ModelCall::durationMs).sum())).toList();

        List<QuestionResult> questionResults = new ArrayList<>();
        for (int i = 0; i < plannedQuestions.size(); i++) {
            int index = i + 1;
            questionResults.add(questions.getOrDefault(index, new QuestionEvents()).summarize(index, plannedQuestions.get(i)));
        }
        return new Summary(traceId, elapsed, calls.size(), modelMs, reportedCalls == 0 ? null : reported,
                reportedCalls, slowest, timings, List.copyOf(questionResults),
                windows, hits, misses, failures(spans, terminal, rejected, fallbacks), noEvidence);
    }

    private static List<Failure> failures(Map<Integer, JsonNode> spans, Map<Integer, JsonNode> terminal,
                                          Map<Integer, String> rejected, List<JsonNode> fallbacks) {
        Set<Integer> wrappers = new HashSet<>();
        for (var entry : terminal.entrySet()) {
            JsonNode end = entry.getValue();
            if (!end.hasNonNull("errorCode")) continue;
            JsonNode parent = spans.get(entry.getKey());
            while (parent != null && parent.has("parentSpanId")) {
                int id = parent.path("parentSpanId").asInt();
                JsonNode outer = terminal.get(id);
                if (outer != null && end.path("errorCode").equals(outer.path("errorCode"))) wrappers.add(id);
                parent = spans.get(id);
            }
        }
        List<Failure> failures = new ArrayList<>();
        terminal.forEach((id, end) -> {
            if (!wrappers.contains(id) && end.hasNonNull("errorCode")) {
                failures.add(new Failure(end.path("node").asText(), optionalInt(end, "subquestionIndex"),
                        optionalInt(end, "round"), end.path("errorCode").asText(), rejected.get(id)));
            }
        });
        for (JsonNode fallback : fallbacks) {
            Integer index = optionalInt(fallback, "subquestionIndex");
            Integer round = optionalInt(fallback, "round");
            String code = fallback.path("errorCode").asText();
            if (failures.stream().noneMatch(f -> code.equals(f.errorCode()) && index.equals(f.subquestionIndex())
                    && round.equals(f.round()))) {
                String node = "firstRerankFallback".equals(fallback.path("event").asText()) ? "rerank" : "supplement";
                failures.add(new Failure(node, index, round, code, null));
            }
        }
        return List.copyOf(failures);
    }

    private static Integer optionalInt(JsonNode row, String field) {
        return row.hasNonNull(field) ? row.path(field).asInt() : null;
    }

    private static Long tokens(JsonNode row) {
        if (row == null) return null;
        if (row.has("total_tokens")) return row.path("total_tokens").asLong();
        if (row.has("prompt_tokens") && row.has("completion_tokens")) {
            return row.path("prompt_tokens").asLong() + row.path("completion_tokens").asLong();
        }
        if (row.has("input_tokens") && row.has("output_tokens")) {
            return row.path("input_tokens").asLong() + row.path("output_tokens").asLong();
        }
        return null;
    }

    private static final class QuestionEvents {
        private JsonNode firstRanking, firstReranked, firstFallback, firstReview, supplementRanking, supplementReranked, result;

        void record(JsonNode row) {
            switch (row.path("event").asText()) {
                case "weightedRanking" -> {
                    if (row.path("round").asInt() == 1) firstRanking = row;
                    else supplementRanking = row;
                }
                case "reranked" -> {
                    if (row.path("round").asInt() == 1) firstReranked = row;
                    else supplementReranked = row;
                }
                case "firstRerankFallback" -> firstFallback = row;
                case "reviewed" -> {
                    if (row.path("round").asInt() == 1) firstReview = row;
                }
                case "subquestionResult" -> result = row;
                default -> { }
            }
        }

        QuestionResult summarize(int index, String question) {
            return new QuestionResult(index, question, firstReview == null ? null : firstReview.path("reviewStatus").asText(),
                    result == null ? null : result.path("status").asText(),
                    result == null ? null : result.path("supplement").asText(),
                    supplementRanking != null, supplementReranked != null, result == null ? List.of() : evidence(),
                    firstReranked != null, firstFallback != null);
        }

        private List<EvidenceRank> evidence() {
            Map<Long, List<String>> citations = new LinkedHashMap<>();
            for (JsonNode citation : result.path("citationIds")) {
                String id = citation.asText();
                JsonNode candidate = findWindow(firstRanking, id);
                if (candidate == null) candidate = findWindow(supplementRanking, id);
                if (candidate != null) citations.computeIfAbsent(candidate.path("startMs").asLong(),
                        ignored -> new ArrayList<>()).add(id);
            }
            return citations.entrySet().stream().map(group -> {
                long startMs = group.getKey();
                Integer firstRank = rank(firstRanking, startMs);
                Integer nextRank = rank(supplementRanking, startMs);
                return new EvidenceRank(startMs, group.getValue(), firstRank, firstSelected(startMs), nextRank,
                        rerankRank(supplementReranked, nextRank), rerankRank(firstReranked, firstRank));
            }).toList();
        }

        private boolean firstSelected(long startMs) {
            // 重排前送入模型的候选不能算作答证据。兼容旧版直接取加权前三的事件。
            JsonNode selection = firstReranked != null ? firstReranked : firstFallback;
            if (selection == null && firstRanking != null && !firstRanking.path("forRerank").asBoolean()) {
                selection = firstRanking;
            }
            if (selection == null) return false;
            for (JsonNode window : selection.path("selectedStartMs")) {
                if (window.asLong() == startMs) return true;
            }
            return false;
        }
    }

    private static Integer rerankRank(JsonNode reranked, Integer weightedRank) {
        if (reranked == null || weightedRank == null) return null;
        int position = 1;
        for (JsonNode inputIndex : reranked.path("orderedInputIndices")) {
            if (inputIndex.asInt() == weightedRank - 1) return position;
            position++;
        }
        return null;
    }

    private static JsonNode findWindow(JsonNode ranking, String sourceId) {
        if (ranking == null) return null;
        for (JsonNode window : ranking.path("candidates")) {
            for (JsonNode id : window.path("sourceIds")) if (sourceId.equals(id.asText())) return window;
        }
        return null;
    }

    private static Integer rank(JsonNode ranking, long startMs) {
        if (ranking == null) return null;
        int position = 1;
        for (JsonNode window : ranking.path("candidates")) {
            if (window.path("startMs").asLong() == startMs) return position;
            position++;
        }
        return null;
    }
}

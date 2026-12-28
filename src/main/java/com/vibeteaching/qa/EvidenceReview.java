package com.vibeteaching.qa;

import com.fasterxml.jackson.databind.JsonNode;
import com.vibeteaching.parsing.ParseService.TaskView;
import com.vibeteaching.qa.VideoQaService.Item;
import com.vibeteaching.qa.VideoQaService.Source;
import com.vibeteaching.qa.VideoQaService.Status;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** 引文校验后核对每个要点的结论序号。具体语义仍由 Critic 判断。 */
record EvidenceReview(Status status, List<Item> items, List<String> gaps, String nextQuery) {
    static final int MAX_CHECKS = 12;

    static EvidenceReview validate(TaskView task, List<Source> sources, JsonNode verdict,
                                   String question, List<String> previousGaps) {
        var answer = VideoQaService.validateAnswer(task, sources, verdict);
        var checks = verdict.path("checks");
        if (!checks.isArray() || checks.isEmpty() || checks.size() > MAX_CHECKS) throw invalidChecks();
        var seen = new HashSet<Integer>();
        var missing = new LinkedHashSet<String>();
        boolean hasSupport = false;
        for (var check : checks) {
            String requirement = VideoQaService.text(check.path("requirement"), 160, "checks.requirement");
            int item = index(check.path("itemNumber"), answer.items().size());
            int prior = index(check.path("priorGap"), previousGaps.size());
            if (prior > 0 && !seen.add(prior)) throw invalidChecks();
            if (item == 0) missing.add(prior == 0 ? requirement : previousGaps.get(prior - 1));
            else hasSupport = true;
        }
        // 即使二审只列出已回答的部分，未复核的首轮缺口也不能消失。
        for (int i = 0; i < previousGaps.size(); i++) {
            if (!seen.contains(i + 1)) missing.add(previousGaps.get(i));
        }
        if ((!answer.items().isEmpty() && !hasSupport) || (missing.isEmpty() && answer.status() != Status.ANSWERED)) {
            throw invalidChecks();
        }
        Status status = answer.items().isEmpty() ? Status.INSUFFICIENT_EVIDENCE
                : missing.isEmpty() ? Status.ANSWERED : Status.PARTIAL;
        List<String> gaps = List.copyOf(missing);
        String query = "";
        if (previousGaps.isEmpty() && !gaps.isEmpty()) {
            JsonNode next = verdict.path("nextQuery");
            query = next.isTextual() ? next.textValue().strip() : "";
            if (query.isBlank() || query.equalsIgnoreCase(question) || query.length() > VideoQaService.MAX_QUESTION_LENGTH) {
                query = gaps.get(0);
                AgentTrace.event("gapQueryFallback", Map.of("gapCount", gaps.size()));
            }
        }
        return new EvidenceReview(status, answer.items(), gaps, query);
    }

    private static int index(JsonNode node, int max) {
        if (!node.isIntegralNumber() || !node.canConvertToInt() || node.intValue() < 0 || node.intValue() > max) {
            throw invalidChecks();
        }
        return node.intValue();
    }

    private static QaException invalidChecks() {
        AgentTrace.event("validationRejected", Map.of("reason", "INVALID_REVIEW_CHECKS"));
        return QaException.invalidModelOutput();
    }
}

package com.vibeteaching.qa;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.List;

record PlannedTask(String question, Type type, Scope scope) {
    enum Type { VIDEO_QA, VIDEO_SUMMARY, CHAT }
    enum Scope { NONE, GLOBAL, TOPIC, TIME, MODEL }

    static List<PlannedTask> parse(JsonNode response) {
        JsonNode tasks = response == null ? null : response.path("questions");
        if (tasks == null || !tasks.isArray() || tasks.isEmpty() || tasks.size() > VideoAgentLoop.MAX_SUBQUESTIONS) {
            throw QaException.invalidModelOutput();
        }
        var result = new LinkedHashMap<String, PlannedTask>();
        for (JsonNode task : tasks) {
            if (!task.path("question").isTextual()) throw QaException.invalidModelOutput();
            String question = task.path("question").textValue().strip();
            if (question.isBlank() || question.length() > VideoQaService.MAX_QUESTION_LENGTH
                    || result.containsKey(question)) throw QaException.invalidModelOutput();
            try {
                Type type = Type.valueOf(task.path("type").asText());
                Scope scope = Scope.valueOf(task.path("scope").asText());
                boolean valid = switch (type) {
                    case VIDEO_QA -> scope == Scope.NONE;
                    case VIDEO_SUMMARY -> scope == Scope.GLOBAL || scope == Scope.TOPIC;
                    case CHAT -> scope == Scope.NONE || scope == Scope.TIME || scope == Scope.MODEL;
                };
                if (!valid) throw QaException.invalidModelOutput();
                result.put(question, new PlannedTask(question, type, scope));
            } catch (IllegalArgumentException invalid) {
                throw QaException.invalidModelOutput();
            }
        }
        return List.copyOf(result.values());
    }
}

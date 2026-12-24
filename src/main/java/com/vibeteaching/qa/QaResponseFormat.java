package com.vibeteaching.qa;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 约束百炼输出的形状，状态与结论的一致性、引用归属和原文匹配仍由 Java 校验。 */
enum QaResponseFormat {
    PLAN("video_plan", object(Map.of("questions", array(string(), 1, VideoAgentLoop.MAX_SUBQUESTIONS)))),
    ANSWER("video_answer", answer(false)),
    REVIEW("video_review", answer(true));

    private final Map<String, ?> strictFormat;

    QaResponseFormat(String name, Map<String, ?> schema) {
        strictFormat = Map.of("type", "json_schema", "json_schema",
                Map.of("name", name, "strict", true, "schema", schema));
    }

    Map<String, ?> forModel(String model) {
        return "qwen4-max".equals(model) ? strictFormat : Map.of("type", "json_object");
    }

    private static Map<String, ?> answer(boolean review) {
        var citation = object(Map.of("id", string(), "quote", string()));
        var item = object(Map.of("text", string(), "citations", array(citation, 1, VideoQaService.MAX_CITATIONS)));
        var fields = new LinkedHashMap<String, Object>();
        fields.put("status", Map.of("type", "string", "enum", VideoQaService.Status.values()));
        fields.put("items", array(item, 0, VideoQaService.MAX_ITEMS));
        if (review) fields.put("nextQuery", string());
        return object(fields);
    }

    private static Map<String, ?> object(Map<String, ?> fields) {
        return Map.of("type", "object", "properties", fields, "required", List.copyOf(fields.keySet()),
                "additionalProperties", false);
    }

    private static Map<String, ?> array(Map<String, ?> items, int min, int max) {
        return Map.of("type", "array", "items", items, "minItems", min, "maxItems", max);
    }

    private static Map<String, ?> string() {
        return Map.of("type", "string");
    }
}

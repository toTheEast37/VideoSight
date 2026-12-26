package com.vibeteaching.qa;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vibeteaching.parsing.ParseModels.TaskStatus;
import com.vibeteaching.qa.VideoQaService.Item;
import com.vibeteaching.qa.VideoQaService.SearchContext;
import com.vibeteaching.qa.VideoQaService.Source;
import com.vibeteaching.qa.VideoQaService.Status;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = {"app.upload.enabled", "app.qa.enabled"}, havingValue = "true")
class PartSummaryService {
    private static final String VERSION = "part-v2";
    private final VideoQaService qa;
    private final QaModelClient model;
    private final PartStore store;
    private final ObjectMapper json;
    private final Map<Long, VideoAgentLoop.Progress> progress = new ConcurrentHashMap<>();
    private final Object[] locks = new Object[32];

    PartSummaryService(VideoQaService qa, QaModelClient model, PartStore store, ObjectMapper json) {
        this.qa = qa;
        this.model = model;
        this.store = store;
        this.json = json;
        for (int i = 0; i < locks.length; i++) locks[i] = new Object();
    }

    VideoAgentLoop.Progress progress(long assetId) {
        return progress.getOrDefault(assetId, new VideoAgentLoop.Progress("IDLE", 0, 0));
    }

    void precompute(long assetId, String taskId) {
        prepare(assetId, taskId, null);
    }

    // 与后台共用单实例锁。已有窗口的普通问答不等待分段生成和最终归纳。
    Material prepare(long assetId, String taskId, SearchContext prepared) {
        synchronized (locks[Math.floorMod(Long.hashCode(assetId), locks.length)]) {
            progress.put(assetId, new VideoAgentLoop.Progress("PREPARING", 0, 0));
            try {
                SearchContext context = prepared == null ? qa.prepare(assetId, taskId) : prepared;
                List<PartContext> parts = PartContext.build(context);
                List<Section> sections = new ArrayList<>();
                Map<String, Source> refs = new HashMap<>();
                List<String> gaps = new ArrayList<>();
                long end = 0;
                progress.put(assetId, new VideoAgentLoop.Progress("RUNNING", 0, parts.size()));
                for (int i = 0; i < parts.size(); i++) {
                    PartContext part = parts.get(i);
                    if (part.startMs() > end) gaps.add(range(end, part.startMs()));
                    end = Math.max(end, part.endMs());
                    Section section = extract(assetId, taskId, part, i + 1, refs);
                    if (section.points().isEmpty()) gaps.add(range(part.startMs(), part.endMs()));
                    else sections.add(section);
                    progress.put(assetId, new VideoAgentLoop.Progress("RUNNING", i + 1, parts.size()));
                }
                if (context.task().durationMs() != null && end < context.task().durationMs()) {
                    gaps.add(range(end, context.task().durationMs()));
                }
                String warning = context.task().status() == TaskStatus.PARTIAL ? "部分识别失败，仅总结可核实的内容。" : "";
                if (!gaps.isEmpty()) warning += "以下时段缺少可核实材料或仅部分覆盖：" + String.join("、", gaps) + "。";
                progress.put(assetId, new VideoAgentLoop.Progress("READY", parts.size(), parts.size()));
                return new Material(List.copyOf(sections), Map.copyOf(refs), warning);
            } catch (RuntimeException failed) {
                var state = progress.get(assetId);
                progress.put(assetId, new VideoAgentLoop.Progress("FAILED", state.completed(), state.total()));
                throw failed;
            }
        }
    }

    private Section extract(long assetId, String taskId, PartContext part, int index, Map<String, Source> refs) {
        try {
            byte[] input = json.writeValueAsBytes(List.of(VERSION, model.modelName(), part));
            String key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
            String cached = store.find(assetId, taskId, key);
            AgentTrace.event("partCache", Map.of("part", index, "hit", cached != null));
            Map<String, Source> excerpts = part.excerpts();
            JsonNode raw;
            if (cached == null) {
                var evidence = excerpts.entrySet().stream().map(entry -> {
                    Source source = entry.getValue();
                    return new Source(entry.getKey(), source.kind(), source.startMs(), source.endMs(), source.text());
                }).toList();
                raw = model.extractPart(evidence);
            } else {
                raw = json.readTree(cached);
            }
            Section section = validateSection(raw, excerpts, part.startMs(), index, refs);
            if (cached == null) {
                store.save(assetId, taskId, key, part.startMs(), part.endMs(), json.writeValueAsString(raw));
            }
            return section;
        } catch (JsonProcessingException invalid) {
            throw QaException.invalidModelOutput();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Section validateSection(JsonNode raw, Map<String, Source> excerpts, long startMs,
                                           int index, Map<String, Source> refs) {
        var items = raw.path("items");
        if (!items.isArray() || items.size() > 4) throw QaException.invalidModelOutput();
        List<Point> points = new ArrayList<>();
        for (var item : items) {
            String id = VideoQaService.text(item.path("sourceId"), 50);
            Source source = excerpts.get(id);
            if (source == null || (item.has("quote") && !source.text().equals(item.path("quote").asText()))) {
                AgentTrace.event("validationRejected", Map.of("reason", "PART_QUOTE_NOT_IN_SOURCE", "part", index));
                throw QaException.invalidModelOutput();
            }
            String ref = "P" + index + "." + (points.size() + 1);
            refs.put(ref, source);
            points.add(new Point(ref, VideoQaService.text(item.path("text"), 500), source.text()));
        }
        if (points.isEmpty()) return new Section(startMs, "", "", List.of());
        return new Section(startMs, VideoQaService.text(raw.path("title"), 150),
                VideoQaService.text(raw.path("summary"), 600), List.copyOf(points));
    }

    Result summarize(PlannedTask task, Material material) {
        if (material.sections().isEmpty()) return new Result(Status.INSUFFICIENT_EVIDENCE, List.of(), material.warning());
        try {
            if (json.writeValueAsBytes(material.sections()).length > 96_000) {
                throw new QaException(HttpStatus.UNPROCESSABLE_ENTITY, "SUMMARY_INPUT_TOO_LARGE",
                        "合并后的摘要材料超出单次归纳预算，已保存分段结果");
            }
        } catch (JsonProcessingException invalid) {
            throw QaException.invalidModelOutput();
        }
        JsonNode draft = AgentTrace.step("summary", () -> {
            JsonNode reply = model.summarize(task, material.sections(), null);
            validate(reply, material);
            return reply;
        });
        return AgentTrace.step("summaryReview", () ->
                validate(model.summarize(task, material.sections(), draft), material));
    }

    // 只接受本次材料中的引用编号，最终展示的原文、来源和时间一律由后端回填。
    private static Result validate(JsonNode response, Material material) {
        Status status;
        try {
            status = Status.fromModel(response.path("status").asText());
        } catch (IllegalArgumentException invalid) {
            throw QaException.invalidModelOutput();
        }
        var rows = response.path("items");
        if (!rows.isArray() || rows.size() > 8 || rows.isEmpty() != (status == Status.INSUFFICIENT_EVIDENCE)) {
            throw QaException.invalidModelOutput();
        }
        List<Item> items = new ArrayList<>();
        for (var row : rows) {
            var ids = row.path("refs");
            if (!ids.isArray() || ids.isEmpty() || ids.size() > 3) throw QaException.invalidModelOutput();
            var sources = new LinkedHashSet<Source>();
            for (var id : ids) {
                Source source = material.refs().get(id.asText());
                if (source == null) throw QaException.invalidModelOutput();
                sources.add(source);
            }
            items.add(new Item(VideoQaService.text(row.path("text"), 1000), List.copyOf(sources)));
        }
        if (!material.warning().isEmpty() && status == Status.ANSWERED) status = Status.PARTIAL;
        return new Result(status, List.copyOf(items), material.warning());
    }

    private static String range(long start, long end) {
        return "%02d:%02d–%02d:%02d".formatted(start / 60000, start / 1000 % 60, end / 60000, end / 1000 % 60);
    }

    record Material(List<Section> sections, Map<String, Source> refs, String warning) { }
    record Section(long startMs, String title, String summary, List<Point> points) { }
    record Point(String ref, String text, String quote) { }
    record Result(Status status, List<Item> items, String message) { }
}

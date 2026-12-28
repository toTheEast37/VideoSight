package com.vibeteaching.qa;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.vibeteaching.parsing.ParseModels.Kind;
import com.vibeteaching.parsing.ParseModels.UnitStatus;
import com.vibeteaching.parsing.ParseService.UnitView;
import com.vibeteaching.qa.VideoQaService.SearchContext;
import com.vibeteaching.qa.VideoQaService.Source;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** repetitions 按首帧 ID 保留被合并的后续采样，供原文回查。 */
record PartContext(long startMs, long endMs, List<Source> sources, Map<String, List<Occurrence>> repetitions) {
    // 约束证据 JSON 数组的 UTF-8 字节数，不将字符或字节数当成模型实际报告的 Token。
    private static final int MAX_BYTES = 32_000;
    private static final ObjectWriter SOURCE_JSON = new ObjectMapper().writerFor(Source.class);

    record Occurrence(String id, long startMs) { }

    PartContext {
        sources = List.copyOf(sources);
        var copy = new LinkedHashMap<String, List<Occurrence>>();
        repetitions.forEach((id, samples) -> copy.put(id, List.copyOf(samples)));
        repetitions = Collections.unmodifiableMap(copy);
    }

    // 在原文上切出连续短引文，避免让模型转抄长段语音或含符号的代码。
    Map<String, Source> excerpts() {
        Map<String, Source> result = new LinkedHashMap<>();
        for (Source source : sources) {
            String text = source.text();
            int offset = 0, number = 0;
            while (offset < text.length()) {
                int end = Math.min(offset + 180, text.length());
                if (end < text.length()) {
                    if (Character.isLowSurrogate(text.charAt(end))) end--;
                    for (int j = end; j > offset + 90; j--) {
                        if ("。！？；\n".indexOf(text.charAt(j - 1)) >= 0) {
                            end = j;
                            break;
                        }
                    }
                }
                String quote = text.substring(offset, end).strip();
                if (!quote.isEmpty()) {
                    String id = text.length() <= 180 ? source.id() : source.id() + "#" + (++number);
                    result.put(id, new Source(source.id(), source.kind(), source.startMs(), source.endMs(), quote));
                }
                offset = end;
            }
        }
        return result;
    }

    static List<PartContext> build(SearchContext context) {
        // 检索副本可能已截断并整分钟去重，只用来初步估算切点。单窗过大时留给下方按原文拆分。
        var segments = context.segment(MAX_BYTES,
                text -> Math.min(MAX_BYTES, text.getBytes(StandardCharsets.UTF_8).length));
        var units = context.task().units().stream()
                .filter(unit -> unit.kind() != Kind.PREPARE)
                .sorted(Comparator.comparingLong(UnitView::startMs)
                        .thenComparing(UnitView::kind).thenComparingInt(UnitView::unitIndex))
                .toList();
        List<PartContext> result = new ArrayList<>();
        for (var segment : segments) {
            var builder = new Builder(segment.endMs(), result);
            for (var unit : units) {
                if (unit.startMs() >= segment.startMs() && unit.startMs() < segment.endMs()) builder.add(unit);
            }
            builder.flush();
        }
        return List.copyOf(result);
    }

    private static final class Builder {
        private final long segmentEnd;
        private final List<PartContext> result;
        private final List<Source> sources = new ArrayList<>();
        private final Map<String, List<Occurrence>> repetitions = new LinkedHashMap<>();
        private UnitView lastOcr;
        private String firstOcrId;
        private long lastStart;
        private int bytes = 2; // JSON 数组的方括号

        Builder(long segmentEnd, List<PartContext> result) {
            this.segmentEnd = segmentEnd;
            this.result = result;
        }

        void add(UnitView unit) {
            boolean ocr = unit.kind() == Kind.OCR;
            if (unit.status() != UnitStatus.SUCCEEDED || unit.text() == null || unit.text().isBlank()) {
                if (ocr) lastOcr = null;
                return;
            }
            String id = unit.kind() + "-" + unit.unitIndex();
            // ASR 插入或跨分钟不影响 OCR 连续性。缺帧、识别中断或完整原文变化都会重新起组。
            if (ocr && lastOcr != null && unit.unitIndex() == lastOcr.unitIndex() + 1
                    && unit.text().equals(lastOcr.text())) {
                repetitions.computeIfAbsent(firstOcrId, key -> new ArrayList<>())
                        .add(new Occurrence(id, unit.startMs()));
            } else {
                append(new Source(id, unit.kind(), unit.startMs(), unit.endMs(), unit.text()));
                if (ocr) firstOcrId = id;
            }
            if (ocr) lastOcr = unit;
            lastStart = unit.startMs();
        }

        private void append(Source source) {
            int size;
            try {
                size = SOURCE_JSON.writeValueAsBytes(source).length;
            } catch (JsonProcessingException failure) {
                throw new IllegalStateException("无法计算分段原文大小", failure);
            }
            if (size + 2 > MAX_BYTES) {
                // 超大单元的片段各自进入不同请求，共用原证据 ID 和时间，不切断代理对。
                String text = source.text();
                int middle = text.length() / 2;
                if (Character.isLowSurrogate(text.charAt(middle))) middle--;
                append(fragment(source, text.substring(0, middle)));
                flush();
                append(fragment(source, text.substring(middle)));
                return;
            }
            if (bytes + size + (sources.isEmpty() ? 0 : 1) > MAX_BYTES) flush();
            bytes += size + (sources.isEmpty() ? 0 : 1);
            sources.add(source);
            lastStart = source.startMs();
        }

        private static Source fragment(Source source, String text) {
            return new Source(source.id(), source.kind(), source.startMs(), source.endMs(), text);
        }

        void flush() {
            if (sources.isEmpty()) return;
            long minute = SemanticSegmenter.MINUTE;
            long start = sources.get(0).startMs() / minute * minute;
            long end = Math.min(segmentEnd, (lastStart / minute + 1) * minute);
            result.add(new PartContext(start, end, sources, repetitions));
            sources.clear();
            repetitions.clear();
            lastOcr = null;
            bytes = 2;
        }
    }
}

package com.vibeteaching.qa;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vibeteaching.parsing.ParseModels.Kind;
import com.vibeteaching.parsing.ParseModels.TaskStatus;
import com.vibeteaching.parsing.ParseModels.UnitStatus;
import com.vibeteaching.parsing.ParseService;
import com.vibeteaching.parsing.ParseService.TaskView;
import com.vibeteaching.parsing.ParseService.UnitView;
import com.vibeteaching.qa.PartContext.Occurrence;
import com.vibeteaching.qa.VideoQaService.Source;
import com.vibeteaching.qa.persistence.VideoVectorMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PartContextTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void preservesRestoredCodeAndOriginalTranscriptsDespiteRetrievalTruncationAndDeduplication() {
        String prefix = "x".repeat(800);
        String a = prefix + " timeout = 1000;";
        String b = prefix + " timeout = 5000;";
        String transcript = "讲".repeat(2400) + "最后撤销修改";
        // 模拟数据库按识别类型返回，第二分钟的语音不会打断连续重复的画面。
        var parts = build(70_000, List.of(
                asr(0, transcript), asr(1, "再回顾一下"),
                ocr(7, a), ocr(8, a), ocr(9, b), ocr(10, a), ocr(11, a), ocr(12, a)));
        assertThat(parts).hasSize(1);
        PartContext part = parts.get(0);
        assertThat(part.startMs()).isZero();
        assertThat(part.endMs()).isEqualTo(70_000);
        assertThat(part.sources()).extracting(Source::id)
                .containsExactly("ASR-0", "OCR-7", "OCR-9", "OCR-10", "ASR-1");
        assertThat(part.sources()).extracting(Source::text).containsExactly(transcript, a, b, a, "再回顾一下");
        assertThat(part.repetitions()).containsOnlyKeys("OCR-7", "OCR-10");
        assertThat(part.repetitions().get("OCR-7")).containsExactly(new Occurrence("OCR-8", 40_000));
        assertThat(part.repetitions().get("OCR-10"))
                .containsExactly(new Occurrence("OCR-11", 55_000), new Occurrence("OCR-12", 60_000));
    }

    @Test
    void failedBlankAndMissingSamplesBreakRunsAndEmptyInputProducesNothing() {
        UnitView failed = new UnitView(Kind.OCR, 1, UnitStatus.FAILED, 1, 5000, 5000, "A", null, null);
        var parts = build(40_000, List.of(ocr(0, "A"), failed, ocr(2, "A"), ocr(3, " "), ocr(4, "A"), ocr(6, "A")));
        assertThat(parts.get(0).sources()).extracting(Source::id)
                .containsExactly("OCR-0", "OCR-2", "OCR-4", "OCR-6");
        assertThat(parts.get(0).repetitions()).isEmpty();
        assertThat(build(40_000, List.of(failed, ocr(3, " ")))).isEmpty();
    }

    @Test
    void startsANewRunAtEachSemanticPartEvenWhenTheSlideNeverChanges() {
        var units = IntStream.range(0, 120).mapToObj(i -> ocr(i, "同一页")).toList();
        var parts = build(600_000, units);
        assertThat(parts).hasSize(2);
        assertThat(parts.get(0).sources()).extracting(Source::id).containsExactly("OCR-0");
        assertThat(parts.get(1).sources()).extracting(Source::id).containsExactly("OCR-60");
        assertThat(parts.get(1).repetitions().get("OCR-60")).hasSize(59);
    }

    @Test
    void rechecksEscapedUtf8SizeAfterRestoringFullSources() throws Exception {
        String text = "汉".repeat(6000);
        var parts = build(60_000, List.of(asr(0, text), ocr(0, text), ocr(1, text)));
        assertThat(parts).hasSize(2);
        assertThat(parts.get(0).sources()).extracting(Source::id).containsExactly("ASR-0");
        assertThat(parts.get(1).sources()).extracting(Source::id).containsExactly("OCR-0");
        assertThat(parts.get(1).repetitions().get("OCR-0")).containsExactly(new Occurrence("OCR-1", 5000));
        for (var part : parts) assertThat(json.writeValueAsBytes(part.sources()).length).isLessThanOrEqualTo(32_000);
    }

    @Test
    void splitsOversizedSourceWithoutBreakingUnicodeOrChangingCitationIdentity() throws Exception {
        String text = "汉".repeat(7000) + "😀" + "\n\"".repeat(3500);
        var parts = build(60_000, List.of(ocr(0, text)));
        assertThat(parts).hasSize(2);
        StringBuilder restored = new StringBuilder();
        for (var part : parts) {
            assertThat(json.writeValueAsBytes(part.sources()).length).isLessThanOrEqualTo(32_000);
            assertThat(part.sources()).hasSize(1);
            Source source = part.sources().get(0);
            assertThat(source.id()).isEqualTo("OCR-0");
            assertThat(source.startMs()).isZero();
            assertThat(Character.isLowSurrogate(source.text().charAt(0))).isFalse();
            assertThat(Character.isHighSurrogate(source.text().charAt(source.text().length() - 1))).isFalse();
            restored.append(source.text());
        }
        assertThat(restored.toString()).isEqualTo(text);
    }

    private List<PartContext> build(long duration, List<UnitView> units) {
        var config = new QaProperties(true, "https://example.test/compatible-mode/v1", "test-only",
                "embedding-test", "answer-test", "rerank-test", Duration.ofSeconds(1));
        var parsing = new ParseService(null, null, null, null) {
            @Override public TaskView byAsset(long assetId) {
                return new TaskView("task", assetId, "profile", TaskStatus.PARTIAL,
                        duration, Instant.EPOCH, Instant.EPOCH, false, units);
            }
        };
        var storage = new VideoVectorMapper() {
            @Override public List<VectorRow> find(long assetId, List<String> keys) { return List.of(); }
            @Override public void save(long assetId, String key, String embeddingJson) { }
        };
        var model = new QaModelClient(config, json) {
            @Override public List<float[]> embed(List<String> inputs) {
                return inputs.stream().map(ignored -> new float[]{1, 0}).toList();
            }
        };
        return PartContext.build(new VideoQaService(parsing, storage, model, config, json).prepare(1));
    }

    private static UnitView asr(int index, String text) {
        long start = index * 60_000L;
        return new UnitView(Kind.ASR, index, UnitStatus.SUCCEEDED, 1, start, start + 60_000, text, null, null);
    }

    private static UnitView ocr(int index, String text) {
        long start = index * 5000L;
        return new UnitView(Kind.OCR, index, UnitStatus.SUCCEEDED, 1, start, start, text, null, null);
    }
}

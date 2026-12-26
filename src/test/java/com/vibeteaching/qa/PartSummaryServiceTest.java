package com.vibeteaching.qa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vibeteaching.parsing.ParseModels.Kind;
import com.vibeteaching.parsing.ParseModels.TaskStatus;
import com.vibeteaching.parsing.ParseModels.UnitStatus;
import com.vibeteaching.parsing.ParseService;
import com.vibeteaching.parsing.ParseService.TaskView;
import com.vibeteaching.parsing.ParseService.UnitView;
import com.vibeteaching.qa.VideoAgentLoop.Progress;
import com.vibeteaching.qa.VideoQaService.Source;
import com.vibeteaching.qa.VideoQaService.Status;
import com.vibeteaching.qa.persistence.VideoVectorMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PartSummaryServiceTest {
    private static final QaProperties CONFIG = new QaProperties(true, "https://example.test/compatible-mode/v1",
            "test-only", "embedding-test", "answer-test", "rerank-test", Duration.ofSeconds(1));
    private static final PlannedTask GLOBAL = new PlannedTask("总结全片",
            PlannedTask.Type.VIDEO_SUMMARY, PlannedTask.Scope.GLOBAL);
    private final ObjectMapper json = new ObjectMapper();
    private final LocalModel model = new LocalModel();
    private final LocalStore store = new LocalStore();
    private TaskView task = task(TaskStatus.SUCCEEDED, asr(0, "RDB 生成快照"));
    private final VideoQaService qa = new VideoQaService(new ParseService(null, null, null, null) {
        @Override public TaskView byAsset(long assetId) { return task; }
    }, new VideoVectorMapper() {
        @Override public List<VectorRow> find(long assetId, List<String> keys) { return List.of(); }
        @Override public void save(long assetId, String key, String embeddingJson) { }
    }, model, CONFIG, json);
    private final PartSummaryService service = new PartSummaryService(qa, model, store, json);

    @Test
    void onDemandRequestWaitsForPrecomputeAndReusesTheSavedPart() throws Exception {
        var extracting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var requested = new CountDownLatch(1);
        model.extract = source -> {
            extracting.countDown();
            await(release);
            return validPart(source);
        };
        var callers = Executors.newFixedThreadPool(2);
        try {
            var background = callers.submit(() -> service.precompute(1, "task"));
            await(extracting);
            assertThat(service.progress(1)).isEqualTo(new Progress("RUNNING", 0, 1));
            assertThat(store.rows).isEmpty();
            var context = qa.prepare(1);
            var onDemand = callers.submit(() -> {
                requested.countDown();
                return service.prepare(1, "task", context);
            });
            await(requested);
            assertThatThrownBy(() -> onDemand.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            background.get(5, TimeUnit.SECONDS);
            var prepared = onDemand.get(5, TimeUnit.SECONDS);
            assertThat(prepared.refs().get("P1.1").text()).isEqualTo("RDB 生成快照");
            assertThat(service.progress(1)).isEqualTo(new Progress("READY", 1, 1));
            assertThat(model.extractions).containsExactly("ASR-0");
            assertThat(store.rows).hasSize(1);
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retryAfterModelOrDatabaseFailureOnlyRegeneratesTheMissingPart(boolean failModel) {
        task = task(TaskStatus.SUCCEEDED, asr(0, "RDB"), asr(2, "AOF"));
        if (failModel) {
            model.extract = source -> {
                if (source.id().equals("ASR-2")) throw new QaException(HttpStatus.BAD_GATEWAY, "TEST", "提炼失败");
                return validPart(source);
            };
        } else {
            store.failAt = 120_000;
        }
        assertThatThrownBy(() -> service.precompute(1, "task"))
                .isInstanceOf(failModel ? QaException.class : DataAccessResourceFailureException.class);
        assertThat(service.progress(1)).isEqualTo(new Progress("FAILED", 1, 2));
        assertThat(store.rows).hasSize(1);

        model.extract = this::validPart;
        store.failAt = -1;
        var material = service.prepare(1, "task", qa.prepare(1));
        assertThat(material.refs()).containsOnlyKeys("P1.1", "P2.1");
        assertThat(material.refs().get("P2.1").text()).isEqualTo("AOF");
        assertThat(service.progress(1)).isEqualTo(new Progress("READY", 2, 2));
        assertThat(model.extractions).containsExactly("ASR-0", "ASR-2", "ASR-2");
        assertThat(store.rows).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void refusesToSaveAnInventedQuoteOrAnUnknownSource(boolean fakeQuote) {
        model.extract = source -> part(fakeQuote ? source.id() : "OCR-7", fakeQuote ? "伪造引文" : source.text());
        assertThatThrownBy(() -> service.precompute(1, "task")).isInstanceOf(QaException.class);
        assertThat(service.progress(1)).isEqualTo(new Progress("FAILED", 0, 1));
        assertThat(store.rows).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void refusesUnknownReferencesInBothDraftAndReview(boolean invalidDraft) {
        var material = service.prepare(1, "task", null);
        if (invalidDraft) model.draftRef = "P1.2";
        else model.reviewRef = "P2.1";
        assertThatThrownBy(() -> service.summarize(GLOBAL, material)).isInstanceOf(QaException.class);
        assertThat(model.summaryCalls).isEqualTo(invalidDraft ? 1 : 2);
    }

    @Test
    void reportsMissingTimeAndRehydratesTheOriginalSourceEvenWhenBothModelsClaimFullCoverage() {
        task = task(TaskStatus.PARTIAL, asr(0, "RDB 快照"), asr(2, "AOF 日志"));
        model.draftRef = model.reviewRef = "P2.1";
        var result = service.summarize(GLOBAL, service.prepare(1, "task", null));
        assertThat(result.status()).isEqualTo(Status.PARTIAL);
        assertThat(result.message()).contains("部分识别失败", "01:00", "02:00");
        assertThat(result.items().get(0).citations())
                .containsExactly(new Source("ASR-2", Kind.ASR, 120_000, 180_000, "AOF 日志"));
    }

    @Test
    void skipsFinalGenerationWhenNoPartHasUsableEvidence() {
        model.extract = source -> json.valueToTree(Map.of("items", List.of()));
        var result = service.summarize(GLOBAL, service.prepare(1, "task", null));
        assertThat(result.status()).isEqualTo(Status.INSUFFICIENT_EVIDENCE);
        assertThat(result.items()).isEmpty();
        assertThat(result.message()).contains("00:00", "01:00");
        assertThat(model.summaryCalls).isZero();
    }

    @Test
    void changesBeyondRetrievalTruncationAndModelChangesInvalidateTheSummaryCache() {
        String prefix = "原".repeat(2400);
        task = task(TaskStatus.SUCCEEDED, asr(0, prefix + "旧配置"));
        service.precompute(1, "task");
        var anotherService = new PartSummaryService(qa, model, store, json);
        anotherService.precompute(1, "task");
        assertThat(model.extractions).hasSize(1);
        task = task(TaskStatus.SUCCEEDED, asr(0, prefix + "新配置"));
        var changed = anotherService.prepare(1, "task", null);
        assertThat(changed.refs().get("P1.1").text()).endsWith("新配置");
        assertThat(model.extractions).hasSize(2);
        model.name = "new-test-model";
        anotherService.precompute(1, "task");
        assertThat(model.extractions).hasSize(3);
        assertThat(store.rows).hasSize(3);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static UnitView asr(int index, String text) {
        return new UnitView(Kind.ASR, index, UnitStatus.SUCCEEDED, 1,
                index * 60_000L, (index + 1) * 60_000L, text, null, null);
    }

    private static TaskView task(TaskStatus status, UnitView... units) {
        return new TaskView("task", 1, "profile", status, units[units.length - 1].endMs(),
                Instant.EPOCH, Instant.EPOCH, false, List.of(units));
    }

    private JsonNode validPart(Source source) {
        return part(source.id(), source.text());
    }

    private JsonNode part(String sourceId, String quote) {
        return json.valueToTree(Map.of("title", "持久化", "summary", quote, "items", List.of(
                Map.of("text", quote, "sourceId", sourceId, "quote", quote))));
    }

    private final class LocalModel extends QaModelClient {
        final List<String> extractions = new CopyOnWriteArrayList<>();
        Function<Source, JsonNode> extract = PartSummaryServiceTest.this::validPart;
        String name = "test-model";
        String draftRef = "P1.1";
        String reviewRef = "P1.1";
        int summaryCalls;

        LocalModel() { super(CONFIG, PartSummaryServiceTest.this.json); }

        @Override String modelName() { return name; }

        @Override public List<float[]> embed(List<String> inputs) {
            return inputs.stream().map(ignored -> new float[]{1, 0}).toList();
        }

        @Override JsonNode extractPart(List<Source> sources) {
            Source source = sources.get(sources.size() - 1);
            extractions.add(source.id());
            return extract.apply(source);
        }

        @Override JsonNode summarize(PlannedTask task, List<?> sections, JsonNode draft) {
            summaryCalls++;
            String ref = draft == null ? draftRef : reviewRef;
            return PartSummaryServiceTest.this.json.valueToTree(Map.of("status", "ANSWERED",
                    "items", List.of(Map.of("text", "持久化", "refs", List.of(ref)))));
        }
    }

    private static final class LocalStore extends PartStore {
        final Map<String, String> rows = new ConcurrentHashMap<>();
        long failAt = -1;

        LocalStore() { super(null); }

        @Override String find(long assetId, String taskId, String key) {
            return rows.get(assetId + "/" + taskId + "/" + key);
        }

        @Override void save(long assetId, String taskId, String key, long startMs, long endMs, String payload) {
            if (startMs == failAt) throw new DataAccessResourceFailureException("保存失败");
            rows.put(assetId + "/" + taskId + "/" + key, payload);
        }
    }
}

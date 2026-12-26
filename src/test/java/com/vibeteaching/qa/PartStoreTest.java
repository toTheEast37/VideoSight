package com.vibeteaching.qa;

import com.vibeteaching.parsing.ParseModels.Input;
import com.vibeteaching.parsing.ParseModels.Kind;
import com.vibeteaching.parsing.ParseModels.TaskStatus;
import com.vibeteaching.parsing.ParseModels.WorkMessage;
import com.vibeteaching.parsing.persistence.ParseMapper;
import com.vibeteaching.parsing.persistence.ParseRepository;
import com.vibeteaching.persistence.RepositoryTestSupport;
import com.vibeteaching.qa.persistence.PartSummaryMapper;
import com.vibeteaching.upload.model.UploadSession;
import com.vibeteaching.upload.model.UploadStatus;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PartStoreTest {
    private static final Instant NOW = Instant.parse("2026-12-24T00:00:00Z");
    private static final Duration LEASE = Duration.ofMinutes(1);

    @Test
    void reopensFileDatabaseAndSeparatesAssetsTasksAndInputVersions(@TempDir Path directory) throws SQLException {
        String url = "jdbc:h2:file:" + directory.resolve("summary").toAbsolutePath() + ";MODE=MySQL";
        var source = new DriverManagerDataSource(url, "sa", "");
        String key = "a".repeat(64);
        String payload = "{\"title\":\"一段课程\"}";
        long assetId;
        String taskId;
        String nextTask;
        // 写入期间维持数据库打开，最后一个连接关闭后再从文件读取。
        try (var connection = source.getConnection()) {
            assetId = seed(source);
            var parses = RepositoryTestSupport.parses(source);
            taskId = parses.createOrFind(assetId, "v1", "a", NOW).taskId();
            nextTask = parses.createOrFind(assetId, "v2", "b", NOW).taskId();
            PartStore store = store(source);
            store.save(assetId, taskId, key, 0, 60_000, payload);
            store.save(assetId, taskId, key, 0, 60_000, payload);
            assertThatThrownBy(() -> store.save(assetId + 1, taskId, key, 0, 60_000, "wrong"))
                    .isInstanceOf(DataAccessException.class);
        }

        var reopened = new DriverManagerDataSource(url, "sa", "");
        PartStore afterRestart = store(reopened);
        assertThat(afterRestart.find(assetId, taskId, key)).isEqualTo(payload);
        assertThat(afterRestart.find(assetId, nextTask, key)).isNull();
        assertThat(afterRestart.find(assetId + 1, taskId, key)).isNull();
        assertThat(afterRestart.find(assetId, taskId, "b".repeat(64))).isNull();
        assertThat(new JdbcTemplate(reopened).queryForObject("SELECT COUNT(*) FROM video_part_summary", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void precomputesOnlyAfterCommitAndKeepsPartialResultsWhenGenerationFails() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        long assetId = seed(source);
        var manager = new DataSourceTransactionManager(source);
        var mapper = RepositoryTestSupport.mapperSession(source).getMapper(ParseMapper.class);
        var qa = new QaProperties(true, "https://example.test/v1", "test-only", "test", "test", "test", LEASE);
        record Call(long id, String task, TaskStatus status, Thread thread) { }
        var calls = new LinkedBlockingQueue<Call>();
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TransactionAutoConfiguration.class))
                .withPropertyValues("app.upload.enabled=true", "app.qa.enabled=true")
                .withBean(DataSourceTransactionManager.class, () -> manager)
                .withBean(PartPrecompute.class, () -> new PartPrecompute(qa, (id, task) -> {
                    TaskStatus status = mapper.findTask(task).status();
                    calls.add(new Call(id, task, status, Thread.currentThread()));
                    if (status == TaskStatus.PARTIAL) throw new IllegalStateException("模拟提炼失败");
                }))
                .run(context -> {
                    var parses = new ParseRepository(mapper, manager, context);
                    String id = parses.createOrFind(assetId, "v1", "request", NOW).taskId();
                    var prepare = new WorkMessage(id, Kind.PREPARE, 0, 0);
                    parses.claim(prepare, "prepare", NOW, LEASE).orElseThrow();
                    parses.completePreparation(prepare, "prepare", 60_000, true, List.of(
                            new Input(Kind.ASR, 0, "audio", 0, 60_000), new Input(Kind.OCR, 0, "frame", 0, 0)), NOW);
                    var asr = new WorkMessage(id, Kind.ASR, 0, 0);
                    parses.claim(asr, "asr", NOW, LEASE).orElseThrow();
                    parses.complete(asr, "asr", "保留的语音", NOW);
                    var ocr = new WorkMessage(id, Kind.OCR, 0, 0);
                    parses.claim(ocr, "ocr", NOW, LEASE).orElseThrow();
                    new TransactionTemplate(manager).executeWithoutResult(tx -> {
                        parses.complete(ocr, "ocr", "回滚文字", NOW);
                        tx.setRollbackOnly();
                    });
                    assertThat(parses.findTask(id).orElseThrow().status()).isEqualTo(TaskStatus.RUNNING);
                    parses.fail(ocr, "ocr", "OCR_ERROR", "模拟失败", false, false, 1, NOW, NOW);
                    Call first = calls.poll(5, TimeUnit.SECONDS);
                    assertThat(first).isNotNull();
                    assertThat(first.thread()).isNotSameAs(Thread.currentThread());
                    assertThat(first).isEqualTo(new Call(assetId, id, TaskStatus.PARTIAL, first.thread()));
                    assertThat(parses.units(id)).anyMatch(unit -> "保留的语音".equals(unit.text()));

                    parses.retry(id, false, NOW);
                    var retry = new WorkMessage(id, Kind.OCR, 0, 1);
                    parses.claim(retry, "new", NOW, LEASE).orElseThrow();
                    parses.complete(retry, "new", "补齐的画面", NOW);
                    assertThat(calls.poll(5, TimeUnit.SECONDS))
                            .isEqualTo(new Call(assetId, id, TaskStatus.SUCCEEDED, first.thread()));
                    assertThat(parses.complete(retry, "new", "重复交付", NOW)).isFalse();
                    assertThat(calls).isEmpty();
                });
    }

    private static PartStore store(DataSource source) {
        var session = RepositoryTestSupport.mapperSession(source);
        session.getConfiguration().addMapper(PartSummaryMapper.class);
        return new PartStore(session.getMapper(PartSummaryMapper.class));
    }

    private static long seed(DataSource source) {
        Flyway.configure().dataSource(source).load().migrate();
        var uploads = RepositoryTestSupport.uploads(source);
        var session = uploads.createOrFind(new UploadSession(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                "课程.mp4", 10, 10, 1, "a".repeat(64), "video/mp4", UploadStatus.INITIALIZING,
                NOW.plusSeconds(3600), NOW, NOW));
        uploads.updateSession(session.uploadId(), UploadStatus.FINALIZING, session.expiresAt());
        return uploads.complete(session, "videos", "video/" + session.uploadId(), "b".repeat(64)).assetId();
    }
}

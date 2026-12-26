package com.vibeteaching.qa;

import com.vibeteaching.parsing.persistence.ParseRepository.ResultReady;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/** 预生成只处理新提交的解析结果，不扫描旧任务，也不在 MQ 消费线程调用模型。 */
@Component
@ConditionalOnProperty(name = {"app.upload.enabled", "app.qa.enabled"}, havingValue = "true")
class PartPrecompute {
    private static final Logger log = LoggerFactory.getLogger(PartPrecompute.class);
    private final QaProperties qa;
    private final BiConsumer<Long, String> precompute;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), task -> new Thread(task, "videosight-part-precompute"),
            new ThreadPoolExecutor.AbortPolicy());

    @Autowired
    PartPrecompute(PartSummaryService service, QaProperties qa) {
        this(qa, service::precompute);
    }

    PartPrecompute(QaProperties qa, BiConsumer<Long, String> precompute) {
        this.qa = qa;
        this.precompute = precompute;
    }

    @TransactionalEventListener
    void afterCommit(ResultReady event) {
        if (!qa.ready()) return;
        try {
            worker.execute(() -> {
                try {
                    precompute.accept(event.assetId(), event.taskId());
                } catch (RuntimeException failure) {
                    log.warn("任务 {} 的分段摘要预生成失败（{}），保留解析结果和已保存摘要",
                            event.taskId(), failure.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException rejected) {
            log.warn("任务 {} 的分段摘要未能排队，可在请求总结时按需生成", event.taskId());
        }
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }
}

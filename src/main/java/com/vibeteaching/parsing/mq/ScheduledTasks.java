package com.vibeteaching.parsing.mq;

import com.vibeteaching.upload.UploadService;
import jakarta.annotation.PreDestroy;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 定时入口只提交任务，具体业务统一在工作线程执行。 */
@Component
@ConditionalOnProperty(name = "app.upload.enabled", havingValue = "true")
public class ScheduledTasks {
    private static final Logger log = LoggerFactory.getLogger(ScheduledTasks.class);
    private final UploadService uploads;
    private final Optional<ParseDispatchScheduler> relay;
    private final Optional<RocketMqParseTransport> transport;
    private final ThreadPoolExecutor executor;
    private final AtomicBoolean cleanupRunning = new AtomicBoolean();
    private final AtomicBoolean dispatchRunning = new AtomicBoolean();
    private final AtomicBoolean recoveryRunning = new AtomicBoolean();
    private final AtomicBoolean connectionRunning = new AtomicBoolean();
    private volatile boolean stopping;

    public ScheduledTasks(UploadService uploads, Optional<ParseDispatchScheduler> relay,
                          Optional<RocketMqParseTransport> transport,
                          @Qualifier("scheduledBusinessExecutor") ThreadPoolExecutor executor) {
        this.uploads = uploads;
        this.relay = relay;
        this.transport = transport;
        this.executor = executor;
    }

    @Scheduled(fixedDelayString = "${app.upload.cleanup-delay-ms:600000}")
    public void cleanup() {
        submit("MinIO 上传清理", cleanupRunning, uploads::cleanupExpired);
    }

    void dispatch() {
        submit("解析消息派发", dispatchRunning, relay.orElseThrow()::dispatch);
    }

    void recover() {
        submit("解析恢复扫描", recoveryRunning, relay.orElseThrow()::recover);
    }

    void connectConsumer() {
        submit("MQ 消费者连接检查", connectionRunning, transport.orElseThrow()::connectConsumer);
    }

    private void submit(String name, AtomicBoolean running, Runnable business) {
        // CAS 在入队前执行，标记同时覆盖排队和实际执行。
        if (stopping || !running.compareAndSet(false, true)) return;
        try {
            executor.execute(new GuardedTask(name, running, business));
        } catch (RejectedExecutionException failure) {
            running.set(false);
            log.warn("{}任务提交被拒绝，将在后续定时触发时重试", name);
        } catch (RuntimeException | Error failure) {
            running.set(false);
            throw failure;
        }
    }

    private record GuardedTask(String name, AtomicBoolean running, Runnable business) implements Runnable {
        @Override public void run() {
            try {
                business.run();
            } catch (RuntimeException failure) {
                // 保留异常类型，避免将外部服务配置或敏感响应写入日志。
                log.warn("{}任务执行异常（{}），将在后续定时触发时重试", name, failure.getClass().getSimpleName());
            } finally {
                release();
            }
        }

        void release() { running.set(false); }
    }

    @PreDestroy
    public void stop() {
        stopping = true;
        // 本组件依赖业务 Bean，先停止接单并有界等待，再由 Spring 销毁依赖。
        executor.shutdown();
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                cancelWaitingTasks();
                log.warn("定时任务业务线程池未在等待期限内结束，已请求中断执行中的任务");
            }
        } catch (InterruptedException failure) {
            cancelWaitingTasks();
            Thread.currentThread().interrupt();
        }
    }

    private void cancelWaitingTasks() {
        // 尚未运行的任务不会进入 finally；shutdownNow 返回的任务须单独释放标记。
        for (Runnable task : executor.shutdownNow()) {
            if (task instanceof GuardedTask guarded) guarded.release();
        }
    }
}

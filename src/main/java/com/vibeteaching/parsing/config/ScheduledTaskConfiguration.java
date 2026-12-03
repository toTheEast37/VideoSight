package com.vibeteaching.parsing.config;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = {"app.upload.enabled", "app.parse.enabled"}, havingValue = "true")
public class ScheduledTaskConfiguration {

    // 专供解析定时任务使用，不让该 Executor 阻止 Boot 创建 MVC 的 applicationTaskExecutor。
    @Bean(defaultCandidate = false, destroyMethod = "shutdown")
    public ThreadPoolExecutor scheduledBusinessExecutor() {
        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory factory = task -> new Thread(task, "videosight-task-" + sequence.incrementAndGet());
        return new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(3), factory, new ThreadPoolExecutor.AbortPolicy());
    }
}

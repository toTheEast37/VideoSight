package com.vibeteaching.parsing.mq;

import com.vibeteaching.parsing.config.ScheduledTaskConfiguration;
import com.vibeteaching.upload.UploadService;
import com.vibeteaching.upload.config.UploadProperties;
import com.vibeteaching.upload.persistence.UploadRepository;
import com.vibeteaching.upload.progress.UploadProgressStore;
import com.vibeteaching.upload.storage.UploadObjectStore;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/** 真实 Spring Task 与线程池装配，外部 IO 使用可控替身，不连接实际服务。 */
class ScheduledTaskContextTest {
    @Test
    void blockedCleanupLeavesOtherScheduledTasksRunningAndBootExecutorIntact() throws Exception {
        Probe probe = new Probe();
        ThreadPoolExecutor business;
        ThreadPoolTaskScheduler scheduler;
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            try {
                start(context, probe, true);
                business = context.getBean("scheduledBusinessExecutor", ThreadPoolExecutor.class);
                scheduler = context.getBean("taskScheduler", ThreadPoolTaskScheduler.class);
                assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(1);
                assertThat(scheduler.getThreadNamePrefix()).isEqualTo("videosight-scheduler-");
                assertThat(business.getCorePoolSize()).isEqualTo(4);
                assertThat(business.getMaximumPoolSize()).isEqualTo(4);
                assertThat(business.getKeepAliveTime(TimeUnit.MILLISECONDS)).isZero();
                assertThat(business.getQueue()).isInstanceOf(ArrayBlockingQueue.class);
                assertThat(business.getQueue().size() + business.getQueue().remainingCapacity()).isEqualTo(4);
                assertThat(business.getRejectedExecutionHandler()).isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
                assertThat(context.getBean("applicationTaskExecutor")).isInstanceOf(ThreadPoolTaskExecutor.class)
                        .isNotSameAs(business);

                assertThat(probe.cleanupEntered.await(5, TimeUnit.SECONDS)).isTrue();
                // 必须在清理尚未返回期间，三个定时入口均实际触发并进入业务线程。
                await().atMost(5, TimeUnit.SECONDS).until(() -> probe.businessThreads.size() == 3);
                assertThat(probe.cleanupThread.get()).startsWith("videosight-task-");
                assertThat(probe.cleanupRelease.getCount()).isEqualTo(1);
                assertThat(probe.businessThreads.values()).allSatisfy(name ->
                        assertThat(name).startsWith("videosight-task-"));
                verify(probe.repository).findCleanupPending(anyInt());
            } finally {
                probe.cleanupRelease.countDown();
            }
        }
        assertThat(business.isTerminated()).isTrue();
        assertThat(scheduler.getScheduledThreadPoolExecutor().isShutdown()).isTrue();
    }

    @Test
    void uploadOnlyRegistersAndRunsCleanupWithoutParseBeans() throws Exception {
        Probe probe = new Probe();
        ThreadPoolExecutor business;
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            try {
                start(context, probe, false);
                business = context.getBean("scheduledBusinessExecutor", ThreadPoolExecutor.class);
                assertThat(context.getBeansOfType(ParseScheduledTasks.class)).isEmpty();
                assertThat(context.getBeansOfType(ParseDispatchScheduler.class)).isEmpty();
                assertThat(context.getBeansOfType(RocketMqParseTransport.class)).isEmpty();
                assertThat(context.getBean(ScheduledAnnotationBeanPostProcessor.class).getScheduledTasks()).hasSize(1);
                assertThat(probe.cleanupEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(probe.cleanupThread.get()).startsWith("videosight-task-");
                probe.cleanupRelease.countDown();
                await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                        verify(probe.repository, atLeast(2)).findCleanupPending(anyInt()));
            } finally {
                probe.cleanupRelease.countDown();
            }
        }
        assertThat(business.isTerminated()).isTrue();
    }

    private void start(AnnotationConfigApplicationContext context, Probe probe, boolean parsingEnabled) throws Exception {
        context.getEnvironment().getPropertySources().addLast(
                new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml")).get(0));
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "app.upload.enabled", "true", "app.parse.enabled", Boolean.toString(parsingEnabled),
                "app.upload.cleanup-delay-ms", "25",
                "app.parse.dispatch-delay-ms", "25", "app.parse.recovery-delay-ms", "25",
                "app.parse.mq-initial-delay-ms", "25", "app.parse.mq-check-delay-ms", "25")));
        context.getBeanFactory().registerSingleton("probe", probe);
        context.register(TestConfig.class);
        context.refresh();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @Import({ScheduledTaskConfiguration.class, ScheduledTasks.class, ParseScheduledTasks.class})
    @ImportAutoConfiguration({TaskExecutionAutoConfiguration.class, TaskSchedulingAutoConfiguration.class})
    static class TestConfig {
        @Bean UploadService uploads(Probe probe) {
            return new UploadService(probe.repository, mock(UploadProgressStore.class),
                    mock(UploadObjectStore.class), mock(UploadProperties.class), Clock.systemUTC());
        }

        @Bean
        @ConditionalOnProperty(name = "app.parse.enabled", havingValue = "true")
        ParseDispatchScheduler relay(Probe probe) { return probe.relay; }

        @Bean
        @ConditionalOnProperty(name = "app.parse.enabled", havingValue = "true")
        RocketMqParseTransport transport(Probe probe) { return probe.transport; }
    }

    static class Probe {
        final CountDownLatch cleanupEntered = new CountDownLatch(1);
        final CountDownLatch cleanupRelease = new CountDownLatch(1);
        final AtomicReference<String> cleanupThread = new AtomicReference<>();
        final Map<String, String> businessThreads = new ConcurrentHashMap<>();
        final UploadRepository repository = mock(UploadRepository.class);
        final ParseDispatchScheduler relay = mock(ParseDispatchScheduler.class);
        final RocketMqParseTransport transport = mock(RocketMqParseTransport.class);

        Probe() {
            when(repository.findCleanupPending(anyInt())).thenAnswer(call -> {
                cleanupThread.set(Thread.currentThread().getName());
                cleanupEntered.countDown();
                if (!cleanupRelease.await(15, TimeUnit.SECONDS)) throw new AssertionError("清理测试未释放");
                return List.of();
            });
            doAnswer(call -> { record("dispatch"); return null; }).when(relay).dispatch();
            doAnswer(call -> { record("recover"); return null; }).when(relay).recover();
            doAnswer(call -> { record("connect"); return null; }).when(transport).connectConsumer();
        }

        private void record(String task) {
            if (cleanupEntered.getCount() == 0 && cleanupRelease.getCount() != 0) {
                businessThreads.put(task, Thread.currentThread().getName());
            }
        }
    }
}

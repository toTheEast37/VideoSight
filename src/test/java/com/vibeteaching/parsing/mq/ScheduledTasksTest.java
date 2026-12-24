package com.vibeteaching.parsing.mq;

import com.vibeteaching.parsing.config.ScheduledTaskConfiguration;
import com.vibeteaching.upload.UploadService;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

class ScheduledTasksTest {
    private final ThreadPoolExecutor executor = new ScheduledTaskConfiguration().scheduledBusinessExecutor();
    private final UploadService uploads = mock(UploadService.class);
    private final ParseDispatchScheduler relay = mock(ParseDispatchScheduler.class);
    private final RocketMqParseTransport transport = mock(RocketMqParseTransport.class);
    private final ScheduledTasks tasks = new ScheduledTasks(uploads, Optional.of(relay), Optional.of(transport), executor);
    private final ParseScheduledTasks parseTasks = new ParseScheduledTasks(tasks);

    @AfterEach
    void stop() { tasks.stop(); }

    @Test
    void eachTypeCanRunConcurrentlyAndIsDeduplicatedWhileQueuedAndRunning() throws Exception {
        CountDownLatch occupiersEntered = new CountDownLatch(4);
        CountDownLatch releaseOccupiers = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> { block(entered, release); return null; }).when(uploads).cleanupExpired();
        doAnswer(call -> { block(entered, release); return null; }).when(relay).dispatch();
        doAnswer(call -> { block(entered, release); return null; }).when(relay).recover();
        doAnswer(call -> { block(entered, release); return null; }).when(transport).connectConsumer();
        try {
            for (int i = 0; i < 4; i++) {
                executor.execute(() -> block(occupiersEntered, releaseOccupiers));
            }
            assertThat(occupiersEntered.await(5, TimeUnit.SECONDS)).isTrue();
            int queued = 0;
            for (Runnable trigger : List.<Runnable>of(
                    tasks::cleanup, parseTasks::dispatch, parseTasks::recover, parseTasks::connectConsumer)) {
                for (int i = 0; i < 20; i++) trigger.run();
                assertThat(executor.getQueue()).hasSize(++queued);
            }
            assertMarkers(true);
            verifyNoInteractions(uploads, relay, transport);

            releaseOccupiers.countDown();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 20; i++) triggerAll();
            assertThat(executor.getQueue()).isEmpty();
            assertMarkers(true);
        } finally {
            releaseOccupiers.countDown();
            release.countDown();
        }
        idle();
        verifyRuns(1);

        triggerAll();
        idle();
        verifyRuns(2);
    }

    @Test
    void rejectionDoesNotLeaveAnyTypePermanentlyMarkedRunning() throws Exception {
        CountDownLatch entered = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        try {
            assertThat(executor.getQueue().remainingCapacity()).isEqualTo(4);
            for (int i = 0; i < 8; i++) {
                executor.execute(() -> block(entered, release));
            }
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(executor.getQueue()).hasSize(4);
            triggerAll();
            assertThat(executor.getQueue()).hasSize(4);
            verifyNoInteractions(uploads, relay, transport);
            assertMarkers(false);
        } finally {
            release.countDown();
        }
        idle();

        triggerAll();
        idle();
        verifyRuns(1);
    }

    @Test
    void unexpectedBusinessExceptionsReleaseAllFourMarkers() {
        doThrow(new IllegalStateException("可控失败")).doNothing().when(uploads).cleanupExpired();
        doThrow(new IllegalStateException("可控失败")).doNothing().when(relay).dispatch();
        doThrow(new IllegalStateException("可控失败")).doNothing().when(relay).recover();
        doThrow(new IllegalStateException("可控失败")).doNothing().when(transport).connectConsumer();

        triggerAll();
        idle();
        triggerAll();
        idle();

        verifyRuns(2);
    }

    @Test
    void stopDrainsAcceptedTasksAndPreventsFurtherSubmissions() {
        triggerAll();
        tasks.stop();
        assertThat(executor.isTerminated()).isTrue();
        triggerAll();
        verifyRuns(1);
        assertMarkers(false);
    }

    @Test
    void interruptedShutdownCancelsQueuedTasksAndClearsAllMarkers() throws Exception {
        CountDownLatch entered = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < 4; i++) {
                executor.execute(() -> block(entered, release));
            }
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            triggerAll();
            assertThat(executor.getQueue()).hasSize(4);
            assertMarkers(true);

            Thread.currentThread().interrupt();
            tasks.stop();
            assertThat(Thread.interrupted()).isTrue();
            await().atMost(5, TimeUnit.SECONDS).until(executor::isTerminated);
            assertThat(executor.getQueue()).isEmpty();
            verifyNoInteractions(uploads, relay, transport);
            assertMarkers(false);
        } finally {
            Thread.interrupted();
            release.countDown();
        }
    }

    private void triggerAll() {
        tasks.cleanup();
        parseTasks.dispatch();
        parseTasks.recover();
        parseTasks.connectConsumer();
    }

    private void verifyRuns(int count) {
        verify(uploads, times(count)).cleanupExpired();
        verify(relay, times(count)).dispatch();
        verify(relay, times(count)).recover();
        verify(transport, times(count)).connectConsumer();
    }

    private void assertMarkers(boolean expected) {
        for (String field : new String[] {"cleanupRunning", "dispatchRunning", "recoveryRunning", "connectionRunning"}) {
            AtomicBoolean marker = (AtomicBoolean) ReflectionTestUtils.getField(tasks, field);
            assertThat(marker.get()).as(field).isEqualTo(expected);
        }
    }

    private void idle() {
        await().atMost(5, TimeUnit.SECONDS).until(() ->
                executor.getActiveCount() == 0 && executor.getQueue().isEmpty()
                        && executor.getCompletedTaskCount() == executor.getTaskCount());
    }

    private static void block(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("等待测试释放超时");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
        }
    }
}

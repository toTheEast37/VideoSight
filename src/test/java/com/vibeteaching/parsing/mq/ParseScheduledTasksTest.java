package com.vibeteaching.parsing.mq;

import com.vibeteaching.parsing.config.ScheduledTaskConfiguration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

class ParseScheduledTasksTest {
    private final ThreadPoolExecutor executor = new ScheduledTaskConfiguration().scheduledBusinessExecutor();
    private final ParseDispatchScheduler relay = mock(ParseDispatchScheduler.class);
    private final RocketMqParseTransport transport = mock(RocketMqParseTransport.class);
    private final ParseScheduledTasks tasks = new ParseScheduledTasks(relay, transport, executor);

    @AfterEach
    void stop() { tasks.stop(); }

    @Test
    void twoTypesRunConcurrentlyAndThirdTypeCannotAccumulateWhileQueued() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> { block(entered, release); return null; }).when(relay).dispatch();
        doAnswer(call -> { block(entered, release); return null; }).when(relay).recover();
        try {
            tasks.dispatch();
            tasks.recover();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            tasks.connectConsumer();

            for (int i = 0; i < 20; i++) {
                tasks.dispatch();
                tasks.recover();
                tasks.connectConsumer();
            }
            assertThat(executor.getActiveCount()).isEqualTo(2);
            assertThat(executor.getQueue()).hasSize(1);
            verify(relay, times(1)).dispatch();
            verify(relay, times(1)).recover();
            verify(transport, never()).connectConsumer();
        } finally {
            release.countDown();
        }
        idle();
        verify(transport, times(1)).connectConsumer();

        tasks.dispatch();
        tasks.recover();
        tasks.connectConsumer();
        idle();
        verify(relay, times(2)).dispatch();
        verify(relay, times(2)).recover();
        verify(transport, times(2)).connectConsumer();
    }

    @Test
    void rejectionDoesNotLeaveAnyTypePermanentlyMarkedRunning() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        try {
            assertThat(executor.getQueue().remainingCapacity()).isEqualTo(3);
            for (int i = 0; i < 5; i++) {
                executor.execute(() -> block(entered, release));
            }
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(executor.getQueue()).hasSize(3);
            tasks.dispatch();
            tasks.recover();
            tasks.connectConsumer();
            assertThat(executor.getQueue()).hasSize(3);
            verifyNoInteractions(relay, transport);
        } finally {
            release.countDown();
        }
        idle();

        tasks.dispatch();
        tasks.recover();
        tasks.connectConsumer();
        idle();
        verify(relay).dispatch();
        verify(relay).recover();
        verify(transport).connectConsumer();
    }

    @Test
    void unexpectedBusinessExceptionsReleaseAllThreeMarkers() {
        doThrow(new IllegalStateException("可控失败")).doNothing().when(relay).dispatch();
        doThrow(new IllegalStateException("可控失败")).doNothing().when(relay).recover();
        doThrow(new IllegalStateException("可控失败")).doNothing().when(transport).connectConsumer();

        tasks.dispatch();
        tasks.recover();
        tasks.connectConsumer();
        idle();
        tasks.dispatch();
        tasks.recover();
        tasks.connectConsumer();
        idle();

        verify(relay, times(2)).dispatch();
        verify(relay, times(2)).recover();
        verify(transport, times(2)).connectConsumer();
    }

    @Test
    void stopDrainsAcceptedTasksAndPreventsFurtherSubmissions() {
        tasks.dispatch();
        tasks.recover();
        tasks.connectConsumer();
        tasks.stop();
        assertThat(executor.isTerminated()).isTrue();
        tasks.dispatch();
        tasks.recover();
        tasks.connectConsumer();
        verify(relay).dispatch();
        verify(relay).recover();
        verify(transport).connectConsumer();
    }

    @Test
    void interruptedShutdownCancelsQueuedTaskAndInterruptsWorkers() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> { block(entered, release); return null; }).when(relay).dispatch();
        doAnswer(call -> { block(entered, release); return null; }).when(relay).recover();
        try {
            tasks.dispatch();
            tasks.recover();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            tasks.connectConsumer();
            assertThat(executor.getQueue()).hasSize(1);

            Thread.currentThread().interrupt();
            tasks.stop();
            assertThat(Thread.interrupted()).isTrue();
            await().atMost(5, TimeUnit.SECONDS).until(executor::isTerminated);
            assertThat(executor.getQueue()).isEmpty();
            verify(transport, never()).connectConsumer();
        } finally {
            Thread.interrupted();
            release.countDown();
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

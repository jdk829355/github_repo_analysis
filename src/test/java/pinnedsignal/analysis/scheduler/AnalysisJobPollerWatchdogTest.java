package pinnedsignal.analysis.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import pinnedsignal.analysis.service.AnalysisQueueService;
import pinnedsignal.support.LogCapture;

// 폴러가 멈추면 감시기가 멈춘 자리의 스택과 함께 error 로그를 남긴다.
class AnalysisJobPollerWatchdogTest {

    private final AnalysisQueueService queueService = mock(AnalysisQueueService.class);
    private final AnalysisJobRunner runner = mock(AnalysisJobRunner.class);
    private final AnalysisJobPoller poller = new AnalysisJobPoller(queueService, runner);

    @Test
    void staysQuietWhileThePollerKeepsPolling() {
        AnalysisJobPollerWatchdog watchdog = new AnalysisJobPollerWatchdog(poller, Duration.ofSeconds(60));

        try (LogCapture logs = LogCapture.of(AnalysisJobPollerWatchdog.class)) {
            watchdog.check();

            assertThat(logs.events("queue.poller_stalled")).isEmpty();
        }
    }

    @Test
    void reportsWhereTheStuckPollIsWaiting() throws Exception {
        // 운영에서 본 상황: claimNext()가 DB 응답을 기다리며 돌아오지 않는다.
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(runner.tryAcquireSlot()).thenReturn(true, false);
        when(queueService.claimNext()).thenAnswer(invocation -> {
            entered.countDown();
            release.await();
            return Optional.empty();
        });
        Thread pollThread = new Thread(poller::poll, "scheduling-1");
        pollThread.start();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(20);
        AnalysisJobPollerWatchdog watchdog = new AnalysisJobPollerWatchdog(poller, Duration.ofMillis(5));

        try (LogCapture logs = LogCapture.of(AnalysisJobPollerWatchdog.class)) {
            watchdog.check();

            assertThat(logs.events("queue.poller_stalled")).singleElement().satisfies(fields -> {
                assertThat(fields).containsEntry("level", "ERROR");
                assertThat((Long) fields.get("silentForMs")).isGreaterThanOrEqualTo(5);
                Throwable trace = (Throwable) fields.get("cause");
                assertThat(trace).hasMessageContaining("scheduling-1");
                assertThat(Arrays.stream(trace.getStackTrace())).anySatisfy(frame -> {
                    assertThat(frame.getClassName()).isEqualTo(AnalysisJobPoller.class.getName());
                    assertThat(frame.getMethodName()).isEqualTo("poll");
                });
            });
        } finally {
            release.countDown();
            pollThread.join(5000);
        }
    }

    @Test
    void reportsEvenWhenNoPollIsRunning() throws InterruptedException {
        // 스케줄러가 다음 poll()을 아예 시작하지 않은 경우다. 남길 스택은 없지만 멈췄다는 사실은 남긴다.
        Thread.sleep(20);
        AnalysisJobPollerWatchdog watchdog = new AnalysisJobPollerWatchdog(poller, Duration.ofMillis(5));

        try (LogCapture logs = LogCapture.of(AnalysisJobPollerWatchdog.class)) {
            watchdog.check();

            assertThat(logs.events("queue.poller_stalled")).singleElement().satisfies(fields ->
                    assertThat((Throwable) fields.get("cause")).hasMessageContaining("no poll is running"));
        }
    }
}

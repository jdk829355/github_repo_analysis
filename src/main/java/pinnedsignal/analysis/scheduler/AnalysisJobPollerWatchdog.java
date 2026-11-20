package pinnedsignal.analysis.scheduler;

import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 폴러가 멈췄으면 1분마다 error 로그(queue.poller_stalled)를 남긴다.
 * 멈춘 폴러는 예외를 던지지 않아서 로그가 하나도 남지 않는다. 그래서 멈춘 자리의 스택을 함께 남겨 thread dump 없이도 원인을 보게 한다.
 * 폴러가 멈춘 동안에도 이 감시기가 돌도록 스케줄러 스레드는 2개로 둔다(application.yml의 spring.task.scheduling.pool.size).
 */
@Slf4j
@Component
public class AnalysisJobPollerWatchdog {

    private final AnalysisJobPoller poller;
    private final Duration maxSilence;

    @Autowired
    public AnalysisJobPollerWatchdog(AnalysisJobPoller poller) {
        this(poller, AnalysisJobPoller.MAX_SILENCE);
    }

    AnalysisJobPollerWatchdog(AnalysisJobPoller poller, Duration maxSilence) {
        this.poller = poller;
        this.maxSilence = maxSilence;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void check() {
        Duration silence = poller.sinceLastPoll();
        if (silence.compareTo(maxSilence) <= 0) {
            return;
        }
        log.atError()
                .addKeyValue("event", "queue.poller_stalled")
                .addKeyValue("silentForMs", silence.toMillis())
                .setCause(new StalledPollerTrace(poller.pollingThread().orElse(null)))
                .log("analysis queue poller has not finished a poll for {}s", silence.toSeconds());
    }

    // 던지는 예외가 아니다. 로그의 stack_trace에 멈춘 폴러 스레드의 지금 스택을 싣는 용도다.
    static final class StalledPollerTrace extends RuntimeException {

        StalledPollerTrace(Thread pollingThread) {
            super(pollingThread == null
                    ? "no poll is running; the scheduler did not start the next poll"
                    : "poller thread " + pollingThread.getName() + " is stuck here");
            setStackTrace(pollingThread == null ? new StackTraceElement[0] : pollingThread.getStackTrace());
        }
    }
}

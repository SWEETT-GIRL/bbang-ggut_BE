package sweetgirl.croissant.monthlyreport.batch;

import java.time.Duration;

import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 서버가 내려갈 때(배포) 도는 Job 을 묶음 경계에서 멈춘다.
 *
 * <p>그냥 내려가면 실행이 "실행 중"으로 남아, 새 서버는 그것이 죽었다고 판단할 때까지(staleAfter) 기다려야 이어서 돌 수 있다.
 * 멈춤 신호를 주면 지금 묶음을 커밋하고 STOPPED 로 남으므로 새 서버가 바로 이어받는다.
 * 기다리는 시간은 종료 단계 제한(spring.lifecycle.timeout-per-shutdown-phase)보다 짧게 잡는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MonthlyReportBatchShutdown implements SmartLifecycle {
	private static final Duration WAIT = Duration.ofSeconds(15);
	private static final long POLL_MILLIS = 200;

	private final MonthlyReportJobLauncher launcher;
	private volatile boolean running;

	@Override
	public void start() {
		running = true;
	}

	@Override
	public void stop() {
		running = false;
		int stopping = launcher.stopRunningExecutions();
		if (stopping == 0) {
			return;
		}
		long deadline = System.nanoTime() + WAIT.toNanos();
		while (launcher.hasRunningExecutions() && System.nanoTime() < deadline) {
			try {
				Thread.sleep(POLL_MILLIS);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		log.info("월간 보고서 Job {}건에 멈춤 신호를 보냈습니다. 아직 도는 실행: {}", stopping, launcher.hasRunningExecutions());
	}

	@Override
	public boolean isRunning() {
		return running;
	}
}

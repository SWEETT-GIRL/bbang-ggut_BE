package sweetgirl.croissant.monthlyreport.batch;

import java.util.concurrent.ThreadPoolExecutor;

import org.springframework.boot.batch.autoconfigure.BatchTaskExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 월간 빵일지 Job 이 도는 자리.
 *
 * <p>{@code @EnableBatchProcessing} 은 붙이지 않는다 — 붙이면 Boot 의 자동 구성(JDBC JobRepository,
 * {@code spring.batch.jdbc.*})이 물러나고 실행 이력이 DB 에 남지 않는다. 메타 테이블은 Flyway 가 만든다.
 */
@Configuration
public class MonthlyReportBatchConfig {

	public static final String JOB_EXECUTOR = "monthlyReportJobExecutor";

	/**
	 * Job 을 띄운 스레드(스케줄러 · 어드민 요청)를 붙잡지 않도록 전용 스레드에서 돌린다. 한정자가 없으면
	 * JobOperator 는 호출한 스레드에서 끝까지 돈다 — 초안 생성은 수십 분이라 다른 예약 작업이 그동안 밀린다.
	 *
	 * <p>스레드는 하나다. 웹 요청과 같은 JVM · 같은 서버에서 도는 작업이라 Job 끼리 겹쳐 돌리지 않는다. 줄은 한 달치
	 * (생성 · 발행 · 푸시)가 밀려도 받을 만큼만 두고, 넘치면 거절한다 — 거절된 실행은 FAILED 로 남아 눈에 보인다.
	 *
	 * <p>{@code defaultCandidate = false}: 앱의 다른 곳이 타입만 보고 이 실행기를 주입받지 않게 한다.
	 */
	@Bean(name = JOB_EXECUTOR, defaultCandidate = false)
	@BatchTaskExecutor
	public ThreadPoolTaskExecutor monthlyReportJobExecutor() {
		ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
		executor.setCorePoolSize(1);
		executor.setMaxPoolSize(1);
		executor.setQueueCapacity(3);
		executor.setThreadNamePrefix("monthly-batch-");
		executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
		return executor;
	}
}

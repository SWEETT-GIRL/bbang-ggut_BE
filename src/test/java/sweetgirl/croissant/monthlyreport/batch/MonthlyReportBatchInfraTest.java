package sweetgirl.croissant.monthlyreport.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.ResourcelessJobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;

import sweetgirl.croissant.external.aws.S3Service;

/**
 * Job 을 만들기 전에 "자리"가 맞게 깔렸는지 본다 — 이력이 DB 에 남는가, 전용 스레드에서 도는가, 같은 실행을 두 번 못 하는가.
 * 여기가 틀리면 Job 이 아무리 맞아도 재시작과 중복 방지가 통째로 없다.
 */
@SpringBootTest
@Import(MonthlyReportBatchInfraTest.ProbeJobConfig.class)
class MonthlyReportBatchInfraTest {

	static final AtomicReference<String> RAN_ON = new AtomicReference<>();

	@MockitoBean
	S3Service s3Service;

	@Autowired
	JobOperator jobOperator;
	@Autowired
	JobRepository jobRepository;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	Job probeJob;

	@Test
	@DisplayName("실행 이력은 인메모리가 아니라 DB(BATCH_*)에 남는다")
	void jobRepositoryIsBackedByDatabase() throws Exception {
		assertThat(jobRepository).isNotInstanceOf(ResourcelessJobRepository.class);

		JobExecution execution = awaitEnd(jobOperator.start(probeJob, params("history")));

		assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(jdbc.queryForObject(
			"SELECT count(*) FROM BATCH_JOB_EXECUTION WHERE JOB_EXECUTION_ID = ?", Integer.class,
			execution.getId())).isEqualTo(1);
		assertThat(jdbc.queryForObject(
			"SELECT count(*) FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = ?", Integer.class,
			execution.getId())).isEqualTo(1);
	}

	@Test
	@DisplayName("Job 은 띄운 스레드가 아니라 전용 스레드에서 돈다")
	void jobRunsOnDedicatedExecutor() throws Exception {
		RAN_ON.set(null);

		awaitEnd(jobOperator.start(probeJob, params("thread")));

		assertThat(RAN_ON.get()).startsWith("monthly-batch-").isNotEqualTo(Thread.currentThread().getName());
	}

	@Test
	@DisplayName("끝난 실행을 같은 파라미터로 다시 띄우면 거절된다")
	void completedInstanceCannotBeStartedAgain() throws Exception {
		awaitEnd(jobOperator.start(probeJob, params("once")));

		assertThatThrownBy(() -> jobOperator.start(probeJob, params("once")))
			.isInstanceOf(JobInstanceAlreadyCompleteException.class);
	}

	private JobParameters params(String key) {
		return new JobParametersBuilder().addString("probe", key).toJobParameters();
	}

	/** 실행기가 비동기라 start 는 바로 돌아온다 — 끝날 때까지 저장소에서 다시 읽는다. */
	private JobExecution awaitEnd(JobExecution started) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		JobExecution current = started;
		while (current.isRunning() && System.nanoTime() < deadline) {
			Thread.sleep(50);
			current = jobRepository.getJobExecution(started.getId());
		}
		return current;
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class ProbeJobConfig {

		@Bean
		Step probeStep(JobRepository jobRepository, PlatformTransactionManager transactionManager) {
			return new StepBuilder("probeStep", jobRepository)
				.tasklet((contribution, chunkContext) -> {
					RAN_ON.set(Thread.currentThread().getName());
					return RepeatStatus.FINISHED;
				}, transactionManager)
				.build();
		}

		@Bean
		Job probeJob(JobRepository jobRepository, Step probeStep) {
			return new JobBuilder("probeJob", jobRepository).start(probeStep).build();
		}
	}
}

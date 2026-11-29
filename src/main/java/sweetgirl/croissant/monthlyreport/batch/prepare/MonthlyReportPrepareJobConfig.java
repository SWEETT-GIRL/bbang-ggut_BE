package sweetgirl.croissant.monthlyreport.batch.prepare;

import java.util.UUID;

import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportDraftRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportPreparation;
import sweetgirl.croissant.monthlyreport.config.MonthlyReportBatchProperties;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportPayloadCodec;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportTargetReader;

/**
 * 초안 생성 Job: 원천 확인 → 회원별 초안 생성 → 검토 상태로 전환.
 *
 * <p>식별 파라미터는 {@code runId} 와 {@code round}(어드민 재시도 회차)다. 같은 회차가 실패 · 중단되면 이어서 돌고,
 * 끝난 회차를 다시 띄우면 거절된다. 원천이 없어 멈춘 경우(BLOCKED)는 실패가 아니라 "여기서 끝"이다 —
 * 어드민이 재시도하면 회차가 올라 새 실행으로 다시 돈다.
 *
 * <p>Step 을 빈으로 두는 이유: Job 안에서 인라인으로 만들면 처리 시간 지표가 붙지 않는다.
 */
@Configuration
public class MonthlyReportPrepareJobConfig {
	public static final String JOB_NAME = "monthlyReportPrepareJob";
	public static final String RUN_ID = "runId";
	public static final String ROUND = "round";
	static final String BLOCKED = "BLOCKED";
	private static final String RUN_ID_PARAMETER = "#{jobParameters['" + RUN_ID + "']}";

	@Bean
	public Job monthlyReportPrepareJob(JobRepository jobRepository, Step monthlyReportPrepareSourceCheckStep,
			Step monthlyReportDraftPrepareStep, Step monthlyReportPrepareReviewStep) {
		return new JobBuilder(JOB_NAME, jobRepository)
			.start(monthlyReportPrepareSourceCheckStep).on(BLOCKED).end()
			.from(monthlyReportPrepareSourceCheckStep).on(ExitStatus.FAILED.getExitCode()).fail()
			.from(monthlyReportPrepareSourceCheckStep).on("*").to(monthlyReportDraftPrepareStep)
			.next(monthlyReportPrepareReviewStep)
			.end()
			.build();
	}

	@Bean
	public Step monthlyReportPrepareSourceCheckStep(JobRepository jobRepository,
			PlatformTransactionManager transactionManager, Tasklet monthlyReportPrepareSourceCheckTasklet) {
		return new StepBuilder("monthlyReportPrepareSourceCheckStep", jobRepository)
			.tasklet(monthlyReportPrepareSourceCheckTasklet, transactionManager)
			.build();
	}

	@Bean
	public Step monthlyReportDraftPrepareStep(JobRepository jobRepository,
			PlatformTransactionManager transactionManager, MonthlyReportBatchProperties properties,
			MonthlyReportPrepareReader monthlyReportPrepareReader,
			MonthlyReportPrepareProcessor monthlyReportPrepareProcessor,
			MonthlyReportPrepareWriter monthlyReportPrepareWriter) {
		return new StepBuilder("monthlyReportDraftPrepareStep", jobRepository)
			.<PrepareTarget, PrepareOutcome>chunk(properties.getPrepareChunkSize())
			.transactionManager(transactionManager)
			.reader(monthlyReportPrepareReader)
			.processor(monthlyReportPrepareProcessor)
			.writer(monthlyReportPrepareWriter)
			.build();
	}

	@Bean
	public Step monthlyReportPrepareReviewStep(JobRepository jobRepository,
			PlatformTransactionManager transactionManager, Tasklet monthlyReportPrepareReviewTasklet) {
		return new StepBuilder("monthlyReportPrepareReviewStep", jobRepository)
			.tasklet(monthlyReportPrepareReviewTasklet, transactionManager)
			.build();
	}

	@Bean
	@StepScope
	public Tasklet monthlyReportPrepareSourceCheckTasklet(@Value(RUN_ID_PARAMETER) String runId,
			MonthlyReportPrepareStateService state) {
		return (contribution, chunkContext) -> {
			if (!state.ensureSourcesReady(UUID.fromString(runId))) {
				contribution.setExitStatus(new ExitStatus(BLOCKED));
			}
			return RepeatStatus.FINISHED;
		};
	}

	@Bean
	@StepScope
	public Tasklet monthlyReportPrepareReviewTasklet(@Value(RUN_ID_PARAMETER) String runId,
			MonthlyReportPrepareStateService state) {
		return (contribution, chunkContext) -> {
			state.markReviewed(UUID.fromString(runId));
			return RepeatStatus.FINISHED;
		};
	}

	@Bean
	@StepScope
	public MonthlyReportPrepareReader monthlyReportPrepareReader(@Value(RUN_ID_PARAMETER) String runId,
			MonthlyReportRunRepository runs, MonthlyReportDraftRepository drafts, MonthlyReportTargetReader targets) {
		return new MonthlyReportPrepareReader(UUID.fromString(runId), runs, drafts, targets);
	}

	@Bean
	@StepScope
	public MonthlyReportPrepareProcessor monthlyReportPrepareProcessor(@Value(RUN_ID_PARAMETER) String runId,
			MonthlyReportRunRepository runs, MonthlyReportTargetReader targets, MonthlyReportPreparation preparation,
			MonthlyReportPayloadCodec codec) {
		return new MonthlyReportPrepareProcessor(UUID.fromString(runId), runs, targets, preparation, codec);
	}

	@Bean
	@StepScope
	public MonthlyReportPrepareWriter monthlyReportPrepareWriter(@Value(RUN_ID_PARAMETER) String runId,
			MonthlyReportRunRepository runs, MonthlyReportDraftRepository drafts) {
		return new MonthlyReportPrepareWriter(UUID.fromString(runId), runs, drafts);
	}
}

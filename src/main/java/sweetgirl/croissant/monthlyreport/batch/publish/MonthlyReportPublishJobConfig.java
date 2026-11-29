package sweetgirl.croissant.monthlyreport.batch.publish;

import java.util.UUID;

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
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAdminPublisher;
import sweetgirl.croissant.monthlyreport.batch.prepare.MonthlyReportPrepareJobConfig;
import sweetgirl.croissant.monthlyreport.config.MonthlyReportBatchProperties;
import sweetgirl.croissant.monthlyreport.repository.MonthlyReportRepository;

/**
 * 발행 Job: 준비된 초안을 발행(보고서 · 알림 · 푸시 예약) → 작업을 완료(또는 실패가 남았으면 멈춤)로.
 *
 * <p>식별 파라미터는 초안 생성 Job 과 같다({@code runId} · {@code round}). 발행 실패를 어드민이 재시도하면 회차가 올라
 * 새 실행으로, 실패했던 초안만 다시 발행한다.
 */
@Configuration
public class MonthlyReportPublishJobConfig {
	public static final String JOB_NAME = "monthlyReportPublishJob";
	private static final String RUN_ID_PARAMETER = "#{jobParameters['" + MonthlyReportPrepareJobConfig.RUN_ID + "']}";

	@Bean
	public Job monthlyReportPublishJob(JobRepository jobRepository, Step monthlyReportPublishStep,
			Step monthlyReportPublishFinishStep) {
		return new JobBuilder(JOB_NAME, jobRepository)
			.start(monthlyReportPublishStep)
			.next(monthlyReportPublishFinishStep)
			.build();
	}

	@Bean
	public Step monthlyReportPublishStep(JobRepository jobRepository, PlatformTransactionManager transactionManager,
			MonthlyReportBatchProperties properties, MonthlyReportPublishReader monthlyReportPublishReader,
			MonthlyReportPublishWriter monthlyReportPublishWriter) {
		return new StepBuilder("monthlyReportPublishStep", jobRepository)
			.<Long, Long>chunk(properties.getPublishChunkSize())
			.transactionManager(transactionManager)
			.reader(monthlyReportPublishReader)
			.writer(monthlyReportPublishWriter)
			.build();
	}

	@Bean
	public Step monthlyReportPublishFinishStep(JobRepository jobRepository,
			PlatformTransactionManager transactionManager, Tasklet monthlyReportPublishFinishTasklet) {
		return new StepBuilder("monthlyReportPublishFinishStep", jobRepository)
			.tasklet(monthlyReportPublishFinishTasklet, transactionManager)
			.build();
	}

	@Bean
	@StepScope
	public Tasklet monthlyReportPublishFinishTasklet(@Value(RUN_ID_PARAMETER) String runId,
			MonthlyReportPublishStateService state) {
		return (contribution, chunkContext) -> {
			state.finishPublication(UUID.fromString(runId));
			return RepeatStatus.FINISHED;
		};
	}

	@Bean
	@StepScope
	public MonthlyReportPublishReader monthlyReportPublishReader(@Value(RUN_ID_PARAMETER) String runId,
			MonthlyReportRunRepository runs, MonthlyReportDraftRepository drafts) {
		return new MonthlyReportPublishReader(UUID.fromString(runId), runs, drafts);
	}

	@Bean
	@StepScope
	public MonthlyReportPublishWriter monthlyReportPublishWriter(@Value(RUN_ID_PARAMETER) String runId,
			MonthlyReportRunRepository runs, MonthlyReportDraftRepository drafts, MonthlyReportRepository reports,
			MonthlyReportAdminPublisher publisher) {
		return new MonthlyReportPublishWriter(UUID.fromString(runId), runs, drafts, reports, publisher);
	}
}

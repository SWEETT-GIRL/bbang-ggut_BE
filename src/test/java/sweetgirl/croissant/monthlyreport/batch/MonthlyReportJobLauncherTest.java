package sweetgirl.croissant.monthlyreport.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;

import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.batch.prepare.MonthlyReportPrepareJobConfig;
import sweetgirl.croissant.monthlyreport.config.MonthlyReportBatchProperties;

class MonthlyReportJobLauncherTest {
	private final JobOperator jobOperator = mock(JobOperator.class);
	private final JobRepository jobRepository = mock(JobRepository.class);
	private final Job prepareJob = mock(Job.class);
	private final Job publishJob = mock(Job.class);
	private final MonthlyReportRunRepository runs = mock(MonthlyReportRunRepository.class);
	private final MonthlyReportBatchProperties properties = new MonthlyReportBatchProperties();
	private final MonthlyReportBatchInstance instance = new MonthlyReportBatchInstance("app-blue", "boot-2");
	private final MonthlyReportJobLauncher launcher = new MonthlyReportJobLauncher(jobOperator, jobRepository,
		prepareJob, publishJob, runs, properties, instance);

	private MonthlyReportRun preparingRun() {
		properties.setPrepareEnabled(true);
		MonthlyReportRun run = MonthlyReportRun.create("2026-11", "v1");
		when(runs.findById(run.getId())).thenReturn(Optional.of(run));
		return run;
	}

	private JobExecution execution(long id, BatchStatus status, LocalDateTime lastUpdated) {
		JobExecution execution = mock(JobExecution.class);
		when(execution.getId()).thenReturn(id);
		when(execution.getStatus()).thenReturn(status);
		when(execution.isRunning()).thenReturn(status == BatchStatus.STARTED || status == BatchStatus.STARTING);
		when(execution.getLastUpdated()).thenReturn(lastUpdated);
		when(execution.getStepExecutions()).thenReturn(List.of());
		return execution;
	}

	private void lastExecutionIs(JobExecution execution) {
		when(jobRepository.getLastJobExecution(eq(MonthlyReportPrepareJobConfig.JOB_NAME), any(JobParameters.class)))
			.thenReturn(execution);
	}

	private void startedBy(JobExecution execution, String host, String boot) {
		when(execution.getJobParameters()).thenReturn(new JobParametersBuilder()
			.addString(MonthlyReportJobLauncher.OWNER_HOST, host, false)
			.addString(MonthlyReportJobLauncher.OWNER_BOOT, boot, false)
			.toJobParameters());
	}

	private JobExecution startReturns(long id) throws Exception {
		JobExecution started = execution(id, BatchStatus.STARTED, LocalDateTime.now());
		when(jobOperator.start(eq(prepareJob), any(JobParameters.class))).thenReturn(started);
		when(jobRepository.getJobExecution(id)).thenReturn(started);
		return started;
	}

	@Test
	@DisplayName("배치가 꺼져 있으면 아무것도 하지 않고 기존 워커에 맡긴다")
	void disabledLeavesRunToPollingWorker() {
		MonthlyReportRun run = MonthlyReportRun.create("2026-11", "v1");

		assertThat(launcher.ensureJobRunning(run.getId())).isFalse();

		verifyNoInteractions(jobOperator, jobRepository, runs);
	}

	@Test
	@DisplayName("생성 중이 아닌 작업은 맡지 않는다")
	void nonPreparingRunIsNotHandled() {
		MonthlyReportRun run = preparingRun();
		run.reviewed();

		assertThat(launcher.ensureJobRunning(run.getId())).isFalse();

		verifyNoInteractions(jobOperator);
	}

	@Test
	@DisplayName("처음이면 작업 번호와 재시도 회차로 Job 을 띄운다")
	void firstTimeStartsJobWithRunIdAndRound() throws Exception {
		MonthlyReportRun run = preparingRun();
		run.block("X");
		run.retry(false); // 회차 1
		startReturns(10L);

		assertThat(launcher.ensureJobRunning(run.getId())).isTrue();

		ArgumentCaptor<JobParameters> parameters = ArgumentCaptor.forClass(JobParameters.class);
		verify(jobOperator).start(eq(prepareJob), parameters.capture());
		assertThat(parameters.getValue().getString(MonthlyReportPrepareJobConfig.RUN_ID))
			.isEqualTo(run.getId().toString());
		assertThat(parameters.getValue().getLong(MonthlyReportPrepareJobConfig.ROUND)).isEqualTo(1L);
	}

	@Test
	@DisplayName("살아 있는 실행이 있으면 또 띄우지 않는다")
	void liveExecutionIsLeftAlone() throws Exception {
		MonthlyReportRun run = preparingRun();
		lastExecutionIs(execution(10L, BatchStatus.STARTED, LocalDateTime.now().minusSeconds(30)));

		assertThat(launcher.ensureJobRunning(run.getId())).isTrue();

		verify(jobOperator, never()).start(any(Job.class), any(JobParameters.class));
		verify(jobOperator, never()).recover(any());
	}

	@Test
	@DisplayName("단계가 최근에 갱신됐으면 실행 자체의 갱신 시각이 오래돼도 살아 있는 것이다")
	void recentStepUpdateMeansAlive() throws Exception {
		MonthlyReportRun run = preparingRun();
		JobExecution execution = execution(10L, BatchStatus.STARTED, LocalDateTime.now().minusMinutes(30));
		StepExecution step = mock(StepExecution.class);
		when(step.getLastUpdated()).thenReturn(LocalDateTime.now().minusSeconds(5));
		when(execution.getStepExecutions()).thenReturn(List.of(step));
		lastExecutionIs(execution);

		launcher.ensureJobRunning(run.getId());

		verify(jobOperator, never()).recover(any());
		verify(jobOperator, never()).start(any(Job.class), any(JobParameters.class));
	}

	@Test
	@DisplayName("갱신 없이 멈춘 실행은 정리한 뒤 이어서 띄운다")
	void staleExecutionIsRecoveredThenRestarted() throws Exception {
		MonthlyReportRun run = preparingRun();
		JobExecution dead = execution(10L, BatchStatus.STARTED, LocalDateTime.now().minusMinutes(10));
		lastExecutionIs(dead);
		startReturns(11L);

		assertThat(launcher.ensureJobRunning(run.getId())).isTrue();

		InOrder order = inOrder(jobOperator);
		order.verify(jobOperator).recover(dead);
		order.verify(jobOperator).start(eq(prepareJob), any(JobParameters.class));
	}

	@Test
	@DisplayName("실패 · 중단된 실행은 같은 파라미터로 다시 띄워 이어서 돌린다")
	void failedOrStoppedExecutionIsStartedAgain() throws Exception {
		MonthlyReportRun run = preparingRun();
		lastExecutionIs(execution(10L, BatchStatus.STOPPED, LocalDateTime.now().minusSeconds(3)));
		startReturns(11L);

		launcher.ensureJobRunning(run.getId());

		verify(jobOperator).start(eq(prepareJob), any(JobParameters.class));
		verify(jobOperator, never()).recover(any());
	}

	@Test
	@DisplayName("끝난 회차는 다시 띄우지 않는다")
	void completedRoundIsNotStartedAgain() throws Exception {
		MonthlyReportRun run = preparingRun();
		lastExecutionIs(execution(10L, BatchStatus.COMPLETED, LocalDateTime.now().minusSeconds(3)));

		assertThat(launcher.ensureJobRunning(run.getId())).isTrue();

		verify(jobOperator, never()).start(any(Job.class), any(JobParameters.class));
	}

	@Test
	@DisplayName("그사이 다른 쪽이 먼저 띄웠으면 조용히 넘어간다")
	void raceWithAnotherStarterIsIgnored() throws Exception {
		MonthlyReportRun run = preparingRun();
		when(jobOperator.start(eq(prepareJob), any(JobParameters.class)))
			.thenThrow(new JobExecutionAlreadyRunningException("already running"));

		assertThat(launcher.ensureJobRunning(run.getId())).isTrue();
		assertThat(launcher.hasRunningExecutions()).isFalse();
	}

	@Test
	@DisplayName("이 서버의 예전 기동이 띄운 실행은 방금 갱신됐어도 기다리지 않고 정리한다")
	void executionFromMyPreviousLifeIsRecoveredImmediately() throws Exception {
		MonthlyReportRun run = preparingRun();
		JobExecution mine = execution(10L, BatchStatus.STARTED, LocalDateTime.now().minusSeconds(2));
		startedBy(mine, "app-blue", "boot-1"); // 같은 컨테이너, 이전 기동 → 돌리던 프로세스는 없다
		lastExecutionIs(mine);
		startReturns(11L);

		launcher.ensureJobRunning(run.getId());

		InOrder order = inOrder(jobOperator);
		order.verify(jobOperator).recover(mine);
		order.verify(jobOperator).start(eq(prepareJob), any(JobParameters.class));
	}

	@Test
	@DisplayName("다른 서버가 띄운 실행은 살아 있을 수 있으므로, 최근에 갱신됐으면 건드리지 않는다")
	void executionFromAnotherServerIsLeftAloneWhileFresh() throws Exception {
		MonthlyReportRun run = preparingRun();
		JobExecution theirs = execution(10L, BatchStatus.STARTED, LocalDateTime.now().minusSeconds(2));
		startedBy(theirs, "app-green", "boot-9");
		lastExecutionIs(theirs);

		launcher.ensureJobRunning(run.getId());

		verify(jobOperator, never()).recover(any());
		verify(jobOperator, never()).start(any(Job.class), any(JobParameters.class));
	}

	@Test
	@DisplayName("띄울 때 이 서버와 이번 기동을 식별에 쓰지 않는 파라미터로 적어 둔다")
	void startRecordsOwnerAsNonIdentifyingParameters() throws Exception {
		MonthlyReportRun run = preparingRun();
		startReturns(10L);

		launcher.ensureJobRunning(run.getId());

		ArgumentCaptor<JobParameters> parameters = ArgumentCaptor.forClass(JobParameters.class);
		verify(jobOperator).start(eq(prepareJob), parameters.capture());
		assertThat(parameters.getValue().getString(MonthlyReportJobLauncher.OWNER_HOST)).isEqualTo("app-blue");
		assertThat(parameters.getValue().getString(MonthlyReportJobLauncher.OWNER_BOOT)).isEqualTo("boot-2");
		assertThat(parameters.getValue().getIdentifyingParameters()).extracting(parameter -> parameter.name())
			.containsExactlyInAnyOrder(MonthlyReportPrepareJobConfig.RUN_ID, MonthlyReportPrepareJobConfig.ROUND);
	}

	@Test
	@DisplayName("발행 중인 작업은 발행 Job 을 띄운다 — 발행 배치가 꺼져 있으면 기존 워커에 맡긴다")
	void publishingRunStartsPublishJobOnlyWhenEnabled() throws Exception {
		MonthlyReportRun run = preparingRun();
		run.reviewed();
		run.approve(null);
		assertThat(launcher.ensureJobRunning(run.getId())).isFalse();

		properties.setPublishEnabled(true);
		JobExecution started = execution(20L, BatchStatus.STARTED, LocalDateTime.now());
		when(jobOperator.start(eq(publishJob), any(JobParameters.class))).thenReturn(started);

		assertThat(launcher.ensureJobRunning(run.getId())).isTrue();

		verify(jobOperator).start(eq(publishJob), any(JobParameters.class));
		verify(jobOperator, never()).start(eq(prepareJob), any(JobParameters.class));
	}

	@Test
	@DisplayName("종료할 때는 이 서버가 띄운, 아직 도는 실행에만 멈춤 신호를 보낸다")
	void shutdownStopsOnlyExecutionsStartedHere() throws Exception {
		MonthlyReportRun run = preparingRun();
		JobExecution mine = startReturns(11L);
		launcher.ensureJobRunning(run.getId());
		MonthlyReportBatchShutdown shutdown = new MonthlyReportBatchShutdown(launcher);
		shutdown.start();
		// 멈춤 신호를 받으면 묶음을 마치고 끝난다
		when(jobOperator.stop(mine)).thenAnswer(call -> {
			when(mine.isRunning()).thenReturn(false);
			return true;
		});

		shutdown.stop();

		verify(jobOperator).stop(mine);
		assertThat(shutdown.isRunning()).isFalse();
		assertThat(launcher.hasRunningExecutions()).isFalse();
		assertThat(launcher.stopRunningExecutions()).isZero();
	}
}

package sweetgirl.croissant.monthlyreport.batch;

import java.time.LocalDateTime;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.InvalidJobParametersException;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.launch.JobExecutionNotRunningException;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.launch.JobRestartException;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.batch.prepare.MonthlyReportPrepareJobConfig;
import sweetgirl.croissant.monthlyreport.batch.publish.MonthlyReportPublishJobConfig;
import sweetgirl.croissant.monthlyreport.config.MonthlyReportBatchProperties;

/**
 * 작업 상태에 맞는 Job 이 "하나 돌고 있게" 유지한다. 스케줄러가 몇 초마다 부르므로 감독자 노릇을 한다 —
 * 처음이면 띄우고, 실패 · 중단됐으면 이어서 띄우고, 죽은 채 "실행 중"으로 남았으면 정리한 뒤 띄운다.
 *
 * <p>호출은 스케줄러의 ShedLock 안에서만 한다. 서버가 둘 떠 있어도 감독은 한쪽만 한다.
 */
@Slf4j
@Component
public class MonthlyReportJobLauncher {
	/** 식별에 쓰지 않는 파라미터 — 실행을 띄운 서버와 그 기동. 같은 작업 · 회차의 재실행을 막지 않는다 */
	static final String OWNER_HOST = "ownerHost";
	static final String OWNER_BOOT = "ownerBoot";

	private final JobOperator jobOperator;
	private final JobRepository jobRepository;
	private final Job prepareJob;
	private final Job publishJob;
	private final MonthlyReportRunRepository runs;
	private final MonthlyReportBatchProperties properties;
	private final MonthlyReportBatchInstance instance;
	/** 이 서버가 띄운 실행. 종료할 때 남의 서버 것까지 멈추지 않으려고 기억한다 */
	private final Set<Long> startedHere = ConcurrentHashMap.newKeySet();

	public MonthlyReportJobLauncher(JobOperator jobOperator, JobRepository jobRepository,
			@Qualifier(MonthlyReportPrepareJobConfig.JOB_NAME) Job prepareJob,
			@Qualifier(MonthlyReportPublishJobConfig.JOB_NAME) Job publishJob, MonthlyReportRunRepository runs,
			MonthlyReportBatchProperties properties, MonthlyReportBatchInstance instance) {
		this.jobOperator = jobOperator;
		this.jobRepository = jobRepository;
		this.prepareJob = prepareJob;
		this.publishJob = publishJob;
		this.runs = runs;
		this.properties = properties;
		this.instance = instance;
	}

	/**
	 * 작업 상태에 맞는 Job(생성 중 → 초안 생성, 발행 중 → 발행)이 돌고 있게 한다.
	 *
	 * @return 이 작업을 배치가 맡았으면 true(기존 폴링 워커는 건드리지 않는다). 그 단계의 배치가 꺼져 있거나 맡을 상태가 아니면 false
	 */
	public boolean ensureJobRunning(UUID runId) {
		if (!properties.isPrepareEnabled() && !properties.isPublishEnabled()) {
			return false;
		}
		MonthlyReportRun run = runs.findById(runId).orElse(null);
		if (run == null) {
			return false;
		}
		if (run.getState() == MonthlyReportRun.State.PREPARING && properties.isPrepareEnabled()) {
			ensureRunning(prepareJob, MonthlyReportPrepareJobConfig.JOB_NAME, run);
			return true;
		}
		if (run.getState() == MonthlyReportRun.State.PUBLISHING && properties.isPublishEnabled()) {
			ensureRunning(publishJob, MonthlyReportPublishJobConfig.JOB_NAME, run);
			return true;
		}
		return false;
	}

	private void ensureRunning(Job job, String jobName, MonthlyReportRun run) {
		UUID runId = run.getId();
		JobParameters parameters = new JobParametersBuilder()
			.addString(MonthlyReportPrepareJobConfig.RUN_ID, runId.toString())
			.addLong(MonthlyReportPrepareJobConfig.ROUND, (long)run.getRetryCount())
			.addString(OWNER_HOST, instance.host(), false)
			.addString(OWNER_BOOT, instance.boot(), false)
			.toJobParameters();
		JobExecution last = jobRepository.getLastJobExecution(jobName, parameters);
		if (last != null && last.getStatus() == BatchStatus.COMPLETED) {
			// 이 회차는 끝났다. 작업 상태가 곧 바뀌거나, 원천이 없어 멈춘 경우다.
			return;
		}
		if (last != null && last.isRunning()) {
			if (!isDead(last)) {
				return;
			}
			log.warn("월간 보고서 Job 실행이 죽은 채 남아 있어 정리 후 이어서 돌립니다 job={} runId={} executionId={}", jobName, runId,
				last.getId());
			jobOperator.recover(last);
		}
		start(job, parameters, runId);
	}

	/** 이 서버가 띄워 아직 도는 실행에 멈춤 신호를 보낸다. 실행은 지금 묶음을 마치고 멈춘다(STOPPED → 다음에 이어서 돈다). */
	public int stopRunningExecutions() {
		int stopped = 0;
		for (Long executionId : Set.copyOf(startedHere)) {
			JobExecution execution = jobRepository.getJobExecution(executionId);
			if (execution == null || !execution.isRunning()) {
				startedHere.remove(executionId);
				continue;
			}
			try {
				jobOperator.stop(execution);
				stopped++;
			} catch (JobExecutionNotRunningException alreadyEnded) {
				startedHere.remove(executionId);
			}
		}
		return stopped;
	}

	/** 이 서버가 띄운 실행 중 아직 끝나지 않은 것이 있는가. */
	public boolean hasRunningExecutions() {
		for (Long executionId : Set.copyOf(startedHere)) {
			JobExecution execution = jobRepository.getJobExecution(executionId);
			if (execution != null && execution.isRunning()) {
				return true;
			}
			startedHere.remove(executionId);
		}
		return false;
	}

	private void start(Job job, JobParameters parameters, UUID runId) {
		try {
			startedHere.add(jobOperator.start(job, parameters).getId());
		} catch (JobExecutionAlreadyRunningException | JobInstanceAlreadyCompleteException alreadyHandled) {
			// 조회와 시작 사이에 다른 쪽이 먼저 띄웠거나 끝냈다. 다음 감독 주기에 다시 본다.
			log.debug("월간 보고서 Job 을 띄우지 않았습니다 runId={} reason={}", runId, alreadyHandled.getMessage());
		} catch (JobRestartException | InvalidJobParametersException cannotStart) {
			log.error("월간 보고서 Job 을 띄우지 못했습니다 runId={}", runId, cannotStart);
		}
	}

	/**
	 * "실행 중"으로 남은 실행을 돌리던 프로세스가 죽었는가.
	 *
	 * <p>내가 지금 돌리고 있는 실행은 살아 있다. 이 컨테이너의 예전 기동이 띄운 실행은 확실히 죽었다 — 기다리지 않는다
	 * (강제 종료 뒤 재개가 3분 늦어지던 것을 없앤다). 다른 서버의 실행은 알 수 없으므로 갱신이 오래 멈췄을 때만 죽었다고 본다.
	 */
	private boolean isDead(JobExecution execution) {
		if (startedHere.contains(execution.getId())) {
			return false;
		}
		JobParameters parameters = execution.getJobParameters();
		if (parameters != null
			&& instance.isMyPreviousLife(parameters.getString(OWNER_HOST), parameters.getString(OWNER_BOOT))) {
			return true;
		}
		LocalDateTime latest = execution.getLastUpdated();
		for (StepExecution step : execution.getStepExecutions()) {
			if (step.getLastUpdated() != null && (latest == null || step.getLastUpdated().isAfter(latest))) {
				latest = step.getLastUpdated();
			}
		}
		return latest != null && latest.isBefore(LocalDateTime.now().minus(properties.getStaleAfter()));
	}
}

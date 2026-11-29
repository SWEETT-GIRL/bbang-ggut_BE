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
	private final JobOperator jobOperator;
	private final JobRepository jobRepository;
	private final Job prepareJob;
	private final MonthlyReportRunRepository runs;
	private final MonthlyReportBatchProperties properties;
	/** 이 서버가 띄운 실행. 종료할 때 남의 서버 것까지 멈추지 않으려고 기억한다 */
	private final Set<Long> startedHere = ConcurrentHashMap.newKeySet();

	public MonthlyReportJobLauncher(JobOperator jobOperator, JobRepository jobRepository,
			@Qualifier(MonthlyReportPrepareJobConfig.JOB_NAME) Job prepareJob, MonthlyReportRunRepository runs,
			MonthlyReportBatchProperties properties) {
		this.jobOperator = jobOperator;
		this.jobRepository = jobRepository;
		this.prepareJob = prepareJob;
		this.runs = runs;
		this.properties = properties;
	}

	/**
	 * 생성 중인 작업이면 초안 생성 Job 이 돌고 있게 한다.
	 *
	 * @return 이 작업을 배치가 맡았으면 true(기존 폴링 워커는 건드리지 않는다). 배치가 꺼져 있거나 생성 중이 아니면 false
	 */
	public boolean ensurePrepareJobRunning(UUID runId) {
		if (!properties.isPrepareEnabled()) {
			return false;
		}
		MonthlyReportRun run = runs.findById(runId).orElse(null);
		if (run == null || run.getState() != MonthlyReportRun.State.PREPARING) {
			return false;
		}
		JobParameters parameters = new JobParametersBuilder()
			.addString(MonthlyReportPrepareJobConfig.RUN_ID, runId.toString())
			.addLong(MonthlyReportPrepareJobConfig.ROUND, (long)run.getRetryCount())
			.toJobParameters();
		JobExecution last = jobRepository.getLastJobExecution(MonthlyReportPrepareJobConfig.JOB_NAME, parameters);
		if (last != null && last.getStatus() == BatchStatus.COMPLETED) {
			// 이 회차는 끝났다. 작업 상태가 곧 바뀌거나, 원천이 없어 멈춘 경우다.
			return true;
		}
		if (last != null && last.isRunning()) {
			if (!isStale(last)) {
				return true;
			}
			log.warn("월간 보고서 초안 생성 실행이 갱신 없이 멈춰 있어 정리 후 이어서 돌립니다 runId={} executionId={}", runId,
				last.getId());
			jobOperator.recover(last);
		}
		start(prepareJob, parameters, runId);
		return true;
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

	/** 실행과 그 단계들 중 가장 최근 갱신이 기준 시간보다 오래됐는가. 단계는 묶음이 커밋될 때마다 갱신된다. */
	private boolean isStale(JobExecution execution) {
		LocalDateTime latest = execution.getLastUpdated();
		for (StepExecution step : execution.getStepExecutions()) {
			if (step.getLastUpdated() != null && (latest == null || step.getLastUpdated().isAfter(latest))) {
				latest = step.getLastUpdated();
			}
		}
		return latest != null && latest.isBefore(LocalDateTime.now().minus(properties.getStaleAfter()));
	}
}

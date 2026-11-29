package sweetgirl.croissant.monthlyreport.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static sweetgirl.croissant.monthlyreport.MonthlyReportFixtures.MONTH;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import sweetgirl.croissant.external.aws.S3Service;
import sweetgirl.croissant.global.exception.CustomException;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraft;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraftId;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportDraftRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAdminPublisher;
import sweetgirl.croissant.monthlyreport.batch.prepare.MonthlyReportPrepareJobConfig;
import sweetgirl.croissant.monthlyreport.batch.publish.MonthlyReportPublishJobConfig;
import sweetgirl.croissant.monthlyreport.code.MonthlyReportErrorCode;
import sweetgirl.croissant.monthlyreport.entity.MonthlyReportMember;
import sweetgirl.croissant.monthlyreport.entity.MonthlyReportMemberId;
import sweetgirl.croissant.monthlyreport.enums.MonthlyReportStatus;
import sweetgirl.croissant.monthlyreport.repository.MonthlyReportRepository;

/**
 * 발행 Job 을 실제 JobRepository 로 끝까지 돌려 흐름을 본다. 묶음 크기를 2로 줄여 묶음 경계가 여러 번 나오게 한다.
 *
 * <p>작업 · 초안 저장소는 메모리 대역이고(월간 보고서 테이블이 H2 에 만들어지지 않는다) 발행기도 대역이다.
 * 발행이 실제로 보고서 · 알림 · 푸시 예약을 함께 남기는지, 묶음이 되돌려진 뒤 다시 돌아도 중복이 없는지는
 * PostgreSQL 통합 테스트가 본다.
 */
@SpringBootTest
@TestPropertySource(properties = "monthly-report.batch.publish-chunk-size=2")
class MonthlyReportPublishJobTest {
	private static final Instant PUSH_AT = Instant.parse("2026-12-01T03:00:00Z");

	@MockitoBean
	S3Service s3Service;
	@MockitoBean
	MonthlyReportRunRepository runs;
	@MockitoBean
	MonthlyReportDraftRepository drafts;
	@MockitoBean
	MonthlyReportRepository reports;
	@MockitoBean
	MonthlyReportAdminPublisher publisher;

	@Autowired
	JobOperator jobOperator;
	@Autowired
	JobRepository jobRepository;
	@Autowired
	@Qualifier(MonthlyReportPublishJobConfig.JOB_NAME)
	Job publishJob;

	private final Map<Long, MonthlyReportDraft> savedDrafts = new ConcurrentSkipListMap<>();
	private MonthlyReportRun run;
	private UUID runId;

	@BeforeEach
	void fixtures() {
		run = MonthlyReportRun.create(MONTH, "v1");
		run.reviewed();
		run.approve(PUSH_AT);
		runId = run.getId();
		savedDrafts.clear();
		for (long memberId = 1; memberId <= 5; memberId++) {
			MonthlyReportDraft draft = MonthlyReportDraft.create(runId, memberId, MONTH);
			draft.prepare("{}", "{}", Instant.now());
			savedDrafts.put(memberId, draft);
		}
		when(runs.findById(runId)).thenAnswer(call -> Optional.of(run));
		when(runs.lockWaiting(runId)).thenAnswer(call -> Optional.of(run));
		when(drafts.save(any(MonthlyReportDraft.class))).thenAnswer(call -> call.getArgument(0));
		when(drafts.findById(any(MonthlyReportDraftId.class))).thenAnswer(call -> Optional
			.ofNullable(savedDrafts.get(call.<MonthlyReportDraftId>getArgument(0).getMemberId())));
		when(drafts.findMemberIdsByRunIdAndState(runId, MonthlyReportDraft.State.PREPARED))
			.thenAnswer(call -> membersIn(MonthlyReportDraft.State.PREPARED));
		when(drafts.countByRunIdAndState(runId, MonthlyReportDraft.State.PUBLISH_FAILED))
			.thenAnswer(call -> (long)membersIn(MonthlyReportDraft.State.PUBLISH_FAILED).size());
		when(publisher.publish(any(MonthlyReportDraft.class), any())).thenReturn(true);
	}

	@Test
	@DisplayName("준비된 초안을 모두 발행하고 작업을 완료로 넘긴다 — 푸시 시각은 승인 때 정한 값 그대로")
	void publishesEveryPreparedDraftAndCompletesRun() throws Exception {
		JobExecution execution = run(0);

		assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(membersIn(MonthlyReportDraft.State.PUBLISHED)).containsExactly(1L, 2L, 3L, 4L, 5L);
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.COMPLETE);
		verify(publisher, times(5)).publish(any(MonthlyReportDraft.class), eq(PUSH_AT));
		StepExecution step = step(execution, "monthlyReportPublishStep");
		assertThat(step.getReadCount()).isEqualTo(5);
		assertThat(step.getCommitCount()).isGreaterThanOrEqualTo(3);
	}

	@Test
	@DisplayName("한 회원의 발행 실패는 그 초안에만 남고, 끝나면 작업을 멈춘다(재시도를 기다린다)")
	void publicationFailureIsRecordedAndBlocksRun() throws Exception {
		doThrow(new CustomException(MonthlyReportErrorCode.INVALID_SNAPSHOT))
			.when(publisher).publish(argThat(draft -> draft != null && draft.getId().getMemberId() == 3L), any());

		JobExecution execution = run(0);

		assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(membersIn(MonthlyReportDraft.State.PUBLISHED)).containsExactly(1L, 2L, 4L, 5L);
		assertThat(savedDrafts.get(3L).getState()).isEqualTo(MonthlyReportDraft.State.PUBLISH_FAILED);
		assertThat(savedDrafts.get(3L).getErrorCode()).isEqualTo(MonthlyReportErrorCode.INVALID_SNAPSHOT.getCode());
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.BLOCKED);
		assertThat(run.getErrorCode()).isEqualTo("PUBLICATION_FAILED");
	}

	@Test
	@DisplayName("이미 발행된 회원은 다시 만들지 않고 발행됨으로 확인만 하고, 더는 대상이 아닌 회원은 건너뜀으로 남긴다")
	void alreadyPublishedIsConfirmedAndIneligibleIsSkipped() throws Exception {
		// 발행기가 false 를 돌려주는 두 경우: 이미 발행돼 있었다(2번) / 더 이상 대상이 아니다(4번)
		doAnswer(call -> false).when(publisher)
			.publish(argThat(draft -> draft != null && List.of(2L, 4L).contains(draft.getId().getMemberId())), any());
		MonthlyReportMember published = org.mockito.Mockito.mock(MonthlyReportMember.class);
		when(published.getStatus()).thenReturn(MonthlyReportStatus.PUBLISHED);
		when(reports.findById(new MonthlyReportMemberId(2L, MONTH))).thenReturn(Optional.of(published));
		when(reports.findById(new MonthlyReportMemberId(4L, MONTH))).thenReturn(Optional.empty());

		run(0);

		assertThat(savedDrafts.get(2L).getState()).isEqualTo(MonthlyReportDraft.State.PUBLISHED);
		assertThat(savedDrafts.get(4L).getState()).isEqualTo(MonthlyReportDraft.State.SKIPPED);
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.COMPLETE);
	}

	@Test
	@DisplayName("도중에 죽으면 다시 돌 때 아직 발행하지 못한 초안만 읽는다")
	void failedExecutionRestartsWithRemainingDraftsOnly() throws Exception {
		AtomicBoolean broken = new AtomicBoolean(true);
		when(drafts.save(argThat(draft -> draft != null && draft.getId().getMemberId() == 4L))).thenAnswer(call -> {
			if (broken.get()) {
				throw new IllegalStateException("DB 연결이 끊겼다");
			}
			return call.getArgument(0);
		});

		JobExecution first = run(0);

		assertThat(first.getStatus()).isEqualTo(BatchStatus.FAILED);
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.PUBLISHING);

		broken.set(false);
		JobExecution second = run(0);

		assertThat(second.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(second.getJobInstanceId()).isEqualTo(first.getJobInstanceId());
		assertThat(membersIn(MonthlyReportDraft.State.PUBLISHED)).containsExactly(1L, 2L, 3L, 4L, 5L);
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.COMPLETE);
		verify(publisher, times(1)).publish(argThat(draft -> draft != null && draft.getId().getMemberId() == 1L),
			any());
	}

	@Test
	@DisplayName("어드민 재시도 뒤에는 새 회차로, 발행에 실패했던 초안만 다시 발행한다")
	void retryRoundPublishesOnlyFailedDrafts() throws Exception {
		doThrow(new CustomException(MonthlyReportErrorCode.INVALID_SNAPSHOT)).doReturn(true)
			.when(publisher).publish(argThat(draft -> draft != null && draft.getId().getMemberId() == 3L), any());
		run(0);
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.BLOCKED);

		// 어드민의 "재시도"가 하는 일: 발행 실패 초안을 준비됨으로 되돌리고 작업을 다시 발행 중으로
		savedDrafts.get(3L).retry();
		run.retry(true);

		JobExecution execution = run(1);

		assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(step(execution, "monthlyReportPublishStep").getReadCount()).isEqualTo(1);
		assertThat(membersIn(MonthlyReportDraft.State.PUBLISHED)).containsExactly(1L, 2L, 3L, 4L, 5L);
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.COMPLETE);
	}

	@Test
	@DisplayName("발행 중이 아닌 작업은 아무것도 발행하지 않고 상태도 바꾸지 않는다")
	void runThatIsNotPublishingIsLeftUntouched() throws Exception {
		run = MonthlyReportRun.create(MONTH, "v1");
		run.reviewed(); // 검토 상태 — 승인 전
		runId = run.getId();
		when(runs.findById(runId)).thenAnswer(call -> Optional.of(run));
		when(runs.lockWaiting(runId)).thenAnswer(call -> Optional.of(run));

		JobExecution execution = run(0);

		assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.REVIEW);
		verify(publisher, never()).publish(any(), any());
	}

	private JobExecution run(long round) throws Exception {
		JobExecution started = jobOperator.start(publishJob, new JobParametersBuilder()
			.addString(MonthlyReportPrepareJobConfig.RUN_ID, runId.toString())
			.addLong(MonthlyReportPrepareJobConfig.ROUND, round)
			.toJobParameters());
		long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
		JobExecution current = started;
		while (current.isRunning() && System.nanoTime() < deadline) {
			Thread.sleep(50);
			current = jobRepository.getJobExecution(started.getId());
		}
		return current;
	}

	private StepExecution step(JobExecution execution, String name) {
		return execution.getStepExecutions().stream().filter(step -> step.getStepName().equals(name)).findFirst()
			.orElseThrow();
	}

	private List<Long> membersIn(MonthlyReportDraft.State state) {
		return savedDrafts.values().stream().filter(draft -> draft.getState() == state)
			.map(draft -> draft.getId().getMemberId()).toList();
	}
}

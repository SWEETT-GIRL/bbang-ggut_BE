package sweetgirl.croissant.monthlyreport.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static sweetgirl.croissant.monthlyreport.MonthlyReportFixtures.MONTH;
import static sweetgirl.croissant.monthlyreport.MonthlyReportFixtures.PAYLOAD;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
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
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.SliceImpl;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import sweetgirl.croissant.external.aws.S3Service;
import sweetgirl.croissant.global.exception.CustomException;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraft;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraftId;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportDraftRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportPreparation;
import sweetgirl.croissant.monthlyreport.batch.prepare.MonthlyReportPrepareJobConfig;
import sweetgirl.croissant.monthlyreport.code.MonthlyReportErrorCode;
import sweetgirl.croissant.monthlyreport.repository.MonthlyReportSourceHistoryRepository;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportGenerationService.Prepared;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportIngestRecoveryService;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportPayloadCodec;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportTargetReader;

/**
 * 초안 생성 Job 을 실제 JobRepository 로 끝까지 돌려 흐름을 본다 — 단계 순서, 분기, 재시작 지점, 재시도 회차.
 * 묶음 크기를 2로 줄여 묶음 경계가 여러 번 나오게 한다.
 *
 * <p>월간 보고서 테이블은 PostgreSQL 전용 타입(jsonb)이라 H2 에 만들어지지 않는다. 그래서 작업 · 초안 저장소는
 * 메모리에 담는 대역으로 바꿨다. 이 테스트가 보지 못하는 것 — 묶음 트랜잭션이 실제로 함께 커밋 · 롤백되는지 — 는
 * PostgreSQL 통합 테스트가 따로 본다.
 */
@SpringBootTest
@TestPropertySource(properties = "monthly-report.batch.prepare-chunk-size=2")
class MonthlyReportPrepareJobTest {

	@MockitoBean
	S3Service s3Service;
	@MockitoBean
	MonthlyReportPreparation preparation;
	@MockitoBean
	MonthlyReportTargetReader targets;
	@MockitoBean
	MonthlyReportSourceHistoryRepository history;
	@MockitoBean
	MonthlyReportIngestRecoveryService recovery;

	@Autowired
	JobOperator jobOperator;
	@Autowired
	JobRepository jobRepository;
	@Autowired
	@Qualifier(MonthlyReportPrepareJobConfig.JOB_NAME)
	Job prepareJob;
	@MockitoBean
	MonthlyReportRunRepository runs;
	@MockitoBean
	MonthlyReportDraftRepository drafts;
	@Autowired
	MonthlyReportPayloadCodec codec;

	private final ObjectMapper mapper = new ObjectMapper();
	private final Map<Long, MonthlyReportDraft> savedDrafts = new ConcurrentSkipListMap<>();
	private MonthlyReportRun run;
	private UUID runId;

	@BeforeEach
	void fixtures() {
		run = MonthlyReportRun.create(MONTH, "v1");
		runId = run.getId();
		savedDrafts.clear();
		when(runs.findById(runId)).thenAnswer(call -> Optional.of(run));
		when(runs.lockWaiting(runId)).thenAnswer(call -> Optional.of(run));
		when(runs.advancePreparingCursor(eq(runId), anyLong())).thenAnswer(call -> {
			if (run.getState() != MonthlyReportRun.State.PREPARING) {
				return 0;
			}
			run.advance(Math.max(run.getAfterMemberId(), call.<Long>getArgument(1)));
			return 1;
		});
		when(drafts.save(any(MonthlyReportDraft.class))).thenAnswer(call -> {
			MonthlyReportDraft draft = call.getArgument(0);
			savedDrafts.put(draft.getId().getMemberId(), draft);
			return draft;
		});
		when(drafts.findById(any(MonthlyReportDraftId.class))).thenAnswer(call -> Optional
			.ofNullable(savedDrafts.get(call.<MonthlyReportDraftId>getArgument(0).getMemberId())));
		when(drafts.findMemberIdsByRunIdAndState(runId, MonthlyReportDraft.State.PENDING))
			.thenAnswer(call -> membersIn(MonthlyReportDraft.State.PENDING));
		when(history.findCoveredFrom()).thenReturn(LocalDateTime.of(2025, 12, 1, 0, 0));
		when(targets.isEligible(anyLong(), eq(MONTH))).thenReturn(true);
		// 대상은 회원 1~5. 커서 다음부터 요청한 만큼 돌려준다.
		when(targets.nextPage(eq(MONTH), anyLong(), anyInt())).thenAnswer(call -> {
			long after = call.getArgument(1);
			List<Long> rest = List.of(1L, 2L, 3L, 4L, 5L).stream().filter(id -> id > after).toList();
			return new SliceImpl<>(rest, PageRequest.of(0, call.getArgument(2)), false);
		});
		when(preparation.prepare(anyLong(), anyString(), anyString()))
			.thenAnswer(call -> prepared(call.getArgument(0)));
	}

	@Test
	@DisplayName("대상을 끝까지 훑어 초안을 만들고 검토 상태로 넘긴다")
	void preparesEveryTargetAndMovesRunToReview() throws Exception {
		JobExecution execution = run(0);

		assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(count(MonthlyReportDraft.State.PREPARED)).isEqualTo(5);
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.REVIEW);
		assertThat(run.isScanComplete()).isTrue();
		assertThat(run.getAfterMemberId()).isEqualTo(5);
		StepExecution draftStep = step(execution, "monthlyReportDraftPrepareStep");
		assertThat(draftStep.getReadCount()).isEqualTo(5);
		assertThat(draftStep.getWriteCount()).isEqualTo(5);
		// 묶음 2 → [1,2] [3,4] [5]: 묶음마다 커밋한다
		assertThat(draftStep.getCommitCount()).isGreaterThanOrEqualTo(3);
	}

	@Test
	@DisplayName("한 회원의 계산 실패는 실패 초안으로 남고 나머지는 계속 만든다")
	void memberFailureIsRecordedAsFailedDraftWithoutStoppingOthers() throws Exception {
		// 이미 응답이 걸린 대역이라 when(...) 으로 다시 걸면 그 응답이 먼저 실행된다 — doThrow 로 건다
		doThrow(new CustomException(MonthlyReportErrorCode.ASSET_MISSING))
			.when(preparation).prepare(eq(3L), anyString(), anyString());

		JobExecution execution = run(0);

		assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(count(MonthlyReportDraft.State.PREPARED)).isEqualTo(4);
		MonthlyReportDraft failed = savedDrafts.get(3L);
		assertThat(failed.getState()).isEqualTo(MonthlyReportDraft.State.FAILED);
		assertThat(failed.getErrorCode()).isEqualTo(MonthlyReportErrorCode.ASSET_MISSING.getCode());
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.REVIEW);
	}

	@Test
	@DisplayName("원천 이력이 없으면 회원을 읽지 않고 작업을 멈춘다 — 실패가 아니라 '여기서 끝'이다")
	void missingSourcesBlockRunBeforeReadingMembers() throws Exception {
		when(history.findCoveredFrom()).thenReturn(null);

		JobExecution execution = run(0);

		assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.BLOCKED);
		assertThat(run.getErrorCode()).isEqualTo(MonthlyReportErrorCode.SOURCE_HISTORY_UNAVAILABLE.getCode());
		assertThat(savedDrafts).isEmpty();
		assertThat(execution.getStepExecutions()).extracting(StepExecution::getStepName)
			.containsExactly("monthlyReportPrepareSourceCheckStep");
	}

	@Test
	@DisplayName("도중에 죽으면 커밋된 묶음 다음부터 이어서 돌고, 이미 만든 회원은 다시 만들지 않는다")
	void failedExecutionRestartsAfterLastCommittedChunk() throws Exception {
		AtomicBoolean broken = new AtomicBoolean(true);
		when(targets.isEligible(eq(4L), eq(MONTH))).thenAnswer(call -> {
			if (broken.get()) {
				throw new IllegalStateException("DB 연결이 끊겼다");
			}
			return true;
		});

		JobExecution first = run(0);

		assertThat(first.getStatus()).isEqualTo(BatchStatus.FAILED);
		assertThat(savedDrafts).containsOnlyKeys(1L, 2L); // [1,2] 만 저장됐고 [3,4] 는 쓰기까지 가지 못했다
		assertThat(run.getAfterMemberId()).isEqualTo(2);
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.PREPARING);

		broken.set(false);
		JobExecution second = run(0);

		assertThat(second.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(second.getJobInstanceId()).isEqualTo(first.getJobInstanceId());
		assertThat(count(MonthlyReportDraft.State.PREPARED)).isEqualTo(5);
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.REVIEW);
		verify(preparation, times(1)).prepare(1L, MONTH, "v1");
		verify(preparation, times(1)).prepare(2L, MONTH, "v1");
		verify(preparation, times(2)).prepare(3L, MONTH, "v1"); // 되돌려진 묶음의 회원은 다시 계산한다
	}

	@Test
	@DisplayName("어드민 재시도 뒤에는 새 회차로, 실패했던 초안만 다시 만든다")
	void retryRoundPreparesOnlyFailedDrafts() throws Exception {
		doThrow(new CustomException(MonthlyReportErrorCode.ASSET_MISSING)).doAnswer(call -> prepared(3L))
			.when(preparation).prepare(eq(3L), anyString(), anyString());
		run(0);
		assertThat(count(MonthlyReportDraft.State.FAILED)).isEqualTo(1);

		// 어드민의 "재시도"가 하는 일: 실패 초안을 대기로 되돌리고 작업을 다시 생성 중으로
		savedDrafts.values().stream().filter(draft -> draft.getState() == MonthlyReportDraft.State.FAILED)
			.forEach(MonthlyReportDraft::retry);
		run.retry(false);

		JobExecution execution = run(1);

		assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(count(MonthlyReportDraft.State.PREPARED)).isEqualTo(5);
		assertThat(step(execution, "monthlyReportDraftPrepareStep").getWriteCount()).isEqualTo(1);
		verify(preparation, times(1)).prepare(1L, MONTH, "v1");
		verify(preparation, times(2)).prepare(3L, MONTH, "v1");
		assertThat(run.getState()).isEqualTo(MonthlyReportRun.State.REVIEW);
	}

	private JobExecution run(long round) throws Exception {
		JobParameters parameters = new JobParametersBuilder()
			.addString(MonthlyReportPrepareJobConfig.RUN_ID, runId.toString())
			.addLong(MonthlyReportPrepareJobConfig.ROUND, round)
			.toJobParameters();
		JobExecution started = jobOperator.start(prepareJob, parameters);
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

	private long count(MonthlyReportDraft.State state) {
		return membersIn(state).size();
	}

	private List<Long> membersIn(MonthlyReportDraft.State state) {
		return savedDrafts.values().stream().filter(draft -> draft.getState() == state)
			.map(draft -> draft.getId().getMemberId()).toList();
	}

	private Prepared prepared(Long memberId) throws Exception {
		ObjectNode payload = (ObjectNode)mapper.readTree(PAYLOAD);
		payload.put("memberId", memberId);
		payload.put("coverImageKey", "monthly-reports/assets/v1/covers/cat/12.png");
		return new Prepared(codec.read(payload.toString(), memberId, MONTH),
			mapper.createObjectNode().put("fixed", true), Instant.now().minusSeconds(60));
	}
}

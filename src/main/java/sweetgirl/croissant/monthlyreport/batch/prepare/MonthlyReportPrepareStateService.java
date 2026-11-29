package sweetgirl.croissant.monthlyreport.batch.prepare;

import java.time.LocalDateTime;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import sweetgirl.croissant.global.exception.CustomException;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.code.MonthlyReportErrorCode;
import sweetgirl.croissant.monthlyreport.repository.MonthlyReportSourceHistoryRepository;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportFailureLogger;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportIngestRecoveryService;

/** 초안 생성 Job 의 앞뒤에서 작업 상태를 옮긴다 — 원천 확인(막히면 BLOCKED)과 생성 완료(REVIEW). */
@Service
@RequiredArgsConstructor
public class MonthlyReportPrepareStateService {
	private static final String UNKNOWN_FAILURE = "REPORT_OPERATION_FAILED";

	private final MonthlyReportRunRepository runs;
	private final MonthlyReportSourceHistoryRepository history;
	private final MonthlyReportIngestRecoveryService recovery;

	/**
	 * 회원을 읽기 전에 그 달의 원천(활동 이력 · 가게 조회 적재)이 갖춰졌는지 본다.
	 *
	 * @return 진행해도 되면 true. 원천이 없어 작업을 BLOCKED 로 멈췄거나, 생성 중인 작업이 아니면 false
	 */
	@Transactional
	public boolean ensureSourcesReady(UUID runId) {
		MonthlyReportRun run = lock(runId);
		if (run.getState() != MonthlyReportRun.State.PREPARING) {
			return false;
		}
		if (run.isSourcesReady()) {
			return true;
		}
		try {
			LocalDateTime coverage = history.findCoveredFrom();
			if (coverage == null) {
				throw new CustomException(MonthlyReportErrorCode.SOURCE_HISTORY_UNAVAILABLE);
			}
			recovery.ensureComplete(run.getYearMonth());
			run.sourceReady();
			return true;
		} catch (RuntimeException exception) {
			MonthlyReportFailureLogger.logFailure(runId, null, null, "sources", exception);
			run.block(exception instanceof CustomException custom ? custom.getErrorCode().getCode() : UNKNOWN_FAILURE);
			return false;
		}
	}

	/** 대상 회원을 끝까지 훑었다. 사람이(또는 자동 승인이) 볼 수 있게 검토 상태로 넘긴다. */
	@Transactional
	public void markReviewed(UUID runId) {
		MonthlyReportRun run = lock(runId);
		if (run.getState() == MonthlyReportRun.State.PREPARING) {
			run.reviewed();
		}
	}

	private MonthlyReportRun lock(UUID runId) {
		return runs.lockWaiting(runId)
			.orElseThrow(() -> new IllegalStateException("월간 보고서 작업이 없습니다 runId=" + runId));
	}
}

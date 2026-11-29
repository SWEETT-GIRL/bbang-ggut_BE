package sweetgirl.croissant.monthlyreport.batch.publish;

import java.time.Instant;
import java.util.UUID;

import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ItemWriter;

import sweetgirl.croissant.global.exception.CustomException;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraft;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraftId;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportDraftRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAdminPublisher;
import sweetgirl.croissant.monthlyreport.entity.MonthlyReportMemberId;
import sweetgirl.croissant.monthlyreport.enums.MonthlyReportStatus;
import sweetgirl.croissant.monthlyreport.repository.MonthlyReportRepository;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportFailureLogger;

/**
 * 한 묶음의 초안을 발행하고 그 결과를 초안 상태에 적는다.
 *
 * <p>발행 자체({@link MonthlyReportAdminPublisher#publish})는 회원마다 자기 트랜잭션에서 보고서 · 알림 · 푸시 예약을
 * 함께 커밋한다 — "발행은 됐는데 푸시 예약이 빠진" 상태가 없다. 그래서 이 묶음의 트랜잭션이 맡는 것은 초안 상태뿐이다.
 *
 * <p>묶음이 실패해 다시 돌아도 안전하다. 이미 발행된 회원을 다시 발행하면 새로 만들지 않고(알림 · 푸시 예약도 다시
 * 만들지 않는다) "이미 발행됨"으로 확인만 한다.
 */
public class MonthlyReportPublishWriter implements ItemWriter<Long> {
	private static final String UNKNOWN_FAILURE = "REPORT_OPERATION_FAILED";

	private final UUID runId;
	private final MonthlyReportRunRepository runs;
	private final MonthlyReportDraftRepository drafts;
	private final MonthlyReportRepository reports;
	private final MonthlyReportAdminPublisher publisher;

	private String yearMonth;
	private Instant pushAt;

	public MonthlyReportPublishWriter(UUID runId, MonthlyReportRunRepository runs,
			MonthlyReportDraftRepository drafts, MonthlyReportRepository reports,
			MonthlyReportAdminPublisher publisher) {
		this.runId = runId;
		this.runs = runs;
		this.drafts = drafts;
		this.reports = reports;
		this.publisher = publisher;
	}

	@Override
	public void write(Chunk<? extends Long> chunk) {
		loadRunOnce();
		for (Long memberId : chunk) {
			MonthlyReportDraft draft = drafts.findById(new MonthlyReportDraftId(runId, memberId, yearMonth))
				.orElse(null);
			// 읽은 뒤 상태가 바뀐 초안(다른 경로가 이미 처리)은 건드리지 않는다.
			if (draft == null || draft.getState() != MonthlyReportDraft.State.PREPARED) {
				continue;
			}
			draft.begin();
			try {
				boolean created = publisher.publish(draft, pushAt);
				draft.finish(created || isAlreadyPublished(memberId));
			} catch (RuntimeException exception) {
				MonthlyReportFailureLogger.logFailure(runId, memberId, null, "publish", exception);
				draft.fail(exception instanceof CustomException custom ? custom.getErrorCode().getCode()
					: UNKNOWN_FAILURE, true);
			}
			drafts.save(draft);
		}
	}

	private boolean isAlreadyPublished(Long memberId) {
		return reports.findById(new MonthlyReportMemberId(memberId, yearMonth))
			.filter(report -> report.getStatus() == MonthlyReportStatus.PUBLISHED).isPresent();
	}

	private void loadRunOnce() {
		if (yearMonth != null) {
			return;
		}
		MonthlyReportRun run = runs.findById(runId)
			.orElseThrow(() -> new IllegalStateException("월간 보고서 작업이 없습니다 runId=" + runId));
		yearMonth = run.getYearMonth();
		pushAt = run.getPushAt();
	}
}

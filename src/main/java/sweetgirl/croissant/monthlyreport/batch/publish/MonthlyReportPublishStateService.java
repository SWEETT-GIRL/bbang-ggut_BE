package sweetgirl.croissant.monthlyreport.batch.publish;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraft;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportDraftRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;

/** 발행 Job 의 끝에서 작업 상태를 옮긴다 — 전부 발행했으면 완료, 발행에 실패한 초안이 남았으면 멈춤. */
@Service
@RequiredArgsConstructor
public class MonthlyReportPublishStateService {
	static final String PUBLICATION_FAILED = "PUBLICATION_FAILED";

	private final MonthlyReportRunRepository runs;
	private final MonthlyReportDraftRepository drafts;

	@Transactional
	public void finishPublication(UUID runId) {
		MonthlyReportRun run = runs.lockWaiting(runId)
			.orElseThrow(() -> new IllegalStateException("월간 보고서 작업이 없습니다 runId=" + runId));
		if (run.getState() != MonthlyReportRun.State.PUBLISHING) {
			return;
		}
		if (drafts.countByRunIdAndState(runId, MonthlyReportDraft.State.PUBLISH_FAILED) > 0) {
			run.block(PUBLICATION_FAILED);
		} else {
			run.complete();
		}
	}
}

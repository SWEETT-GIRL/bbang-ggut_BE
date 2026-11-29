package sweetgirl.croissant.monthlyreport.batch.prepare;

import java.util.UUID;

import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ItemWriter;

import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraft;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraftId;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportDraftRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;

/**
 * 한 묶음의 초안을 저장하고 작업의 회원 커서를 그만큼 전진시킨다. 둘은 같은 트랜잭션이다 —
 * 저장만 되고 커서가 안 밀리거나(다시 만들어 중복), 커서만 밀리고 저장이 안 되는(누락) 일이 없다.
 */
public class MonthlyReportPrepareWriter implements ItemWriter<PrepareOutcome> {
	private final UUID runId;
	private final MonthlyReportRunRepository runs;
	private final MonthlyReportDraftRepository drafts;

	private String yearMonth;

	public MonthlyReportPrepareWriter(UUID runId, MonthlyReportRunRepository runs,
			MonthlyReportDraftRepository drafts) {
		this.runId = runId;
		this.runs = runs;
		this.drafts = drafts;
	}

	@Override
	public void write(Chunk<? extends PrepareOutcome> chunk) {
		loadRunOnce();
		long lastNewMemberId = 0;
		for (PrepareOutcome outcome : chunk) {
			MonthlyReportDraft draft = draftOf(outcome);
			switch (outcome.result()) {
				case PREPARED -> {
					draft.begin();
					draft.prepare(outcome.payload(), outcome.rawMetrics(), outcome.generatedAt());
				}
				case FAILED -> {
					draft.begin();
					draft.fail(outcome.errorCode(), false);
				}
				case SKIPPED -> draft.finish(false);
			}
			drafts.save(draft);
			if (!outcome.retry()) {
				lastNewMemberId = Math.max(lastNewMemberId, outcome.memberId());
			}
		}
		if (lastNewMemberId > 0 && runs.advancePreparingCursor(runId, lastNewMemberId) == 0) {
			// 도는 사이에 작업 상태가 바뀌었다. 이 묶음을 되돌리고 멈춘다 — 다음 판단은 상태를 다시 읽은 쪽이 한다.
			throw new IllegalStateException("월간 보고서 작업이 더 이상 생성 중이 아닙니다 runId=" + runId);
		}
	}

	private MonthlyReportDraft draftOf(PrepareOutcome outcome) {
		if (!outcome.retry()) {
			return MonthlyReportDraft.create(runId, outcome.memberId(), yearMonth);
		}
		return drafts.findById(new MonthlyReportDraftId(runId, outcome.memberId(), yearMonth))
			.orElseGet(() -> MonthlyReportDraft.create(runId, outcome.memberId(), yearMonth));
	}

	private void loadRunOnce() {
		if (yearMonth == null) {
			yearMonth = runs.findById(runId)
				.orElseThrow(() -> new IllegalStateException("월간 보고서 작업이 없습니다 runId=" + runId))
				.getYearMonth();
		}
	}
}

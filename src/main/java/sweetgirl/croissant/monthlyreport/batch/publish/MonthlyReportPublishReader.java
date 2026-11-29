package sweetgirl.croissant.monthlyreport.batch.publish;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;

import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemStreamException;
import org.springframework.batch.infrastructure.item.ItemStreamReader;

import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraft;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportDraftRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;

/**
 * 발행할 초안의 회원 번호를 차례로 읽는다 — 준비된(PREPARED) 초안 전부.
 *
 * <p>읽은 위치를 따로 기억하지 않는다. 발행하면 초안 상태가 PREPARED 를 벗어나므로, 중단 뒤 다시 열면
 * 아직 발행하지 못한 것만 다시 읽힌다. 회원 번호만 읽어 두므로 수만 명이어도 메모리에 부담이 없다.
 */
public class MonthlyReportPublishReader implements ItemStreamReader<Long> {
	private final UUID runId;
	private final MonthlyReportRunRepository runs;
	private final MonthlyReportDraftRepository drafts;
	private final Deque<Long> remaining = new ArrayDeque<>();

	public MonthlyReportPublishReader(UUID runId, MonthlyReportRunRepository runs,
			MonthlyReportDraftRepository drafts) {
		this.runId = runId;
		this.runs = runs;
		this.drafts = drafts;
	}

	@Override
	public void open(ExecutionContext executionContext) {
		MonthlyReportRun run = runs.findById(runId)
			.orElseThrow(() -> new ItemStreamException("월간 보고서 작업이 없습니다 runId=" + runId));
		remaining.clear();
		// 발행 중이 아닌 작업(이미 끝났거나 멈춘 작업)은 읽을 것이 없다.
		if (run.getState() == MonthlyReportRun.State.PUBLISHING) {
			remaining.addAll(drafts.findMemberIdsByRunIdAndState(runId, MonthlyReportDraft.State.PREPARED));
		}
	}

	@Override
	public Long read() {
		return remaining.poll();
	}
}

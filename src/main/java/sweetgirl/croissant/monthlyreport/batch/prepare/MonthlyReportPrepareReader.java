package sweetgirl.croissant.monthlyreport.batch.prepare;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemStreamException;
import org.springframework.batch.infrastructure.item.ItemStreamReader;
import org.springframework.data.domain.Slice;

import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraft;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportDraftRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportTargetReader;

/**
 * 초안을 만들 회원을 차례로 읽는다. 재시도로 되돌려 둔 초안을 먼저, 그다음 아직 훑지 않은 회원을 번호 순으로.
 *
 * <p>어디까지 읽었는지는 배치의 ExecutionContext 가 아니라 작업 행의 커서({@code after_member_id})에 둔다.
 * 그 커서는 쓰기와 같은 트랜잭션에서 전진하므로, 중단 뒤 다시 열면 커밋된 지점 바로 다음부터 읽게 된다 —
 * 읽은 위치와 실제 저장된 양이 어긋날 수 없다. 어드민 화면도 같은 값을 본다.
 */
public class MonthlyReportPrepareReader implements ItemStreamReader<PrepareTarget> {
	private static final int PAGE_SIZE = 200;

	private final UUID runId;
	private final MonthlyReportRunRepository runs;
	private final MonthlyReportDraftRepository drafts;
	private final MonthlyReportTargetReader targets;

	private final Deque<PrepareTarget> buffer = new ArrayDeque<>();
	private String yearMonth;
	private Long singleMemberId;
	private long cursor;
	private boolean exhausted;

	public MonthlyReportPrepareReader(UUID runId, MonthlyReportRunRepository runs,
			MonthlyReportDraftRepository drafts, MonthlyReportTargetReader targets) {
		this.runId = runId;
		this.runs = runs;
		this.drafts = drafts;
		this.targets = targets;
	}

	@Override
	public void open(ExecutionContext executionContext) {
		MonthlyReportRun run = runs.findById(runId)
			.orElseThrow(() -> new ItemStreamException("월간 보고서 작업이 없습니다 runId=" + runId));
		yearMonth = run.getYearMonth();
		singleMemberId = run.getTargetMemberId();
		cursor = run.getAfterMemberId();
		exhausted = run.isScanComplete();
		buffer.clear();
		List<Long> pending = drafts.findMemberIdsByRunIdAndState(runId, MonthlyReportDraft.State.PENDING);
		pending.forEach(memberId -> buffer.add(new PrepareTarget(memberId, true)));
	}

	@Override
	public PrepareTarget read() {
		if (buffer.isEmpty() && !exhausted) {
			fill();
		}
		return buffer.poll();
	}

	private void fill() {
		if (singleMemberId != null) {
			// 회원 1명 재생성 작업: 아직 안 만들었으면 그 한 명뿐이다.
			if (cursor == 0) {
				buffer.add(new PrepareTarget(singleMemberId, false));
			}
			exhausted = true;
			return;
		}
		Slice<Long> page = targets.nextPage(yearMonth, cursor, PAGE_SIZE);
		for (Long memberId : page) {
			buffer.add(new PrepareTarget(memberId, false));
			cursor = memberId;
		}
		if (!page.hasNext()) {
			exhausted = true;
		}
	}
}

package sweetgirl.croissant.monthlyreport.admin.service;

import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraft;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportDraftRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.config.MonthlyReportAutoApprovalProperties;

/**
 * 전월 "월 전체" 작업을 사람 대신 승인한다. 승인 자체는 수동 경로와 같은 {@code approveReportPublication} 을 부른다 —
 * 승인 조건을 여기서 다시 쓰지 않는다. 이 클래스가 정하는 것은 "언제 부르고, 언제 포기하는가"뿐이다.
 *
 * <p>회원 1명 재생성 작업은 대상이 아니다. 푸시는 회수할 수 없으므로 애매하면 승인하지 않는 쪽으로 판정한다.
 */
@Service
@RequiredArgsConstructor
public class MonthlyReportAutoApprovalCommandService {
	private static final ZoneId KOREA = ZoneId.of("Asia/Seoul");

	private final MonthlyReportAutoApprovalProperties properties;
	private final MonthlyReportRunRepository runs;
	private final MonthlyReportDraftRepository drafts;
	private final MonthlyReportAdminCommandService reports;

	/** 초안 생성이 끝난 작업을 한 번만 "알렸다"고 표시하고 요약을 돌려준다. 보내는 일은 호출한 쪽이 커밋 뒤에 한다. */
	@Transactional
	public Optional<ReviewSummary> markReviewNotified(Instant now) {
		Optional<MonthlyReportRun> locked = lockDueRun(now);
		if (locked.isEmpty()) {
			return Optional.empty();
		}
		MonthlyReportRun run = locked.get();
		if (run.getState() != MonthlyReportRun.State.REVIEW || !run.isScanComplete()
			|| run.getReviewNotifiedAt() != null) {
			return Optional.empty();
		}
		Map<MonthlyReportDraft.State, Long> counts = new EnumMap<>(MonthlyReportDraft.State.class);
		for (MonthlyReportDraft.State state : MonthlyReportDraft.State.values()) {
			counts.put(state, drafts.countByRunIdAndState(run.getId(), state));
		}
		run.markReviewNotified(now);
		return Optional.of(new ReviewSummary(run.getYearMonth(), run.getId(), counts, run.isAutoApprovalHeld(),
			earliestApprovalAt(run, now)));
	}

	/** 승인 시각이 지났고 조건이 맞으면 승인한다. 조건이 어긋나면 보류로 남겨 다시 판정하지 않는다. */
	@Transactional
	public Outcome approveDueReportRun(Instant now) {
		Optional<MonthlyReportRun> locked = lockDueRun(now);
		if (locked.isEmpty()) {
			return Outcome.none();
		}
		MonthlyReportRun run = locked.get();
		if (run.isAutoApprovalHeld()) {
			return Outcome.none();
		}
		if (run.getState() == MonthlyReportRun.State.BLOCKED) {
			run.holdAutoApproval(MonthlyReportRun.HoldReason.BLOCKED, now);
			return Outcome.refused(run, 0);
		}
		if (run.getState() != MonthlyReportRun.State.REVIEW || !run.isScanComplete()
			|| run.getReviewNotifiedAt() == null || now.isBefore(earliestApprovalAt(run, now))) {
			return Outcome.none();
		}
		long failedDrafts = drafts.countByRunIdAndState(run.getId(), MonthlyReportDraft.State.FAILED);
		if (failedDrafts > 0) {
			run.holdAutoApproval(MonthlyReportRun.HoldReason.FAILED_DRAFTS, now);
			return Outcome.refused(run, failedDrafts);
		}
		Instant pushAt = resolvePushAt(now);
		reports.approveReportPublication(run.getYearMonth(), run.getId(), pushAt);
		return Outcome.approved(run, pushAt);
	}

	/**
	 * 푸시 시각. 여유가 있으면 오늘 {@code pushTime}, 승인이 늦었으면 {@code pushLeadMinutes} 뒤,
	 * 그것이 당일 마지막 시각을 넘으면 다음 날 {@code pushTime}.
	 */
	private Instant resolvePushAt(Instant now) {
		ZonedDateTime current = now.atZone(KOREA);
		ZonedDateTime todayPush = current.toLocalDate().atTime(properties.getPushTime()).atZone(KOREA);
		ZonedDateTime earliest = current.plusMinutes(properties.getPushLeadMinutes());
		if (!earliest.isAfter(todayPush)) {
			return todayPush.toInstant();
		}
		ZonedDateTime latest = current.toLocalDate().atTime(properties.getLatestPushTime()).atZone(KOREA);
		if (!earliest.isAfter(latest)) {
			return earliest.truncatedTo(ChronoUnit.MINUTES).toInstant();
		}
		return todayPush.plusDays(1).toInstant();
	}

	/** 판정 기간(그 달 1일 승인 시각부터 windowDays 일) 안에 있을 때만 전월 "월 전체" 작업을 잠가 돌려준다. */
	private Optional<MonthlyReportRun> lockDueRun(Instant now) {
		if (!properties.isEnabled()) {
			return Optional.empty();
		}
		YearMonth currentMonth = YearMonth.from(now.atZone(KOREA));
		Instant windowEnd = approvalAt(currentMonth).plus(Duration.ofDays(properties.getWindowDays()));
		if (!now.isBefore(windowEnd)) {
			return Optional.empty();
		}
		return runs.findByYearMonthAndTargetMemberId(currentMonth.minusMonths(1).toString(), null)
			.flatMap(run -> runs.lock(run.getId()));
	}

	private Instant earliestApprovalAt(MonthlyReportRun run, Instant now) {
		Instant scheduled = approvalAt(YearMonth.from(now.atZone(KOREA)));
		Instant notifiedAt = run.getReviewNotifiedAt() == null ? now : run.getReviewNotifiedAt();
		Instant afterReview = notifiedAt.plus(Duration.ofMinutes(properties.getMinReviewMinutes()));
		return scheduled.isAfter(afterReview) ? scheduled : afterReview;
	}

	private Instant approvalAt(YearMonth month) {
		return month.atDay(1).atTime(properties.getApprovalTime()).atZone(KOREA).toInstant();
	}

	/** 초안 생성 요약. {@code approvalAt} 은 자동 승인이 일어날 수 있는 가장 이른 시각이다. */
	public record ReviewSummary(String yearMonth, UUID runId, Map<MonthlyReportDraft.State, Long> counts,
			boolean held, Instant approvalAt) {
		public ReviewSummary {
			counts = Map.copyOf(counts);
		}

		public long count(MonthlyReportDraft.State state) {
			return counts.getOrDefault(state, 0L);
		}
	}

	public record Outcome(Type type, String yearMonth, UUID runId, Instant pushAt,
			MonthlyReportRun.HoldReason reason, long failedDrafts) {
		public enum Type {
			NONE, APPROVED, REFUSED
		}

		static Outcome none() {
			return new Outcome(Type.NONE, "", new UUID(0, 0), Instant.EPOCH, MonthlyReportRun.HoldReason.ADMIN, 0);
		}

		static Outcome approved(MonthlyReportRun run, Instant pushAt) {
			return new Outcome(Type.APPROVED, run.getYearMonth(), run.getId(), pushAt,
				MonthlyReportRun.HoldReason.ADMIN, 0);
		}

		static Outcome refused(MonthlyReportRun run, long failedDrafts) {
			return new Outcome(Type.REFUSED, run.getYearMonth(), run.getId(), Instant.EPOCH,
				run.getAutoApprovalHoldReason(), failedDrafts);
		}
	}
}

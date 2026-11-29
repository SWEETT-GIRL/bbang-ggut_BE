package sweetgirl.croissant.monthlyreport.admin.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "monthly_report_run")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MonthlyReportRun {
	@Column(name = "updated_at", insertable = false, updatable = false)
	private Instant updatedAt;

	@Id
	private UUID id;
	@Column(name = "year_month", nullable = false, length = 7)
	private String yearMonth;
	@Column(name = "asset_version", nullable = false, length = 60)
	private String assetVersion;
	@Column(name = "target_member_id")
	private Long targetMemberId;
	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 20)
	private State state;
	@Column(name = "after_member_id")
	private long afterMemberId;
	@Column(name = "scan_complete")
	private boolean scanComplete;
	@Column(name = "sources_ready")
	private boolean sourcesReady;
	@Column(name = "push_at")
	private Instant pushAt;
	@Column(name = "created_at")
	private Instant createdAt;
	@Column(name = "error_code", length = 100)
	private String errorCode;
	@Column(name = "auto_approval_held_at")
	private Instant autoApprovalHeldAt;
	@Enumerated(EnumType.STRING)
	@Column(name = "auto_approval_hold_reason", length = 40)
	private HoldReason autoApprovalHoldReason;
	@Column(name = "review_notified_at")
	private Instant reviewNotifiedAt;
	@Column(name = "retry_count", nullable = false)
	private int retryCount;

	public enum State {
		PREPARING, REVIEW, PUBLISHING, COMPLETE, BLOCKED
	}

	/** 자동 승인을 하지 않는 이유. ADMIN 은 사람이 막은 것이고, 나머지는 조건이 어긋나 시스템이 포기한 것이다. */
	public enum HoldReason {
		ADMIN, FAILED_DRAFTS, BLOCKED
	}

	public static MonthlyReportRun create(String month, String version) {
		MonthlyReportRun run = new MonthlyReportRun();
		run.id = UUID.randomUUID();
		run.yearMonth = month;
		run.assetVersion = version;
		run.state = State.PREPARING;
		run.createdAt = Instant.now();
		return run;
	}

	public void sourceReady() {
		sourcesReady = true;
		errorCode = null;
	}

	public void advance(long memberId) {
		afterMemberId = memberId;
	}

	public void reviewed() {
		scanComplete = true;
		state = State.REVIEW;
	}

	public void approve(Instant at) {
		pushAt = at;
		state = State.PUBLISHING;
	}

	public void complete() {
		state = State.COMPLETE;
	}

	public void block(String error) {
		errorCode = error;
		state = State.BLOCKED;
	}

	/** 실패한 것만 다시 돌린다. 회차가 올라 배치가 새 실행으로 본다. */
	public void retry(boolean publishing) {
		errorCode = null;
		state = publishing ? State.PUBLISHING : State.PREPARING;
		retryCount++;
	}

	public boolean isAutoApprovalHeld() {
		return autoApprovalHeldAt != null;
	}

	/** 한 번 보류하면 풀지 않는다 — 그 뒤로는 수동 승인으로만 발행한다. 먼저 남은 이유를 유지한다. */
	public void holdAutoApproval(HoldReason reason, Instant at) {
		if (isAutoApprovalHeld()) {
			return;
		}
		autoApprovalHeldAt = at;
		autoApprovalHoldReason = reason;
	}

	public void markReviewNotified(Instant at) {
		reviewNotifiedAt = at;
	}
}

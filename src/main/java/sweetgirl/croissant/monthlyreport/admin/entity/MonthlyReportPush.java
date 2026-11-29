package sweetgirl.croissant.monthlyreport.admin.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "monthly_report_push")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MonthlyReportPush {
	/** 자동으로 다시 보내는 횟수의 상한. 발송 대상 조회(findDue)와 어드민 상태 쿼리도 같은 값을 쓴다 */
	public static final int MAX_AUTO_ATTEMPTS = 5;

	@Column(name = "created_at", insertable = false, updatable = false)
	private Instant createdAt;

	@Column(name = "updated_at", insertable = false, updatable = false)
	private Instant updatedAt;

	@Id
	@Column(name = "notification_id")
	private Long notificationId;
	@Column(name = "member_id", nullable = false)
	private Long memberId;
	@Column(name = "send_at", nullable = false)
	private Instant sendAt;
	@Column(name = "next_attempt_at", nullable = false)
	private Instant nextAttemptAt;
	private int attempts;
	private boolean done;
	@Column(name = "completed_at")
	private Instant completedAt;
	@Column(name = "total_attempts")
	private int totalAttempts;
	@Column(name = "manual_retries")
	private int manualRetries;

	@Column(name = "error_code", length = 100)
	private String errorCode;
	@Column(name = "lease_token")
	private UUID leaseToken;
	@Column(name = "lease_expires_at")
	private Instant leaseExpiresAt;

	public boolean isClaimAvailable(Instant now) {
		return !done && !nextAttemptAt.isAfter(now)
			&& (leaseExpiresAt == null || !leaseExpiresAt.isAfter(now));
	}

	public UUID claimDelivery(Instant now) {
		begin();
		leaseToken = UUID.randomUUID();
		leaseExpiresAt = now.plusSeconds(600);
		return leaseToken;
	}

	public boolean ownsDelivery(UUID token) {
		return token != null && token.equals(leaseToken);
	}

	private void releaseDelivery() {
		leaseToken = null;
		leaseExpiresAt = null;
	}

	public static MonthlyReportPush schedule(Long notificationId, Long memberId, Instant sendAt) {
		MonthlyReportPush push = new MonthlyReportPush();
		push.notificationId = notificationId;
		push.memberId = memberId;
		push.sendAt = sendAt;
		push.nextAttemptAt = sendAt;
		return push;
	}

	public void begin() {
		attempts++;
		totalAttempts++;
	}

	public void complete() {
		releaseDelivery();
		done = true;
		completedAt = Instant.now();
		errorCode = null;
	}

	public void skip(String reason) {
		releaseDelivery();
		done = true;
		completedAt = Instant.now();
		errorCode = reason;
	}

	public boolean retry() {
		if (done || attempts < MAX_AUTO_ATTEMPTS || (leaseExpiresAt != null && leaseExpiresAt.isAfter(Instant.now()))) {
			return false;
		}
		releaseDelivery();
		attempts = 0;
		manualRetries++;
		done = false;
		errorCode = null;
		nextAttemptAt = Instant.now();
		return true;
	}

	public void fail() {
		releaseDelivery();
		errorCode = "PUSH_FAILED";
		nextAttemptAt = Instant.now().plusSeconds(300L * attempts);
	}

	/**
	 * 다시 보내도 같은 결과인 실패(토큰이 전부 죽었거나 키 · 설정이 맞지 않는다). 자동 재시도를 여기서 끝낸다.
	 *
	 * <p>끝난 것으로 닫지는 않는다 — 원인을 고친 뒤 어드민이 수동으로 다시 보낼 수 있어야 한다. 그래서 시도 횟수를 상한으로
	 * 올려 "자동 재시도를 다 쓴" 상태로 둔다. 실제로 몇 번 보냈는지는 {@code totalAttempts} 에 남아 있다.
	 */
	public void reject() {
		releaseDelivery();
		errorCode = "PUSH_REJECTED";
		attempts = MAX_AUTO_ATTEMPTS;
	}
}

package sweetgirl.croissant.monthlyreport.batch.prepare;

import java.time.Instant;

/**
 * 회원 한 명의 초안 계산 결과. 계산이 실패해도 예외로 던지지 않고 결과로 넘긴다 —
 * 실패 초안의 수가 자동 승인을 막는 근거라, 건너뛰어 버리면 안 되고 상태로 남아야 한다.
 */
public record PrepareOutcome(long memberId, boolean retry, Result result, String payload, String rawMetrics,
		Instant generatedAt, String errorCode) {

	public enum Result {
		PREPARED, FAILED, SKIPPED
	}

	public static PrepareOutcome prepared(PrepareTarget target, String payload, String rawMetrics,
			Instant generatedAt) {
		return new PrepareOutcome(target.memberId(), target.retry(), Result.PREPARED, payload, rawMetrics,
			generatedAt, "");
	}

	public static PrepareOutcome failed(PrepareTarget target, String errorCode) {
		return new PrepareOutcome(target.memberId(), target.retry(), Result.FAILED, "", "", Instant.EPOCH, errorCode);
	}

	/** 더 이상 대상이 아니다(탈퇴 등). 초안은 남기되 발행하지 않는다. */
	public static PrepareOutcome skipped(PrepareTarget target) {
		return new PrepareOutcome(target.memberId(), target.retry(), Result.SKIPPED, "", "", Instant.EPOCH, "");
	}
}

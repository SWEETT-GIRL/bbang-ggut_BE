package sweetgirl.croissant.alarm.enums;

import com.google.firebase.ErrorCode;
import com.google.firebase.messaging.MessagingErrorCode;

/**
 * FCM 발송 실패를 "그래서 무엇을 할 것인가"로 나눈다.
 *
 * <p>모르는 실패는 {@link #TRANSIENT} 로 둔다. 다시 보내도 안 될 것을 몇 번 더 보내는 쪽이, 보낼 수 있었던 것을 버리는 쪽보다 싸다.
 */
public enum FcmFailureType {
	/** 그 토큰이 죽었다(앱 삭제 · 만료). 토큰을 버리고, 같은 토큰으로 다시 보내지 않는다 */
	INVALID_TOKEN,
	/** FCM 쪽 사정이거나 닿지 못했다. 잠시 뒤 다시 보내면 될 수 있다 */
	TRANSIENT,
	/** 우리 쪽 키 · 설정이 맞지 않는다. 고치기 전에는 몇 번을 보내도 같다 */
	PERMANENT;

	public static FcmFailureType of(MessagingErrorCode messagingErrorCode, ErrorCode errorCode) {
		if (messagingErrorCode != null) {
			return switch (messagingErrorCode) {
				case UNREGISTERED, INVALID_ARGUMENT -> INVALID_TOKEN;
				case UNAVAILABLE, INTERNAL, QUOTA_EXCEEDED -> TRANSIENT;
				case SENDER_ID_MISMATCH, THIRD_PARTY_AUTH_ERROR -> PERMANENT;
			};
		}
		// FCM 이 이유를 말하기 전에 막힌 경우. 서버 키가 틀렸거나 권한이 없으면 다시 보내도 같다.
		if (errorCode == ErrorCode.UNAUTHENTICATED || errorCode == ErrorCode.PERMISSION_DENIED) {
			return PERMANENT;
		}
		return TRANSIENT;
	}

	/** 발송 대장에 적는 값. FCM 이 준 이름 앞에 FCM_ 을 붙인다(예: FCM_UNREGISTERED). 둘 다 없으면 FCM_UNKNOWN */
	public static String reasonOf(MessagingErrorCode messagingErrorCode, ErrorCode errorCode) {
		if (messagingErrorCode != null) {
			return "FCM_" + messagingErrorCode.name();
		}
		return "FCM_" + (errorCode == null ? "UNKNOWN" : errorCode.name());
	}

	public boolean isRetryable() {
		return this == TRANSIENT;
	}
}

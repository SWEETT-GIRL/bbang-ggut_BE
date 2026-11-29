package sweetgirl.croissant.external.firebase;

import com.google.firebase.ErrorCode;
import com.google.firebase.messaging.MessagingErrorCode;

import lombok.Getter;

/**
 * FCM 발송 실패. Firebase 가 준 코드를 그대로 들고 나온다 — 무엇을 할지(토큰을 버릴지, 다시 보낼지)는 부르는 쪽이 정한다.
 *
 * <p>코드는 둘이다. FCM 이 이유를 아는 실패는 {@code messagingErrorCode}(UNREGISTERED 등)가 있고,
 * 인증 · 연결처럼 그 앞에서 난 실패는 그것이 없고 {@code errorCode}(UNAUTHENTICATED 등)만 있다. 둘 다 없을 수도 있다.
 */
@Getter
public class FcmSendException extends RuntimeException {

	private final MessagingErrorCode messagingErrorCode;
	private final ErrorCode errorCode;

	public FcmSendException(MessagingErrorCode messagingErrorCode, ErrorCode errorCode, Throwable cause) {
		super("FCM send failed [messagingErrorCode=" + messagingErrorCode + ", errorCode=" + errorCode + "]", cause);
		this.messagingErrorCode = messagingErrorCode;
		this.errorCode = errorCode;
	}
}

package sweetgirl.croissant.alarm.exception;

import lombok.Getter;
import sweetgirl.croissant.alarm.code.AlarmErrorCode;
import sweetgirl.croissant.alarm.enums.FcmFailureType;

/** FCM 이 메시지를 받아주지 않았다. 대장에 적을 코드와, 다시 보낼 만한 실패인지를 들고 나온다. */
@Getter
public class FcmSendFailedException extends AlarmException {

	private final String failReason;
	private final FcmFailureType failureType;

	public FcmSendFailedException(String failReason, FcmFailureType failureType) {
		super(AlarmErrorCode.FCM_SEND_FAILED);
		this.failReason = failReason;
		this.failureType = failureType;
	}

	public boolean isRetryable() {
		return failureType.isRetryable();
	}
}

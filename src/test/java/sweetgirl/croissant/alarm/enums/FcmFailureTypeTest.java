package sweetgirl.croissant.alarm.enums;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import com.google.firebase.ErrorCode;
import com.google.firebase.messaging.MessagingErrorCode;

class FcmFailureTypeTest {

	@ParameterizedTest(name = "{0} → {1}")
	@CsvSource({
		"UNREGISTERED, INVALID_TOKEN",
		"INVALID_ARGUMENT, INVALID_TOKEN",
		"UNAVAILABLE, TRANSIENT",
		"INTERNAL, TRANSIENT",
		"QUOTA_EXCEEDED, TRANSIENT",
		"SENDER_ID_MISMATCH, PERMANENT",
		"THIRD_PARTY_AUTH_ERROR, PERMANENT"
	})
	@DisplayName("FCM 오류 코드마다 정해진 분류로 간다")
	void classifiesMessagingErrorCode(MessagingErrorCode code, FcmFailureType expected) {
		assertThat(FcmFailureType.of(code, null)).isEqualTo(expected);
		assertThat(FcmFailureType.reasonOf(code, null)).isEqualTo("FCM_" + code.name());
	}

	@ParameterizedTest
	@EnumSource(MessagingErrorCode.class)
	@DisplayName("FCM 코드가 있으면 플랫폼 코드는 보지 않는다")
	void messagingErrorCodeWinsOverPlatformCode(MessagingErrorCode code) {
		assertThat(FcmFailureType.of(code, ErrorCode.UNAUTHENTICATED)).isEqualTo(FcmFailureType.of(code, null));
		assertThat(FcmFailureType.reasonOf(code, ErrorCode.UNAUTHENTICATED)).isEqualTo("FCM_" + code.name());
	}

	@ParameterizedTest(name = "{0} → {1}")
	@CsvSource({
		"UNAUTHENTICATED, PERMANENT",
		"PERMISSION_DENIED, PERMANENT",
		"UNAVAILABLE, TRANSIENT",
		"DEADLINE_EXCEEDED, TRANSIENT",
		"NOT_FOUND, TRANSIENT",
		"UNKNOWN, TRANSIENT"
	})
	@DisplayName("FCM 코드가 없으면 플랫폼 코드로 가른다 — 인증 · 권한만 영구, 나머지는 다시 보낸다")
	void classifiesByPlatformCodeWhenNoMessagingCode(ErrorCode code, FcmFailureType expected) {
		assertThat(FcmFailureType.of(null, code)).isEqualTo(expected);
		assertThat(FcmFailureType.reasonOf(null, code)).isEqualTo("FCM_" + code.name());
	}

	@Test
	@DisplayName("코드가 하나도 없으면 FCM_UNKNOWN 이고 다시 보낸다")
	void unknownWhenNoCode() {
		assertThat(FcmFailureType.of(null, null)).isEqualTo(FcmFailureType.TRANSIENT);
		assertThat(FcmFailureType.reasonOf(null, null)).isEqualTo("FCM_UNKNOWN");
	}

	@Test
	@DisplayName("다시 보낼 만한 것은 일시적 실패뿐이다")
	void onlyTransientIsRetryable() {
		assertThat(FcmFailureType.TRANSIENT.isRetryable()).isTrue();
		assertThat(FcmFailureType.INVALID_TOKEN.isRetryable()).isFalse();
		assertThat(FcmFailureType.PERMANENT.isRetryable()).isFalse();
	}
}

package sweetgirl.croissant.alarm.enums;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class NotificationTypeTest {

	@Test
	@DisplayName("월간 빵일지 푸시는 하루 동안 유효하다")
	void monthlyReport_pushTtlIsOneDay() {
		assertThat(NotificationType.MONTHLY_REPORT.pushTtl()).isEqualTo(Duration.ofHours(24));
	}

	@ParameterizedTest
	@EnumSource(value = NotificationType.class, mode = EnumSource.Mode.EXCLUDE, names = "MONTHLY_REPORT")
	@DisplayName("그 밖의 알림은 한 시간만 유효하다 — 묵은 알림이 한꺼번에 쏟아지지 않게")
	void others_pushTtlIsOneHour(NotificationType type) {
		assertThat(type.pushTtl()).isEqualTo(Duration.ofHours(1));
	}
}

package sweetgirl.croissant.external.firebase.fake;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

import com.google.firebase.messaging.MessagingErrorCode;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;

/**
 * 가짜 FCM. 실제 FCM 을 부르지 않고 지연과 오류만 흉내 낸다 — 발송 단계의 부하 · 장애 대응을 실제 기기 없이 보려는 것이다.
 *
 * <p><b>켜면 실제 푸시가 한 건도 나가지 않는다.</b> 운영 배포 설정은 false 로 고정돼 있다.
 */
@Getter
@Setter
@Component
@Validated
@ConfigurationProperties(prefix = "fcm.fake")
public class FakeFcmProperties {
	private boolean enabled = false;
	/** 호출 한 번이 걸리는 시간 */
	@NotNull
	private Duration latency = Duration.ofMillis(150);
	/** 지연에 더하거나 빼는 무작위 폭(±). 0 이면 항상 같은 지연이다 */
	@NotNull
	private Duration jitter = Duration.ZERO;
	/** 무작위로 실패시키는 비율(0~1). 토큰으로 결과를 정한 호출에는 적용하지 않는다 */
	@DecimalMin("0.0")
	@DecimalMax("1.0")
	private double errorRate = 0.0;
	/** 무작위 실패가 돌려주는 FCM 오류 코드 */
	@NotNull
	private MessagingErrorCode errorCode = MessagingErrorCode.UNAVAILABLE;
}

package sweetgirl.croissant.external.firebase.fake;

import java.util.Arrays;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import sweetgirl.croissant.external.firebase.FcmSendException;
import sweetgirl.croissant.external.firebase.FcmSender;

/**
 * 실제 FCM 대신 뜨는 발송기(fcm.fake.enabled=true). 아무것도 내보내지 않는다.
 *
 * <p>결과는 이 순서로 정한다.
 * <ol>
 * <li>토큰이 {@code fake-fail-<코드>-…} 모양이면 그 코드로 실패한다(예: {@code fake-fail-UNREGISTERED-0001}).
 * 어느 회원이 어떤 오류를 맞을지 데이터로 정해 두고 같은 상황을 다시 만들 수 있다</li>
 * <li>아니면 {@code error-rate} 확률로 {@code error-code} 실패</li>
 * <li>아니면 성공</li>
 * </ol>
 * 어느 쪽이든 먼저 {@code latency ± jitter} 만큼 기다린다. 결과는 {@code fcm.fake.send} 카운터(outcome 태그)로 센다.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "fcm.fake", name = "enabled", havingValue = "true")
public class FakeFcmSender implements FcmSender {
	static final String FAIL_TOKEN_PREFIX = "fake-fail-";
	static final String METRIC = "fcm.fake.send";

	private final FakeFcmProperties properties;
	private final MeterRegistry meterRegistry;
	private final DoubleSupplier random;

	@Autowired
	public FakeFcmSender(FakeFcmProperties properties, MeterRegistry meterRegistry) {
		this(properties, meterRegistry, () -> ThreadLocalRandom.current().nextDouble());
		log.warn("가짜 FCM 이 켜져 있습니다 — 실제 푸시는 한 건도 나가지 않습니다 [latency={}, jitter={}, errorRate={}, errorCode={}]",
			properties.getLatency(), properties.getJitter(), properties.getErrorRate(), properties.getErrorCode());
	}

	FakeFcmSender(FakeFcmProperties properties, MeterRegistry meterRegistry, DoubleSupplier random) {
		this.properties = properties;
		this.meterRegistry = meterRegistry;
		this.random = random;
	}

	@Override
	public void send(String token, Message message) {
		pause();
		MessagingErrorCode failure = failureOf(token);
		if (failure != null) {
			meterRegistry.counter(METRIC, "outcome", failure.name()).increment();
			throw new FcmSendException(failure, null, null);
		}
		meterRegistry.counter(METRIC, "outcome", "SENT").increment();
	}

	private MessagingErrorCode failureOf(String token) {
		if (token != null && token.startsWith(FAIL_TOKEN_PREFIX)) {
			String name = token.substring(FAIL_TOKEN_PREFIX.length()).split("-", 2)[0];
			return Arrays.stream(MessagingErrorCode.values())
				.filter(code -> code.name().equals(name))
				.findFirst()
				.orElseThrow(() -> new IllegalArgumentException("가짜 FCM 토큰의 오류 코드를 모릅니다: " + name));
		}
		return random.getAsDouble() < properties.getErrorRate() ? properties.getErrorCode() : null;
	}

	private void pause() {
		long base = properties.getLatency().toMillis();
		long jitter = properties.getJitter().toMillis();
		long millis = jitter == 0 ? base : base + Math.round((random.getAsDouble() * 2 - 1) * jitter);
		if (millis <= 0) {
			return;
		}
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new FcmSendException(null, null, e);
		}
	}
}

package sweetgirl.croissant.external.firebase.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import sweetgirl.croissant.external.firebase.FcmSendException;

class FakeFcmSenderTest {

	private final FakeFcmProperties properties = new FakeFcmProperties();
	private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
	private double nextRandom = 0.5;
	private FakeFcmSender sender;

	@BeforeEach
	void setUp() {
		properties.setLatency(Duration.ZERO);
		sender = new FakeFcmSender(properties, meters, () -> nextRandom);
	}

	@Test
	@DisplayName("오류율이 0 이면 성공하고 성공으로 센다")
	void sendsWhenNoErrorConfigured() {
		assertThatCode(() -> sender.send("any-token", message())).doesNotThrowAnyException();

		assertThat(count("SENT")).isEqualTo(1);
	}

	@Test
	@DisplayName("fake-fail-<코드>- 토큰은 오류율과 무관하게 그 코드로 실패한다")
	void failsWithCodeNamedInToken() {
		assertThatThrownBy(() -> sender.send("fake-fail-SENDER_ID_MISMATCH-0001", message()))
			.isInstanceOfSatisfying(FcmSendException.class,
				e -> assertThat(e.getMessagingErrorCode()).isEqualTo(MessagingErrorCode.SENDER_ID_MISMATCH));
		assertThatThrownBy(() -> sender.send("fake-fail-UNREGISTERED", message()))
			.isInstanceOfSatisfying(FcmSendException.class,
				e -> assertThat(e.getMessagingErrorCode()).isEqualTo(MessagingErrorCode.UNREGISTERED));

		assertThat(count("SENDER_ID_MISMATCH")).isEqualTo(1);
		assertThat(count("UNREGISTERED")).isEqualTo(1);
		assertThat(count("SENT")).isZero();
	}

	@Test
	@DisplayName("토큰에 적힌 코드를 모르면 조용히 성공시키지 않고 알린다")
	void rejectsUnknownCodeInToken() {
		assertThatThrownBy(() -> sender.send("fake-fail-NO_SUCH_CODE-1", message()))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	@DisplayName("오류율만큼 설정한 코드로 실패한다 — 난수가 오류율보다 작을 때만")
	void failsRandomlyAtConfiguredRate() {
		properties.setErrorRate(0.3);
		properties.setErrorCode(MessagingErrorCode.QUOTA_EXCEEDED);

		nextRandom = 0.29;
		assertThatThrownBy(() -> sender.send("token", message()))
			.isInstanceOfSatisfying(FcmSendException.class,
				e -> assertThat(e.getMessagingErrorCode()).isEqualTo(MessagingErrorCode.QUOTA_EXCEEDED));
		nextRandom = 0.3;
		assertThatCode(() -> sender.send("token", message())).doesNotThrowAnyException();

		assertThat(count("QUOTA_EXCEEDED")).isEqualTo(1);
		assertThat(count("SENT")).isEqualTo(1);
	}

	@Test
	@DisplayName("설정한 지연만큼 기다린 뒤 돌아온다")
	void waitsForConfiguredLatency() {
		properties.setLatency(Duration.ofMillis(80));

		long started = System.nanoTime();
		sender.send("token", message());
		long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();

		assertThat(elapsedMillis).isGreaterThanOrEqualTo(75);
	}

	@Test
	@DisplayName("지연 폭은 ± 로 적용한다 — 난수 0 이면 지연에서 폭을 뺀다")
	void appliesJitterAroundLatency() {
		properties.setLatency(Duration.ofMillis(80));
		properties.setJitter(Duration.ofMillis(80));
		nextRandom = 0.0;

		long started = System.nanoTime();
		sender.send("token", message());
		long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();

		assertThat(elapsedMillis).isLessThan(60);
	}

	@Test
	@DisplayName("기다리는 중에 인터럽트되면 인터럽트 표시를 남기고 실패로 나온다")
	void failsWhenInterruptedWhileWaiting() {
		properties.setLatency(Duration.ofSeconds(5));
		Thread.currentThread().interrupt();
		try {
			assertThatThrownBy(() -> sender.send("token", message())).isInstanceOf(FcmSendException.class);
			assertThat(Thread.currentThread().isInterrupted()).isTrue();
		} finally {
			Thread.interrupted();
		}
	}

	private double count(String outcome) {
		var counter = meters.find(FakeFcmSender.METRIC).tag("outcome", outcome).counter();
		return counter == null ? 0 : counter.count();
	}

	private Message message() {
		return Message.builder().setToken("ignored").build();
	}
}

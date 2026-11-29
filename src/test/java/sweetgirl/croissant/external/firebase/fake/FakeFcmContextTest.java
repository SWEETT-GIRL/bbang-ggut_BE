package sweetgirl.croissant.external.firebase.fake;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.google.firebase.messaging.FirebaseMessaging;

import sweetgirl.croissant.alarm.service.FcmService;
import sweetgirl.croissant.external.aws.S3Service;
import sweetgirl.croissant.external.firebase.FcmSender;
import sweetgirl.croissant.external.firebase.FirebaseFcmSender;
import sweetgirl.croissant.external.firebase.config.FirebaseConfig;

/**
 * 스위치 하나로 발송기가 통째로 바뀌는지 본다. 여기가 틀리면 가짜를 켰다고 믿은 채 실제 푸시가 나가거나, 그 반대가 된다.
 */
@SpringBootTest(properties = {"fcm.fake.enabled=true", "fcm.fake.latency=0ms"})
class FakeFcmContextTest {

	@MockitoBean
	S3Service s3Service;

	@Autowired
	ApplicationContext context;
	@Autowired
	FcmService fcmService;

	@Test
	@DisplayName("가짜 모드에서는 가짜 발송기만 뜨고, Firebase 는 초기화하지도 않는다")
	void onlyFakeSenderIsWired() {
		assertThat(context.getBean(FcmSender.class)).isInstanceOf(FakeFcmSender.class);
		assertThat(context.getBeanNamesForType(FirebaseFcmSender.class)).isEmpty();
		assertThat(context.getBeanNamesForType(FirebaseConfig.class)).isEmpty();
		assertThat(context.getBeanNamesForType(FirebaseMessaging.class)).isEmpty();
	}

	@Test
	@DisplayName("가짜 모드의 발송은 실제 서비스 경로를 그대로 지나 성공으로 돌아온다")
	void sendGoesThroughRealServicePath() {
		assertThat(fcmService.sendPushNotification("some-token", "제목", "내용", java.util.Map.of()))
			.isEqualTo(FcmService.SendResult.SENT);
	}
}

package sweetgirl.croissant.external.firebase;

import com.google.firebase.messaging.Message;

/**
 * FCM 으로 메시지 하나를 내보내는 자리. 실제 구현은 Firebase 를 부르고, 가짜 구현은 부르지 않고 흉내만 낸다.
 *
 * <p>토큰을 따로 받는다 — {@link Message} 는 받는 쪽을 밖에서 읽을 수 없어, 가짜 구현이 토큰별 동작을 정할 방법이 없다.
 */
public interface FcmSender {

	/**
	 * @throws FcmSendException FCM 이 받아주지 않았거나 닿지 못했을 때
	 */
	void send(String token, Message message);
}

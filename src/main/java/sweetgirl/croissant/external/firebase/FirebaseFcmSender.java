package sweetgirl.croissant.external.firebase;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;

import lombok.RequiredArgsConstructor;

/** 실제 FCM 으로 보낸다. 가짜 모드(fcm.fake.enabled=true)에서는 뜨지 않는다. */
@Component
@ConditionalOnProperty(prefix = "fcm.fake", name = "enabled", havingValue = "false", matchIfMissing = true)
@RequiredArgsConstructor
public class FirebaseFcmSender implements FcmSender {

	private final FirebaseMessaging firebaseMessaging;

	@Override
	public void send(String token, Message message) {
		try {
			firebaseMessaging.send(message);
		} catch (FirebaseMessagingException e) {
			throw new FcmSendException(e.getMessagingErrorCode(), e.getErrorCode(), e);
		}
	}
}

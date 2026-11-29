package sweetgirl.croissant.alarm.service;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.ApnsConfig;
import com.google.firebase.messaging.Aps;
import com.google.firebase.messaging.ApsAlert;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.Notification;

import lombok.RequiredArgsConstructor;
import sweetgirl.croissant.alarm.code.AlarmErrorCode;
import sweetgirl.croissant.alarm.dto.request.FcmTokenRequest;
import sweetgirl.croissant.alarm.entity.FcmToken;
import sweetgirl.croissant.alarm.enums.DeviceOs;
import sweetgirl.croissant.alarm.enums.FcmFailureType;
import sweetgirl.croissant.alarm.exception.FcmSendFailedException;
import sweetgirl.croissant.alarm.repository.FcmTokenRepository;
import sweetgirl.croissant.external.firebase.FcmSendException;
import sweetgirl.croissant.external.firebase.FcmSender;
import sweetgirl.croissant.global.exception.CustomException;
import sweetgirl.croissant.member.service.MemberReader;

@Service
@RequiredArgsConstructor
@Transactional
public class FcmService {

	private static final Logger log = LoggerFactory.getLogger(FcmService.class);

	final FcmTokenRepository fcmTokenRepository;
	final MemberReader memberReader;
	final FcmSender fcmSender;

	// 기기별 FCM Token 저장 또는 갱신
	public void saveOrUpdateFcmToken(Long memberId, FcmTokenRequest fcmTokenRequest) {

		// 없는 회원이면 여기서 404 — 아래 업서트가 FK 로 깨져 500 이 되지 않게
		memberReader.getMember(memberId);

		String deviceId = fcmTokenRequest.getDeviceId();
		DeviceOs deviceOs = fcmTokenRequest.getDeviceOs();
		String token = fcmTokenRequest.getToken();
		String appVersion = fcmTokenRequest.getAppVersion();
		String buildVersion = fcmTokenRequest.getBuildVersion();
		String bundleId = fcmTokenRequest.getBundleId();

		// 동일 token을 가진 다른 row를 모두 비활성화 — (memberId, deviceId)가 정확히 일치하는 row만 활성으로 유지
		// 다른 member든 같은 member의 다른 deviceId든, 잔재된 활성 row가 중복 발송을 일으키지 않도록 정리
		fcmTokenRepository.findAllByTokenAndIsActiveTrue(token).stream()
			.filter(other -> !(other.getMember().getId().equals(memberId)
				&& other.getDeviceId().equals(deviceId)))
			.forEach(FcmToken::deactivate);

		// (회원, 기기) 한 행을 한 문장으로 넣거나 갱신한다. 같은 기기의 등록이 동시에 둘 와도 뒤 쪽은 갱신으로 돈다 —
		// 예전엔 insert 가 유니크로 깨진 뒤 같은 세션에서 다시 읽다가 Hibernate 가 세션을 버리라며 500 을 냈다.
		fcmTokenRepository.upsert(memberId, deviceId, deviceOs.name(), token, appVersion, buildVersion, bundleId);
	}

	// FCM Token 비활성화
	public void deactivateFcmToken(String fcmToken) {
		List<FcmToken> tokens = fcmTokenRepository.findAllByToken(fcmToken);
		if (tokens.isEmpty()) {
			throw new CustomException(AlarmErrorCode.FCM_TOKEN_NOT_FOUND);
		}

		tokens.forEach(FcmToken::deactivate);
		fcmTokenRepository.saveAll(tokens);
	}

	// FCM 메시지 기본 TTL — 1시간. OS 가 throttle 해서 묵힌 알림이 한꺼번에 쏟아지는 현상 방지.
	private static final Duration DEFAULT_TTL = Duration.ofHours(1);

	/** 기본 TTL(1시간)로 보낸다. */
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public SendResult sendPushNotification(String fcmToken, String title, String body, Map<String, String> data) {
		return sendPushNotification(fcmToken, title, body, data, DEFAULT_TTL);
	}

	// Firebase에 푸시 메시지를 쏘는 메서드. ttl 은 기기가 꺼져 있을 때 FCM · APNs 가 들고 기다리는 시간이다.
	// NOT_SUPPORTED: 부모 트랜잭션과 분리해 FCM 실패가 DB 트랜잭션을 rollback-only로 오염시키지 않도록
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public SendResult sendPushNotification(String fcmToken, String title, String body, Map<String, String> data,
			Duration ttl) {
		// Android: HIGH priority 명시 (Doze 우회 시도) + TTL.
		AndroidConfig androidConfig = AndroidConfig.builder()
			.setPriority(AndroidConfig.Priority.HIGH)
			.setTtl(ttl.toMillis())
			.build();

		// iOS: apns-priority 10 (즉시 전달) + push-type alert + 같은 시간 뒤 만료.
		long apnsExpirationEpochSec = System.currentTimeMillis() / 1000 + ttl.toSeconds();
		ApnsConfig apnsConfig = ApnsConfig.builder()
			.putHeader("apns-priority", "10")
			.putHeader("apns-push-type", "alert")
			.putHeader("apns-expiration", String.valueOf(apnsExpirationEpochSec))
			.setAps(Aps.builder()
				.setAlert(ApsAlert.builder()
					.setTitle(title)
					.setBody(body)
					.build())
				.setSound("default")
				.build())
			.build();

		Message message = Message.builder()
			.setToken(fcmToken) // 어느 기기로 보낼지
			.setNotification(Notification.builder() // 뭘 보낼지 (제목 + 본문)
				.setTitle(title)
				.setBody(body)
				.build())
			.putAllData(data)
			.setAndroidConfig(androidConfig)
			.setApnsConfig(apnsConfig)
			.build();

		try {
			fcmSender.send(fcmToken, message);
			return SendResult.SENT;
		} catch (FcmSendException e) {
			MessagingErrorCode errorCode = e.getMessagingErrorCode();
			FcmFailureType failureType = FcmFailureType.of(errorCode, e.getErrorCode());
			String failReason = FcmFailureType.reasonOf(errorCode, e.getErrorCode());
			if (failureType == FcmFailureType.INVALID_TOKEN) {
				log.warn("FCM 토큰 비활성화 [token={}, errorCode={}]", maskToken(fcmToken), errorCode);
				deactivateFcmToken(fcmToken);
				return SendResult.invalidToken(failReason);
			} else if (errorCode == MessagingErrorCode.THIRD_PARTY_AUTH_ERROR) {
				if (deactivateIfMemberHasAnotherActiveToken(fcmToken)) {
					log.warn("FCM APNs 환경이 안 맞는 토큰 비활성화 — 같은 회원의 다른 토큰은 살아 있다 [token={}]",
						maskToken(fcmToken));
					return SendResult.invalidToken(failReason);
				}
				log.error("FCM APNs 인증/환경 오류 [token={}, errorCode={}]", maskToken(fcmToken), errorCode, e);
				throw new FcmSendFailedException(failReason, failureType);
			} else {
				log.error("FCM 발송 실패 [token={}, errorCode={}, reason={}, retryable={}]", maskToken(fcmToken),
					errorCode, failReason, failureType.isRetryable(), e);
				throw new FcmSendFailedException(failReason, failureType);
			}
		}
	}

	/**
	 * 토큰 하나에 대한 결과. 보냈거나, 그 토큰이 죽어 있어 버렸거나다 — 그 밖의 실패는 {@link FcmSendFailedException} 으로 나간다.
	 *
	 * @param failReason 보내지 못했을 때 대장에 적을 코드(예: FCM_UNREGISTERED). 보냈으면 null
	 */
	public record SendResult(boolean sent, String failReason) {
		public static final SendResult SENT = new SendResult(true, null);

		public static SendResult invalidToken(String failReason) {
			return new SendResult(false, failReason);
		}
	}

	/**
	 * APNs 인증 오류(THIRD_PARTY_AUTH_ERROR)는 두 경우다. Firebase 의 APNs 키가 잘못됐거나, 그 토큰이 로컬 개발 빌드가
	 * 받은 샌드박스 토큰이라 운영 APNs 로 못 보내는 것. 앞의 경우는 회원의 토큰이 전부 실패하니 손대면 안 되고,
	 * 뒤의 경우는 같은 회원의 스토어 빌드 토큰이 멀쩡히 살아 있다. 그래서 다른 살아 있는 토큰이 있을 때만 이 토큰을 버린다.
	 */
	private boolean deactivateIfMemberHasAnotherActiveToken(String fcmToken) {
		List<FcmToken> stale = fcmTokenRepository.findAllByTokenAndIsActiveTrue(fcmToken);
		if (stale.isEmpty()) {
			return false;
		}
		boolean everyOwnerHasAnother = stale.stream()
			.allMatch(row -> fcmTokenRepository.existsByMemberAndIsActiveTrueAndTokenNot(row.getMember(), fcmToken));
		if (!everyOwnerHasAnother) {
			return false;
		}
		stale.forEach(FcmToken::deactivate);
		fcmTokenRepository.saveAll(stale);
		return true;
	}

	private boolean isInvalidTokenError(MessagingErrorCode errorCode) {
		return errorCode == MessagingErrorCode.UNREGISTERED
			|| errorCode == MessagingErrorCode.INVALID_ARGUMENT;
	}

	private String maskToken(String token) {
		if (token == null || token.length() <= 12) {
			return "***";
		}
		return token.substring(0, 6) + "..." + token.substring(token.length() - 6);
	}

}

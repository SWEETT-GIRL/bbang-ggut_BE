package sweetgirl.croissant.alarm.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.google.firebase.ErrorCode;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;

import sweetgirl.croissant.alarm.code.AlarmErrorCode;
import sweetgirl.croissant.alarm.dto.request.FcmTokenRequest;
import sweetgirl.croissant.alarm.entity.FcmToken;
import sweetgirl.croissant.alarm.enums.DeviceOs;
import sweetgirl.croissant.alarm.enums.FcmFailureType;
import sweetgirl.croissant.alarm.exception.FcmSendFailedException;
import sweetgirl.croissant.alarm.repository.FcmTokenRepository;
import sweetgirl.croissant.external.firebase.FirebaseFcmSender;
import sweetgirl.croissant.global.exception.CustomException;
import sweetgirl.croissant.member.code.MemberErrorCode;
import sweetgirl.croissant.member.entity.Member;
import sweetgirl.croissant.member.exception.MemberException;
import sweetgirl.croissant.member.service.MemberReader;

@ExtendWith(MockitoExtension.class)
class FcmServiceTest {

	@Mock
	FcmTokenRepository fcmTokenRepository;

	@Mock
	MemberReader memberReader;

	/**
	 * Firebase 를 목으로 끼우고, 그 위의 발송 포트는 실제 구현을 쓴다 — Firebase 예외가 포트 예외로 바뀌는 것까지 같이 본다.
	 */
	@Mock
	FirebaseMessaging firebaseMessaging;

	FcmService fcmService;

	@BeforeEach
	void setUpService() {
		fcmService = new FcmService(fcmTokenRepository, memberReader, new FirebaseFcmSender(firebaseMessaging));
	}

	@Test
	@DisplayName("saveOrUpdateFcmToken: 기존 행 유무를 따지지 않고 업서트 한 문장으로 넣거나 갱신한다")
	void saveOrUpdateFcmToken_upsertsOnce() {
		Member member = mock(Member.class);
		FcmTokenRequest request = mock(FcmTokenRequest.class);
		given(request.getDeviceId()).willReturn("device-001");
		given(request.getDeviceOs()).willReturn(DeviceOs.ANDROID);
		given(request.getToken()).willReturn("new-token");
		given(request.getAppVersion()).willReturn("2.0.0");
		given(request.getBuildVersion()).willReturn("43");
		given(request.getBundleId()).willReturn("com.bbanggut.app");
		given(memberReader.getMember(1L)).willReturn(member);

		fcmService.saveOrUpdateFcmToken(1L, request);

		verify(fcmTokenRepository).upsert(1L, "device-001", "ANDROID", "new-token", "2.0.0", "43", "com.bbanggut.app");
		verify(fcmTokenRepository, never()).save(any());
	}

	@Test
	@DisplayName("saveOrUpdateFcmToken: 없는 회원이면 예외가 나고 업서트는 부르지 않는다")
	void saveOrUpdateFcmToken_throws_whenMemberNotFound() {
		FcmTokenRequest request = mock(FcmTokenRequest.class);
		given(memberReader.getMember(99L)).willThrow(new MemberException(MemberErrorCode.MEMBER_NOT_FOUND));

		assertThatThrownBy(() -> fcmService.saveOrUpdateFcmToken(99L, request))
			.isInstanceOf(MemberException.class);
		verify(fcmTokenRepository, never()).upsert(any(), any(), any(), any(), any(), any(), any());
	}

	@Test
	@DisplayName("saveOrUpdateFcmToken: 다른 member에 동일 token이 활성으로 있으면 비활성화한다")
	void saveOrUpdateFcmToken_deactivatesOtherMemberToken_whenSameTokenActive() {
		Member currentMember = mock(Member.class);

		Member otherMember = mock(Member.class);
		given(otherMember.getId()).willReturn(5L);

		FcmToken otherMemberToken = FcmToken.builder()
			.member(otherMember)
			.deviceId("device-shared")
			.deviceOs(DeviceOs.IOS)
			.token("shared-token")
			.build();

		FcmTokenRequest request = mock(FcmTokenRequest.class);
		given(request.getDeviceId()).willReturn("device-shared");
		given(request.getDeviceOs()).willReturn(DeviceOs.IOS);
		given(request.getToken()).willReturn("shared-token");

		given(memberReader.getMember(10L)).willReturn(currentMember);
		given(fcmTokenRepository.findAllByTokenAndIsActiveTrue("shared-token"))
			.willReturn(List.of(otherMemberToken));

		fcmService.saveOrUpdateFcmToken(10L, request);

		assertThat(otherMemberToken.isActive()).isFalse();
		verify(fcmTokenRepository).upsert(10L, "device-shared", "IOS", "shared-token", null, null, null);
	}

	@Test
	@DisplayName("saveOrUpdateFcmToken: 동일 member의 활성 token row는 비활성화하지 않는다")
	void saveOrUpdateFcmToken_keepsOwnActiveToken() {
		Member currentMember = mock(Member.class);
		given(currentMember.getId()).willReturn(10L);

		FcmToken ownToken = FcmToken.builder()
			.member(currentMember)
			.deviceId("device-001")
			.deviceOs(DeviceOs.IOS)
			.token("same-token")
			.build();

		FcmTokenRequest request = mock(FcmTokenRequest.class);
		given(request.getDeviceId()).willReturn("device-001");
		given(request.getDeviceOs()).willReturn(DeviceOs.IOS);
		given(request.getToken()).willReturn("same-token");

		given(memberReader.getMember(10L)).willReturn(currentMember);
		given(fcmTokenRepository.findAllByTokenAndIsActiveTrue("same-token"))
			.willReturn(List.of(ownToken));

		fcmService.saveOrUpdateFcmToken(10L, request);

		assertThat(ownToken.isActive()).isTrue();
		verify(fcmTokenRepository).upsert(10L, "device-001", "IOS", "same-token", null, null, null);
	}

	@Test
	@DisplayName("saveOrUpdateFcmToken: 동일 member여도 다른 deviceId의 동일 token row는 비활성화한다")
	void saveOrUpdateFcmToken_deactivatesSameMemberOtherDevice_whenSameTokenActive() {
		Member currentMember = mock(Member.class);
		given(currentMember.getId()).willReturn(10L);

		FcmToken oldDeviceToken = FcmToken.builder()
			.member(currentMember)
			.deviceId("device-old")
			.deviceOs(DeviceOs.IOS)
			.token("same-token")
			.build();

		FcmTokenRequest request = mock(FcmTokenRequest.class);
		given(request.getDeviceId()).willReturn("device-new");
		given(request.getDeviceOs()).willReturn(DeviceOs.IOS);
		given(request.getToken()).willReturn("same-token");

		given(memberReader.getMember(10L)).willReturn(currentMember);
		given(fcmTokenRepository.findAllByTokenAndIsActiveTrue("same-token"))
			.willReturn(List.of(oldDeviceToken));

		fcmService.saveOrUpdateFcmToken(10L, request);

		assertThat(oldDeviceToken.isActive()).isFalse();
		verify(fcmTokenRepository).upsert(10L, "device-new", "IOS", "same-token", null, null, null);
	}

	@Test
	@DisplayName("deactivateFcmToken: 토큰이 존재하면 비활성화한다")
	void deactivateFcmToken_deactivatesToken_whenTokenExists() {
		Member member = mock(Member.class);
		FcmToken fcmToken = FcmToken.builder()
			.member(member)
			.deviceId("device-001")
			.deviceOs(DeviceOs.IOS)
			.token("some-token")
			.build();

		given(fcmTokenRepository.findAllByToken("some-token")).willReturn(List.of(fcmToken));

		fcmService.deactivateFcmToken("some-token");

		assertThat(fcmToken.isActive()).isFalse();
	}

	@Test
	@DisplayName("deactivateFcmToken: 동일 토큰이 여러 row에 있으면 모두 비활성화한다")
	void deactivateFcmToken_deactivatesAllTokens_whenTokenDuplicated() {
		Member member = mock(Member.class);
		FcmToken firstToken = FcmToken.builder()
			.member(member)
			.deviceId("device-001")
			.deviceOs(DeviceOs.IOS)
			.token("some-token")
			.build();
		FcmToken secondToken = FcmToken.builder()
			.member(member)
			.deviceId("device-002")
			.deviceOs(DeviceOs.ANDROID)
			.token("some-token")
			.build();

		given(fcmTokenRepository.findAllByToken("some-token")).willReturn(List.of(firstToken, secondToken));

		fcmService.deactivateFcmToken("some-token");

		assertThat(firstToken.isActive()).isFalse();
		assertThat(secondToken.isActive()).isFalse();
	}

	@Test
	@DisplayName("deactivateFcmToken: 토큰이 없으면 FCM_TOKEN_NOT_FOUND 예외를 던진다")
	void deactivateFcmToken_throwsException_whenTokenNotFound() {
		given(fcmTokenRepository.findAllByToken("invalid-token")).willReturn(List.of());

		assertThatThrownBy(() -> fcmService.deactivateFcmToken("invalid-token"))
			.isInstanceOf(CustomException.class)
			.satisfies(e -> assertThat(((CustomException)e).getErrorCode())
				.isEqualTo(AlarmErrorCode.FCM_TOKEN_NOT_FOUND));
	}

	@Test
	@DisplayName("sendPushNotification: 넘긴 TTL 이 Android · iOS 에 같이 실리고, 안 넘기면 1시간이다")
	void sendPushNotification_appliesTtlToBothPlatforms() throws FirebaseMessagingException {
		given(firebaseMessaging.send(any())).willReturn("message-id");
		long before = System.currentTimeMillis() / 1000;

		fcmService.sendPushNotification("some-token", "제목", "내용", Map.of(), Duration.ofHours(24));
		fcmService.sendPushNotification("some-token", "제목", "내용", Map.of());

		ArgumentCaptor<Message> sent = ArgumentCaptor.forClass(Message.class);
		verify(firebaseMessaging, times(2)).send(sent.capture());
		Message daily = sent.getAllValues().get(0);
		Message hourly = sent.getAllValues().get(1);
		assertThat(androidTtl(daily)).startsWith("86400");
		assertThat(androidTtl(hourly)).startsWith("3600");
		assertThat(apnsExpiration(daily) - before).isBetween(86_400L, 86_400L + 5);
		assertThat(apnsExpiration(hourly) - before).isBetween(3_600L, 3_600L + 5);
	}

	private String androidTtl(Message message) {
		return (String)ReflectionTestUtils.getField(ReflectionTestUtils.getField(message, "androidConfig"), "ttl");
	}

	@SuppressWarnings("unchecked")
	private long apnsExpiration(Message message) {
		Map<String, String> headers = (Map<String, String>)ReflectionTestUtils
			.getField(ReflectionTestUtils.getField(message, "apnsConfig"), "headers");
		return Long.parseLong(headers.get("apns-expiration"));
	}

	@Test
	@DisplayName("sendPushNotification: 전송 성공 시 토큰을 비활성화하지 않는다")
	void sendPushNotification_doesNotDeactivate_whenSuccess() throws FirebaseMessagingException {
		given(firebaseMessaging.send(any())).willReturn("message-id");

		assertThat(fcmService.sendPushNotification("some-token", "제목", "내용", Map.of()))
			.isEqualTo(FcmService.SendResult.SENT);

		verify(fcmTokenRepository, never()).findAllByToken(any());
	}

	@Test
	@DisplayName("sendPushNotification: UNREGISTERED 에러 시 토큰을 비활성화한다")
	void sendPushNotification_deactivatesToken_whenUnregistered() throws FirebaseMessagingException {
		Member member = mock(Member.class);
		FcmToken fcmToken = FcmToken.builder()
			.member(member)
			.deviceId("device-001")
			.deviceOs(DeviceOs.IOS)
			.token("some-token")
			.build();

		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		given(exception.getMessagingErrorCode()).willReturn(MessagingErrorCode.UNREGISTERED);

		given(firebaseMessaging.send(any())).willThrow(exception);
		given(fcmTokenRepository.findAllByToken("some-token")).willReturn(List.of(fcmToken));

		assertThat(fcmService.sendPushNotification("some-token", "제목", "내용", Map.of()))
			.isEqualTo(FcmService.SendResult.invalidToken("FCM_UNREGISTERED"));

		assertThat(fcmToken.isActive()).isFalse();
	}

	@Test
	@DisplayName("sendPushNotification: INVALID_ARGUMENT 에러 시 토큰을 비활성화한다")
	void sendPushNotification_deactivatesToken_whenInvalidArgument() throws FirebaseMessagingException {
		Member member = mock(Member.class);
		FcmToken fcmToken = FcmToken.builder()
			.member(member)
			.deviceId("device-001")
			.deviceOs(DeviceOs.IOS)
			.token("bad-token")
			.build();

		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		given(exception.getMessagingErrorCode()).willReturn(MessagingErrorCode.INVALID_ARGUMENT);

		given(firebaseMessaging.send(any())).willThrow(exception);
		given(fcmTokenRepository.findAllByToken("bad-token")).willReturn(List.of(fcmToken));

		assertThat(fcmService.sendPushNotification("bad-token", "제목", "내용", Map.of()))
			.isEqualTo(FcmService.SendResult.invalidToken("FCM_INVALID_ARGUMENT"));

		assertThat(fcmToken.isActive()).isFalse();
	}

	@Test
	@DisplayName("sendPushNotification: THIRD_PARTY_AUTH_ERROR 인데 그 회원의 다른 토큰이 살아 있으면 이 토큰만 비활성화한다")
	void sendPushNotification_deactivatesStaleToken_whenThirdPartyAuthErrorAndMemberHasAnother()
			throws FirebaseMessagingException {
		Member member = mock(Member.class);
		FcmToken devBuildToken = FcmToken.builder()
			.member(member)
			.deviceId("device-dev-build")
			.deviceOs(DeviceOs.IOS)
			.token("sandbox-token")
			.build();
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		given(exception.getMessagingErrorCode()).willReturn(MessagingErrorCode.THIRD_PARTY_AUTH_ERROR);
		given(firebaseMessaging.send(any())).willThrow(exception);
		given(fcmTokenRepository.findAllByTokenAndIsActiveTrue("sandbox-token")).willReturn(List.of(devBuildToken));
		given(fcmTokenRepository.existsByMemberAndIsActiveTrueAndTokenNot(member, "sandbox-token")).willReturn(true);

		FcmService.SendResult result = fcmService.sendPushNotification("sandbox-token", "제목", "내용", Map.of());

		assertThat(result).isEqualTo(FcmService.SendResult.invalidToken("FCM_THIRD_PARTY_AUTH_ERROR"));
		assertThat(devBuildToken.isActive()).isFalse();
		verify(fcmTokenRepository).saveAll(List.of(devBuildToken));
	}

	@Test
	@DisplayName("sendPushNotification: THIRD_PARTY_AUTH_ERROR 인데 그 회원의 유일한 토큰이면 비활성화하지 않고 예외를 던진다")
	void sendPushNotification_doesNotDeactivate_whenThirdPartyAuthErrorAndOnlyToken()
			throws FirebaseMessagingException {
		Member member = mock(Member.class);
		FcmToken onlyToken = FcmToken.builder()
			.member(member)
			.deviceId("device-only")
			.deviceOs(DeviceOs.IOS)
			.token("only-token")
			.build();
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		given(exception.getMessagingErrorCode()).willReturn(MessagingErrorCode.THIRD_PARTY_AUTH_ERROR);
		given(firebaseMessaging.send(any())).willThrow(exception);
		given(fcmTokenRepository.findAllByTokenAndIsActiveTrue("only-token")).willReturn(List.of(onlyToken));
		given(fcmTokenRepository.existsByMemberAndIsActiveTrueAndTokenNot(member, "only-token")).willReturn(false);

		assertThatThrownBy(() -> fcmService.sendPushNotification("only-token", "제목", "내용", Map.of()))
			.isInstanceOfSatisfying(FcmSendFailedException.class, e -> {
				assertThat(e.getFailReason()).isEqualTo("FCM_THIRD_PARTY_AUTH_ERROR");
				assertThat(e.isRetryable()).isFalse();
			});

		assertThat(onlyToken.isActive()).isTrue();
		verify(fcmTokenRepository, never()).saveAll(any());
	}

	@Test
	@DisplayName("sendPushNotification: THIRD_PARTY_AUTH_ERROR 인데 활성 행이 없으면 예외만 던진다")
	void sendPushNotification_throws_whenThirdPartyAuthErrorAndNoActiveRow() throws FirebaseMessagingException {
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		given(exception.getMessagingErrorCode()).willReturn(MessagingErrorCode.THIRD_PARTY_AUTH_ERROR);
		given(firebaseMessaging.send(any())).willThrow(exception);
		given(fcmTokenRepository.findAllByTokenAndIsActiveTrue("some-token")).willReturn(List.of());

		assertThatThrownBy(() -> fcmService.sendPushNotification("some-token", "제목", "내용", Map.of()))
			.isInstanceOf(FcmSendFailedException.class);

		verify(fcmTokenRepository, never()).saveAll(any());
	}

	@Test
	@DisplayName("sendPushNotification: FCM 일시 오류(INTERNAL)는 토큰을 그대로 두고, 다시 보낼 수 있는 실패로 코드를 들고 나온다")
	void sendPushNotification_throwsRetryable_whenTransientError() throws FirebaseMessagingException {
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		given(exception.getMessagingErrorCode()).willReturn(MessagingErrorCode.INTERNAL);

		given(firebaseMessaging.send(any())).willThrow(exception);

		assertThatThrownBy(() -> fcmService.sendPushNotification("some-token", "제목", "내용", Map.of()))
			.isInstanceOfSatisfying(FcmSendFailedException.class, e -> {
				assertThat(e.getFailReason()).isEqualTo("FCM_INTERNAL");
				assertThat(e.getFailureType()).isEqualTo(FcmFailureType.TRANSIENT);
				assertThat(e.isRetryable()).isTrue();
			});

		verify(fcmTokenRepository, never()).findAllByToken(any());
	}

	@Test
	@DisplayName("sendPushNotification: 다른 프로젝트의 토큰(SENDER_ID_MISMATCH)은 토큰을 버리지 않고, 다시 보내도 같은 실패로 나온다")
	void sendPushNotification_throwsPermanent_whenSenderIdMismatch() throws FirebaseMessagingException {
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		given(exception.getMessagingErrorCode()).willReturn(MessagingErrorCode.SENDER_ID_MISMATCH);
		given(firebaseMessaging.send(any())).willThrow(exception);

		assertThatThrownBy(() -> fcmService.sendPushNotification("some-token", "제목", "내용", Map.of()))
			.isInstanceOfSatisfying(FcmSendFailedException.class, e -> {
				assertThat(e.getFailReason()).isEqualTo("FCM_SENDER_ID_MISMATCH");
				assertThat(e.getFailureType()).isEqualTo(FcmFailureType.PERMANENT);
				assertThat(e.isRetryable()).isFalse();
			});

		// 서버 키가 틀렸을 때 멀쩡한 토큰을 지우면 키를 고친 뒤에도 보낼 곳이 없다
		verify(fcmTokenRepository, never()).findAllByToken(any());
		verify(fcmTokenRepository, never()).saveAll(any());
	}

	@Test
	@DisplayName("sendPushNotification: FCM 코드 없이 인증에서 막히면(UNAUTHENTICATED) 그 코드를 적고 다시 보내지 않는다")
	void sendPushNotification_throwsPermanent_whenUnauthenticatedWithoutMessagingCode()
			throws FirebaseMessagingException {
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		given(exception.getMessagingErrorCode()).willReturn(null);
		given(exception.getErrorCode()).willReturn(ErrorCode.UNAUTHENTICATED);
		given(firebaseMessaging.send(any())).willThrow(exception);

		assertThatThrownBy(() -> fcmService.sendPushNotification("some-token", "제목", "내용", Map.of()))
			.isInstanceOfSatisfying(FcmSendFailedException.class, e -> {
				assertThat(e.getFailReason()).isEqualTo("FCM_UNAUTHENTICATED");
				assertThat(e.isRetryable()).isFalse();
			});
	}

	@Test
	@DisplayName("sendPushNotification: 코드를 하나도 받지 못한 실패는 FCM_UNKNOWN 으로 적고 다시 보낸다")
	void sendPushNotification_throwsRetryable_whenNoCodeAtAll() throws FirebaseMessagingException {
		FirebaseMessagingException exception = mock(FirebaseMessagingException.class);
		given(firebaseMessaging.send(any())).willThrow(exception);

		assertThatThrownBy(() -> fcmService.sendPushNotification("some-token", "제목", "내용", Map.of()))
			.isInstanceOfSatisfying(FcmSendFailedException.class, e -> {
				assertThat(e.getFailReason()).isEqualTo("FCM_UNKNOWN");
				assertThat(e.isRetryable()).isTrue();
			});
	}
}

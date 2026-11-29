package sweetgirl.croissant.monthlyreport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import sweetgirl.croissant.external.slack.client.SlackWebhookClient;
import sweetgirl.croissant.external.slack.config.SlackProperties;
import sweetgirl.croissant.external.slack.dto.SlackMessage;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraft;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAutoApprovalCommandService;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAutoApprovalCommandService.Outcome;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAutoApprovalCommandService.ReviewSummary;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAutoApprovalNotifier;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAutoApprovalScheduler;
import sweetgirl.croissant.monthlyreport.config.MonthlyReportAutoApprovalProperties;

class MonthlyReportAutoApprovalSchedulerTest {
	private static final UUID RUN_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
	private static final Instant PUSH_TIME = Instant.parse("2026-12-01T03:00:00Z"); // 12-01 12:00 KST

	private final MonthlyReportAutoApprovalProperties properties = new MonthlyReportAutoApprovalProperties();
	private final MonthlyReportAutoApprovalCommandService approvals = mock(
		MonthlyReportAutoApprovalCommandService.class);
	private final SlackWebhookClient slack = mock(SlackWebhookClient.class);
	private final SlackProperties slackProperties = new SlackProperties();
	private final MonthlyReportAutoApprovalNotifier notifier = new MonthlyReportAutoApprovalNotifier(slack,
		slackProperties, properties);
	private final MonthlyReportAutoApprovalScheduler scheduler = new MonthlyReportAutoApprovalScheduler(properties,
		approvals, notifier);

	private Outcome outcome(Outcome.Type type, MonthlyReportRun.HoldReason reason, long failedDrafts) {
		return new Outcome(type, "2026-11", RUN_ID, PUSH_TIME, reason, failedDrafts);
	}

	private SlackMessage sentMessage() {
		ArgumentCaptor<SlackMessage> message = ArgumentCaptor.forClass(SlackMessage.class);
		verify(slack).send(eq("https://hooks.example/monthly"), message.capture());
		return message.getValue();
	}

	private void enable() {
		properties.setEnabled(true);
		properties.setSlackWebhookUrl("https://hooks.example/monthly");
		when(approvals.markReviewNotified(any())).thenReturn(Optional.empty());
		when(approvals.approveDueReportRun(any())).thenReturn(outcome(Outcome.Type.NONE,
			MonthlyReportRun.HoldReason.ADMIN, 0));
	}

	@Test
	void disabledSchedulerDoesNothing() {
		scheduler.approve();

		verifyNoInteractions(approvals, slack);
	}

	@Test
	void nothingDueSendsNothing() {
		enable();

		scheduler.approve();

		verifyNoInteractions(slack);
	}

	@Test
	void reviewSummaryTellsWhenItWillPublishAndHowToStopIt() {
		enable();
		when(approvals.markReviewNotified(any())).thenReturn(Optional.of(new ReviewSummary("2026-11", RUN_ID,
			Map.of(MonthlyReportDraft.State.PREPARED, 1400L, MonthlyReportDraft.State.SKIPPED, 49L), false,
			Instant.parse("2026-12-01T02:00:00Z"))));

		scheduler.approve();

		SlackMessage message = sentMessage();
		assertThat(message.title()).contains("2026-11").contains("초안 생성 완료");
		assertThat(message.description()).contains("12월 1일 11:00").contains("보류");
		assertThat(message.fields()).extracting(SlackMessage.Field::value).contains("1400", "0", "49");
	}

	@Test
	void reviewSummaryWithFailuresSaysItWillNotPublish() {
		enable();
		when(approvals.markReviewNotified(any())).thenReturn(Optional.of(new ReviewSummary("2026-11", RUN_ID,
			Map.of(MonthlyReportDraft.State.FAILED, 2L), false, Instant.parse("2026-12-01T02:00:00Z"))));

		scheduler.approve();

		assertThat(sentMessage().description()).contains("자동 발행하지 않습니다");
	}

	@Test
	void approvalAnnouncesPushTimeInKoreaTime() {
		enable();
		slackProperties.setTitlePrefix("[prod]");
		when(approvals.approveDueReportRun(any())).thenReturn(outcome(Outcome.Type.APPROVED,
			MonthlyReportRun.HoldReason.ADMIN, 0));

		scheduler.approve();

		SlackMessage message = sentMessage();
		assertThat(message.title()).startsWith("[prod] ").contains("자동 승인");
		assertThat(message.description()).contains("12월 1일 12:00");
	}

	@Test
	void refusalExplainsFailedDrafts() {
		enable();
		when(approvals.approveDueReportRun(any())).thenReturn(outcome(Outcome.Type.REFUSED,
			MonthlyReportRun.HoldReason.FAILED_DRAFTS, 3));

		scheduler.approve();

		assertThat(sentMessage().description()).contains("3건").contains("직접 처리");
	}

	@Test
	void slackDisabledStillJudgesButSendsNothing() {
		enable();
		slackProperties.setEnabled(false);
		when(approvals.approveDueReportRun(any())).thenReturn(outcome(Outcome.Type.APPROVED,
			MonthlyReportRun.HoldReason.ADMIN, 0));

		scheduler.approve();

		verify(approvals).approveDueReportRun(any());
		verify(slack, never()).send(any(), any());
	}

	@Test
	void failureIsSwallowedSoNextTickCanRetry() {
		enable();
		when(approvals.markReviewNotified(any())).thenThrow(new IllegalStateException("DB unavailable"))
			.thenReturn(Optional.empty());

		scheduler.approve();
		scheduler.approve();

		verify(approvals, times(2)).markReviewNotified(any());
		verify(approvals, times(1)).approveDueReportRun(any());
	}
}

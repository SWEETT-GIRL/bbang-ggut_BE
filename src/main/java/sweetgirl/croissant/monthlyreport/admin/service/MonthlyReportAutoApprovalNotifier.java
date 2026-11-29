package sweetgirl.croissant.monthlyreport.admin.service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import sweetgirl.croissant.external.slack.client.SlackWebhookClient;
import sweetgirl.croissant.external.slack.config.SlackProperties;
import sweetgirl.croissant.external.slack.dto.SlackMessage;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraft;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.config.MonthlyReportAutoApprovalProperties;

/** 자동 승인의 진행을 운영 채널에 알린다. 사람이 "막을지"를 판단할 수 있는 유일한 신호라 숫자를 그대로 싣는다. */
@Component
@RequiredArgsConstructor
public class MonthlyReportAutoApprovalNotifier {
	private static final int INFO_COLOR = 0x3498DB;
	private static final int SUCCESS_COLOR = 0x2ECC71;
	private static final int WARNING_COLOR = 0xE67E22;
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("M월 d일 HH:mm")
		.withZone(ZoneId.of("Asia/Seoul"));

	private final SlackWebhookClient slackWebhookClient;
	private final SlackProperties slackProperties;
	private final MonthlyReportAutoApprovalProperties properties;

	public void sendReviewSummary(MonthlyReportAutoApprovalCommandService.ReviewSummary summary) {
		long failed = summary.count(MonthlyReportDraft.State.FAILED);
		String next;
		if (summary.held()) {
			next = "보류된 작업이라 자동 발행하지 않습니다. 어드민에서 직접 승인해 주세요.";
		} else if (failed > 0) {
			next = "실패한 초안이 있어 자동 발행하지 않습니다. 재시도 후 직접 승인해 주세요.";
		} else {
			next = TIME.format(summary.approvalAt()) + " 이후 자동 발행됩니다. 막으려면 어드민 월간보고서 화면에서 보류하세요.";
		}
		send(new SlackMessage(failed > 0 || summary.held() ? WARNING_COLOR : INFO_COLOR,
			"📝 " + summary.yearMonth() + " 월간보고서 초안 생성 완료", next, Instant.now(),
			List.of(
				new SlackMessage.Field("준비됨", String.valueOf(summary.count(MonthlyReportDraft.State.PREPARED)), true),
				new SlackMessage.Field("실패", String.valueOf(failed), true),
				new SlackMessage.Field("건너뜀", String.valueOf(summary.count(MonthlyReportDraft.State.SKIPPED)), true),
				new SlackMessage.Field("작업 ID", summary.runId().toString(), false))));
	}

	public void sendOutcome(MonthlyReportAutoApprovalCommandService.Outcome outcome) {
		switch (outcome.type()) {
			case APPROVED -> send(new SlackMessage(SUCCESS_COLOR,
				"✅ " + outcome.yearMonth() + " 월간보고서 자동 승인",
				"발행을 시작했습니다. 푸시는 " + TIME.format(outcome.pushAt()) + " 에 나갑니다.", Instant.now(),
				List.of(new SlackMessage.Field("작업 ID", outcome.runId().toString(), false))));
			case REFUSED -> send(new SlackMessage(WARNING_COLOR,
				"⚠️ " + outcome.yearMonth() + " 월간보고서 자동 승인 안 함",
				describe(outcome) + " 이 작업은 더 이상 자동 승인하지 않습니다. 어드민에서 직접 처리해 주세요.", Instant.now(),
				List.of(new SlackMessage.Field("작업 ID", outcome.runId().toString(), false))));
			case NONE -> {
				// 알릴 일이 없다.
			}
		}
	}

	private String describe(MonthlyReportAutoApprovalCommandService.Outcome outcome) {
		return outcome.reason() == MonthlyReportRun.HoldReason.FAILED_DRAFTS
			? "실패한 초안이 " + outcome.failedDrafts() + "건 있습니다."
			: "작업이 중단(BLOCKED) 상태입니다.";
	}

	private void send(SlackMessage message) {
		if (!slackProperties.isEnabled()) {
			return;
		}
		String prefix = slackProperties.getTitlePrefix();
		SlackMessage prefixed = prefix == null || prefix.isBlank() ? message
			: new SlackMessage(message.color(), prefix.strip() + " " + message.title(), message.description(),
				message.timestamp(), message.fields());
		slackWebhookClient.send(properties.getSlackWebhookUrl(), prefixed);
	}
}

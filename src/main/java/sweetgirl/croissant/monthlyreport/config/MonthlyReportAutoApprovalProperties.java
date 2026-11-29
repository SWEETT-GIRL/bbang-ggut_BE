package sweetgirl.croissant.monthlyreport.config;

import java.time.LocalTime;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.AssertTrue;
import lombok.Getter;
import lombok.Setter;

/**
 * 월간보고서 자동 승인 설정. 기본은 꺼져 있고 운영에서만 켠다.
 *
 * <p>시각은 모두 한국 시각이다. 매월 1일 {@code approvalTime} 에 전월 작업을 판정하고, 통과하면 {@code pushTime} 에 푸시를 예약한다.
 */
@Getter
@Setter
@Component
@Validated
@ConfigurationProperties(prefix = "monthly-report.auto-approval")
public class MonthlyReportAutoApprovalProperties {
	private boolean enabled = false;
	/** 이 시각까지 아무도 막지 않으면 승인한다 */
	private LocalTime approvalTime = LocalTime.of(11, 0);
	/** 푸시를 보내는 시각 */
	private LocalTime pushTime = LocalTime.of(12, 0);
	/** 승인이 늦어졌을 때 당일 푸시를 허용하는 마지막 시각. 넘으면 다음 날 {@code pushTime} 으로 미룬다 */
	private LocalTime latestPushTime = LocalTime.of(20, 0);
	/** 승인부터 푸시까지 두는 최소 간격(분) — 발행이 끝나기 전에 푸시가 시작되지 않게 */
	private int pushLeadMinutes = 30;
	/** 초안 요약을 알린 뒤 이만큼(분)은 지나야 승인한다 — 사람이 볼 시간 */
	private int minReviewMinutes = 30;
	/** 매월 1일부터 며칠 동안만 판정한다. 기능을 처음 켰을 때 묵은 작업이 나가지 않게 */
	private int windowDays = 7;
	/** 요약·결과를 보낼 슬랙 웹훅. 비어 있으면 보내지 않는다 */
	private String slackWebhookUrl = "";

	@AssertTrue(message = "자동 승인 시각은 승인 < 푸시 <= 당일 마지막 푸시 순서여야 하고, 간격·기간은 양수여야 합니다")
	public boolean isConfigurationValid() {
		return approvalTime != null && pushTime != null && latestPushTime != null
			&& approvalTime.isBefore(pushTime) && !pushTime.isAfter(latestPushTime)
			&& pushLeadMinutes > 0 && minReviewMinutes >= 0 && windowDays > 0;
	}
}

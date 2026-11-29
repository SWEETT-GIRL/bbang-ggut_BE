package sweetgirl.croissant.monthlyreport.admin.service;

import java.time.Instant;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import sweetgirl.croissant.monthlyreport.config.MonthlyReportAutoApprovalProperties;

/**
 * 초안 생성이 끝나면 요약을 알리고, 승인 시각까지 아무도 막지 않으면 발행을 승인한다.
 *
 * <p>알림은 DB 커밋 뒤에 보낸다 — 슬랙이 실패해도 판정 결과는 남고, 같은 알림을 두 번 보내지 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MonthlyReportAutoApprovalScheduler {
	private final MonthlyReportAutoApprovalProperties properties;
	private final MonthlyReportAutoApprovalCommandService approvals;
	private final MonthlyReportAutoApprovalNotifier notifier;

	@Scheduled(cron = "${monthly-report.auto-approval.cron:0 */5 * * * *}", zone = "Asia/Seoul")
	@SchedulerLock(name = "MonthlyReportAutoApprovalScheduler_approve", lockAtMostFor = "PT4M")
	public void approve() {
		if (!properties.isEnabled()) {
			return;
		}
		Instant now = Instant.now();
		try {
			approvals.markReviewNotified(now).ifPresent(notifier::sendReviewSummary);
			notifier.sendOutcome(approvals.approveDueReportRun(now));
		} catch (RuntimeException error) {
			log.error("월간 보고서 자동 승인 판정 실패 — 다음 실행에서 다시 판정", error);
		}
	}
}

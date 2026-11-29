package sweetgirl.croissant.monthlyreport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraft;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportDraftRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAdminCommandService;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAutoApprovalCommandService;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAutoApprovalCommandService.Outcome;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAutoApprovalCommandService.ReviewSummary;
import sweetgirl.croissant.monthlyreport.config.MonthlyReportAutoApprovalProperties;

/** 시각은 모두 UTC 로 적는다. 한국 시각 = UTC + 9시간 (12월 1일 11:00 KST = 02:00Z). */
class MonthlyReportAutoApprovalTest {
	private static final Instant REVIEWED_AT = Instant.parse("2026-11-30T15:30:00Z"); // 12-01 00:30 KST
	private static final Instant APPROVAL_TIME = Instant.parse("2026-12-01T02:00:00Z"); // 12-01 11:00 KST
	private static final Instant PUSH_TIME = Instant.parse("2026-12-01T03:00:00Z"); // 12-01 12:00 KST

	private final MonthlyReportAutoApprovalProperties properties = new MonthlyReportAutoApprovalProperties();
	private final MonthlyReportRunRepository runs = mock(MonthlyReportRunRepository.class);
	private final MonthlyReportDraftRepository drafts = mock(MonthlyReportDraftRepository.class);
	private final MonthlyReportAdminCommandService reports = mock(MonthlyReportAdminCommandService.class);
	private final MonthlyReportAutoApprovalCommandService approvals = new MonthlyReportAutoApprovalCommandService(
		properties, runs, drafts, reports);

	private MonthlyReportRun run(String month) {
		MonthlyReportRun run = MonthlyReportRun.create(month, "v1");
		when(runs.findByYearMonthAndTargetMemberId(month, null)).thenReturn(Optional.of(run));
		when(runs.lock(run.getId())).thenReturn(Optional.of(run));
		return run;
	}

	private MonthlyReportRun reviewedRun() {
		properties.setEnabled(true);
		MonthlyReportRun run = run("2026-11");
		run.reviewed();
		run.markReviewNotified(REVIEWED_AT);
		return run;
	}

	@Test
	void disabledByDefaultNeverTouchesRuns() {
		assertThat(approvals.approveDueReportRun(APPROVAL_TIME).type()).isEqualTo(Outcome.Type.NONE);
		assertThat(approvals.markReviewNotified(APPROVAL_TIME)).isEmpty();
		verifyNoInteractions(runs, drafts, reports);
	}

	@Test
	void approvesAtApprovalTimeAndSchedulesPushAtNoon() {
		MonthlyReportRun run = reviewedRun();

		Outcome outcome = approvals.approveDueReportRun(APPROVAL_TIME);

		assertThat(outcome.type()).isEqualTo(Outcome.Type.APPROVED);
		assertThat(outcome.pushAt()).isEqualTo(PUSH_TIME);
		verify(reports).approveReportPublication("2026-11", run.getId(), PUSH_TIME);
	}

	@Test
	void waitsUntilApprovalTime() {
		reviewedRun();

		Outcome outcome = approvals.approveDueReportRun(APPROVAL_TIME.minusSeconds(1));

		assertThat(outcome.type()).isEqualTo(Outcome.Type.NONE);
		verifyNoInteractions(reports);
	}

	@Test
	void failedDraftsRefuseOnceAndLeaveRunHeld() {
		MonthlyReportRun run = reviewedRun();
		when(drafts.countByRunIdAndState(run.getId(), MonthlyReportDraft.State.FAILED)).thenReturn(3L);

		Outcome first = approvals.approveDueReportRun(APPROVAL_TIME);
		Outcome second = approvals.approveDueReportRun(APPROVAL_TIME.plusSeconds(300));

		assertThat(first.type()).isEqualTo(Outcome.Type.REFUSED);
		assertThat(first.reason()).isEqualTo(MonthlyReportRun.HoldReason.FAILED_DRAFTS);
		assertThat(first.failedDrafts()).isEqualTo(3);
		assertThat(run.getAutoApprovalHoldReason()).isEqualTo(MonthlyReportRun.HoldReason.FAILED_DRAFTS);
		assertThat(second.type()).isEqualTo(Outcome.Type.NONE);
		verifyNoInteractions(reports);
	}

	@Test
	void runHeldByAdminIsNeverApproved() {
		MonthlyReportRun run = reviewedRun();
		run.holdAutoApproval(MonthlyReportRun.HoldReason.ADMIN, REVIEWED_AT);

		assertThat(approvals.approveDueReportRun(APPROVAL_TIME).type()).isEqualTo(Outcome.Type.NONE);
		verifyNoInteractions(reports);
	}

	@Test
	void stillPreparingRunWaitsWithoutBeingHeld() {
		properties.setEnabled(true);
		MonthlyReportRun run = run("2026-11");

		assertThat(approvals.approveDueReportRun(APPROVAL_TIME).type()).isEqualTo(Outcome.Type.NONE);
		assertThat(run.isAutoApprovalHeld()).isFalse();
		verifyNoInteractions(reports);
	}

	@Test
	void blockedRunIsRefusedAndHeld() {
		properties.setEnabled(true);
		MonthlyReportRun run = run("2026-11");
		run.block("SOURCE_HISTORY_UNAVAILABLE");

		Outcome outcome = approvals.approveDueReportRun(APPROVAL_TIME);

		assertThat(outcome.type()).isEqualTo(Outcome.Type.REFUSED);
		assertThat(outcome.reason()).isEqualTo(MonthlyReportRun.HoldReason.BLOCKED);
		assertThat(run.isAutoApprovalHeld()).isTrue();
		verifyNoInteractions(reports);
	}

	@Test
	void reviewTimeIsGuaranteedWhenDraftsFinishLate() {
		properties.setEnabled(true);
		MonthlyReportRun run = run("2026-11");
		run.reviewed();
		run.markReviewNotified(Instant.parse("2026-12-01T01:50:00Z")); // 10:50 KST 에 요약 발송

		// 11:00 — 요약 뒤 10분밖에 안 지났다
		assertThat(approvals.approveDueReportRun(APPROVAL_TIME).type()).isEqualTo(Outcome.Type.NONE);
		// 11:20 — 30분이 지났다. 12:00 까지 30분 넘게 남아 정시에 보낸다
		Outcome outcome = approvals.approveDueReportRun(Instant.parse("2026-12-01T02:20:00Z"));

		assertThat(outcome.type()).isEqualTo(Outcome.Type.APPROVED);
		assertThat(outcome.pushAt()).isEqualTo(PUSH_TIME);
	}

	@Test
	void runWithoutReviewSummaryIsNotApproved() {
		properties.setEnabled(true);
		MonthlyReportRun run = run("2026-11");
		run.reviewed();

		assertThat(approvals.approveDueReportRun(APPROVAL_TIME).type()).isEqualTo(Outcome.Type.NONE);
		verifyNoInteractions(reports);
	}

	@Test
	void lateApprovalPushesAfterLeadTime() {
		reviewedRun();

		// 11:45 KST — 12:00 까지 30분이 안 남았다 → 30분 뒤(12:15)
		Outcome outcome = approvals.approveDueReportRun(Instant.parse("2026-12-01T02:45:00Z"));

		assertThat(outcome.pushAt()).isEqualTo(Instant.parse("2026-12-01T03:15:00Z"));
	}

	@Test
	void approvalInTheEveningPushesNextDayAtNoon() {
		reviewedRun();

		// 19:45 KST — 30분 뒤(20:15)는 당일 마지막 시각(20:00)을 넘는다 → 다음 날 12:00
		Outcome outcome = approvals.approveDueReportRun(Instant.parse("2026-12-01T10:45:00Z"));

		assertThat(outcome.pushAt()).isEqualTo(Instant.parse("2026-12-02T03:00:00Z"));
	}

	@Test
	void approvalAfterMidnightOnADayLaterStillPushesThatDayAtNoon() {
		reviewedRun();

		// 12-02 00:10 KST — 서버가 하루 늦게 깨어났다. 새벽에 보내지 않고 그날 12:00 에 보낸다
		Outcome outcome = approvals.approveDueReportRun(Instant.parse("2026-12-01T15:10:00Z"));

		assertThat(outcome.pushAt()).isEqualTo(Instant.parse("2026-12-02T03:00:00Z"));
	}

	@Test
	void windowClosesAfterSevenDays() {
		reviewedRun();

		// 12-08 10:59 KST 는 아직 기간 안, 12-08 11:00 KST 부터는 판정하지 않는다
		assertThat(approvals.approveDueReportRun(Instant.parse("2026-12-08T01:59:00Z")).type())
			.isEqualTo(Outcome.Type.APPROVED);
		assertThat(approvals.approveDueReportRun(Instant.parse("2026-12-08T02:00:00Z")).type())
			.isEqualTo(Outcome.Type.NONE);
	}

	@Test
	void targetsPreviousMonthInKoreaTimeAcrossNewYear() {
		properties.setEnabled(true);
		MonthlyReportRun december = run("2026-12");
		december.reviewed();
		december.markReviewNotified(Instant.parse("2026-12-31T15:30:00Z")); // 2027-01-01 00:30 KST

		// 2027-01-01 11:00 KST
		Outcome outcome = approvals.approveDueReportRun(Instant.parse("2027-01-01T02:00:00Z"));

		assertThat(outcome.yearMonth()).isEqualTo("2026-12");
		verify(reports).approveReportPublication(eq("2026-12"), eq(december.getId()),
			eq(Instant.parse("2027-01-01T03:00:00Z")));
	}

	@Test
	void missingOrBusyRunDoesNothing() {
		properties.setEnabled(true);
		when(runs.findByYearMonthAndTargetMemberId("2026-11", null)).thenReturn(Optional.empty());
		assertThat(approvals.approveDueReportRun(APPROVAL_TIME).type()).isEqualTo(Outcome.Type.NONE);

		MonthlyReportRun run = MonthlyReportRun.create("2026-11", "v1");
		when(runs.findByYearMonthAndTargetMemberId("2026-11", null)).thenReturn(Optional.of(run));
		when(runs.lock(run.getId())).thenReturn(Optional.empty()); // 다른 작업이 잠그고 있다
		assertThat(approvals.approveDueReportRun(APPROVAL_TIME).type()).isEqualTo(Outcome.Type.NONE);
		verify(reports, never()).approveReportPublication(any(), any(), any());
	}

	@Test
	void reviewSummaryIsProducedOnceWithCountsAndEarliestApprovalTime() {
		properties.setEnabled(true);
		MonthlyReportRun run = run("2026-11");
		assertThat(approvals.markReviewNotified(REVIEWED_AT)).isEmpty(); // 아직 생성 중

		run.reviewed();
		when(drafts.countByRunIdAndState(run.getId(), MonthlyReportDraft.State.PREPARED)).thenReturn(1400L);
		when(drafts.countByRunIdAndState(run.getId(), MonthlyReportDraft.State.SKIPPED)).thenReturn(49L);

		ReviewSummary summary = approvals.markReviewNotified(REVIEWED_AT).orElseThrow();

		assertThat(summary.yearMonth()).isEqualTo("2026-11");
		assertThat(summary.count(MonthlyReportDraft.State.PREPARED)).isEqualTo(1400);
		assertThat(summary.count(MonthlyReportDraft.State.SKIPPED)).isEqualTo(49);
		assertThat(summary.count(MonthlyReportDraft.State.FAILED)).isZero();
		assertThat(summary.held()).isFalse();
		assertThat(summary.approvalAt()).isEqualTo(APPROVAL_TIME);
		assertThat(run.getReviewNotifiedAt()).isEqualTo(REVIEWED_AT);
		assertThat(approvals.markReviewNotified(REVIEWED_AT.plusSeconds(300))).isEmpty();
	}

	@Test
	void reviewSummaryAfterApprovalTimePromisesReviewMinutes() {
		properties.setEnabled(true);
		run("2026-11").reviewed();
		Instant late = Instant.parse("2026-12-01T04:00:00Z"); // 13:00 KST 에야 초안이 끝났다

		ReviewSummary summary = approvals.markReviewNotified(late).orElseThrow();

		assertThat(summary.approvalAt()).isEqualTo(late.plusSeconds(30 * 60));
	}

	@Test
	void propertiesRejectInvertedTimes() {
		try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
			assertThat(factory.getValidator().validate(properties)).isEmpty();
			properties.setPushTime(properties.getApprovalTime());
			assertThat(factory.getValidator().validate(properties)).isNotEmpty();
			properties.setPushTime(properties.getLatestPushTime().plusMinutes(1));
			assertThat(factory.getValidator().validate(properties)).isNotEmpty();
		}
	}
}

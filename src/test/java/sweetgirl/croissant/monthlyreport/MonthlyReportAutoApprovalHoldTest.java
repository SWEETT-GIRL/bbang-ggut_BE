package sweetgirl.croissant.monthlyreport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import sweetgirl.croissant.global.exception.CustomException;
import sweetgirl.croissant.monthlyreport.admin.dto.MonthlyReportRunResponse;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportDraftRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAdminCommandService;
import sweetgirl.croissant.monthlyreport.code.MonthlyReportErrorCode;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportTargetReader;

class MonthlyReportAutoApprovalHoldTest {
	private final MonthlyReportRunRepository runs = mock(MonthlyReportRunRepository.class);
	private final MonthlyReportAdminCommandService reports = new MonthlyReportAdminCommandService(runs,
		mock(MonthlyReportDraftRepository.class), mock(MonthlyReportTargetReader.class));

	private MonthlyReportRun lockedRun() {
		MonthlyReportRun run = MonthlyReportRun.create("2026-11", "v1");
		when(runs.lock(run.getId())).thenReturn(Optional.of(run));
		return run;
	}

	@Test
	void holdMarksRunAndRepeatingKeepsFirstHold() {
		MonthlyReportRun run = lockedRun();
		run.reviewed();

		MonthlyReportRunResponse first = reports.holdAutoApproval("2026-11", run.getId());
		Instant heldAt = run.getAutoApprovalHeldAt();
		MonthlyReportRunResponse second = reports.holdAutoApproval("2026-11", run.getId());

		assertThat(first.autoApprovalHoldReason()).isEqualTo(MonthlyReportRun.HoldReason.ADMIN);
		assertThat(first.autoApprovalHeldAt()).isNotNull();
		assertThat(second.autoApprovalHeldAt()).isEqualTo(heldAt);
		assertThat(run.isAutoApprovalHeld()).isTrue();
	}

	@Test
	void holdIsAllowedWhileDraftsAreStillPreparing() {
		MonthlyReportRun run = lockedRun();

		reports.holdAutoApproval("2026-11", run.getId());

		assertThat(run.isAutoApprovalHeld()).isTrue();
	}

	@Test
	void systemHoldReasonIsNotOverwrittenByAdminHold() {
		MonthlyReportRun run = lockedRun();
		run.holdAutoApproval(MonthlyReportRun.HoldReason.FAILED_DRAFTS, Instant.parse("2026-12-01T02:00:00Z"));

		MonthlyReportRunResponse response = reports.holdAutoApproval("2026-11", run.getId());

		assertThat(response.autoApprovalHoldReason()).isEqualTo(MonthlyReportRun.HoldReason.FAILED_DRAFTS);
	}

	@Test
	void holdAfterPublicationStartedConflicts() {
		MonthlyReportRun publishing = lockedRun();
		publishing.reviewed();
		publishing.approve(null);
		assertConflict(() -> reports.holdAutoApproval("2026-11", publishing.getId()));
		assertThat(publishing.isAutoApprovalHeld()).isFalse();

		MonthlyReportRun complete = lockedRun();
		complete.complete();
		assertConflict(() -> reports.holdAutoApproval("2026-11", complete.getId()));
	}

	@Test
	void holdForUnknownRunOrOtherMonthConflicts() {
		UUID unknown = UUID.randomUUID();
		when(runs.lock(unknown)).thenReturn(Optional.empty());
		assertConflict(() -> reports.holdAutoApproval("2026-11", unknown));

		MonthlyReportRun run = lockedRun();
		assertConflict(() -> reports.holdAutoApproval("2026-10", run.getId()));
		assertThat(run.isAutoApprovalHeld()).isFalse();
	}

	@Test
	void holdRejectsMalformedMonth() {
		assertThatThrownBy(() -> reports.holdAutoApproval("2026-13", UUID.randomUUID()))
			.isInstanceOfSatisfying(CustomException.class,
				error -> assertThat(error.getErrorCode()).isEqualTo(MonthlyReportErrorCode.INVALID_MONTH));
	}

	private void assertConflict(Runnable action) {
		assertThatThrownBy(action::run).isInstanceOfSatisfying(CustomException.class,
			error -> assertThat(error.getErrorCode()).isEqualTo(MonthlyReportErrorCode.ADMIN_CONFLICT));
	}
}

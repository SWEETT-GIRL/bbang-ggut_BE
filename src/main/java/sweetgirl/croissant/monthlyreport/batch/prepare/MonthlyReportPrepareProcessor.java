package sweetgirl.croissant.monthlyreport.batch.prepare;

import java.util.UUID;

import org.springframework.batch.infrastructure.item.ItemProcessor;

import sweetgirl.croissant.global.exception.CustomException;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportPreparation;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportFailureLogger;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportGenerationService.Prepared;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportPayloadCodec;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportTargetReader;

/**
 * 회원 한 명의 보고서를 계산한다. 계산은 {@link MonthlyReportPreparation} 이 자기 읽기 전용 트랜잭션에서 하므로,
 * 한 회원의 실패가 같은 묶음의 다른 회원이나 묶음 트랜잭션을 오염시키지 않는다.
 */
public class MonthlyReportPrepareProcessor implements ItemProcessor<PrepareTarget, PrepareOutcome> {
	private static final String UNKNOWN_FAILURE = "REPORT_OPERATION_FAILED";

	private final UUID runId;
	private final MonthlyReportRunRepository runs;
	private final MonthlyReportTargetReader targets;
	private final MonthlyReportPreparation preparation;
	private final MonthlyReportPayloadCodec codec;

	private String yearMonth;
	private String assetVersion;

	public MonthlyReportPrepareProcessor(UUID runId, MonthlyReportRunRepository runs,
			MonthlyReportTargetReader targets, MonthlyReportPreparation preparation,
			MonthlyReportPayloadCodec codec) {
		this.runId = runId;
		this.runs = runs;
		this.targets = targets;
		this.preparation = preparation;
		this.codec = codec;
	}

	@Override
	public PrepareOutcome process(PrepareTarget target) {
		loadRunOnce();
		long memberId = target.memberId();
		if (!targets.isEligible(memberId, yearMonth)) {
			return PrepareOutcome.skipped(target);
		}
		try {
			Prepared prepared = preparation.prepare(memberId, yearMonth, assetVersion);
			return PrepareOutcome.prepared(target, codec.write(prepared.report(), memberId, yearMonth),
				prepared.metrics().toString(), prepared.generatedAt());
		} catch (RuntimeException exception) {
			MonthlyReportFailureLogger.logFailure(runId, memberId, null, "prepare", exception);
			return PrepareOutcome.failed(target, exception instanceof CustomException custom
				? custom.getErrorCode().getCode() : UNKNOWN_FAILURE);
		}
	}

	private void loadRunOnce() {
		if (yearMonth != null) {
			return;
		}
		MonthlyReportRun run = runs.findById(runId)
			.orElseThrow(() -> new IllegalStateException("월간 보고서 작업이 없습니다 runId=" + runId));
		yearMonth = run.getYearMonth();
		assetVersion = run.getAssetVersion();
	}
}

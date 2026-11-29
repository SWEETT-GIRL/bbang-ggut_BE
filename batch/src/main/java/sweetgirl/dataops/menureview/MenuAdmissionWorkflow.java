package sweetgirl.dataops.menureview;

import java.util.Map;

import sweetgirl.dataops.menureview.MenuAdmissionAgent.Evidence;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Field;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Verdict;

public final class MenuAdmissionWorkflow {
	private final MenuAdmissionModels models;

	public MenuAdmissionWorkflow(MenuAdmissionModels models) {
		this.models = models;
	}

	public Decision judge(Evidence original, Evidence alternative) {
		if (MenuAdmissionAgent.nameAndGroupConflict(original)
				|| (alternative != null && MenuAdmissionAgent.nameAndGroupConflict(alternative))) {
			return Decision.hold("MENU_ADMISSION_EVIDENCE_CONFLICT");
		}

		UsageCollector usage = new UsageCollector();
		try {
			Verdict first = models.classify(original, usage);
			if (first != Verdict.HOLD) {
				return new Decision(first, "MENU_ADMISSION_JEV", usage.snapshot(), null);
			}
			if (!addsEvidence(original, alternative)) {
				return new Decision(Verdict.HOLD, "MENU_ADMISSION_EVIDENCE_MISSING", usage.snapshot(), null);
			}
			MenuAdmissionModels.Citation result = models.rejudge(original, alternative, usage);
			Map<Field, String> fields = ("ORIGINAL".equals(result.source()) ? original : alternative).fields();
			if (!MenuAdmissionAgent.valid(result.answer(), fields)) {
				return new Decision(Verdict.HOLD, "MENU_ADMISSION_INVALID_EVIDENCE", usage.snapshot(), null);
			}
			return new Decision(result.answer().verdict(), "MENU_ADMISSION_CLAUDE", usage.snapshot(), result);
		} catch (MenuAdmissionModels.CallFailure failure) {
			return new Decision(Verdict.HOLD, failure.code(), usage.snapshot(), null);
		}
	}

	private boolean addsEvidence(Evidence original, Evidence alternative) {
		if (alternative == null) return false;
		return distinct(alternative.groupName(), original.groupName())
			|| distinct(alternative.description(), original.description());
	}

	private boolean distinct(String candidate, String original) {
		return candidate != null && !candidate.isBlank()
			&& (original == null || !candidate.strip().equals(original.strip()));
	}

	public record Usage(int jevCalls, int jevInput, int jevOutput, int claudeCalls,
			int claudeInput, int claudeOutput, int evidenceReads) {}

	public record Decision(Verdict verdict, String reason, Usage usage, MenuAdmissionModels.Citation citation) {
		public static Decision hold(String reason) {
			return new Decision(Verdict.HOLD, reason, new Usage(0, 0, 0, 0, 0, 0, 0), null);
		}
	}

	static final class UsageCollector {
		int jevCalls;
		int jevInput;
		int jevOutput;
		int claudeCalls;
		int claudeInput;
		int claudeOutput;
		int evidenceReads;

		Usage snapshot() {
			return new Usage(jevCalls, jevInput, jevOutput, claudeCalls, claudeInput, claudeOutput, evidenceReads);
		}
	}
}

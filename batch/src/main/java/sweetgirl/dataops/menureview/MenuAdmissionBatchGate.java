package sweetgirl.dataops.menureview;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import sweetgirl.dataops.menureview.MenuAdmissionAgent.Evidence;
import sweetgirl.dataops.menureview.MenuAdmissionWorkflow.Decision;
import sweetgirl.dataops.reconcile.enums.ProvenanceSource;
import sweetgirl.dataops.snapshot.parser.ParsedMenu;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "dataops.menu-admission.enabled", havingValue = "true")
public final class MenuAdmissionBatchGate {
	public static final long BUDGET_NANOS = Duration.ofSeconds(60).toNanos();
	private final MenuAdmissionWorkflow workflow;
	private final String version;

	public MenuAdmissionBatchGate(ObjectMapper mapper,
			@Value("${dataops.menu-admission.jev-key}") String jevKey,
			@Value("${dataops.menu-admission.claude-key}") String claudeKey,
			@Value("${dataops.menu-admission.jev-model}") String jevModel,
			@Value("${dataops.menu-admission.claude-model}") String claudeModel) {
		if (jevKey.isBlank() || claudeKey.isBlank()) throw new IllegalArgumentException("Menu admission API keys are required");
		workflow = new MenuAdmissionWorkflow(new MenuAdmissionModels(mapper, jevKey, claudeKey, jevModel, claudeModel));
		version = "menu-admission-tool-v1:" + jevModel + ":" + claudeModel;
	}

	public String version() {
		return version;
	}

	public Decision evaluate(ParsedMenu original, ParsedMenu alternative, long started) {
		if (System.nanoTime() - started >= BUDGET_NANOS || Thread.currentThread().isInterrupted()) {
			return Decision.hold("MENU_ADMISSION_BUDGET_EXCEEDED");
		}
		try {
			return workflow.judge(evidence(original), alternative == null ? null : evidence(alternative));
		} catch (IllegalArgumentException invalid) {
			return Decision.hold("MENU_ADMISSION_INVALID_INPUT");
		}
	}

	private Evidence evidence(ParsedMenu menu) {
		return new Evidence(menu.name(), menu.groupName(), menu.description());
	}

	public record Key(ProvenanceSource source, String proposedValue) {}
}

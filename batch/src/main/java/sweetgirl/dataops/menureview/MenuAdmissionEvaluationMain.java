package sweetgirl.dataops.menureview;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.web.client.RestClient;

import sweetgirl.croissant.external.anthropic.client.AnthropicLlmAdapter;
import sweetgirl.croissant.external.anthropic.config.AnthropicProperties;
import sweetgirl.croissant.external.anthropic.config.AnthropicRestClientConfig;
import sweetgirl.croissant.external.gemini.client.GeminiClient;
import sweetgirl.croissant.external.gemini.client.GeminiLlmAdapter;
import sweetgirl.croissant.external.gemini.config.GeminiProperties;
import sweetgirl.croissant.external.gemini.config.GeminiRestClientConfig;
import sweetgirl.croissant.external.llm.client.LlmClient;
import sweetgirl.croissant.external.llm.client.LlmClientRegistry;
import sweetgirl.croissant.external.llm.dto.LlmModelRef;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Evidence;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Result;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Status;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Verdict;
import sweetgirl.dataops.reconcile.policy.BeverageFilter;
import tools.jackson.databind.ObjectMapper;

public final class MenuAdmissionEvaluationMain {
	private MenuAdmissionEvaluationMain() {}

	public static void main(String[] args) throws IOException, NoSuchAlgorithmException {
		if (args.length < 1 || args.length > 2) {
			throw new IllegalArgumentException("Usage: MenuAdmissionEvaluationMain <cases.json> [provider:model]");
		}
		ObjectMapper json = new ObjectMapper();
		byte[] input = Files.readAllBytes(Path.of(args[0]));
		Sample[] samples = json.readValue(input, Sample[].class);
		String fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
		String model = args.length == 2 ? args[1] : null;
		Report report = evaluate(samples, fingerprint, model, model == null ? null : agent(LlmModelRef.parse(model), json));
		System.out.println(json.writerWithDefaultPrettyPrinter().writeValueAsString(report));
	}

	static Report evaluate(Sample[] samples, String fingerprint, String model, MenuAdmissionAgent agent) {
		validateSamples(samples);
		BeverageFilter rules = new BeverageFilter();
		List<Observation> observations = new ArrayList<>(samples.length);
		for (Sample sample : samples) {
			Evidence evidence = sample.evidence();
			Optional<String> exclusion = rules.newMenuExclusionReason(evidence.name(), evidence.groupName(), evidence.description());
			Verdict ruleVerdict = exclusion.isPresent() ? Verdict.EXCLUDE : Verdict.ADMIT;
			observations.add(new Observation(sample.id(), sample.expected(), ruleVerdict, exclusion.orElse(null),
				agent == null ? null : agent.judge(evidence)));
		}
		List<Verdict> expected = observations.stream().map(Observation::expected).toList();
		Metrics ruleMetrics = Metrics.count(expected, observations.stream().map(Observation::ruleVerdict).toList());
		Metrics modelMetrics = agent == null ? null
			: Metrics.count(expected, observations.stream().map(row -> row.modelResult().verdict()).toList());
		long modelErrors = observations.stream()
			.filter(row -> row.modelResult() != null && row.modelResult().status() == Status.MODEL_ERROR).count();
		long invalidResponses = observations.stream()
			.filter(row -> row.modelResult() != null && row.modelResult().status() == Status.INVALID_RESPONSE).count();
		long evidenceConflicts = observations.stream()
			.filter(row -> row.modelResult() != null && row.modelResult().status() == Status.EVIDENCE_CONFLICT).count();
		return new Report(MenuAdmissionAgent.POLICY_VERSION, fingerprint, model, ruleMetrics, modelMetrics, modelErrors, invalidResponses,
			evidenceConflicts, List.copyOf(observations));
	}

	private static void validateSamples(Sample[] samples) {
		if (samples == null || samples.length == 0 || samples.length > 100) {
			throw new IllegalArgumentException("평가 입력은 1~100건이어야 합니다");
		}
		Set<String> ids = new HashSet<>();
		for (Sample sample : samples) {
			if (sample == null || sample.id() == null || !sample.id().matches("[a-z0-9-]{1,80}")
					|| sample.evidence() == null || sample.expected() == null || !ids.add(sample.id())) {
				throw new IllegalArgumentException("평가 케이스에 유효한 고유 ID, 입력, 정답이 필요합니다");
			}
		}
	}

	private static MenuAdmissionAgent agent(LlmModelRef model, ObjectMapper json) {
		if (!model.model().matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}")) {
			throw new IllegalArgumentException("유효한 모델 ID가 필요합니다");
		}
		com.fasterxml.jackson.databind.ObjectMapper jackson = new com.fasterxml.jackson.databind.ObjectMapper();
		LlmClient adapter = switch (model.provider()) {
			case ANTHROPIC -> anthropic(jackson);
			case GEMINI -> gemini(jackson);
			default -> throw new IllegalArgumentException("메뉴 판정 평가는 Anthropic과 Gemini를 지원합니다");
		};
		return new MenuAdmissionAgent(new LlmClientRegistry(List.of(adapter)), model, json);
	}

	private static LlmClient anthropic(com.fasterxml.jackson.databind.ObjectMapper jackson) {
		String key = System.getenv("CLAUDE_API_KEY");
		if (key == null || key.isBlank()) key = System.getenv("ANTHROPIC_API_KEY");
		if (key == null || key.isBlank()) {
			throw new IllegalArgumentException("Claude 평가에는 CLAUDE_API_KEY 또는 ANTHROPIC_API_KEY가 필요합니다");
		}
		AnthropicProperties properties = new AnthropicProperties();
		properties.setKey(key);
		properties.setReadTimeout(Duration.ofSeconds(20));
		RestClient transport = new AnthropicRestClientConfig().anthropicRestClient(RestClient.builder(), properties);
		return new AnthropicLlmAdapter(transport, properties, jackson);
	}

	private static LlmClient gemini(com.fasterxml.jackson.databind.ObjectMapper jackson) {
		String key = System.getenv("GEMINI_API_KEY");
		if (key == null || key.isBlank()) {
			throw new IllegalArgumentException("모델 평가에는 GEMINI_API_KEY 환경변수가 필요합니다");
		}
		GeminiProperties properties = new GeminiProperties();
		properties.setKey(key);
		properties.setReadTimeout(Duration.ofSeconds(20));
		RestClient transport = new GeminiRestClientConfig().geminiRestClient(RestClient.builder(), properties);
		return new GeminiLlmAdapter(new GeminiClient(transport, properties, jackson), properties, jackson);
	}

	record Sample(String id, Evidence evidence, Verdict expected) {}
	record Observation(String id, Verdict expected, Verdict ruleVerdict, String ruleReason, Result modelResult) {}
	record Report(String policyVersion, String casesSha256, String model, Metrics rules, Metrics agent, long modelErrors,
			long invalidResponses, long evidenceConflicts,
			List<Observation> observations) {}
	record Metrics(int total, int correct, int falseAdmits, int falseExcludes, int ambiguousExcluded,
			int eligibleHeld, int held) {
		static Metrics count(List<Verdict> expected, List<Verdict> actual) {
			int correct = 0;
			int falseAdmits = 0;
			int falseExcludes = 0;
			int ambiguousExcluded = 0;
			int eligibleHeld = 0;
			int held = 0;
			for (int index = 0; index < expected.size(); index++) {
				Verdict truth = expected.get(index);
				Verdict result = actual.get(index);
				if (truth == result) correct++;
				if (truth != Verdict.ADMIT && result == Verdict.ADMIT) falseAdmits++;
				if (truth == Verdict.ADMIT && result == Verdict.EXCLUDE) falseExcludes++;
				if (truth == Verdict.HOLD && result == Verdict.EXCLUDE) ambiguousExcluded++;
				if (truth == Verdict.ADMIT && result == Verdict.HOLD) eligibleHeld++;
				if (result == Verdict.HOLD) held++;
			}
			return new Metrics(expected.size(), correct, falseAdmits, falseExcludes, ambiguousExcluded, eligibleHeld, held);
		}
	}
}

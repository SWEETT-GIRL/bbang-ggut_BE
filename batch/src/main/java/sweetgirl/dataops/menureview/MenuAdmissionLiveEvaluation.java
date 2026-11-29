package sweetgirl.dataops.menureview;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import sweetgirl.dataops.menureview.MenuAdmissionAgent.Evidence;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Verdict;
import sweetgirl.dataops.menureview.MenuAdmissionWorkflow.Decision;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public final class MenuAdmissionLiveEvaluation {
	private MenuAdmissionLiveEvaluation() {}

	public static void main(String[] args) throws Exception {
		if (args.length != 2) {
			throw new IllegalArgumentException("Usage: MenuAdmissionLiveEvaluation <cases.json> <alternative-evidence.json>");
		}
		ObjectMapper json = new ObjectMapper();
		byte[] input = Files.readAllBytes(Path.of(args[0]));
		byte[] supplemental = Files.readAllBytes(Path.of(args[1]));
		Sample[] cases = json.readValue(input, Sample[].class);
		JsonNode alternatives = json.readTree(supplemental);
		MenuAdmissionWorkflow workflow = new MenuAdmissionWorkflow(new MenuAdmissionModels(json,
			requireKey("TYPESAFE_API_KEY"), requireKey("CLAUDE_API_KEY"), "jev-1.14.0", "claude-haiku-4-5-20251001"));
		List<Result> results = new ArrayList<>();
		for (Sample sample : cases) {
			JsonNode extra = alternatives.get(sample.id());
			Evidence alternate = extra == null ? null : json.treeToValue(extra, Evidence.class);
			Decision decision = workflow.judge(sample.evidence(), alternate);
			results.add(new Result(sample.id(), sample.expected(), alternate != null, decision));
		}
		System.out.println(json.writerWithDefaultPrettyPrinter().writeValueAsString(
			new Report(sha256(input), sha256(supplemental), results)));
	}

	private static String requireKey(String name) {
		String value = System.getenv(name);
		if (value == null || value.isBlank()) throw new IllegalStateException(name + " is required");
		return value;
	}

	private static String sha256(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}

	record Sample(String id, Evidence evidence, Verdict expected) {}
	record Result(String id, Verdict expected, boolean alternateProvided, Decision decision) {}
	record Report(String casesSha256, String supplementSha256, List<Result> results) {}
}

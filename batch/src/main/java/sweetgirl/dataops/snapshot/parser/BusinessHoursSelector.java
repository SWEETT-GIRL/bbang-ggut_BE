package sweetgirl.dataops.snapshot.parser;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

public final class BusinessHoursSelector {

	private static final int MAX_REFERENCE_DEPTH = 8;
	private static final String CAFE = "카페";
	private static final String MUSIC_HALL = "뮤직홀";

	private BusinessHoursSelector() {
	}

	public static Selection select(JsonNode payload, JsonNode container) {
		Objects.requireNonNull(payload);
		Objects.requireNonNull(container);
		Resolution resolvedContainer = resolve(payload, container);
		if (!resolvedContainer.resolved()) return missing(Status.UNRESOLVED_REFERENCE);
		JsonNode blocks = resolvedContainer.node();
		if (blocks.isMissingNode() || blocks.isNull() || (blocks.isArray() && blocks.isEmpty())) {
			return missing(Status.ABSENT);
		}
		if (!blocks.isArray()) return missing(Status.INVALID);

		JsonNode selected = MissingNode.getInstance();
		int cafeCount = 0;
		for (JsonNode candidate : blocks) {
			Resolution resolvedBlock = resolve(payload, candidate);
			if (!resolvedBlock.resolved()) return missing(Status.UNRESOLVED_REFERENCE);
			JsonNode block = resolvedBlock.node();
			if (!block.isObject()) return missing(Status.INVALID);
			if (blocks.size() == 1) return new Selection(block, Status.SINGLE);
			// 이름 없는 블록을 카페가 아니라고 추정하지 않는다.
			JsonNode name = block.path("name");
			if (!name.isString() || normalized(name.asString()).isBlank()) return missing(Status.AMBIGUOUS);
			String blockName = normalized(name.asString());
			if (CAFE.equals(blockName)) {
				selected = block;
				cafeCount++;
			} else if (!MUSIC_HALL.equals(blockName)) {
				// 별도 빵 판매 시간일 수 있으므로 확인되지 않은 이름은 자동 제외하지 않는다.
				return missing(Status.AMBIGUOUS);
			}
		}
		return cafeCount == 1 ? new Selection(selected, Status.CAFE) : missing(Status.AMBIGUOUS);
	}

	private static String normalized(String name) {
		return Normalizer.normalize(name, Normalizer.Form.NFKC).strip();
	}

	private static Selection missing(Status status) {
		return new Selection(MissingNode.getInstance(), status);
	}

	private static Resolution resolve(JsonNode payload, JsonNode candidate) {
		Set<String> visited = new HashSet<>();
		JsonNode current = candidate;
		while (current.isObject() && current.has("__ref")) {
			JsonNode reference = current.path("__ref");
			if (!reference.isString()) return new Resolution(MissingNode.getInstance(), false);
			String key = reference.asString();
			if (visited.size() >= MAX_REFERENCE_DEPTH || !visited.add(key) || !payload.has(key)) {
				return new Resolution(MissingNode.getInstance(), false);
			}
			current = payload.path(key);
		}
		return new Resolution(current, true);
	}

	public enum Status {
		ABSENT, SINGLE, CAFE, AMBIGUOUS, INVALID, UNRESOLVED_REFERENCE
	}

	public record Selection(JsonNode block, Status status) {
		public boolean selected() {
			return status == Status.SINGLE || status == Status.CAFE;
		}
	}

	private record Resolution(JsonNode node, boolean resolved) {
	}
}

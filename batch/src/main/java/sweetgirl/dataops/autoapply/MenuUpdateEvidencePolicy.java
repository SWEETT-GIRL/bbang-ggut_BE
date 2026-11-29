package sweetgirl.dataops.autoapply;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Optional;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import sweetgirl.dataops.reconcile.enums.ProvenanceSource;
import sweetgirl.dataops.reconcile.policy.BeverageFilter;
import sweetgirl.dataops.reconcile.service.ReconcileService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 현재 관측의 메뉴 근거만 검증한다. 출처 등록·보호 정책은 별도로 통과해야 한다. */
@Component
@RequiredArgsConstructor
public class MenuUpdateEvidencePolicy {

	private final ObjectMapper mapper;
	private final BeverageFilter menuFilter = new BeverageFilter();
	private final MenuCompositionPolicy composition = new MenuCompositionPolicy();

	public void verify(AutomaticCandidate candidate, JsonNode payload, String externalId,
			String currentMenuName, String registeredSourceMenuId) {
		if (candidate.source() != ProvenanceSource.BAEMIN
			|| !candidate.target().matches("menu\\.\\d+\\.(price|description)")) return;
		String key = ReconcileService.menuKey(currentMenuName);
		if (key.isBlank()) hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
		JsonNode root = placeRoot(payload, externalId);
		JsonNode baemin = resolve(payload, root.path("baemin"));
		if (!"PlaceDetail_BaeminData".equals(text(baemin.path("__typename")).orElse("")))
			hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		JsonNode menus = resolve(payload, baemin.path("menus"));
		if (!menus.isArray()) hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		List<JsonNode> matches = new ArrayList<>();
		Set<String> rootIds = new HashSet<>();
		Map<String, Integer> sourceMenuIdCounts = new HashMap<>();
		for (JsonNode menuReference : menus) {
			JsonNode menu = resolve(payload, menuReference);
			verifyMenuShape(menu);
			if (!rootIds.add(text(menu.path("id")).orElse(""))) hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
			text(menu.path("menuId")).ifPresent(sourceMenuId -> sourceMenuIdCounts.merge(sourceMenuId, 1, Integer::sum));
			if (key.equals(ReconcileService.menuKey(text(menu.path("name")).orElse("")))) matches.add(menu);
		}
		if (matches.size() != 1) hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
		JsonNode selected = matches.get(0);
		verifyMenuSource(selected);
		// id는 Apollo 엔티티 식별자이며, 갱신 기준으로 등록한 배민 메뉴 식별자는 menuId다.
		String sourceMenuId = text(selected.path("menuId")).orElse("");
		if (sourceMenuId.isBlank()
			|| sourceMenuIdCounts.getOrDefault(sourceMenuId, 0) != 1
			|| registeredSourceMenuId != null && !sourceMenuId.equals(registeredSourceMenuId))
			hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
		Set<String> groups = groupsFor(payload, baemin, selected, key);
		String name = text(selected.path("name")).orElse("");
		String description = text(selected.path("desc")).orElse("");
		if (composition.isMixed(name, description, groups)) hold(AutomaticApplyException.Reason.MIXED_MENU_SET_REVIEW_REQUIRED);
		for (String group : groups.isEmpty() ? Set.of("") : groups) {
			if (menuFilter.isExcluded(name, group)) {
				String evidence = (name + " " + group).toLowerCase(Locale.ROOT);
				hold(composition.hasDrink(evidence) ? AutomaticApplyException.Reason.MENU_BEVERAGE_REVIEW_REQUIRED
					: AutomaticApplyException.Reason.MENU_POLICY_REVIEW_REQUIRED);
			}
		}
		verifyValue(candidate, selected);
	}

	public record ExclusionEvidence(String reason, List<MenuEvidence> menus) {}
	public record MenuEvidence(String apolloId, String sourceMenuId, String name, String description,
			String price, String group, boolean inRoot, String rule) {}

	record MenuOccurrence(JsonNode menu, String groupName, boolean inRoot) {}

	public Optional<ExclusionEvidence> exclusion(AutomaticCandidate candidate, JsonNode payload,
			String externalId, String currentMenuName) {
		if (candidate.source() != ProvenanceSource.BAEMIN
			|| !candidate.target().matches("menu\\.\\d+\\.(price|description)")) return Optional.empty();
		String key = ReconcileService.menuKey(currentMenuName);
		JsonNode root = placeRoot(payload, externalId);
		JsonNode baemin = resolve(payload, root.path("baemin"));
		if (!"PlaceDetail_BaeminData".equals(text(baemin.path("__typename")).orElse("")))
			hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		List<MenuOccurrence> occurrences = rootOccurrences(payload, baemin);
		List<MenuOccurrence> selected = occurrences.stream().filter(item -> hasMenuKey(item.menu(), key)).toList();
		if (selected.size() != 1) return Optional.empty();
		occurrences.addAll(groupOccurrences(payload, baemin));
		if (!hasConsistentIdentities(occurrences, key)) return Optional.empty();
		Optional<ExclusionEvidence> decision = classifyOccurrences(occurrences, key);
		if (decision.isPresent()) verifyValue(candidate, selected.get(0).menu());
		return decision;
	}

	private List<MenuOccurrence> rootOccurrences(JsonNode payload, JsonNode baemin) {
		JsonNode menus = resolve(payload, baemin.path("menus"));
		if (!menus.isArray()) hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		List<MenuOccurrence> occurrences = new ArrayList<>();
		for (JsonNode reference : menus) {
			JsonNode menu = resolve(payload, reference);
			verifyMenuShape(menu);
			occurrences.add(new MenuOccurrence(menu, "", true));
		}
		return occurrences;
	}

	private List<MenuOccurrence> groupOccurrences(JsonNode payload, JsonNode baemin) {
		JsonNode groups = resolve(payload, baemin.path("menuGroups"));
		if (!groups.isArray() && !groups.isNull() && !groups.isMissingNode())
			hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		List<MenuOccurrence> occurrences = new ArrayList<>();
		for (JsonNode reference : groups) {
			JsonNode group = resolve(payload, reference);
			JsonNode members = resolve(payload, group.path("menus"));
			if (!"PlaceDetail_BaeminMenuGroup".equals(text(group.path("__typename")).orElse(""))
				|| !group.path("name").isString() || !members.isArray()) hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
			for (JsonNode member : members) {
				JsonNode menu = resolve(payload, member);
				verifyMenuShape(menu);
				occurrences.add(new MenuOccurrence(menu, group.path("name").asString(), false));
			}
		}
		return occurrences;
	}

	private boolean hasConsistentIdentities(List<MenuOccurrence> occurrences, String key) {
		Set<String> ids = new HashSet<>();
		Set<String> sourceIds = new HashSet<>();
		for (MenuOccurrence occurrence : occurrences) {
			JsonNode menu = occurrence.menu();
			if (!hasMenuKey(menu, key)) continue;
			verifyMenuSource(menu);
			String sourceId = text(menu.path("menuId")).orElse("");
			if (sourceId.isBlank()) return false;
			ids.add(menu.path("id").asString());
			sourceIds.add(sourceId);
		}
		for (MenuOccurrence occurrence : occurrences) {
			JsonNode menu = occurrence.menu();
			if (!hasMenuKey(menu, key)
				&& (ids.contains(menu.path("id").asString()) || sourceIds.contains(text(menu.path("menuId")).orElse("")))) return false;
		}
		return true;
	}

	private Optional<ExclusionEvidence> classifyOccurrences(List<MenuOccurrence> occurrences, String key) {
		List<MenuEvidence> evidence = new ArrayList<>();
		Set<String> reasons = new HashSet<>();
		for (MenuOccurrence occurrence : occurrences) {
			JsonNode menu = occurrence.menu();
			if (!hasMenuKey(menu, key)) continue;
			String name = menu.path("name").asString();
			String description = text(menu.path("desc")).orElse("");
			boolean mixed = composition.isMixed(name, description, Set.of());
			Optional<String> rule = mixed ? Optional.of("EXPLICIT_BAKERY_DRINK_COMPOSITION") : menuFilter.clearBeverageReason(name, description);
			if (rule.isEmpty()) return Optional.empty();
			reasons.add(mixed ? "MIXED_MENU_SET_EXCLUDED" : "BEVERAGE_MENU_EXCLUDED");
			evidence.add(new MenuEvidence(menu.path("id").asString(), menu.path("menuId").asString(),
				name, description, text(menu.path("price")).orElse(""), occurrence.groupName(), occurrence.inRoot(), rule.get()));
		}
		return reasons.size() == 1 ? Optional.of(new ExclusionEvidence(reasons.iterator().next(), List.copyOf(evidence))) : Optional.empty();
	}

	private boolean hasMenuKey(JsonNode menu, String key) {
		return key.equals(ReconcileService.menuKey(menu.path("name").asString()));
	}

	private JsonNode placeRoot(JsonNode payload, String externalId) {
		if (payload == null || !payload.isObject() || externalId == null || externalId.isBlank())
			hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
		List<JsonNode> roots = new ArrayList<>();
		for (Map.Entry<String, JsonNode> entry : payload.path("ROOT_QUERY").properties()) {
			String key = entry.getKey();
			if (!key.startsWith("placeDetail(")) continue;
			if (!key.endsWith(")")) hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
			JsonNode arguments = json(key.substring("placeDetail(".length(), key.length() - 1));
			JsonNode input = arguments.has("input") ? arguments.path("input") : arguments;
			if (!externalId.equals(text(input.path("id")).orElse(""))) hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
			roots.add(resolve(payload, entry.getValue()));
		}
		if (roots.size() != 1) hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
		JsonNode root = roots.get(0);
		if (!root.isObject()) hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		verifyPlaceId(root, externalId);
		JsonNode base = resolve(payload, root.path("base"));
		if (!base.isNull() && !base.isMissingNode()) verifyBaseId(base, externalId);
		int baseCount = 0;
		for (Map.Entry<String, JsonNode> entry : payload.properties()) {
			if (!entry.getKey().startsWith("PlaceDetailBase")) continue;
			baseCount++;
			verifyBaseId(resolve(payload, entry.getValue()), externalId);
		}
		if (baseCount != 1) hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
		return root;
	}

	private void verifyBaseId(JsonNode node, String externalId) {
		if (!node.isObject() || !externalId.equals(text(node.path("id")).orElse("")))
			hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
	}

	private void verifyPlaceId(JsonNode node, String externalId) {
		if (node.has("id") && !externalId.equals(text(node.path("id")).orElse("")))
			hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
	}

	private Set<String> groupsFor(JsonNode payload, JsonNode baemin, JsonNode selected, String key) {
		JsonNode groups = resolve(payload, baemin.path("menuGroups"));
		if (groups.isMissingNode() || groups.isNull()) return Set.of();
		if (!groups.isArray()) hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		Set<String> names = new HashSet<>();
		for (JsonNode entry : groups) {
			JsonNode group = resolve(payload, entry);
			JsonNode members = resolve(payload, group.path("menus"));
			if (!"PlaceDetail_BaeminMenuGroup".equals(text(group.path("__typename")).orElse(""))
				|| !group.path("name").isString() || !members.isArray())
				hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
			for (JsonNode member : members) {
				JsonNode menu = resolve(payload, member);
				verifyMenuShape(menu);
				boolean sameName = key.equals(ReconcileService.menuKey(text(menu.path("name")).orElse("")));
				boolean sameId = selected.path("id").equals(menu.path("id"));
				boolean sameSourceMenuId = text(selected.path("menuId")).equals(text(menu.path("menuId")));
				if (!sameName && !sameId && !sameSourceMenuId) continue;
				if (!sameName || !sameId || !sameSourceMenuId)
					hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
				verifyMenuSource(menu);
				for (String field : List.of("price", "desc")) {
					if (!selected.path(field).equals(menu.path(field)))
						hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
				}
				names.add(group.path("name").asString());
			}
		}
		return names;
	}

	private void verifyMenuSource(JsonNode menu) {
		if (!"baemin".equals(text(menu.path("source")).orElse(""))) hold(AutomaticApplyException.Reason.SOURCE_CONFLICT);
	}

	private void verifyMenuShape(JsonNode menu) {
		if (!"PlaceDetail_BaeminMenu".equals(text(menu.path("__typename")).orElse(""))
			|| text(menu.path("id")).orElse("").isBlank()
			|| !menu.path("name").isString() || menu.path("name").asString().isBlank())
			hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		for (String field : List.of("price", "desc")) {
			JsonNode value = menu.path(field);
			if (!value.isMissingNode() && !value.isNull() && !value.isString()
				&& !(field.equals("price") && value.isIntegralNumber()))
				hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		}
	}

	private void verifyValue(AutomaticCandidate candidate, JsonNode menu) {
		JsonNode value = json(candidate.newValue());
		if (candidate.target().endsWith(".price")) {
			String price = text(menu.path("price")).orElse("");
			if (!price.matches("\\d{1,9}") || !value.isIntegralNumber()
				|| !value.canConvertToInt() || value.asInt() != Integer.parseInt(price))
				hold(AutomaticApplyException.Reason.CANDIDATE_CONFLICT);
		} else {
			String description = text(menu.path("desc")).orElse("");
			String normalized = description.replaceAll("\\s+", " ").trim();
			if (normalized.length() > 255) normalized = normalized.substring(0, 255);
			if (normalized.isEmpty() || !value.isString() || !normalized.equals(value.asString()))
				hold(AutomaticApplyException.Reason.CANDIDATE_CONFLICT);
		}
	}

	private JsonNode resolve(JsonNode payload, JsonNode node) {
		Set<String> visited = new HashSet<>();
		while (node.isObject() && node.has("__ref")) {
			String reference = text(node.path("__ref")).orElseThrow(() -> new AutomaticApplyException.Hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED));
			if (visited.size() >= 8 || !visited.add(reference) || !payload.has(reference))
				hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
			node = payload.path(reference);
		}
		return node;
	}

	private JsonNode json(String value) {
		try { return mapper.readTree(value == null ? "null" : value); }
		catch (RuntimeException malformed) { throw new AutomaticApplyException.Hold(AutomaticApplyException.Reason.INVALID_JSON); }
	}
	private Optional<String> text(JsonNode node) { return node.isString() || node.isIntegralNumber() ? Optional.of(node.asString()) : Optional.empty(); }
	private void hold(AutomaticApplyException.Reason reason) { throw new AutomaticApplyException.Hold(reason); }
}

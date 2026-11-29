package sweetgirl.dataops.autoapply;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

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

	private static final Pattern DRINK = Pattern.compile(
		"아메리카노|라떼|라테|라뗴|슈페너|슈패너|커피|에스프레소|카푸치노|콜드브루|스무디|에이드|주스|밀크티|coffee|latte|ade|smoothie|juice");
	private static final Pattern DESSERT = Pattern.compile("빵|도넛|도너츠|쿠키|마카롱|스콘|케이크|베이글|휘낭시에|크루아상");
	private final ObjectMapper mapper;
	private final BeverageFilter menuFilter = new BeverageFilter();

	public void verify(AutomaticCandidate candidate, JsonNode payload, String externalId,
			String currentMenuName, String registeredSourceMenuId) {
		if (candidate.source() != ProvenanceSource.BAEMIN
			|| !candidate.target().matches("menu\\.\\d+\\.(price|description)")) return;
		String key = ReconcileService.menuKey(currentMenuName);
		if (key.isBlank()) hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
		JsonNode root = placeRoot(payload, externalId);
		JsonNode baemin = resolve(payload, root.path("baemin"));
		if (!"PlaceDetail_BaeminData".equals(text(baemin.path("__typename"))))
			hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		JsonNode menus = resolve(payload, baemin.path("menus"));
		if (!menus.isArray()) hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		List<JsonNode> matches = new ArrayList<>();
		Set<String> rootIds = new HashSet<>();
		Map<String, Integer> sourceMenuIdCounts = new HashMap<>();
		for (JsonNode item : menus) {
			JsonNode menu = resolve(payload, item);
			verifyMenuShape(menu);
			if (!rootIds.add(text(menu.path("id")))) hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
			String sourceMenuId = text(menu.path("menuId"));
			if (sourceMenuId != null) sourceMenuIdCounts.merge(sourceMenuId, 1, Integer::sum);
			if (key.equals(ReconcileService.menuKey(text(menu.path("name"))))) matches.add(menu);
		}
		if (matches.size() != 1) hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
		JsonNode selected = matches.get(0);
		verifyMenuSource(selected);
		// id는 Apollo 엔티티 식별자이며, 갱신 기준으로 등록한 배민 메뉴 식별자는 menuId다.
		String sourceMenuId = text(selected.path("menuId"));
		if (sourceMenuId == null || sourceMenuId.isBlank()
			|| sourceMenuIdCounts.getOrDefault(sourceMenuId, 0) != 1
			|| registeredSourceMenuId != null && !sourceMenuId.equals(registeredSourceMenuId))
			hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
		Set<String> groups = groupsFor(payload, baemin, selected, key);
		String name = text(selected.path("name"));
		String description = text(selected.path("desc"));
		if (mixedSet(name, description, groups)) hold(AutomaticApplyException.Reason.MIXED_MENU_SET_REVIEW_REQUIRED);
		for (String group : groups.isEmpty() ? Set.of("") : groups) {
			if (menuFilter.isExcluded(name, group, description)) {
				String evidence = (name + " " + group + " " + (description == null ? "" : description)).toLowerCase(Locale.ROOT);
				hold(DRINK.matcher(evidence).find() ? AutomaticApplyException.Reason.MENU_BEVERAGE_REVIEW_REQUIRED
					: AutomaticApplyException.Reason.MENU_POLICY_REVIEW_REQUIRED);
			}
		}
		verifyValue(candidate, selected);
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
			if (!externalId.equals(text(input.path("id")))) hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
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
		if (!node.isObject() || !externalId.equals(text(node.path("id"))))
			hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
	}

	private void verifyPlaceId(JsonNode node, String externalId) {
		if (node.has("id") && !externalId.equals(text(node.path("id"))))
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
			if (!"PlaceDetail_BaeminMenuGroup".equals(text(group.path("__typename")))
				|| !group.path("name").isString() || !members.isArray())
				hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
			for (JsonNode member : members) {
				JsonNode menu = resolve(payload, member);
				verifyMenuShape(menu);
				boolean sameName = key.equals(ReconcileService.menuKey(text(menu.path("name"))));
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
		if (!"baemin".equals(text(menu.path("source")))) hold(AutomaticApplyException.Reason.SOURCE_CONFLICT);
	}

	private void verifyMenuShape(JsonNode menu) {
		if (!"PlaceDetail_BaeminMenu".equals(text(menu.path("__typename")))
			|| text(menu.path("id")) == null || text(menu.path("id")).isBlank()
			|| !menu.path("name").isString() || menu.path("name").asString().isBlank())
			hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		for (String field : List.of("price", "desc")) {
			JsonNode value = menu.path(field);
			if (!value.isMissingNode() && !value.isNull() && !value.isString()
				&& !(field.equals("price") && value.isIntegralNumber()))
				hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		}
	}

	private boolean mixedSet(String name, String description, Set<String> groups) {
		if (groups.stream().map(this::compact).anyMatch("베이커리&커피세트메뉴"::equals)) return true;
		if (!name.contains("세트") || description == null) return false;
		String[] components = description.toLowerCase(Locale.ROOT).split("[+&]");
		if (components.length < 2) return false;
		boolean dessert = false;
		boolean drink = false;
		for (String component : components) {
			boolean excluded = menuFilter.isExcluded(component.strip(), null);
			dessert |= DESSERT.matcher(component).find() && !excluded;
			drink |= DRINK.matcher(component).find() && excluded;
		}
		return dessert && drink;
	}

	private void verifyValue(AutomaticCandidate candidate, JsonNode menu) {
		JsonNode value = json(candidate.newValue());
		if (candidate.target().endsWith(".price")) {
			String price = text(menu.path("price"));
			if (price == null || !price.matches("\\d{1,9}") || !value.isIntegralNumber()
				|| !value.canConvertToInt() || value.asInt() != Integer.parseInt(price))
				hold(AutomaticApplyException.Reason.CANDIDATE_CONFLICT);
		} else {
			String description = text(menu.path("desc"));
			String normalized = description == null ? "" : description.replaceAll("\\s+", " ").trim();
			if (normalized.length() > 255) normalized = normalized.substring(0, 255);
			if (normalized.isEmpty() || !value.isString() || !normalized.equals(value.asString()))
				hold(AutomaticApplyException.Reason.CANDIDATE_CONFLICT);
		}
	}

	private JsonNode resolve(JsonNode payload, JsonNode node) {
		Set<String> visited = new HashSet<>();
		while (node.isObject() && node.has("__ref")) {
			String reference = text(node.path("__ref"));
			if (reference == null || visited.size() >= 8 || !visited.add(reference) || !payload.has(reference))
				hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
			node = payload.path(reference);
		}
		return node;
	}

	private JsonNode json(String value) {
		try { return mapper.readTree(value == null ? "null" : value); }
		catch (RuntimeException malformed) { throw new AutomaticApplyException.Hold(AutomaticApplyException.Reason.INVALID_JSON); }
	}
	private String text(JsonNode node) { return node.isString() || node.isIntegralNumber() ? node.asString() : null; }
	private String compact(String value) { return Normalizer.normalize(value, Normalizer.Form.NFKC).replaceAll("\\s+", "").toLowerCase(Locale.ROOT); }
	private void hold(AutomaticApplyException.Reason reason) { throw new AutomaticApplyException.Hold(reason); }
}

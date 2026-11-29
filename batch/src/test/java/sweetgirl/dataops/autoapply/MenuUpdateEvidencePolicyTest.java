package sweetgirl.dataops.autoapply;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import sweetgirl.dataops.reconcile.enums.ProvenanceSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

class MenuUpdateEvidencePolicyTest {

	private static final String ROOT_KEY = "placeDetail({\"input\":{\"id\":\"123\"}})";
	private final ObjectMapper mapper = new ObjectMapper();
	private final MenuUpdateEvidencePolicy policy = new MenuUpdateEvidencePolicy(mapper);

	@Test
	void 동일한_출처_ID의_현재_루트_가격만_허용하고_등록_여부는_별도_정책에_맡긴다() {
		ObjectNode payload = payload("초코마카롱(원형모양)", "마카롱", "달콤한 마카롱");
		JsonNode before = payload.deepCopy();
		for (String registration : new String[] {null, "vendor-menu-1"}) {
			assertThatCode(() -> policy.verify(price("3500"), payload, "123", "초코마카롱(원형모양) 3300원", registration))
				.doesNotThrowAnyException();
		}
		assertThat(payload).isEqualTo(before);
	}

	@Test
	void 원본_재고표시와_이름_공백은_판정층과_같은_키로_대응한다() {
		ObjectNode payload = payload("블루베리 마카롱 (남은수량2개)", "마카롱", "");
		assertThatCode(() -> policy.verify(price("3500"), payload, "123", "블루베리마카롱", "vendor-menu-1"))
			.doesNotThrowAnyException();
	}

	@Test
	void 동명_다른_ID가_그룹에_남으면_음료_정책보다_정체성_충돌을_먼저_알린다() {
		ObjectNode payload = payload("썸타는 베리(ONLY ICE)", "크림", "딸기 크림 라떼");
		ObjectNode outsider = menu(payload).deepCopy().put("id", "old-apollo-id").put("menuId", "old-vendor-id");
		((ArrayNode)group(payload).path("menus")).add(outsider);
		assertHold(payload, "썸타는 베리(ONLY ICE)", null, "MENU_SOURCE_ID_CONFLICT");
	}

	@Test
	void 이름이_같아도_등록_ID가_다르거나_현재_출처_ID가_없으면_갱신하지_않는다() {
		ObjectNode payload = payload("소금빵", "빵", "");
		assertHold(payload, "소금빵", "different-vendor-id", "MENU_SOURCE_ID_CONFLICT");
		menu(payload).remove("menuId");
		assertHold(payload, "소금빵", null, "MENU_SOURCE_ID_CONFLICT");
	}

	@Test
	void 배민_목록에_있어도_메뉴의_실제_출처가_다르거나_없으면_보류한다() {
		ObjectNode otherSource = payload("소금빵", "빵", "");
		menu(otherSource).put("source", "naver");
		ObjectNode missingSource = payload("소금빵", "빵", "");
		menu(missingSource).remove("source");
		for (ObjectNode payload : List.of(otherSource, missingSource))
			assertHold(payload, "소금빵", "vendor-menu-1", "SOURCE_CONFLICT");
	}

	@Test
	void 같은_ID의_그룹_메뉴라도_가격이나_설명이_다르면_충돌로_보류한다() {
		for (String field : List.of("price", "desc")) {
			ObjectNode payload = payload("소금빵", "빵", "담백한 빵");
			ObjectNode conflicting = menu(payload).deepCopy();
			conflicting.put(field, field.equals("price") ? "3700" : "초콜릿 빵");
			group(payload).putArray("menus").add(conflicting);
			assertHold(payload, "소금빵", "vendor-menu-1", "MENU_SOURCE_ID_CONFLICT");
		}
	}

	@Test
	void 현재_루트의_동명_다른_ID와_같은_ID_중복도_모두_보류한다() {
		for (boolean sameId : List.of(true, false)) {
			ObjectNode payload = payload("소금빵", "빵", "");
			ObjectNode duplicate = menu(payload).deepCopy();
			if (!sameId) duplicate.put("id", "other-apollo-id").put("menuId", "other-vendor-id");
			((ArrayNode)payload.path("baemin").path("menus")).add(duplicate);
			assertHold(payload, "소금빵", null, "MENU_SOURCE_ID_CONFLICT");
		}
	}

	@Test
	void 선택한_출처_ID를_다른_이름의_루트_항목도_사용하면_보류한다() {
		ObjectNode payload = payload("소금빵", "빵", "");
		ObjectNode duplicate = menu(payload).deepCopy().put("id", "other-apollo-id").put("name", "마카롱");
		((ArrayNode)payload.path("baemin").path("menus")).add(duplicate);
		assertHold(payload, "소금빵", "vendor-menu-1", "MENU_SOURCE_ID_CONFLICT");
	}

	@Test
	void 선택한_출처_ID를_다른_이름의_그룹_항목도_사용하면_보류한다() {
		ObjectNode payload = payload("소금빵", "빵", "");
		ObjectNode duplicate = menu(payload).deepCopy().put("id", "other-apollo-id").put("name", "마카롱");
		((ArrayNode)group(payload).path("menus")).add(duplicate);
		assertHold(payload, "소금빵", "vendor-menu-1", "MENU_SOURCE_ID_CONFLICT");
	}

	@Test
	void 무관한_메뉴끼리의_출처_ID_중복은_선택한_정상_메뉴를_막지_않는다() {
		ObjectNode payload = payload("소금빵", "빵", "");
		ArrayNode roots = (ArrayNode)payload.path("baemin").path("menus");
		ArrayNode members = (ArrayNode)group(payload).path("menus");
		for (String drink : List.of("아메리카노", "라떼")) {
			ObjectNode unrelated = menu(payload).deepCopy().put("id", "other-" + drink)
				.put("menuId", "other-vendor-id").put("name", drink);
			roots.add(unrelated);
			members.add(unrelated.deepCopy());
		}
		assertThatCode(() -> policy.verify(price("3500"), payload, "123", "소금빵", "vendor-menu-1"))
			.doesNotThrowAnyException();
	}

	@Test
	void 빵과_음료의_혼합_세트는_갱신을_보류하고_디저트_세트는_유지한다() {
		assertHold(payload("[추천] 아메도넛세트", "베이커리&커피 세트메뉴", "도넛 + 아메리카노"),
			"[추천] 아메도넛세트", null, "MIXED_MENU_SET_REVIEW_REQUIRED");
		assertHold(payload("도넛세트", "추천", "도넛 + 아메리카노"),
			"도넛세트", "vendor-menu-1", "MIXED_MENU_SET_REVIEW_REQUIRED");
		for (String description : List.of("마카롱 + 쿠키", "마카롱 + 커피 쿠키")) {
			ObjectNode dessert = payload("마카롱세트", "마카롱", description);
			assertThatCode(() -> policy.verify(price("3500"), dessert, "123", "마카롱세트", "vendor-menu-1"))
				.doesNotThrowAnyException();
		}
	}

	@Test
	void 기존_음료는_이름과_그룹으로_판정하고_신규용_설명_추론을_적용하지_않는다() {
		ObjectNode existing = payload("시그니처", "디저트", "어울리는 음료는 라떼");
		assertThatCode(() -> policy.verify(price("3500"), existing, "123", "시그니처", null)).doesNotThrowAnyException();
		assertHold(payload("아메리카노", "COFFEE", ""), "아메리카노", "vendor-menu-1", "MENU_BEVERAGE_REVIEW_REQUIRED");
		assertHold(payload("포케", "식사", ""), "포케", null, "MENU_POLICY_REVIEW_REQUIRED");
	}

	@Test
	void 이름에_세트가_없어도_명시적인_빵과_음료_구성은_보류한다() {
		for (String description : List.of("마카롱 2개 + 아메리카노", "아메리카노 1잔, 도넛 1개", "도넛 1개/쥬스 1잔", "마카롱 & 쉐이크", "도넛 콤보 아이스티")) {
			assertHold(payload("초코마카롱", "마카롱", description), "초코마카롱", "vendor-menu-1", "MIXED_MENU_SET_REVIEW_REQUIRED");
		}
		for (String description : List.of("마카롱, 커피 쿠키", "마카롱 + 아메리카노 추천", "라떼와 어울리는 마카롱", "마카롱 + 쿠키")) {
			ObjectNode dessert = payload("초코마카롱", "마카롱", description);
			assertThatCode(() -> policy.verify(price("3500"), dessert, "123", "초코마카롱", "vendor-menu-1")).doesNotThrowAnyException();
		}
	}

	@Test
	void 이번_관측과_다른_가격이나_설명은_후보가_있어도_반영하지_않는다() {
		ObjectNode payload = payload("소금빵", "빵", "  겉은   바삭한 빵  ");
		assertThatThrownBy(() -> policy.verify(price("3600"), payload, "123", "소금빵", "vendor-menu-1"))
			.hasMessage("CANDIDATE_CONFLICT");
		AutomaticCandidate description = new AutomaticCandidate(7L, "menu.9.description", "null", "\"겉은 바삭한 빵\"", ProvenanceSource.BAEMIN);
		assertThatCode(() -> policy.verify(description, payload, "123", "소금빵", "vendor-menu-1"))
			.doesNotThrowAnyException();
		AutomaticCandidate wrong = new AutomaticCandidate(7L, "menu.9.description", "null", "\"다른 설명\"", ProvenanceSource.BAEMIN);
		assertThatThrownBy(() -> policy.verify(wrong, payload, "123", "소금빵", "vendor-menu-1"))
			.hasMessage("CANDIDATE_CONFLICT");
	}

	@Test
	void 다른_가게와_복수_루트는_원본_증거가_되지_않는다() {
		ObjectNode wrongRoot = payload("소금빵", "빵", "");
		ObjectNode query = (ObjectNode)wrongRoot.path("ROOT_QUERY");
		query.set("placeDetail({\"input\":{\"id\":\"999\"}})", query.remove(ROOT_KEY));
		ObjectNode wrongBase = payload("소금빵", "빵", "");
		((ObjectNode)wrongBase.path("PlaceDetailBase:123")).put("id", "999");
		ObjectNode duplicateRoot = payload("소금빵", "빵", "");
		((ObjectNode)duplicateRoot.path("ROOT_QUERY")).set("placeDetail({\"id\":\"123\"})", mapper.readTree("{\"__ref\":\"root\"}"));
		for (ObjectNode payload : List.of(wrongRoot, wrongBase, duplicateRoot))
			assertHold(payload, "소금빵", null, "MENU_SOURCE_ID_CONFLICT");
	}

	@Test
	void 요청_ID만_맞고_가게_기본정보의_ID가_없으면_등록_근거가_되지_않는다() {
		ObjectNode missingBase = payload("소금빵", "빵", "");
		missingBase.remove("PlaceDetailBase:123");
		ObjectNode missingId = payload("소금빵", "빵", "");
		((ObjectNode)missingId.path("PlaceDetailBase:123")).remove("id");
		for (ObjectNode payload : List.of(missingBase, missingId))
			assertHold(payload, "소금빵", null, "MENU_SOURCE_ID_CONFLICT");
	}

	@Test
	void 끊긴_참조와_순환_참조와_잘못된_필드_형식은_보류한다() {
		ObjectNode missing = payload("소금빵", "빵", "");
		missing.remove("menu");
		ObjectNode cycle = payload("소금빵", "빵", "");
		cycle.putObject("menu").put("__ref", "menu");
		ObjectNode invalid = payload("소금빵", "빵", "");
		menu(invalid).putObject("price");
		for (ObjectNode payload : List.of(missing, cycle, invalid))
			assertHold(payload, "소금빵", null, "STRUCTURE_CHANGED");
	}

	@Test
	void 신규_추가와_다른_출처는_기존_검증_흐름을_유지한다() {
		AutomaticCandidate added = new AutomaticCandidate(7L, "menu.add.test", null, "{}", ProvenanceSource.BAEMIN);
		AutomaticCandidate naver = new AutomaticCandidate(7L, "menu.9.price", "3300", "3500", ProvenanceSource.NAVER);
		for (AutomaticCandidate candidate : List.of(added, naver))
			assertThatCode(() -> policy.verify(candidate, mapper.readTree("null"), null, null, null)).doesNotThrowAnyException();
	}

	@Test
	void 이번_아덴_원본은_마카롱_가격만_허용하고_베리와_혼합세트는_사유를_분리한다() throws Exception {
		JsonNode fixture;
		try (InputStream input = getClass().getResourceAsStream("/dataops/menu-update-source-evidence.json")) {
			assertThat(input).isNotNull();
			fixture = mapper.readTree(input);
		}
		JsonNode before = fixture.deepCopy();
		Map<String, String> reasons = Map.of("berry", "MENU_SOURCE_ID_CONFLICT",
			"coffeeSet", "MIXED_MENU_SET_REVIEW_REQUIRED");
		for (Map.Entry<String, JsonNode> entry : fixture.path("menus").properties()) {
			JsonNode menu = entry.getValue();
			String field = menu.path("proposedField").asString();
			AutomaticCandidate candidate = new AutomaticCandidate(7L,
				"menu." + menu.path("menuId").asLong() + "." + field,
				menu.path(field).toString(), menu.path("proposedValue").toString(), ProvenanceSource.BAEMIN);
			for (String registration : new String[] {null, menu.path("sourceMenuId").asString()}) {
				if (reasons.containsKey(entry.getKey())) {
					assertThatThrownBy(() -> policy.verify(candidate, fixture.path("payload"), fixture.path("externalId").asString(),
						menu.path("name").asString(), registration)).hasMessage(reasons.get(entry.getKey()));
				} else {
					assertThatCode(() -> policy.verify(candidate, fixture.path("payload"), fixture.path("externalId").asString(),
						menu.path("name").asString(), registration)).doesNotThrowAnyException();
				}
			}
		}
		assertThat(fixture).isEqualTo(before);
	}

	@Test
	void 재료_설명과_실제_세트_구성을_공통_회귀_입력으로_구분한다() throws Exception {
		MenuCompositionPolicy composition = new MenuCompositionPolicy();
		try (InputStream input = getClass().getResourceAsStream("/dataops/menu-composition-cases.json")) {
			assertThat(input).isNotNull();
			for (JsonNode example : mapper.readTree(input)) {
				assertThat(composition.isMixed(example.path("name").asString(), example.path("description").asString(), java.util.Set.of()))
					.as(example.path("name").asString() + ": " + example.path("description").asString())
					.isEqualTo(example.path("mixed").asBoolean());
			}
		}
	}

	@Test
	void 실제_아덴_원본에서_베리는_두_ID_모두_음료이고_아메도넛은_명시적인_혼합세트다() throws Exception {
		try (InputStream input = getClass().getResourceAsStream("/dataops/menu-update-source-evidence.json")) {
			JsonNode fixture = mapper.readTree(input);
			JsonNode unchanged = fixture.deepCopy();
			for (Map.Entry<String, JsonNode> entry : fixture.path("menus").properties()) {
				JsonNode menu = entry.getValue();
				String field = menu.path("proposedField").asString();
				AutomaticCandidate candidate = new AutomaticCandidate(7, "menu." + menu.path("menuId").asLong() + "." + field,
					menu.path(field).toString(), menu.path("proposedValue").toString(), ProvenanceSource.BAEMIN);
				java.util.Optional<MenuUpdateEvidencePolicy.ExclusionEvidence> result = policy.exclusion(candidate,
					fixture.path("payload"), fixture.path("externalId").asString(), menu.path("name").asString());
				if (entry.getKey().equals("berry")) {
					assertThat(result).isPresent();
					assertThat(result.get().reason()).isEqualTo("BEVERAGE_MENU_EXCLUDED");
					assertThat(result.get().menus().stream().map(MenuUpdateEvidencePolicy.MenuEvidence::sourceMenuId).distinct()).hasSize(2);
					assertThat(result.get().menus()).allMatch(e -> e.rule().equals("DESCRIPTION_DRINK_END"));
				} else if (entry.getKey().equals("coffeeSet")) {
					assertThat(result.orElseThrow().reason()).isEqualTo("MIXED_MENU_SET_EXCLUDED");
					assertThat(result.get().menus()).allMatch(e -> e.description().equals("도넛 + 아메리카노"));
				} else assertThat(result).isEmpty();
			}
			assertThat(fixture).isEqualTo(unchanged);
		}
	}

	@Test
	void 같은_이름_원본_중_하나라도_분류가_모호하면_충돌을_자동_제외하지_않는다() {
		ObjectNode payload = payload("썸타는 베리", "SIGNATURE CREAM", "딸기 크림 라떼");
		ObjectNode alternative = menu(payload).deepCopy().put("id", "old-id").put("menuId", "old-source")
			.put("desc", "딸기 크림 디저트");
		((ArrayNode)group(payload).path("menus")).add(alternative);
		assertThat(policy.exclusion(price("3500"), payload, "123", "썸타는 베리")).isEmpty();
		assertHold(payload, "썸타는 베리", null, "MENU_SOURCE_ID_CONFLICT");
		alternative.put("desc", "딸기 슈페너");
		assertThat(policy.exclusion(price("3500"), payload, "123", "썸타는 베리")).isPresent();
		alternative.put("name", "마카롱").put("menuId", "vendor-menu-1");
		assertThat(policy.exclusion(price("3500"), payload, "123", "썸타는 베리")).isEmpty();
	}

	@Test
	void 원본_설명이_바뀌면_이전_제외_판정을_재사용하지_않는다() {
		ObjectNode payload = payload("썸타는 베리", "추천", "딸기 슈페너");
		assertThat(policy.exclusion(price("3500"), payload, "123", "썸타는 베리")).isPresent();
		menu(payload).put("desc", "딸기 크림 디저트");
		assertThat(policy.exclusion(price("3500"), payload, "123", "썸타는 베리")).isEmpty();
	}

	@Test
	void 빵과_재료_설명과_추천_음료_및_그룹명만으로는_갱신을_제외하지_않는다() {
		for (String name : List.of("버터바 말차", "커피 쿠키", "초코마카롱", "판나코타", "시그니처", "커피 크림", "코코아 파우더")) {
			ObjectNode payload = payload(name, "COFFEE", "함께 어울리는 음료는 라떼");
			assertThat(policy.exclusion(price("3500"), payload, "123", name)).as(name).isEmpty();
		}
		for (String description : List.of("쿠키 + 커피 크림", "도넛, 커피 파우더", "도넛 + 아메리카노 추천")) {
			ObjectNode payload = payload("도넛", "베이커리&커피 세트메뉴", description);
			assertThat(policy.exclusion(price("3500"), payload, "123", "도넛")).isEmpty();
		}
	}

	@Test
	void 제외도_현재_가게와_후보값과_원본_구조를_검증한다() {
		ObjectNode payload = payload("아메리카노", "COFFEE", "커피");
		assertThat(policy.exclusion(price("3500"), payload, "123", "아메리카노")).isPresent();
		assertThatThrownBy(() -> policy.exclusion(price("3600"), payload, "123", "아메리카노")).hasMessage("CANDIDATE_CONFLICT");
		assertThatThrownBy(() -> policy.exclusion(price("3500"), payload, "999", "아메리카노")).hasMessage("MENU_SOURCE_ID_CONFLICT");
		menu(payload).putObject("desc");
		assertThatThrownBy(() -> policy.exclusion(price("3500"), payload, "123", "아메리카노")).hasMessage("STRUCTURE_CHANGED");
	}

	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.ValueSource(strings = {
		"아메리카노(쿠키)", "아메리카노(머핀)", "아메리카노(판나코타)", "커피 머핀", "코코아 머핀",
		"와인 무화과 깜빠뉴", "커피 시나몬롤", "밀크티 크레이프", "라떼 수플레", "커피 브리오슈",
		"커피 피낭시에", "커피 쿠키", "커피번", "밀크티 스콘", "아메리카노(ICE)(쿠키)", "아메리카노 (ICE) 머핀"
	})
	void 사전에_없는_제품명과_괄호의_디저트_표기를_음료로_단정하지_않는다(String name) {
		ObjectNode payload = payload(name, "COFFEE", "아메리카노 향을 넣은 쿠키");
		assertThat(policy.exclusion(price("3500"), payload, "123", name)).as(name).isEmpty();
	}

	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.ValueSource(strings = {
		"아메리카노", "바닐라 라떼", "아메리카노 (ICE)", "아메리카노(HOT)", "아메리카노 (ICE/HOT)",
		"아메리카노 (ONLY ICE)", "아메리카노 ICE", "아메리카노 HOT L", "콜드브루 (500ml)"
	})
	void 음료_완제품명과_명확한_온도_크기_옵션은_제외할_수_있다(String name) {
		ObjectNode payload = payload(name, "COFFEE", "");
		assertThat(policy.exclusion(price("3500"), payload, "123", name).orElseThrow().reason())
			.isEqualTo("BEVERAGE_MENU_EXCLUDED");
	}

	private void assertHold(ObjectNode payload, String name, String registered, String reason) {
		assertThatThrownBy(() -> policy.verify(price("3500"), payload, "123", name, registered))
			.isInstanceOf(AutomaticApplyException.Hold.class).hasMessage(reason);
	}
	private AutomaticCandidate price(String value) { return new AutomaticCandidate(7L, "menu.9.price", "3300", value, ProvenanceSource.BAEMIN); }
	private ObjectNode menu(ObjectNode payload) { return (ObjectNode)payload.path("menu"); }
	private ObjectNode group(ObjectNode payload) { return (ObjectNode)payload.path("group"); }

	private ObjectNode payload(String name, String group, String description) {
		ObjectNode payload = mapper.createObjectNode();
		payload.putObject("PlaceDetailBase:123").put("id", "123");
		payload.putObject("ROOT_QUERY").putObject(ROOT_KEY).put("__ref", "root");
		payload.putObject("root").putObject("baemin").put("__ref", "baemin");
		ObjectNode baemin = payload.putObject("baemin").put("__typename", "PlaceDetail_BaeminData");
		baemin.putArray("menus").addObject().put("__ref", "menu");
		baemin.putArray("menuGroups").addObject().put("__ref", "group");
		payload.putObject("menu").put("__typename", "PlaceDetail_BaeminMenu").put("id", "apollo-1")
			.put("menuId", "vendor-menu-1").put("source", "baemin").put("name", name).put("price", "3500").put("desc", description);
		payload.putObject("group").put("__typename", "PlaceDetail_BaeminMenuGroup").put("name", group)
			.putArray("menus").addObject().put("__ref", "menu");
		return payload;
	}
}

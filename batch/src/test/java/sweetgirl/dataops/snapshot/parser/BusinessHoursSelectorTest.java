package sweetgirl.dataops.snapshot.parser;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

class BusinessHoursSelectorTest {

	private final ObjectMapper mapper = new ObjectMapper();

	@Test
	void 카페와_뮤직홀의_순서에_관계없이_카페의_영업시간을_선택한다() {
		ObjectNode payload = mapper.createObjectNode();
		JsonNode cafe = cafe();
		JsonNode musicHall = mapper.readTree("""
			{"name":"뮤직홀","businessHours":[
			 {"day":"매일","businessHours":{"start":"11:00","end":"20:00"}}]}
			""");
		for (ArrayNode blocks : List.of(mapper.createArrayNode().add(cafe).add(musicHall),
			mapper.createArrayNode().add(musicHall).add(cafe))) {
			BusinessHoursSelector.Selection selection = BusinessHoursSelector.select(payload, blocks);
			assertThat(selection.status()).isEqualTo(BusinessHoursSelector.Status.CAFE);
			assertThat(selection.block()).isEqualTo(cafe);
			List<BusinessHourRow> hours = new BusinessHoursParser().parse(selection.block().path("businessHours").toString());
			assertThat(hours).hasSize(7);
			assertThat(hours.get(0).openTime()).isEqualTo("10:00");
			assertThat(hours.get(0).closeTime()).isEqualTo("20:00");
			assertThat(hours.get(5).closeTime()).isEqualTo("21:00");
			assertThat(hours.get(6).closeTime()).isEqualTo("21:00");
			assertThat(selection.block().path("businessHours").path(5).path("lastOrderTimes").path(0).path("time").asString())
				.isEqualTo("20:30");
		}
	}

	@Test
	void 유일한_카페임을_확인할_수_없으면_시간을_선택하지_않는다() {
		List<String> ambiguous = List.of(
			"[{\"name\":\"카페\"},{\"name\":\" 카페 \"}]",
			"[{\"name\":\"식당\"},{\"name\":\"뮤직홀\"}]",
			"[{\"name\":\"카페\"},{}]",
			"[{\"name\":\"카페\"},{\"name\":null}]",
			"[{\"name\":\"카페\"},{\"name\":12}]",
			"[{\"name\":\"카페\"},{\"name\":\"　\"}]",
			"[{\"name\":\"카페 본관\"},{\"name\":\"카페 별관\"}]",
			"[{\"name\":\"Cafe\"},{\"name\":\"뮤직홀\"}]");
		for (String input : ambiguous) {
			BusinessHoursSelector.Selection selection = BusinessHoursSelector.select(mapper.createObjectNode(), mapper.readTree(input));
			assertThat(selection.status()).as(input).isEqualTo(BusinessHoursSelector.Status.AMBIGUOUS);
			assertThat(selection.selected()).as(input).isFalse();
			assertThat(selection.block().isMissingNode()).as(input).isTrue();
		}
	}

	@Test
	void 카페가_유일해도_확인되지_않은_다른_영업시간이_있으면_선택하지_않는다() {
		for (String siblingName : List.of("베이커리", "빵 판매시간", "식당", "임의이름", "뮤직홀 별관")) {
			ObjectNode sibling = mapper.createObjectNode().put("name", siblingName);
			sibling.putArray("businessHours").addObject().put("day", "매일")
				.putObject("businessHours").put("start", "09:00").put("end", "18:00");
			for (ArrayNode blocks : List.of(mapper.createArrayNode().add(cafe()).add(sibling),
				mapper.createArrayNode().add(sibling).add(cafe()),
				mapper.createArrayNode().add(cafe()).add(mapper.readTree("{\"name\":\"뮤직홀\"}")).add(sibling))) {
				BusinessHoursSelector.Selection selection = BusinessHoursSelector.select(mapper.createObjectNode(), blocks);
				assertThat(selection.status()).as(siblingName).isEqualTo(BusinessHoursSelector.Status.AMBIGUOUS);
				assertThat(selection.selected()).as(siblingName).isFalse();
				assertThat(selection.block().isMissingNode()).as(siblingName).isTrue();
			}
		}
	}

	@Test
	void 유니코드_정규화와_바깥_공백만_정리하고_정확한_카페_이름을_비교한다() {
		JsonNode blocks = mapper.readTree("""
			[{"name":"　카페 ","businessHours":[]},{"name":"뮤직홀","businessHours":[]}]
			""");
		assertThat(BusinessHoursSelector.select(mapper.createObjectNode(), blocks).status())
			.isEqualTo(BusinessHoursSelector.Status.CAFE);
		assertThat(BusinessHoursSelector.select(mapper.createObjectNode(), mapper.readTree("""
			[{"name":"카 페"},{"name":"뮤직홀"}]
			""")).selected()).isFalse();
	}

	@Test
	void 단일_블록과_미제공은_기존_동작을_유지한다() {
		for (String input : List.of("[{\"businessHours\":[],\"name\":null}]",
			"[{\"businessHours\":[],\"name\":\"베이커리\"}]", "[{\"businessHours\":[],\"name\":\"식당\"}]")) {
			JsonNode single = mapper.readTree(input);
			BusinessHoursSelector.Selection selection = BusinessHoursSelector.select(mapper.createObjectNode(), single);
			assertThat(selection.status()).as(input).isEqualTo(BusinessHoursSelector.Status.SINGLE);
			assertThat(selection.block()).as(input).isEqualTo(single.path(0));
		}
		for (JsonNode unavailable : List.of(mapper.readTree("null"), mapper.readTree("[]"), MissingNode.getInstance())) {
			assertThat(BusinessHoursSelector.select(mapper.createObjectNode(), unavailable).status())
				.isEqualTo(BusinessHoursSelector.Status.ABSENT);
		}
	}

	@Test
	void 컨테이너와_블록의_참조를_해소하되_원본을_수정하지_않는다() {
		ObjectNode payload = mapper.createObjectNode();
		payload.set("Hours:cafe", cafe());
		payload.set("Hours:hall", mapper.readTree("{\"name\":\"뮤직홀\",\"businessHours\":[]}"));
		payload.set("Hours:list", mapper.readTree("[{\"__ref\":\"Hours:hall\"},{\"__ref\":\"Hours:cafe\"}]"));
		JsonNode before = payload.deepCopy();
		BusinessHoursSelector.Selection selection = BusinessHoursSelector.select(payload, mapper.readTree("{\"__ref\":\"Hours:list\"}"));
		assertThat(selection.status()).isEqualTo(BusinessHoursSelector.Status.CAFE);
		assertThat(selection.block()).isEqualTo(payload.path("Hours:cafe"));
		assertThat(payload).isEqualTo(before);
	}

	@Test
	void 깨진_참조나_잘못된_블록을_무시해_카페_선택을_확정하지_않는다() {
		ObjectNode payload = mapper.createObjectNode();
		payload.set("cycle:a", mapper.readTree("{\"__ref\":\"cycle:b\"}"));
		payload.set("cycle:b", mapper.readTree("{\"__ref\":\"cycle:a\"}"));
		for (String broken : List.of("{\"__ref\":\"missing\"}", "{\"__ref\":\"cycle:a\"}", "{\"__ref\":12}")) {
			ArrayNode blocks = mapper.createArrayNode().add(cafe()).add(mapper.readTree(broken));
			assertThat(BusinessHoursSelector.select(payload, blocks).status())
				.as(broken).isEqualTo(BusinessHoursSelector.Status.UNRESOLVED_REFERENCE);
		}
		for (String malformed : List.of("null", "false", "12", "\"뮤직홀\"", "[]")) {
			ArrayNode blocks = mapper.createArrayNode().add(cafe()).add(mapper.readTree(malformed));
			assertThat(BusinessHoursSelector.select(payload, blocks).status())
				.as(malformed).isEqualTo(BusinessHoursSelector.Status.INVALID);
		}
		assertThat(BusinessHoursSelector.select(payload, mapper.readTree("{}")).status())
			.isEqualTo(BusinessHoursSelector.Status.INVALID);
	}

	@Test
	void 과도하게_긴_참조_연결은_선택하지_않는다() {
		ObjectNode payload = mapper.createObjectNode();
		for (int depth = 0; depth < 9; depth++) {
			payload.putObject("Hours:" + depth).put("__ref", "Hours:" + (depth + 1));
		}
		payload.set("Hours:9", cafe());
		JsonNode blocks = mapper.readTree("[{\"__ref\":\"Hours:0\"},{\"name\":\"뮤직홀\"}]");
		assertThat(BusinessHoursSelector.select(payload, blocks).status())
			.isEqualTo(BusinessHoursSelector.Status.UNRESOLVED_REFERENCE);
	}

	private JsonNode cafe() {
		return mapper.readTree("""
			{"name":"카페","businessHours":[
			 {"day":"월","businessHours":{"start":"10:00","end":"20:00"}},
			 {"day":"화","businessHours":{"start":"10:00","end":"20:00"}},
			 {"day":"수","businessHours":{"start":"10:00","end":"20:00"}},
			 {"day":"목","businessHours":{"start":"10:00","end":"20:00"}},
			 {"day":"금","businessHours":{"start":"10:00","end":"20:00"}},
			 {"day":"토","businessHours":{"start":"10:00","end":"21:00"},
			  "lastOrderTimes":[{"time":"20:30","type":"영업시간"}]},
			 {"day":"일","businessHours":{"start":"10:00","end":"21:00"}}]}
			""");
	}
}

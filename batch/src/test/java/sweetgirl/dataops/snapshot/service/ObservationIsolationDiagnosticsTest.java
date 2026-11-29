package sweetgirl.dataops.snapshot.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

import sweetgirl.dataops.snapshot.dto.request.SnapshotSubmitRequest;
import sweetgirl.dataops.snapshot.dto.response.MenuSourceAvailability;
import sweetgirl.dataops.snapshot.parser.BusinessHoursParser;
import sweetgirl.dataops.snapshot.parser.MenuEvidenceParser;
import sweetgirl.dataops.snapshot.parser.NaverPlaceParser;
import sweetgirl.dataops.snapshot.parser.ParsedPlace;
import sweetgirl.dataops.sync.enums.SyncSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

class ObservationIsolationDiagnosticsTest {

	private static final String ROOT = "placeDetail({\"input\":{\"id\":\"123\"}})";
	private static final String SAFE_MENU = "PlaceDetail_BaeminMenu:safe";
	private static final String OUTSIDE_MENU = "PlaceDetail_BaeminMenu:outside";
	private static final String GROUP = "PlaceDetail_BaeminMenuGroup:g1";
	private final ObjectMapper mapper = new ObjectMapper();
	private final NaverPlaceParser parser = new NaverPlaceParser();
	private final ResponseDiagnostics diagnostics = new ResponseDiagnostics(mapper, parser,
		new BusinessHoursParser(), new MenuEvidenceParser(mapper));

	@Test
	void 그룹에만_남은_정상_참조는_원본에_격리하고_최상위_목록만_처리한다() {
		ObjectNode payload = payload();
		JsonNode before = payload.deepCopy();

		ResponseDiagnostics.Report report = inspect(payload);
		ParsedPlace parsed = parser.parse(payload);

		assertThat(report.assessment()).isEqualTo("PARTIAL");
		assertThat(report.held()).isFalse();
		assertThat(report.baeminVerified()).isTrue();
		assertThat(report.baeminAllowed()).isTrue();
		assertThat(report.targetVerified()).isTrue();
		assertThat(report.modelEligible()).isFalse();
		assertThat(report.menuSources().baemin()).isEqualTo(MenuSourceAvailability.State.AVAILABLE);
		assertThat(report.issues()).extracting(ResponseDiagnostics.Issue::code)
			.containsExactly("MENU_INCOMPLETE", "BAEMIN_GROUP_MEMBER_QUARANTINED");
		assertThat(report.issues()).filteredOn(issue -> issue.code().equals("BAEMIN_GROUP_MEMBER_QUARANTINED"))
			.extracting(ResponseDiagnostics.Issue::path).containsExactly("baemin.menuGroups[].menus");
		assertThat(parsed.baeminMenus()).extracting(menu -> menu.name()).containsExactly("소금빵");
		assertThat(payload).isEqualTo(before);
		assertThat(payload.path(OUTSIDE_MENU).path("name").asString()).isEqualTo("소금빵");
	}

	@Test
	void 목록에_이름이_없거나_여러_항목에_대응하면_누락으로_보류한다() {
		ObjectNode missing = payload();
		((ObjectNode)missing.path(OUTSIDE_MENU)).put("name", "새 메뉴");
		ObjectNode ambiguous = payload();
		((ArrayNode)baemin(ambiguous).path("menus")).add(mapper.readTree("""
			{"__typename":"PlaceDetail_BaeminMenu","id":"same-name","name":"소금빵","price":"3000"}
			"""));
		for (ObjectNode input : List.of(missing, ambiguous)) {
			ResponseDiagnostics.Report report = inspect(input);
			assertBlocked(report);
			assertThat(report.baeminVerified()).isFalse();
			assertThat(report.issues()).extracting(ResponseDiagnostics.Issue::code).contains("BAEMIN_GROUP_OUT_OF_SCOPE");
		}
	}

	@Test
	void 여러_그룹의_같은_ID는_한_건이지만_두_개_이상_ID_불일치는_보류한다() {
		ObjectNode repeated = payload();
		((ArrayNode)baemin(repeated).path("menuGroups")).addObject().put("__ref", GROUP);
		ResponseDiagnostics.Report repeatedReport = inspect(repeated);
		assertThat(repeatedReport.held()).isFalse();
		assertThat(repeatedReport.issues()).filteredOn(issue -> issue.code().equals("BAEMIN_GROUP_MEMBER_QUARANTINED"))
			.hasSize(1);
		for (int mismatchCount : List.of(2, 100)) {
			ObjectNode truncated = payload();
			ArrayNode members = (ArrayNode)truncated.path(GROUP).path("menus");
			for (int index = 1; index < mismatchCount; index++) {
				members.addObject().put("__typename", "PlaceDetail_BaeminMenu").put("id", "outside-" + index)
					.put("name", "소금빵").put("price", "3000");
			}
			ResponseDiagnostics.Report report = inspect(truncated);
			assertBlocked(report);
			assertThat(report.baeminVerified()).isFalse();
			assertThat(report.issues()).extracting(ResponseDiagnostics.Issue::code).contains("BAEMIN_GROUP_OUT_OF_SCOPE");
		}
	}

	@Test
	void 격리_ID와_그룹_ID가_달라도_진단_구조는_같다() {
		ObjectNode original = payload();
		ObjectNode differentIds = payload();
		((ObjectNode)differentIds.path(GROUP)).put("id", "another-group");
		((ObjectNode)differentIds.path(OUTSIDE_MENU)).put("id", "x".repeat(10000));
		assertThat(inspect(differentIds).issues()).containsExactlyElementsOf(inspect(original).issues());
	}

	@Test
	void 그룹_참조가_없거나_순환하면_격리_성공으로_취급하지_않는다() {
		ObjectNode missing = payload();
		missing.remove(OUTSIDE_MENU);
		ObjectNode cyclic = payload();
		cyclic.putObject(OUTSIDE_MENU).put("__ref", "cycle");
		cyclic.putObject("cycle").put("__ref", OUTSIDE_MENU);

		for (ObjectNode input : List.of(missing, cyclic)) {
			ResponseDiagnostics.Report report = inspect(input);
			assertBlocked(report);
			assertThat(report.baeminVerified()).isFalse();
			assertThat(report.issues()).extracting(ResponseDiagnostics.Issue::code)
				.contains("UNRESOLVED_REFERENCE", "BAEMIN_GROUP_OUT_OF_SCOPE");
		}
	}

	@Test
	void 그룹에만_남았어도_타입이나_식별자나_이름이_잘못되면_계속_보류한다() {
		for (String invalid : List.of(
			"{\"__typename\":\"OtherEntity\",\"id\":\"outside\",\"name\":\"라떼\"}",
			"{\"__typename\":\"PlaceDetail_BaeminMenu\",\"name\":\"라떼\"}",
			"{\"__typename\":\"PlaceDetail_BaeminMenu\",\"id\":\"outside\"}",
			"{\"__typename\":\"PlaceDetail_BaeminMenu\",\"id\":\"outside\",\"name\":\" \"}",
			"null", "12")) {
			ObjectNode payload = payload();
			payload.set(OUTSIDE_MENU, mapper.readTree(invalid));

			ResponseDiagnostics.Report report = inspect(payload);

			assertBlocked(report);
			assertThat(report.baeminVerified()).as(invalid).isFalse();
			assertThat(report.issues()).extracting(ResponseDiagnostics.Issue::code)
				.contains("BAEMIN_GROUP_OUT_OF_SCOPE");
		}
	}

	@Test
	void 격리_항목의_가격과_설명과_이미지도_최상위_메뉴와_같이_검증한다() {
		for (String invalidFields : List.of(
			"{\"price\":{}}", "{\"price\":3000.5}", "{\"desc\":{}}", "{\"desc\":3000}",
			"{\"images\":{}}", "{\"images\":[{}]}", "{\"images\":[null]}", "{\"images\":[{\"url\":1}]}")) {
			ObjectNode payload = payload();
			((ObjectNode)payload.path(OUTSIDE_MENU)).setAll((ObjectNode)mapper.readTree(invalidFields));

			ResponseDiagnostics.Report report = inspect(payload);

			assertBlocked(report);
			assertThat(report.baeminVerified()).as(invalidFields).isFalse();
			assertThat(report.modelEligible()).isTrue();
			assertThat(report.issues()).extracting(ResponseDiagnostics.Issue::code)
				.containsAnyOf("BAEMIN_FIELD_TYPE_UNSUPPORTED", "BAEMIN_IMAGE_UNSUPPORTED")
				.doesNotContain("BAEMIN_GROUP_MEMBER_QUARANTINED");
			assertThat(report.issues()).filteredOn(ResponseDiagnostics.Issue::modelEligible)
				.allSatisfy(issue -> assertThat(issue.path()).startsWith("baemin.menuGroups[].menus[]."));
		}
	}

	@Test
	void 격리한_ID가_다시_나와도_필드_오류_검증을_건너뛰지_않는다() {
		ObjectNode payload = payload();
		ObjectNode invalidDuplicate = ((ObjectNode)payload.path(OUTSIDE_MENU)).deepCopy();
		invalidDuplicate.putObject("price");
		((ArrayNode)payload.path(GROUP).path("menus")).add(invalidDuplicate);

		ResponseDiagnostics.Report report = inspect(payload);

		assertBlocked(report);
		assertThat(report.baeminVerified()).isFalse();
		assertThat(report.issues()).extracting(ResponseDiagnostics.Issue::code)
			.contains("BAEMIN_GROUP_MEMBER_QUARANTINED", "BAEMIN_FIELD_TYPE_UNSUPPORTED");
	}

	@Test
	void 격리_항목의_생략과_null과_정상_필드_형식은_계속_허용한다() {
		for (String validFields : List.of("{}", "{\"price\":null,\"desc\":null,\"images\":null}",
			"{\"price\":3000,\"desc\":\"담백한 빵\",\"images\":[\"https://example.com/menu.jpg\",{\"url\":\"https://example.com/menu2.jpg\"}]}")) {
			ObjectNode payload = payload();
			ObjectNode outside = (ObjectNode)payload.path(OUTSIDE_MENU);
			outside.remove("price");
			outside.setAll((ObjectNode)mapper.readTree(validFields));

			ResponseDiagnostics.Report report = inspect(payload);

			assertThat(report.held()).as(validFields).isFalse();
			assertThat(report.baeminAllowed()).isTrue();
			assertThat(report.modelEligible()).isFalse();
			assertThat(report.issues()).extracting(ResponseDiagnostics.Issue::code)
				.containsExactly("MENU_INCOMPLETE", "BAEMIN_GROUP_MEMBER_QUARANTINED");
		}
	}

	@Test
	void 최상위_메뉴_자체의_오류는_정상_외부_항목_격리와_함께_있어도_보류한다() {
		for (String invalid : List.of(
			"{\"__typename\":\"OtherEntity\",\"id\":\"safe\",\"name\":\"소금빵\"}",
			"{\"__typename\":\"PlaceDetail_BaeminMenu\",\"name\":\"소금빵\"}",
			"{\"__typename\":\"PlaceDetail_BaeminMenu\",\"id\":\"safe\",\"name\":null}",
			"{\"__typename\":\"PlaceDetail_BaeminMenu\",\"id\":\"safe\",\"name\":\"소금빵\",\"price\":{}}",
			"{\"__typename\":\"PlaceDetail_BaeminMenu\",\"id\":\"safe\",\"name\":\"소금빵\",\"images\":{}}")) {
			ObjectNode payload = payload();
			payload.set(SAFE_MENU, mapper.readTree(invalid));

			ResponseDiagnostics.Report report = inspect(payload);

			assertBlocked(report);
			assertThat(report.baeminVerified()).as(invalid).isFalse();
		}
	}

	@Test
	void 최상위_메뉴의_중복_ID를_격리_경고로_덮지_않는다() {
		ObjectNode payload = payload();
		ArrayNode menus = (ArrayNode)baemin(payload).path("menus");
		menus.add(mapper.readTree("""
			{"__typename":"PlaceDetail_BaeminMenu","id":"safe","name":"다른 빵","price":"5000"}
			"""));

		ResponseDiagnostics.Report report = inspect(payload);

		assertBlocked(report);
		assertThat(report.baeminVerified()).isFalse();
		assertThat(report.issues()).extracting(ResponseDiagnostics.Issue::code).contains("BAEMIN_IDENTITY_AMBIGUOUS");
	}

	@Test
	void 같은_ID를_빌린_잘못된_그룹_엔티티도_검증을_건너뛰지_않는다() {
		ObjectNode payload = payload();
		((ObjectNode)payload.path(GROUP)).putArray("menus").add(mapper.readTree("""
			{"__typename":"OtherEntity","id":"safe","name":"소금빵"}
			"""));

		ResponseDiagnostics.Report report = inspect(payload);

		assertBlocked(report);
		assertThat(report.baeminVerified()).isFalse();
	}

	@Test
	void 다른_가게의_원본은_유효한_메뉴_참조가_있어도_반영하지_않는다() {
		ObjectNode wrongBase = payload();
		((ObjectNode)wrongBase.path("PlaceDetailBase:123")).put("id", "999");
		ObjectNode wrongRoot = payload();
		ObjectNode rootQuery = (ObjectNode)wrongRoot.path("ROOT_QUERY");
		rootQuery.set("placeDetail({\"input\":{\"id\":\"999\"}})", rootQuery.remove(ROOT));
		ObjectNode duplicateRoot = payload();
		((ObjectNode)duplicateRoot.path("ROOT_QUERY")).set("placeDetail({\"input\":{\"id\":\"999\"}})",
			root(duplicateRoot).deepCopy());

		for (ObjectNode input : List.of(wrongBase, wrongRoot, duplicateRoot)) {
			ResponseDiagnostics.Report report = inspect(input);
			assertBlocked(report);
			assertThat(report.targetVerified()).isFalse();
		}
	}

	private void assertBlocked(ResponseDiagnostics.Report report) {
		assertThat(report.assessment()).isEqualTo("HELD");
		assertThat(report.held()).isTrue();
		assertThat(report.baeminAllowed()).isFalse();
		assertThat(report.menuAllowed()).isFalse();
		assertThat(report.menuSources()).isEqualTo(MenuSourceAvailability.unverified());
	}

	private ResponseDiagnostics.Report inspect(ObjectNode payload) {
		return diagnostics.inspect(new SnapshotSubmitRequest(1L, SyncSource.NAVER, payload, null,
			"isolation-test", "123", OffsetDateTime.now(), 1L));
	}

	private ObjectNode root(ObjectNode payload) {
		return (ObjectNode)payload.path("ROOT_QUERY").path(ROOT);
	}

	private ObjectNode baemin(ObjectNode payload) {
		return (ObjectNode)root(payload).path("baemin");
	}

	private ObjectNode payload() {
		ObjectNode payload = mapper.createObjectNode();
		payload.set("PlaceDetailBase:123", mapper.readTree("{\"id\":\"123\",\"name\":\"빵집\"}"));
		ObjectNode root = payload.putObject("ROOT_QUERY").putObject(ROOT);
		root.putNull("placeMenus");
		root.putArray("newBusinessHours");
		ObjectNode baemin = root.putObject("baemin").put("__typename", "PlaceDetail_BaeminData");
		baemin.putArray("menus").addObject().put("__ref", SAFE_MENU);
		baemin.putArray("menuGroups").addObject().put("__ref", GROUP);
		payload.set(SAFE_MENU, mapper.readTree("""
			{"__typename":"PlaceDetail_BaeminMenu","id":"safe","name":"소금빵","price":"3000","images":[]}
			"""));
		payload.set(OUTSIDE_MENU, mapper.readTree("""
			{"__typename":"PlaceDetail_BaeminMenu","id":"outside","name":"소금빵","price":"3000"}
			"""));
		ObjectNode group = payload.putObject(GROUP).put("__typename", "PlaceDetail_BaeminMenuGroup")
			.put("id", "g1").put("name", "메뉴");
		ArrayNode members = group.putArray("menus");
		members.addObject().put("__ref", SAFE_MENU);
		members.addObject().put("__ref", OUTSIDE_MENU);
		return payload;
	}
}

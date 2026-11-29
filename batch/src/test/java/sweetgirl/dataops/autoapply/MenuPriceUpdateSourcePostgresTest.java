package sweetgirl.dataops.autoapply;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import sweetgirl.dataops.proposal.entity.ChangeProposal;
import sweetgirl.dataops.proposal.enums.ProposalProducer;
import sweetgirl.dataops.reconcile.enums.ProvenanceSource;
import sweetgirl.dataops.serving.client.ServingReader;
import sweetgirl.dataops.serving.client.ServingWriter;
import sweetgirl.dataops.snapshot.dto.request.SnapshotSubmitRequest;
import sweetgirl.dataops.sync.enums.SyncSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@EnabledIfEnvironmentVariable(named = "DATAOPS_AUTO_APPLY_TEST_JDBC_URL", matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/.*")
class MenuPriceUpdateSourcePostgresTest {
	private final ObjectMapper mapper = new ObjectMapper();
	private JdbcTemplate admin;
	private JdbcTemplate jdbc;
	private String schema;
	private JsonNode fixture;
	private MenuPriceUpdateSourceQueryService gate;
	private ServingWriter writer;
	private AutomaticApplyPolicy policy;
	private ObjectProvider<ServingReader> readers;
	private static final LocalDateTime BASELINE = LocalDateTime.parse("2026-07-21T13:06:33.838718");

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setup() throws Exception {
		String base = System.getenv("DATAOPS_AUTO_APPLY_TEST_JDBC_URL");
		admin = new JdbcTemplate(new DriverManagerDataSource(base, "postgres", ""));
		schema = "price_source_" + UUID.randomUUID().toString().replace("-", "");
		admin.execute("CREATE SCHEMA " + schema);
		DriverManagerDataSource source = new DriverManagerDataSource(base + "?currentSchema=" + schema, "postgres", "");
		jdbc = new JdbcTemplate(source);
		jdbc.execute(Files.readString(Path.of("src/main/resources/db/dataops-migration/V20261129060000__menu_price_update_source.sql")));
		jdbc.update("INSERT INTO menu_price_source_evidence(bundle_sha256,bundle) VALUES(?, '{}'::jsonb)", "a".repeat(64));
		jdbc.execute("CREATE TABLE store(id bigint PRIMARY KEY,naver_place_id text,status text)");
		jdbc.execute("CREATE TABLE menu(id bigint PRIMARY KEY,store_id bigint,name text,price int,description text,updated_at timestamp,deleted_at timestamp,created_by_member_id bigint)");
		fixture = mapper.readTree(Files.readString(Path.of("src/test/resources/dataops/menu-update-source-evidence.json")));
		jdbc.update("INSERT INTO store VALUES(1001,?,'ACTIVE')", fixture.path("externalId").asString());
		for (JsonNode menu : fixture.path("menus")) {
			jdbc.update("INSERT INTO menu(id,store_id,name,price,description,updated_at) VALUES(?,1001,?,?,?,?)",
				menu.path("menuId").asLong(), menu.path("name").asString(), menu.path("price").asInt(),
				menu.path("description").asString(null), BASELINE);
		}
		readers = mock(ObjectProvider.class);
		when(readers.getIfAvailable()).thenReturn(new ServingReader(jdbc));
		gate = new MenuPriceUpdateSourceQueryService(source, readers, new MenuUpdateEvidencePolicy(mapper));
		writer = new ServingWriter(jdbc);
		policy = new AutomaticApplyPolicy(mapper);
	}

	@AfterEach void cleanup() { if (admin != null && schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE"); }

	private AutomaticApplyQueryService.CaptureResponseDto capture(JsonNode payload) {
		return new AutomaticApplyQueryService.CaptureResponseDto(new SnapshotSubmitRequest(1001L, SyncSource.NAVER,
			payload, null, UUID.randomUUID().toString(), fixture.path("externalId").asString(), OffsetDateTime.now(), 1L),
			true, "PARTIAL", mapper.readTree("{\"assessment\":\"PARTIAL\"}"),
            sweetgirl.dataops.snapshot.service.ResponseDigests.sha256(sweetgirl.dataops.snapshot.service.ResponseDigests.canonical(payload, mapper)));
	}

	private AutomaticCandidate candidate(String key) {
		JsonNode menu = fixture.path("menus").path(key);
		String field = menu.path("proposedField").asString();
		return new AutomaticCandidate(menu.path("menuId").asLong(), "menu." + menu.path("menuId").asLong() + "." + field,
			mapper.writeValueAsString(menu.path(field)), mapper.writeValueAsString(menu.path("proposedValue")), ProvenanceSource.BAEMIN);
	}

	private ChangeProposal proposal(AutomaticCandidate candidate) {
		ChangeProposal proposal = ChangeProposal.builder().storeId(1001L).target(candidate.target()).oldValue(candidate.oldValue())
			.newValue(candidate.newValue()).source(ProvenanceSource.BAEMIN).producer(ProposalProducer.NAVER_SNAPSHOT_RECONCILE).build();
		ReflectionTestUtils.setField(proposal, "id", candidate.proposalId());
		return proposal;
	}

	private void register(String key) {
		JsonNode menu = fixture.path("menus").path(key);
		jdbc.update("INSERT INTO menu_price_update_source(store_id,menu_id,source,external_id,source_menu_id,menu_name,baseline_price,baseline_updated_at,bundle_sha256,evidence) VALUES(1001,?,'BAEMIN',?,?,?,?,?,?,?::jsonb)",
			menu.path("menuId").asLong(), fixture.path("externalId").asString(), menu.path("sourceMenuId").asString(),
			menu.path("name").asString(), menu.path("price").asInt(), BASELINE, "a".repeat(64), "{}");
	}

	private MenuPriceUpdateSourceQueryService.Verification verify(String key, JsonNode payload, Map<String, ProvenanceSource> sources) {
		AutomaticCandidate candidate = candidate(key);
		MenuPriceUpdateSourceQueryService.Verification verification = gate.verify(capture(payload), candidate, sources);
		policy.verify(proposal(candidate), candidate, 1001L, sources, verification.registeredPriceBaseline());
		return verification;
	}

	@Test void original_four_holds_become_two_price_updates_and_two_specific_exceptions() {
		JsonNode payload = fixture.path("payload");
		assertThatThrownBy(() -> verify("chocolateMacaron", payload, Map.of())).hasMessage("SOURCE_UNKNOWN");
		assertThatThrownBy(() -> verify("blueberryMacaron", payload, Map.of())).hasMessage("SOURCE_UNKNOWN");
		register("chocolateMacaron"); register("blueberryMacaron");
		Map<String, String> results = new LinkedHashMap<>();
		for (String key : List.of("chocolateMacaron", "blueberryMacaron", "berry", "coffeeSet")) {
			try {
				MenuPriceUpdateSourceQueryService.Verification verification = verify(key, payload, Map.of());
				assertThat(verification.registeredPriceBaseline()).isTrue();
				int changed = writer.updateMenuPrice(verification.revision(), 1001L, fixture.path("externalId").asString(), 3300, 3500);
				assertThat(changed).isEqualTo(1);
				results.put(key, "APPLIED");
			} catch (AutomaticApplyException.Hold held) { results.put(key, held.getMessage()); }
		}
		assertThat(results).containsEntry("chocolateMacaron", "APPLIED").containsEntry("blueberryMacaron", "APPLIED")
			.containsEntry("berry", "MENU_SOURCE_ID_CONFLICT").containsEntry("coffeeSet", "MIXED_MENU_SET_REVIEW_REQUIRED");
		assertThat(jdbc.queryForList("SELECT price FROM menu ORDER BY id", Integer.class)).containsExactly(4500, 3500, 3500, 6800);
	}

	@Test void classification_or_description_changes_do_not_invalidate_the_price_binding() {
		register("chocolateMacaron");
		for (ProvenanceSource protectedSource : List.of(ProvenanceSource.ADMIN, ProvenanceSource.USER, ProvenanceSource.NAVER)) {
			assertThatThrownBy(() -> verify("chocolateMacaron", fixture.path("payload"), Map.of("menu.2002.price", protectedSource)))
				.hasMessage(protectedSource == ProvenanceSource.NAVER ? "SOURCE_CONFLICT" : "PROTECTED_SOURCE");
		}
		jdbc.update("UPDATE menu SET description='설명 수정',updated_at=updated_at+interval '1 second' WHERE id=2002");
		MenuPriceUpdateSourceQueryService.Verification verified = verify("chocolateMacaron", fixture.path("payload"), Map.of());
		assertThat(verified.registeredPriceBaseline()).isTrue();
		assertThat(writer.updateMenuPrice(verified.revision(), 1001L, fixture.path("externalId").asString(), 3300, 3500)).isEqualTo(1);
	}

	@Test void a_changed_baseline_price_still_requires_review() {
		register("chocolateMacaron");
		jdbc.update("UPDATE menu SET price=3400,updated_at=now() WHERE id=2002");
		assertThatThrownBy(() -> verify("chocolateMacaron", fixture.path("payload"), Map.of())).hasMessage("CANDIDATE_CONFLICT");
	}

	@Test void even_a_non_price_change_after_verification_blocks_the_stale_write() {
		register("chocolateMacaron");
		MenuPriceUpdateSourceQueryService.Verification verified = verify("chocolateMacaron", fixture.path("payload"), Map.of());
		jdbc.update("UPDATE menu SET description='설명 수정',updated_at=updated_at+interval '1 second' WHERE id=2002");
		assertThat(writer.updateMenuPrice(verified.revision(), 1001L, fixture.path("externalId").asString(), 3300, 3500)).isZero();
	}

	@Test void registered_external_menu_id_is_checked_even_after_price_provenance_exists() {
		register("chocolateMacaron");
		ObjectNode changed = (ObjectNode) fixture.path("payload").deepCopy();
		((ObjectNode) changed.path("PlaceDetail_BaeminMenu:1147492330")).put("menuId", "13911932_replaced");
		assertThatThrownBy(() -> verify("chocolateMacaron", changed, Map.of("menu.2002.price", ProvenanceSource.BAEMIN)))
			.hasMessage("MENU_SOURCE_ID_CONFLICT");
	}

	@Test void price_binding_does_not_authorize_description_changes() {
		register("chocolateMacaron");
		AutomaticCandidate price = candidate("chocolateMacaron");
		AutomaticCandidate description = new AutomaticCandidate(price.proposalId(), "menu.2002.description", "\"old\"", "\"new\"", ProvenanceSource.BAEMIN);
		assertThatThrownBy(() -> policy.verify(proposal(description), description, 1001L, Map.of(), true)).hasMessage("SOURCE_UNKNOWN");
	}

	@Test void later_price_changes_keep_the_registered_identity_without_reusing_the_initial_revision() {
		register("chocolateMacaron");
		jdbc.update("UPDATE menu SET price=3500,updated_at=now() WHERE id=2002");
		ObjectNode next = (ObjectNode) fixture.path("payload").deepCopy();
		((ObjectNode) next.path("PlaceDetail_BaeminMenu:1147492330")).put("price", "3700");
		AutomaticCandidate candidate = new AutomaticCandidate(2002L, "menu.2002.price", "3500", "3700", ProvenanceSource.BAEMIN);
		Map<String, ProvenanceSource> appliedSource = Map.of("menu.2002.price", ProvenanceSource.BAEMIN);
		MenuPriceUpdateSourceQueryService.Verification verified = gate.verify(capture(next), candidate, appliedSource);
		assertThat(verified.registeredPriceBaseline()).isFalse();
		policy.verify(proposal(candidate), candidate, 1001L, appliedSource, verified.registeredPriceBaseline());
		assertThat(writer.updateMenuPrice(verified.revision(), 1001L, fixture.path("externalId").asString(), 3500, 3700)).isEqualTo(1);
	}

	@Test void a_registered_price_cannot_silently_switch_to_naver() {
		register("chocolateMacaron");
		AutomaticCandidate original = candidate("chocolateMacaron");
		AutomaticCandidate naver = new AutomaticCandidate(original.proposalId(), original.target(), original.oldValue(),
			original.newValue(), ProvenanceSource.NAVER);
		assertThatThrownBy(() -> gate.verify(capture(fixture.path("payload")), naver, Map.of())).hasMessage("SOURCE_CONFLICT");
	}

	@Test void missing_reader_configuration_is_distinct_from_unknown_provenance() {
		when(readers.getIfAvailable()).thenReturn(null);
		assertThatThrownBy(() -> verify("chocolateMacaron", fixture.path("payload"), Map.of())).hasMessage("SERVING_READER_UNAVAILABLE");
	}

	@Test void an_operating_menu_with_the_same_reconcile_key_is_ambiguous() {
		register("chocolateMacaron");
		jdbc.update("INSERT INTO menu(id,store_id,name,price,updated_at) VALUES(2999,1001,?,3300,?)",
			fixture.path("menus").path("chocolateMacaron").path("name").asString() + " 3300원", BASELINE);
		assertThatThrownBy(() -> verify("chocolateMacaron", fixture.path("payload"), Map.of())).hasMessage("MENU_SOURCE_ID_CONFLICT");
	}

	@Test void rename_after_validation_cannot_receive_the_price_of_the_old_menu() {
		register("chocolateMacaron");
		MenuPriceUpdateSourceQueryService.Verification verified = verify("chocolateMacaron", fixture.path("payload"), Map.of());
		jdbc.update("UPDATE menu SET name='다른 메뉴' WHERE id=2002");
		assertThat(writer.updateMenuPrice(verified.revision(), 1001L, fixture.path("externalId").asString(), 3300, 3500)).isZero();
	}

	@Test void simultaneous_writers_update_the_verified_revision_only_once() throws Exception {
		register("chocolateMacaron");
		MenuPriceUpdateSourceQueryService.Verification verified = verify("chocolateMacaron", fixture.path("payload"), Map.of());
		CountDownLatch start = new CountDownLatch(1);
		java.util.concurrent.ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			java.util.concurrent.Callable<Integer> write = () -> { start.await(); return writer.updateMenuPrice(verified.revision(), 1001L,
				fixture.path("externalId").asString(), 3300, 3500); };
			java.util.concurrent.Future<Integer> first = pool.submit(write), second = pool.submit(write);
			start.countDown();
			assertThat(first.get(10, TimeUnit.SECONDS) + second.get(10, TimeUnit.SECONDS)).isEqualTo(1);
		} finally { pool.shutdownNow(); }
	}
}

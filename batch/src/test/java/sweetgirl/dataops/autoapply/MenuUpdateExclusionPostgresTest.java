package sweetgirl.dataops.autoapply;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import sweetgirl.dataops.proposal.entity.ChangeProposal;
import sweetgirl.dataops.proposal.enums.ProposalProducer;
import sweetgirl.dataops.proposal.enums.ProposalStatus;
import sweetgirl.dataops.proposal.repository.ChangeProposalRepository;
import sweetgirl.dataops.proposal.service.ProposalCommandService;
import sweetgirl.dataops.reconcile.enums.ProvenanceSource;
import sweetgirl.dataops.reconcile.entity.StoreFieldProvenance;
import sweetgirl.dataops.reconcile.repository.StoreFieldProvenanceRepository;
import sweetgirl.dataops.reconcile.service.ReconcileService;
import sweetgirl.dataops.serving.client.ServingReader;
import sweetgirl.dataops.snapshot.concurrency.StoreObservationBarrier;
import sweetgirl.dataops.snapshot.parser.NaverPlaceParser;
import sweetgirl.dataops.snapshot.service.ResponseDiagnostics;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@EnabledIfEnvironmentVariable(named = "DATAOPS_AUTO_APPLY_TEST_JDBC_URL", matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/.*")
class MenuUpdateExclusionPostgresTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private DriverManagerDataSource source;
    private JdbcTemplate admin, jdbc;
    private String schema;
    private JsonNode fixture;
    private ChangeProposalRepository proposals;
    private StoreFieldProvenanceRepository provenance;
    private AutomaticApplyQueryService queries;
    private MenuPriceUpdateSourceQueryService menuSources;
    private MenuUpdateExclusionCommandService exclusions;
    private AutomaticApplyCommandService service;
    private ProposalCommandService commands;
    private ReconcileService reconcile;
    private StoreObservationBarrier barrier;
    private List<AutomaticCandidate> candidates;

    @BeforeEach void setup() throws Exception {
        String url = System.getenv("DATAOPS_AUTO_APPLY_TEST_JDBC_URL");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", ""));
        schema = "exclusion_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "postgres", "");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE response_capture(capture_id varchar(64) primary key, store_id bigint, source text, external_id text, payload jsonb, payload_digest varchar(64) NOT NULL, observed_at timestamptz, received_at timestamptz default clock_timestamp(), attempt_seq bigint, target_verified boolean, status text, processed_response jsonb)");
        for (String file : List.of("V20260801100300__create_change_proposal.sql", "V20261127010000__automatic_capture_apply.sql", "V20261130010000__menu_update_exclusion.sql"))
            jdbc.execute(Files.readString(Path.of("src/main/resources/db/dataops-migration", file)));
        jdbc.execute("ALTER TABLE change_proposal ADD COLUMN apply_outcome_reason varchar(40)");
        jdbc.execute("CREATE TABLE menu(id bigint primary key, store_id bigint, name text, price integer, description text, updated_at timestamp default now(), deleted_at timestamp, created_by_member_id bigint)");
        jdbc.execute("CREATE TABLE store_sync_state(store_id bigint, state text, next_due_at timestamptz)");
        jdbc.execute("INSERT INTO store_sync_state VALUES(1001,'ACTIVE','2026-12-06T07:09:14Z')");
        fixture = mapper.readTree(Files.readString(Path.of("src/test/resources/dataops/menu-update-source-evidence.json")));
        for (String key : List.of("berry", "coffeeSet")) {
            JsonNode menu = fixture.path("menus").path(key);
            jdbc.update("INSERT INTO menu(id,store_id,name,price,description) VALUES(?,1001,?,?,?)", menu.path("menuId").asLong(),
                menu.path("name").asString(), menu.path("price").asInt(), menu.path("description").asString());
        }
        candidates = List.of(candidate(7, "berry"), candidate(8, "coffeeSet"));
        candidates.forEach(this::insertProposal);
        capture("first", fixture.path("payload"));
        proposals = mock(ChangeProposalRepository.class);
        when(proposals.findById(anyLong())).thenAnswer(call -> load(call.getArgument(0), false));
        when(proposals.findForApplyUpdate(anyLong())).thenAnswer(call -> load(call.getArgument(0), true));
        provenance = mock(StoreFieldProvenanceRepository.class);
        queries = transactional(new AutomaticApplyQueryService(source, mapper, proposals, provenance));
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("reader", new ServingReader(jdbc));
        menuSources = new MenuPriceUpdateSourceQueryService(source, beans.getBeanProvider(ServingReader.class), new MenuUpdateEvidencePolicy(mapper));
        exclusions = transactional(new MenuUpdateExclusionCommandService(source, proposals, queries, menuSources, new AutomaticApplyPolicy(mapper), mapper));
        barrier = new StoreObservationBarrier(source, source);
        commands = mock(ProposalCommandService.class);
        reconcile = mock(ReconcileService.class);
        when(reconcile.reconcileAutomatic(anyLong(), any(), any(), anyBoolean(), anyBoolean())).thenAnswer(call -> candidates);
        ResponseDiagnostics diagnostics = mock(ResponseDiagnostics.class);
        when(diagnostics.inspect(any())).thenReturn(new ResponseDiagnostics.Report("parser", List.of(
            new ResponseDiagnostics.Issue("placeDetail.menus", "MENU_INCOMPLETE", "null", false)), true));
        service = transactional(new AutomaticApplyCommandService(source, new DataSourceTransactionManager(source), mapper, barrier,
            diagnostics, new NaverPlaceParser(), reconcile, queries, new AutomaticApplyPolicy(mapper), commands,
            mock(AutomaticApplyWriter.class), menuSources, exclusions, java.util.Optional.empty()));
    }

    @AfterEach void cleanup() { admin.execute("DROP SCHEMA " + schema + " CASCADE"); }

    @Test void actual_berry_and_set_are_excluded_with_audit_without_serving_or_schedule_changes() {
        String menus = jdbc.queryForObject("SELECT jsonb_agg(to_jsonb(m) ORDER BY id)::text FROM menu m", String.class);
        String schedule = jdbc.queryForObject("SELECT to_jsonb(s)::text FROM store_sync_state s", String.class);
        AutomaticApplyResponseDto result = service.apply("first");
        assertThat(result.excluded()).isEqualTo(2);
        assertThat(result.held()).isZero();
        assertThat(result.applied()).isZero();
        assertThat(jdbc.queryForList("SELECT status FROM change_proposal ORDER BY id", String.class)).containsExactly("EXCLUDED", "EXCLUDED");
        assertThat(jdbc.queryForList("SELECT reason FROM menu_update_exclusion ORDER BY proposal_id", String.class))
            .containsExactly("BEVERAGE_MENU_EXCLUDED", "MIXED_MENU_SET_EXCLUDED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM menu_update_exclusion WHERE capture_id='first' AND length(payload_sha256)=64 AND policy_version=? AND jsonb_array_length(evidence->'menus')>0",
            Integer.class, service.currentPolicyVersion())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT jsonb_agg(to_jsonb(m) ORDER BY id)::text FROM menu m", String.class)).isEqualTo(menus);
        assertThat(jdbc.queryForObject("SELECT to_jsonb(s)::text FROM store_sync_state s", String.class)).isEqualTo(schedule);
        verifyNoInteractions(commands);
    }

    @Test void exclusion_reuses_the_stored_capture_digest_without_reserializing_payload() {
        String canonicalDigest = sweetgirl.dataops.snapshot.service.ResponseDigests.sha256(
            sweetgirl.dataops.snapshot.service.ResponseDigests.canonical(fixture.path("payload"), mapper));
        String reserializedDigest = sweetgirl.dataops.snapshot.service.ResponseDigests.sha256(
            mapper.writeValueAsString(queries.findCapture("first").request().payload()));
        assertThat(reserializedDigest).isNotEqualTo(canonicalDigest);
        assertThat(service.apply("first").excluded()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT e.payload_sha256=c.payload_digest FROM menu_update_exclusion e JOIN response_capture c ON c.capture_id=e.capture_id", Boolean.class))
            .containsExactly(true, true);
    }

    @Test void crash_after_exclusion_commit_before_result_save_recovers_without_duplicate_evidence() {
        service.apply("first");
        jdbc.update("UPDATE response_auto_apply SET results='{}'");
        AutomaticApplyResponseDto replay = service.apply("first");
        assertThat(replay.excluded()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM menu_update_exclusion", Integer.class)).isEqualTo(2);
        assertThat(service.apply("first").excluded()).isEqualTo(2);
        verifyNoInteractions(commands);
    }

    @Test void failed_state_transition_rolls_back_inserted_evidence() {
        jdbc.execute("CREATE FUNCTION reject_exclusion() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.status='EXCLUDED' THEN RAISE EXCEPTION 'injected transition failure'; END IF; RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER reject_exclusion BEFORE UPDATE ON change_proposal FOR EACH ROW EXECUTE FUNCTION reject_exclusion()");
        assertThatThrownBy(() -> service.apply("first")).hasMessageContaining("injected transition failure");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM menu_update_exclusion", Integer.class)).isZero();
        assertThat(jdbc.queryForList("SELECT status FROM change_proposal", String.class)).containsOnly("PENDING");
    }

    @Test void changed_policy_demands_recollection_and_fresh_observation_is_rejudged() {
        service.apply("first");
        jdbc.update("UPDATE response_auto_apply SET policy_version='previous-policy'");
        AutomaticApplyResponseDto old = service.apply("first");
        assertThat(old.excluded()).isZero();
        assertThat(old.held()).isEqualTo(2);
        assertThat(old.items()).allMatch(item -> item.reason().equals("POLICY_CHANGED"));
        candidates = List.of(candidate(9, "berry"), candidate(10, "coffeeSet"));
        candidates.forEach(this::insertProposal);
        capture("second", fixture.path("payload"));
        assertThat(service.apply("second").excluded()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM menu_update_exclusion WHERE capture_id='second' AND policy_version=?", Integer.class,
            service.currentPolicyVersion())).isEqualTo(2);
    }

    @Test void changed_raw_no_longer_clear_drink_is_held_instead_of_inheriting_exclusion() {
        service.apply("first");
        ObjectNode changed = (ObjectNode)fixture.path("payload").deepCopy();
        ((ObjectNode)changed.path("PlaceDetail_BaeminMenu:1134462975")).put("desc", "딸기 크림 디저트");
        candidates = List.of(candidate(9, "berry"));
        candidates.forEach(this::insertProposal);
        capture("second", changed);
        AutomaticApplyResponseDto result = service.apply("second");
        assertThat(result.excluded()).isZero();
        assertThat(result.held()).isEqualTo(1);
        assertThat(result.items().get(0).reason()).isEqualTo("MENU_SOURCE_ID_CONFLICT");
        assertThat(jdbc.queryForObject("SELECT status FROM change_proposal WHERE id=9", String.class)).isEqualTo("PENDING");
    }

    @Test void user_admin_and_agent_protected_candidates_remain_held() {
        for (ProvenanceSource protectedSource : List.of(ProvenanceSource.USER, ProvenanceSource.ADMIN)) {
            when(provenance.findByStoreId(1001L)).thenReturn(List.of(StoreFieldProvenance.builder()
                .storeId(1001L).field("menu." + fixture.path("menus").path("berry").path("menuId").asLong())
                .source(protectedSource).build()));
            candidates = List.of(candidate(7, "berry"));
            assertThat(service.apply("first").items().get(0).reason()).isEqualTo("PROTECTED_SOURCE");
            jdbc.update("DELETE FROM response_auto_apply");
        }
        when(provenance.findByStoreId(1001L)).thenReturn(List.of());
        when(proposals.requiresAgentManifest(7L)).thenReturn(true);
        assertThat(service.apply("first").items().get(0).reason()).isEqualTo("AGENT_APPROVAL_REQUIRED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM menu_update_exclusion", Integer.class)).isZero();
        verifyNoInteractions(commands);
    }

    @Test void pending_row_lock_prevents_competing_approval_from_claiming_excluded_candidate() throws Exception {
        CountDownLatch locked = new CountDownLatch(1), release = new CountDownLatch(1), claiming = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(1001)) {
            Future<Optional<AutomaticApplyItemResponseDto>> exclusion = executor.submit(() -> exclusions.exclude(
                queries.findCapture("first"), candidates.get(0), service.currentPolicyVersion(), scope, () -> {
                    locked.countDown();
                    try { if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test release timeout"); }
                    catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException(failure); }
                }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            Future<Integer> approval = executor.submit(() -> {
                claiming.countDown();
                return jdbc.update("UPDATE change_proposal SET status='APPLYING' WHERE id=7 AND status='PENDING'");
            });
            assertThat(claiming.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> approval.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            assertThat(exclusion.get(5, TimeUnit.SECONDS).orElseThrow().status()).isEqualTo("EXCLUDED");
            assertThat(approval.get(5, TimeUnit.SECONDS)).isZero();
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test void already_claimed_proposal_is_never_reclassified_or_released() {
        jdbc.update("UPDATE change_proposal SET status='APPLYING' WHERE id=7");
        try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(1001)) {
            assertThat(exclusions.exclude(queries.findCapture("first"), candidates.get(0), service.currentPolicyVersion(), scope, () -> {})
                .orElseThrow().status()).isEqualTo("UNKNOWN");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM menu_update_exclusion", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM change_proposal WHERE id=7", String.class)).isEqualTo("APPLYING");
    }

    private AutomaticCandidate candidate(long id, String key) {
        JsonNode menu = fixture.path("menus").path(key);
        String field = menu.path("proposedField").asString();
        return new AutomaticCandidate(id, "menu." + menu.path("menuId").asLong() + "." + field,
            menu.path(field).toString(), menu.path("proposedValue").toString(), ProvenanceSource.BAEMIN);
    }
    private void insertProposal(AutomaticCandidate candidate) {
        jdbc.update("INSERT INTO change_proposal(id,store_id,target,old_value,new_value,source) VALUES(?,1001,?,CAST(? AS jsonb),CAST(? AS jsonb),'BAEMIN')",
            candidate.proposalId(), candidate.target(), candidate.oldValue(), candidate.newValue());
    }
    private Optional<ChangeProposal> load(long id, boolean lock) {
        return jdbc.query("SELECT * FROM change_proposal WHERE id=?" + (lock ? " FOR UPDATE" : ""), (row, index) -> {
            ChangeProposal proposal = ChangeProposal.builder().storeId(row.getLong("store_id")).target(row.getString("target"))
                .oldValue(row.getString("old_value")).newValue(row.getString("new_value")).source(ProvenanceSource.BAEMIN)
                .producer(ProposalProducer.NAVER_SNAPSHOT_RECONCILE).build();
            ReflectionTestUtils.setField(proposal, "id", id);
            ReflectionTestUtils.setField(proposal, "status", ProposalStatus.valueOf(row.getString("status")));
            ReflectionTestUtils.setField(proposal, "reviewNote", row.getString("review_note"));
            ReflectionTestUtils.setField(proposal, "applyOutcomeReason", row.getString("apply_outcome_reason"));
            return proposal;
        }, id).stream().findFirst();
    }
    private void capture(String id, JsonNode payload) {
        jdbc.update("INSERT INTO response_capture(capture_id,store_id,source,external_id,payload,payload_digest,observed_at,target_verified,status,processed_response) VALUES(?,1001,'NAVER',?,CAST(? AS jsonb),?,clock_timestamp(),true,'PARTIAL',CAST(? AS jsonb))",
            id, fixture.path("externalId").asString(), mapper.writeValueAsString(payload), sweetgirl.dataops.snapshot.service.ResponseDigests.sha256(
                sweetgirl.dataops.snapshot.service.ResponseDigests.canonical(payload, mapper)), "{\"assessment\":\"PARTIAL\",\"snapshotId\":10}");
    }
    @SuppressWarnings("unchecked") private <T> T transactional(T target) {
        ProxyFactory proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        return (T)proxy.getProxy();
    }
}

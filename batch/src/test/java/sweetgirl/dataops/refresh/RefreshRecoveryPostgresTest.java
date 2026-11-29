package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import sweetgirl.dataops.autoapply.AutomaticApplyCommandService;
import sweetgirl.dataops.snapshot.concurrency.StoreObservationBarrier;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@EnabledIfEnvironmentVariable(named="DATAOPS_REFRESH_TEST_URL", matches="jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/[a-z0-9_]+")
class RefreshRecoveryPostgresTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate admin, jdbc;
    private DriverManagerDataSource source;
    private String schema;
    private java.sql.Connection gate;
    private RefreshWorkRepository work;
    private RefreshRecoveryCommandService service;
    private StoreObservationBarrier barrier;
    private AutomaticApplyCommandService automatic;
    private final UUID runId = UUID.randomUUID();
    private RefreshWorkRepository.Work original;
    private ObjectNode receipt;

    @BeforeEach void setup() throws Exception {
        String url=System.getenv("DATAOPS_REFRESH_TEST_URL"), password=System.getenv("DATAOPS_REFRESH_TEST_PASSWORD");
        admin=new JdbcTemplate(new DriverManagerDataSource(url,"postgres",password));
        gate=admin.getDataSource().getConnection();
        try(var statement=gate.createStatement()) { statement.execute("SELECT pg_advisory_lock(1072,99)"); }
        schema="recovery_test_"+UUID.randomUUID().toString().replace("-","");
        admin.execute("CREATE SCHEMA "+schema);
        source=new DriverManagerDataSource(url+"?currentSchema="+schema,"postgres",password);
        jdbc=new JdbcTemplate(source);
        jdbc.execute("""
            CREATE TABLE store_sync_state(id bigint PRIMARY KEY,store_id bigint,source text,state text,external_id text,
                next_due_at timestamp,last_attempt_at timestamp,claimed_at timestamp,claim_token uuid,attempt_seq bigint NOT NULL DEFAULT 0)
            """);
        jdbc.execute("""
            CREATE TABLE response_capture(capture_id varchar(64) PRIMARY KEY,store_id bigint,source text,external_id text,
                observed_at timestamptz,received_at timestamptz DEFAULT now(),attempt_seq bigint,target_verified boolean,
                status text,processed_response text)
            """);
        jdbc.execute("CREATE TABLE change_proposal(id bigint PRIMARY KEY,store_id bigint,target text,source text,old_value jsonb,new_value jsonb,status text)");
        for(String migration : List.of("V20261129010000__refresh_batch_execution.sql","V20261129020000__freshness_cycle_execution.sql",
                "V20261129030000__refresh_shared_spool.sql","V20261129040000__refresh_expired_observation_recovery.sql",
                "V20261127010000__automatic_capture_apply.sql"))
            new ResourceDatabasePopulator(new ClassPathResource("db/dataops-migration/"+migration)).execute(source);
        jdbc.execute("INSERT INTO store_sync_state(id,store_id,source,state,external_id,next_due_at) VALUES(1,1,'NAVER','ACTIVE','123',localtimestamp-interval '1 day')");
        work=new RefreshWorkRepository(source.getConnection());
        work.plan(runId,1,"http://localhost:1",Path.of("/local-recovery")); original=work.next(runId).orElseThrow();
        receipt=(ObjectNode)mapper.readTree("""
            {"assessment":"READY","reasons":[],"automaticApply":{"applied":0,"alreadyApplied":0,"held":0,"failed":0,"unknown":0,
                "observationHold":"OBSERVATION_EXPIRED","items":[]}}
            """);
        receipt.put("captureId",original.captureId().toString());
        ((ObjectNode)receipt.path("automaticApply")).put("captureId",original.captureId().toString());
        jdbc.update("""
            INSERT INTO response_capture(capture_id,store_id,source,external_id,observed_at,attempt_seq,target_verified,status,processed_response)
            VALUES(?,1,'NAVER','123',now()-interval '8 hours',1,true,'READY',?)
            """,original.captureId().toString(),mapper.writeValueAsString(receipt));
        automatic=mock(AutomaticApplyCommandService.class); when(automatic.currentPolicyVersion()).thenReturn("current");
        barrier=new StoreObservationBarrier(source,source);
        service=new RefreshRecoveryCommandService(source,new JdbcTransactionManager(source),mapper,barrier,automatic);
    }
    @AfterEach void cleanup() throws Exception {
        try { if(work!=null) work.close(); if(schema!=null) admin.execute("DROP SCHEMA "+schema+" CASCADE"); }
        finally { if(gate!=null) gate.close(); }
    }
    private RefreshRecoveryCommandService.Request request() {
        return new RefreshRecoveryCommandService.Request(original.captureId(),original.attemptSeq(),receipt);
    }
    private void unchanged() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_run_attempt",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT capture_id FROM refresh_run_item",UUID.class)).isEqualTo(original.captureId());
        assertThat(work.counts(runId)).containsEntry("pending",1L);
    }
    private void partialPlan() {
        jdbc.execute("INSERT INTO change_proposal VALUES(7,1,'menu.7.price','NAVER','3000','3500','APPROVED'),(8,1,'menu.8.price','NAVER','3000','3500','PENDING')");
        var apply=(ObjectNode)receipt.path("automaticApply"); apply.putNull("observationHold");apply.put("applied",1);apply.put("held",1);
        apply.set("items",mapper.readTree("""
            [{"proposalId":7,"status":"APPLIED","reason":"VALIDATED"},{"proposalId":8,"status":"HELD","reason":"OBSERVATION_EXPIRED"}]
            """));
        jdbc.update("""
            INSERT INTO response_auto_apply(capture_id,policy_version,candidates,results) VALUES(?,'current',
            '[{"proposalId":7,"target":"menu.7.price","source":"NAVER","oldValue":"3000","newValue":"3500"},
              {"proposalId":8,"target":"menu.8.price","source":"NAVER","oldValue":"3000","newValue":"3500"}]',
            '{"7":{"proposalId":7,"status":"APPLIED","reason":"VALIDATED"},"8":{"proposalId":8,"status":"HELD","reason":"OBSERVATION_EXPIRED"}}')
            """,original.captureId().toString());
    }

    private void excludedPlan() {
        partialPlan();
        jdbc.execute("UPDATE change_proposal SET status='EXCLUDED' WHERE id=7");
        ObjectNode apply = (ObjectNode)receipt.path("automaticApply");
        apply.put("applied", 0).put("excluded", 1);
        ((ObjectNode)apply.path("items").get(0)).put("status", "EXCLUDED").put("reason", "BEVERAGE_MENU_EXCLUDED");
        jdbc.update("UPDATE response_auto_apply SET results=jsonb_set(results,'{7}',CAST(? AS jsonb))",
            mapper.writeValueAsString(apply.path("items").get(0)));
    }

    @Test void excluded_and_expired_candidates_renew_without_counting_exclusion_as_serving_writes() {
        excludedPlan();
        RefreshRecoveryCommandService.Result renewed = service.renew(runId, 1, request());
        assertThat(renewed.captureId()).isNotEqualTo(original.captureId());
        assertThat(service.renew(runId, 1, request()).captureId()).isEqualTo(renewed.captureId());
        assertThat(jdbc.queryForList("SELECT status FROM change_proposal ORDER BY id", String.class))
            .containsExactly("EXCLUDED", "PENDING");
        assertThat(jdbc.queryForObject("SELECT applied_count+already_applied_count FROM refresh_run_attempt", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT receipt->'automaticApply'->>'excluded' FROM refresh_run_attempt", String.class)).isEqualTo("1");
        assertThat(work.metrics(runId)).containsEntry("auto_apply_applied", 0L).containsEntry("auto_apply_already_applied", 0L);
        assertThat(work.counts(runId)).containsEntry("pending", 1L);
    }

    @ParameterizedTest @ValueSource(strings = {"APPROVED", "PENDING", "SUPERSEDED"})
    void excluded_receipt_requires_the_same_excluded_proposal_state(String changedState) {
        excludedPlan();
        jdbc.update("UPDATE change_proposal SET status=? WHERE id=7", changedState);
        assertThatThrownBy(() -> service.renew(runId, 1, request())).isInstanceOf(RefreshRecoveryException.class);
        unchanged();
    }

    @ParameterizedTest @ValueSource(strings = {"APPLIED", "ALREADY_APPLIED", "HELD"})
    void excluded_proposal_requires_a_matching_excluded_receipt(String reportedStatus) {
        excludedPlan();
        ObjectNode apply = (ObjectNode)receipt.path("automaticApply");
        apply.put("excluded", 0);
        apply.put(reportedStatus.equals("HELD") ? "held" : reportedStatus.equals("APPLIED") ? "applied" : "alreadyApplied",
            reportedStatus.equals("HELD") ? 2 : 1);
        ((ObjectNode)apply.path("items").get(0)).put("status", reportedStatus).put("reason", "OBSERVATION_EXPIRED");
        jdbc.update("UPDATE response_auto_apply SET results=jsonb_set(results,'{7}',CAST(? AS jsonb))",
            mapper.writeValueAsString(apply.path("items").get(0)));
        assertThatThrownBy(() -> service.renew(runId, 1, request())).isInstanceOf(RefreshRecoveryException.class);
        unchanged();
    }

    @Test void expired_raw_is_rotated_once_and_response_loss_replays_the_same_committed_identity() throws Exception {
        var first=service.renew(runId,1,request());
        assertThat(first.captureId()).isNotEqualTo(original.captureId()); assertThat(first.attemptSeq()).isEqualTo(2);
        var retry=service.renew(runId,1,request());
        assertThat(retry.captureId()).isEqualTo(first.captureId()); assertThat(retry.replayed()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_run_attempt",Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM response_capture",Long.class)).isEqualTo(1);
        work.close();work=new RefreshWorkRepository(source.getConnection());
        var resumed=work.next(runId).orElseThrow();
        assertThat(resumed.captureId()).isEqualTo(first.captureId()); assertThat(resumed.ordinal()).isEqualTo(original.ordinal());
        assertThatThrownBy(() -> work.complete(runId,original,"READY","{}")) .isInstanceOf(IllegalStateException.class);
        work.complete(runId,resumed,"READY","{}");
        assertThat(work.finish(runId)).containsEntry("planned_count",1).containsEntry("pending",0L);
    }

    @Test void partial_confirmed_effects_survive_rotation_and_are_counted_without_completing_the_item() {
        partialPlan();service.renew(runId,1,request());
        assertThat(jdbc.queryForList("SELECT status FROM change_proposal ORDER BY id",String.class)).containsExactly("APPROVED","PENDING");
        assertThat(jdbc.queryForObject("SELECT applied_count FROM refresh_run_attempt",Integer.class)).isEqualTo(1);
        assertThat(work.metrics(runId)).containsEntry("auto_apply_applied",1L).containsEntry("attempted",0L);
        assertThat(work.counts(runId)).containsEntry("pending",1L);
    }

    @ParameterizedTest @ValueSource(strings={"UNKNOWN","APPLYING","FAILED"})
    void expired_receipt_cannot_hide_actual_unresolved_effects(String state) {
        partialPlan();jdbc.update("UPDATE change_proposal SET status=? WHERE id=8",state);
        assertThatThrownBy(() -> service.renew(runId,1,request())).isInstanceOf(RefreshRecoveryException.class);
        unchanged();
    }
    @ParameterizedTest @ValueSource(strings={"newer","generation","claim","external","policy","fresh","assessment","proposal","receipt"})
    void changing_evidence_or_ownership_never_rotates(String changed) {
        partialPlan();
        switch(changed) {
            case "newer" -> jdbc.execute("INSERT INTO response_capture(capture_id,store_id,source,received_at,status) VALUES('newer',1,'NAVER',now(),'RECEIVED')");
            case "generation" -> jdbc.execute("UPDATE store_sync_state SET attempt_seq=2");
            case "claim" -> jdbc.update("UPDATE store_sync_state SET claim_token=?",UUID.randomUUID());
            case "external" -> jdbc.execute("UPDATE store_sync_state SET external_id='other'");
            case "policy" -> when(automatic.currentPolicyVersion()).thenReturn("changed");
            case "fresh" -> jdbc.execute("UPDATE response_capture SET observed_at=now()");
            case "assessment" -> jdbc.execute("UPDATE response_capture SET processed_response='{\"captureId\":\"wrong\",\"assessment\":\"READY\"}'");
            case "proposal" -> jdbc.execute("UPDATE change_proposal SET new_value='4000' WHERE id=8");
            case "receipt" -> ((ObjectNode)receipt.path("automaticApply")).put("unknown",1);
        }
        assertThatThrownBy(() -> service.renew(runId,1,request())).isInstanceOf(RefreshRecoveryException.class);
        unchanged();
    }
    @Test void active_serving_barrier_blocks_rotation_without_changing_identity() {
        try(var scope=barrier.lockApproval(1)) {
            assertThatThrownBy(() -> service.renew(runId,1,request())).isInstanceOf(org.springframework.dao.CannotAcquireLockException.class);
            unchanged();
        }
        assertThat(service.renew(runId,1,request()).replayed()).isFalse();
    }
    @Test void expired_result_masking_an_already_approved_proposal_keeps_the_confirmed_effect() {
        partialPlan();jdbc.execute("UPDATE change_proposal SET status='APPROVED' WHERE id=8");
        service.renew(runId,1,request());
        assertThat(jdbc.queryForObject("SELECT already_applied_count FROM refresh_run_attempt",Integer.class)).isEqualTo(1);
    }
}

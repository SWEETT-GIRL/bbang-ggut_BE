package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

@EnabledIfEnvironmentVariable(named="DATAOPS_REFRESH_TEST_URL", matches="jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/[a-z0-9_]+")
class CycleBatchPostgresTest {
    @TempDir Path root;
    private JdbcTemplate admin, jdbc;
    private DriverManagerDataSource source;
    private String schema;
    private java.sql.Connection fixtureGate;
    private final UUID runId = UUID.randomUUID();
    @BeforeEach void setup() throws Exception {
        String url = System.getenv("DATAOPS_REFRESH_TEST_URL"), password = System.getenv("DATAOPS_REFRESH_TEST_PASSWORD");
        admin = new JdbcTemplate(new DriverManagerDataSource(url,"postgres",password));
        fixtureGate = admin.getDataSource().getConnection();
        try (var statement = fixtureGate.createStatement()) { statement.execute("SELECT pg_advisory_lock(1072,99)"); }
        schema = "cycle_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        source = new DriverManagerDataSource(url + "?currentSchema=" + schema,"postgres",password);
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE store_sync_state(id bigint PRIMARY KEY)");
        new ResourceDatabasePopulator(new ClassPathResource("db/dataops-migration/V20261129010000__refresh_batch_execution.sql"),
            new ClassPathResource("db/dataops-migration/V20261129020000__freshness_cycle_execution.sql")).execute(source);
    }
    @AfterEach void cleanup() throws Exception {
        try { if (schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE"); }
        finally { if (fixtureGate != null) fixtureGate.close(); }
    }
    private CyclePlan plan() {
        var stages = new ArrayList<CyclePlan.Stage>();
        stages.add(new CyclePlan.Stage("pull","cloud_public_pull.py",List.of(),List.of("pull"),List.of()));
        stages.add(new CyclePlan.Stage("verify","localdata_new_verify.py",List.of(),List.of("verify"),List.of("pull")));
        stages.add(new CyclePlan.Stage("candidates","cloud_candidates.py",List.of(),List.of("candidates"),List.of("verify")));
        stages.add(new CyclePlan.Stage("closures","localdata_status_delta.py",List.of(),List.of("closures"),List.of("pull")));
        return new CyclePlan("public",root,CyclePlan.JSON.createObjectNode(),stages);
    }
    private int complete(CyclePlan.Stage stage) throws Exception { Files.writeString(root.resolve(stage.name()),"fixed"); return 0; }

    @Test void failed_verification_does_not_block_closures_and_restart_skips_successful_steps() throws Exception {
        var called = new ArrayList<String>();
        try (var work = new CycleWorkRepository(source.getConnection(),runId,plan())) {
            assertThat(CycleBatchMain.execute(plan(),work,source,runId,stage -> {
                called.add(stage.name()); return stage.name().equals("verify") ? 3 : complete(stage);
            })).isEqualTo(3);
        }
        assertThat(called).containsExactly("pull","verify","closures"); called.clear();
        try (var work = new CycleWorkRepository(source.getConnection(),runId,plan())) {
            assertThat(CycleBatchMain.execute(plan(),work,source,runId,stage -> { called.add(stage.name()); return complete(stage); })).isZero();
            assertThatThrownBy(() -> new CycleWorkRepository(source.getConnection(),UUID.randomUUID(),plan())).isInstanceOf(IllegalStateException.class);
        }
        assertThat(called).containsExactly("verify","candidates");
        assertThat(jdbc.queryForList("SELECT status FROM batch_job_execution ORDER BY job_execution_id",String.class)).containsExactly("FAILED","COMPLETED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM batch_job_instance",Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM batch_step_execution WHERE step_name='closures'",Long.class)).isEqualTo(1);
        Files.writeString(root.resolve("pull"),"tampered");
        assertThatThrownBy(() -> new CycleWorkRepository(source.getConnection(),runId,plan())).hasMessageContaining("artifact changed");
    }

    @Test @org.junit.jupiter.api.Timeout(15) void checkpoint_failure_keeps_committed_success_and_restart_rebuilds_it() throws Exception {
        var called = new ArrayList<String>();
        Files.createDirectory(root.resolve("checkpoint.json")); // SQL 커밋 후 실제 파일 발행 실패를 유발한다.
        try (var work = new CycleWorkRepository(source.getConnection(),runId,plan())) {
            assertThatThrownBy(() -> CycleBatchMain.execute(plan(),work,source,runId,stage -> {
                called.add(stage.name()); return complete(stage);
            })).isInstanceOf(IllegalStateException.class).hasMessageContaining("checkpoint");
            assertThat(work.code("pull")).isZero();
            work.record(plan().stages().get(0),1); // 커밋 응답이 불확실해도 기존 성공을 지우지 않는다.
            assertThat(work.code("pull")).isZero();
            work.verifyCompleted();
        }
        assertThat(called).containsExactly("pull"); called.clear();
        Files.move(root.resolve("checkpoint.json"),root.resolve("failed-checkpoint-directory"));
        try (var work = new CycleWorkRepository(source.getConnection(),runId,plan())) {
            assertThat(CycleBatchMain.execute(plan(),work,source,runId,stage -> {
                called.add(stage.name()); return complete(stage);
            })).isZero();
        }
        assertThat(called).containsExactlyInAnyOrder("verify","candidates","closures");
        assertThat(CyclePlan.JSON.readTree(Files.readString(root.resolve("checkpoint.json")))
            .path("stages").path("pull").path("exit_code").asInt()).isZero();
        assertThat(jdbc.queryForList("SELECT status FROM batch_job_execution ORDER BY job_execution_id",String.class))
            .containsExactly("FAILED","COMPLETED");
    }

    @Test void incomplete_pull_blocks_every_dependent_step_and_missing_output_cannot_complete() throws Exception {
        var called = new ArrayList<String>();
        try (var work = new CycleWorkRepository(source.getConnection(),runId,plan())) {
            assertThat(CycleBatchMain.execute(plan(),work,source,runId,stage -> { called.add(stage.name()); return 4; })).isEqualTo(4);
        }
        assertThat(called).containsExactly("pull");
        try (var work = new CycleWorkRepository(source.getConnection(),runId,plan())) {
            assertThat(CycleBatchMain.execute(plan(),work,source,runId,stage -> 0)).isEqualTo(1);
            assertThat(work.code("pull")).isEqualTo(1);
        }
    }

    @Test void closure_failure_does_not_stop_the_longer_new_candidate_branch() throws Exception {
        var called = new ArrayList<String>();
        try (var work = new CycleWorkRepository(source.getConnection(),runId,plan())) {
            assertThat(CycleBatchMain.execute(plan(),work,source,runId,stage -> {
                called.add(stage.name()); return stage.name().equals("closures") ? 4 : complete(stage);
            })).isEqualTo(4);
            assertThat(work.code("candidates")).isZero();
        }
        assertThat(called).containsExactlyInAnyOrder("pull","verify","candidates","closures");
        called.clear();
        try (var work = new CycleWorkRepository(source.getConnection(),runId,plan())) {
            assertThat(CycleBatchMain.execute(plan(),work,source,runId,stage -> { called.add(stage.name()); return complete(stage); })).isZero();
        }
        assertThat(called).containsExactly("closures");
    }

    @Test void completed_ledger_reconciles_without_repeating_side_effect_and_scope_is_immutable() throws Exception {
        try (var work = new CycleWorkRepository(source.getConnection(),runId,plan())) {
            for (var stage : plan().stages()) { complete(stage); work.record(stage,0); }
        }
        try (var work = new CycleWorkRepository(source.getConnection(),runId,plan())) {
            assertThat(CycleBatchMain.execute(plan(),work,source,runId,stage -> { throw new AssertionError("repeated side effect"); })).isZero();
        }
        var altered = new CyclePlan("public",root,CyclePlan.JSON.createObjectNode().put("dataset","changed"),plan().stages());
        assertThatThrownBy(() -> new CycleWorkRepository(source.getConnection(),runId,altered)).hasMessageContaining("identity changed");
    }
}

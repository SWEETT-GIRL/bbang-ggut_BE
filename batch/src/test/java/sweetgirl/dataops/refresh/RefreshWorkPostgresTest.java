package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.Query;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import sweetgirl.dataops.sync.repository.StoreSyncStateRepository;
import tools.jackson.databind.JsonNode;

@EnabledIfEnvironmentVariable(named="DATAOPS_REFRESH_TEST_URL", matches="jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/[a-z0-9_]+")
class RefreshWorkPostgresTest {
    @org.junit.jupiter.api.io.TempDir Path root;
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private DriverManagerDataSource source;
    private String schema;
    private java.sql.Connection fixtureGate;
    private final UUID runId = UUID.randomUUID();
    private final Path workDir = Path.of("/local-only/refresh-test");

    @BeforeEach void setup() throws Exception {
        String url = System.getenv("DATAOPS_REFRESH_TEST_URL");
        String password = System.getenv("DATAOPS_REFRESH_TEST_PASSWORD");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", password));
        fixtureGate = admin.getDataSource().getConnection();
        try (var statement = fixtureGate.createStatement()) { statement.execute("SELECT pg_advisory_lock(1072,99)"); }
        schema = "refresh_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "postgres", password);
        jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            CREATE TABLE store_sync_state(id bigint PRIMARY KEY, store_id bigint,source text,state text,
            external_id text,next_due_at timestamp,last_attempt_at timestamp,claimed_at timestamp,
            claim_token uuid,attempt_seq bigint NOT NULL DEFAULT 0)
            """);
        jdbc.execute("CREATE TABLE response_capture(capture_id text PRIMARY KEY)");
        new ResourceDatabasePopulator(new ClassPathResource("db/dataops-migration/V20261129010000__refresh_batch_execution.sql"), new ClassPathResource("db/dataops-migration/V20261129020000__freshness_cycle_execution.sql"), new ClassPathResource("db/dataops-migration/V20261129030000__refresh_shared_spool.sql"), new ClassPathResource("db/dataops-migration/V20261129040000__refresh_expired_observation_recovery.sql")).execute(source);
        jdbc.execute("INSERT INTO store_sync_state(id,store_id,source,state,external_id,next_due_at) SELECT n,n,'NAVER','ACTIVE',n::text,localtimestamp-interval '1 day' FROM generate_series(1,21) n");
    }
    @AfterEach void cleanup() throws Exception {
        try { if (schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE"); }
        finally { if (fixtureGate != null) fixtureGate.close(); }
    }

    @Test void released_session_resumes_original_claims_without_waiting_two_hours() throws Exception {
        RefreshWorkRepository.Work stopped;
        try (var work = new RefreshWorkRepository(source.getConnection())) {
            work.plan(runId,20,"http://localhost:1",workDir);
            for (int n=1;n<=7;n++) {
                var item=work.next(runId).orElseThrow(); assertThat(item.storeId()).isEqualTo(n);
                work.complete(runId,item,"READY","{}");
            }
            stopped=work.next(runId).orElseThrow();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM store_sync_state WHERE attempt_seq=1",Long.class)).isEqualTo(10);
            assertThatThrownBy(() -> work.finish(runId)).isInstanceOf(IllegalStateException.class);
        }
        try (var work = new RefreshWorkRepository(source.getConnection())) {
            work.plan(runId,20,"http://localhost:1",workDir);
            assertThat(work.next(runId).orElseThrow()).isEqualTo(stopped);
            for (int n=8;n<=20;n++) {
                var item=work.next(runId).orElseThrow();
                assertThat(item.storeId()).isEqualTo(n); assertThat(item.attemptSeq()).isEqualTo(1);
                work.complete(runId,item,n>18 ? "HELD" : n>16 ? "PARTIAL" : "READY","{}");
            }
            assertThat(work.finish(runId)).containsEntry("pending",0L).containsEntry("held",2L);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM store_sync_state WHERE refresh_run_id IS NOT NULL",Long.class)).isZero();
        }
    }

    @Test void metrics_follow_committed_policy_outcome_instead_of_raw_assessment() throws Exception {
        try (var work = new RefreshWorkRepository(source.getConnection())) {
            work.plan(runId,4,"http://localhost:1",workDir);
            work.complete(runId,work.next(runId).orElseThrow(),"HELD",
                "{\"assessment\":\"READY\",\"changed\":true,\"automaticApply\":{\"held\":1}}");
            work.complete(runId,work.next(runId).orElseThrow(),"HELD","{\"assessment\":\"PARTIAL\",\"changed\":true}");
            work.complete(runId,work.next(runId).orElseThrow(),"PARTIAL","{\"assessment\":\"PARTIAL\",\"changed\":true,\"automaticApply\":{\"excluded\":2}}");
            work.complete(runId,work.next(runId).orElseThrow(),"READY","{\"assessment\":\"READY\",\"changed\":true}");
            assertThat(work.metrics(runId)).containsEntry("held",2L).containsEntry("partial",1L)
                .containsEntry("changed",1L).containsEntry("attempted",4L).containsEntry("auto_apply_held",1L)
                .containsEntry("auto_apply_excluded",2L);
            assertThat(work.finish(runId)).containsEntry("held",2L).containsEntry("partial",1L);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"recover-retained,3", "recover-retained,4", "refresh-items,3", "refresh-items,1", "budget,4"})
    void source_exit_is_preserved_in_process_status_and_persisted_step_diagnostics(String phase, int code) throws Exception {
        Path worker = root.resolve("worker.py");
        java.nio.file.Files.writeString(worker,"import sys\nsys.exit(0 if '--prepare-context' in sys.argv else " + code + ")\n");
        var options = new RefreshOptions(runId,1,"http://localhost:1",root,"python3",worker,
            List.of(),root.resolve("spool"),phase.equals("budget") ? 0.000001 : 60, phase.equals("recover-retained") ? worker : null);
        assertThat(new RefreshJobRunner().execute(options,source)).isEqualTo(code);
        var summary = CyclePlan.JSON.readTree(java.nio.file.Files.readString(root.resolve("summary.json")));
        assertThat(summary.path("jobStatus").asString()).isEqualTo("FAILED");
        assertThat(summary.path("pending").asLong()).isEqualTo(1);
        String stepName = phase.equals("budget") ? "refresh-items" : phase;
        var failed = java.util.stream.StreamSupport.stream(summary.path("steps").spliterator(),false)
            .filter(step -> step.path("name").asString().equals(stepName)).findFirst().orElseThrow();
        assertThat(failed.path("exit_code").asInt()).isEqualTo(code);
        var repository = RefreshBatchConfiguration.repository(source,new org.springframework.jdbc.support.JdbcTransactionManager(source));
        var persisted = repository.getLastJobExecution("dataops-refresh",
            new org.springframework.batch.core.job.parameters.JobParametersBuilder().addString("runId",runId.toString()).toJobParameters());
        persisted = repository.getJobExecution(persisted.getId());
        assertThat(persisted.getStepExecutions().stream().filter(step -> step.getStepName().equals(stepName)).findFirst().orElseThrow()
            .getExecutionContext().getInt("sourceExitCode")).isEqualTo(code);
    }

    @Test
    @Timeout(20)
    void successful_worker_without_collection_receipt_fails_and_keeps_original_work_pending() throws Exception {
        Path worker = root.resolve("worker.py");
        Files.writeString(worker,"import sys\nsys.exit(0)\n");
        RefreshOptions options = new RefreshOptions(runId,1,"http://localhost:1",root,"python3",worker,
            List.of(),root.resolve("spool"),60,null);

        assertThat(new RefreshJobRunner().execute(options,source)).isEqualTo(1);

        JsonNode summary = CyclePlan.JSON.readTree(Files.readString(root.resolve("summary.json")));
        assertThat(summary.path("jobStatus").asString()).isEqualTo("FAILED");
        assertThat(summary.path("pending").asLong()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_run_item WHERE outcome='PENDING'",Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM store_sync_state WHERE refresh_run_id IS NOT NULL",Long.class)).isEqualTo(1);
        JobRepository repository = RefreshBatchConfiguration.repository(source,new JdbcTransactionManager(source));
        JobExecution latest = repository.getLastJobExecution("dataops-refresh",
            new JobParametersBuilder().addString("runId",runId.toString()).toJobParameters());
        JobExecution persisted = repository.getJobExecution(latest.getId());
        assertThat(persisted.getStatus()).isEqualTo(BatchStatus.FAILED);
        StepExecution failed = persisted.getStepExecutions().stream()
            .filter(step -> step.getStepName().equals("refresh-items")).findFirst().orElseThrow();
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(failed.getExecutionContext().getInt("sourceExitCode")).isEqualTo(1);
        assertThat(failed.getWriteCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 3, 4})
    @Timeout(30)
    void parallel_spring_configuration_preserves_failure_restart_and_effective_settings(int sourceExitCode) throws Exception {
        Path worker = root.resolve("parallel-worker.py");
        Files.writeString(worker, parallelWorker(sourceExitCode));
        RefreshOptions options = new RefreshOptions(runId, 2, "http://localhost:1", root, "python3", worker,
            List.of(), root.resolve("spool"), 60, null, 2, 2);

        assertThat(new RefreshJobRunner().execute(options, source)).isEqualTo(sourceExitCode);
        JsonNode first = CyclePlan.JSON.readTree(Files.readString(root.resolve("summary.json")));
        assertThat(first.path("collectionWorkers").asInt()).isEqualTo(2);
        assertThat(first.path("effectiveConfigurationKnown").asBoolean()).isTrue();
        List<Map<String, Object>> identities = jdbc.queryForList(
            "SELECT capture_id,attempt_seq FROM refresh_run_item ORDER BY ordinal");
        if (sourceExitCode != 0) {
            assertThat(first.path("jobStatus").asString()).isEqualTo("FAILED");
            assertThat(first.path("pending").asLong()).isEqualTo(2);
            assertThat(first.path("steps").findValuesAsString("name")).doesNotContain("reconcile-completion");
            assertThat(new RefreshJobRunner().execute(options, source)).isZero();
        }
        JsonNode completed = CyclePlan.JSON.readTree(Files.readString(root.resolve("summary.json")));
        assertThat(completed.path("jobStatus").asString()).isEqualTo("COMPLETED");
        assertThat(completed.path("pending").asLong()).isZero();
        assertThat(completed.path("ready").asLong()).isEqualTo(2);
        assertThat(completed.path("chunkSize").asInt()).isEqualTo(2);
        assertThat(completed.path("collectionWorkers").asInt()).isEqualTo(2);
        assertThat(completed.path("effectiveConfigurationKnown").asBoolean()).isTrue();
        assertThat(jdbc.queryForList("SELECT capture_id,attempt_seq FROM refresh_run_item ORDER BY ordinal"))
            .isEqualTo(identities);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM store_sync_state WHERE refresh_run_id IS NOT NULL", Long.class))
            .isZero();
    }

    private String parallelWorker(int sourceExitCode) {
        return """
            import json, sys, time
            from pathlib import Path
            args = dict(zip(sys.argv[1::2], sys.argv[2::2]))
            root = Path(__file__).parent
            if '--prepare-context' in args:
                for marker in root.glob('started-*.marker'):
                    marker.unlink()
                sys.exit(0)
            request = json.loads(Path(args['--request']).read_text())
            capture = request['observationId']
            if args['--phase'] == 'collect':
                (root / f"started-{request['storeId']}.marker").touch()
                deadline = time.monotonic() + 5
                while len(list(root.glob('started-*.marker'))) < 2:
                    if time.monotonic() >= deadline:
                        raise RuntimeError('Both collection workers must start before either can finish')
                    time.sleep(0.01)
                failed = root / 'failed-once.marker'
                if request['storeId'] == 2 and %d != 0 and not failed.exists():
                    failed.touch()
                    sys.exit(%d)
                response = dict(collected=True, captureId=capture, storeId=request['storeId'],
                                attemptSeq=request['attemptSeq'], requestDigest='a' * 64)
            else:
                response = dict(captureId=capture, assessment='READY', changed=False,
                    automaticApply=dict(captureId=capture, applied=0, alreadyApplied=0,
                                        held=0, failed=0, unknown=0, items=[]))
            Path(args['--receipt']).write_text(json.dumps(response))
            """.formatted(sourceExitCode, sourceExitCode);
    }

    @Test void concurrent_coordinator_and_changed_parameters_are_rejected() throws Exception {
        try (var work = new RefreshWorkRepository(source.getConnection())) {
            work.plan(runId,20,"http://localhost:1",workDir);
            assertThatThrownBy(() -> new RefreshWorkRepository(source.getConnection())).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> work.plan(runId,19,"http://localhost:1",workDir)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> work.plan(runId,20,"http://localhost:2",workDir)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> work.plan(runId,20,"http://localhost:1",Path.of("/different"))).isInstanceOf(IllegalArgumentException.class);
            work.plan(UUID.randomUUID(),1,"http://localhost:1",workDir);
            var empty = UUID.randomUUID(); work.plan(empty,20,"http://localhost:1",workDir);
            assertThat(work.finish(empty)).containsEntry("planned_count",0);
        }
    }

    @Test void legacy_cannot_claim_unfetched_reserved_rows_even_after_lease_expiry() throws Exception {
        try (var work = new RefreshWorkRepository(source.getConnection())) {
            work.plan(runId,20,"http://localhost:1",workDir); work.next(runId);
            jdbc.execute("UPDATE store_sync_state SET last_attempt_at=localtimestamp-interval '3 hours'");
            String query = StoreSyncStateRepository.class.getMethod("claimSelectedDue",List.class,LocalDateTime.class,
                LocalDateTime.class,int.class,UUID.class).getAnnotation(Query.class).value();
            int claimed=new NamedParameterJdbcTemplate(source).update(query,Map.of("storeIds",List.of(1L,6L,9L,21L),
                "now",LocalDateTime.now(),"leaseExpiry",LocalDateTime.now().minusHours(2),"limit",5,"token",UUID.randomUUID()));
            assertThat(claimed).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT attempt_seq FROM store_sync_state WHERE id=9",Long.class)).isZero();
        }
    }

    @Test void selected_scope_is_fixed_and_partly_ineligible_selection_is_not_silently_completed() throws Exception {
        try (var work = new RefreshWorkRepository(source.getConnection())) {
            assertThatThrownBy(() -> work.plan(runId,20,"http://localhost:1",workDir,List.of(1L,99L),workDir.resolve("spool")))
                .isInstanceOf(IllegalStateException.class);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_run",Long.class)).isZero();
            work.plan(runId,20,"http://localhost:1",workDir,List.of(3L,1L),workDir.resolve("spool"));
            assertThat(work.counts(runId)).containsEntry("planned_count",2);
            assertThatThrownBy(() -> work.plan(runId,20,"http://localhost:1",workDir,List.of(1L),workDir.resolve("spool")))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(work.next(runId).orElseThrow().storeId()).isEqualTo(1);
        }
    }

    @Test void lost_generation_and_missing_retained_evidence_do_not_complete() throws Exception {
        try (var work=new RefreshWorkRepository(source.getConnection())) {
            work.plan(runId,20,"http://localhost:1",workDir);
            var item=work.next(runId).orElseThrow();
            jdbc.update("INSERT INTO response_capture VALUES(?)",item.captureId().toString());
            assertThatThrownBy(() -> work.requireRetainedEvidence(item,workDir)).isInstanceOf(IllegalStateException.class);
            jdbc.update("UPDATE store_sync_state SET attempt_seq=attempt_seq+1 WHERE store_id=?",item.storeId());
            assertThatThrownBy(() -> work.complete(runId,item,"READY","{}")).isInstanceOf(IllegalStateException.class);
            assertThat(work.counts(runId)).containsEntry("pending",20L);
        }
    }

    @Test void legacy_statement_started_before_reservation_commit_cannot_steal_the_row() throws Exception {
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var gate = source.getConnection(); var work = new RefreshWorkRepository(source.getConnection())) {
            try (var statement=gate.createStatement()) { statement.execute("SELECT pg_advisory_lock(1072,2)"); }
            String query = StoreSyncStateRepository.class.getMethod("claimSelectedDue",List.class,LocalDateTime.class,
                LocalDateTime.class,int.class,UUID.class).getAnnotation(Query.class).value();
            String gated = "WITH gate AS MATERIALIZED (SELECT pg_advisory_xact_lock(1072,2)) "
                + query.replace("WHERE state = 'ACTIVE'", "WHERE (SELECT count(*) FROM gate)=1 AND state = 'ACTIVE'");
            var future = executor.submit(() -> new NamedParameterJdbcTemplate(source).update(gated,
                Map.of("storeIds",List.of(1L),"now",LocalDateTime.now(),"leaseExpiry",LocalDateTime.now().minusHours(2),
                    "limit",1,"token",UUID.randomUUID())));
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND classid=1072 AND objid=2 AND NOT granted",Long.class)==0) {
                if (System.nanoTime()>deadline) throw new AssertionError("Legacy statement did not reach the snapshot gate");
                Thread.sleep(10);
            }
            work.plan(runId,20,"http://localhost:1",workDir);
            try (var statement=gate.createStatement()) { statement.execute("SELECT pg_advisory_unlock(1072,2)"); }
            assertThat(future.get(5,java.util.concurrent.TimeUnit.SECONDS)).isZero();
            assertThat(jdbc.queryForObject("SELECT attempt_seq FROM store_sync_state WHERE id=1",Long.class)).isZero();
            assertThat(work.next(runId).orElseThrow().attemptSeq()).isEqualTo(1);
        } finally { executor.shutdownNow(); }
    }
}

package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.configuration.support.MapJobRegistry;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.support.TaskExecutorJobOperator;
import org.springframework.batch.core.listener.StepExecutionListener;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.core.step.tasklet.TaskletStep;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@EnabledIfEnvironmentVariable(named="DATAOPS_REFRESH_TEST_URL", matches="jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/[a-z0-9_]+")
@Timeout(45)
class RefreshChunkPostgresTest {
    private final UUID runId = UUID.randomUUID();
    private final Path workDir = Path.of("/local-only/chunk-test");
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private DriverManagerDataSource source;
    private JobRepository observer;
    private Connection fixtureGate;
    private String schema;

    @BeforeEach
    void setup() throws Exception {
        String url = System.getenv("DATAOPS_REFRESH_TEST_URL");
        String password = System.getenv("DATAOPS_REFRESH_TEST_PASSWORD");
        DriverManagerDataSource adminSource = new DriverManagerDataSource(url + "?connectTimeout=5&socketTimeout=35", "postgres", password);
        admin = new JdbcTemplate(adminSource);
        fixtureGate = adminSource.getConnection();
        try (Statement statement = fixtureGate.createStatement()) {
            statement.setQueryTimeout(30);
            statement.execute("SELECT pg_advisory_lock(1072,99)");
        }
        schema = "refresh_chunk_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        source = new DriverManagerDataSource(url + "?currentSchema=" + schema + "&connectTimeout=5&socketTimeout=10", "postgres", password);
        jdbc = new JdbcTemplate(source);
        jdbc.setQueryTimeout(10);
        jdbc.execute("""
            CREATE TABLE store_sync_state(id bigint PRIMARY KEY, store_id bigint,source text,state text,
            external_id text,next_due_at timestamp,last_attempt_at timestamp,claimed_at timestamp,
            claim_token uuid,attempt_seq bigint NOT NULL DEFAULT 0)
            """);
        jdbc.execute("CREATE TABLE response_capture(capture_id text PRIMARY KEY)");
        new ResourceDatabasePopulator(
            new ClassPathResource("db/dataops-migration/V20261129010000__refresh_batch_execution.sql"),
            new ClassPathResource("db/dataops-migration/V20261129020000__freshness_cycle_execution.sql"),
            new ClassPathResource("db/dataops-migration/V20261129030000__refresh_shared_spool.sql"),
            new ClassPathResource("db/dataops-migration/V20261129040000__refresh_expired_observation_recovery.sql")).execute(source);
        jdbc.execute("""
            INSERT INTO store_sync_state(id,store_id,source,state,external_id,next_due_at)
            SELECT n,n,'NAVER','ACTIVE',n::text,localtimestamp-interval '1 day' FROM generate_series(1,20) n
            """);
        observer = RefreshBatchConfiguration.repository(source, new JdbcTransactionManager(source));
    }

    @AfterEach
    void cleanup() throws Exception {
        try {
            if (schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
        } finally {
            if (fixtureGate != null) fixtureGate.close();
        }
    }

    @Test
    void conventional_chunks_commit_twenty_distinct_items_and_their_checkpoint() throws Exception {
        FakeRemote remote = new FakeRemote();
        try (RefreshWorkRepository work = preparedWork()) {
            JobExecution execution = launch(work, remote.client, ignored -> {});

            assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
            StepExecution step = persisted(execution);
            assertThat(step.getReadCount()).isEqualTo(20);
            assertThat(step.getWriteCount()).isEqualTo(20);
            assertThat(step.getCommitCount()).isGreaterThanOrEqualTo(4);
            assertThat(checkpoint(step)).isEqualTo(20);
            assertThat(remote.collected).containsExactlyElementsOf(IntStream.rangeClosed(1,20).boxed().toList());
            assertThat(remote.effects).hasSize(20);
            assertThat(ready()).isEqualTo(20);
            assertThat(reserved()).isZero();
            assertThat(work.finish(runId)).containsEntry("pending",0L);
        }
    }

    @Test
    void partial_remote_success_replays_the_same_captures_without_duplicate_effects() throws Exception {
        FakeRemote remote = new FakeRemote();
        remote.failAt = 8;
        JobExecution failed;
        List<Map<String,Object>> originalCaptures;
        try (RefreshWorkRepository work = preparedWork()) {
            originalCaptures = captures();
            failed = launch(work, remote.client, ignored -> {});
            assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
            assertThat(checkpoint(persisted(failed))).isEqualTo(5);
            assertThat(ready()).isEqualTo(5);
            assertThat(reserved()).isEqualTo(15);
            assertThat(remote.effects).hasSize(7);
        }

        remote.collected.clear();
        try (RefreshWorkRepository work = preparedWork()) {
            JobExecution resumed = launch(work, remote.client, ignored -> {});

            assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
            assertThat(resumed.getJobInstance().getId()).isEqualTo(failed.getJobInstance().getId());
            assertThat(resumed.getId()).isNotEqualTo(failed.getId());
            assertThat(persisted(resumed).getReadCount()).isEqualTo(15);
            assertThat(persisted(resumed).getWriteCount()).isEqualTo(15);
            assertThat(checkpoint(persisted(resumed))).isEqualTo(20);
            assertThat(remote.collected).containsExactlyElementsOf(IntStream.rangeClosed(6,20).boxed().toList());
            assertThat(remote.deliveries.get(6)).isEqualTo(2);
            assertThat(remote.deliveries.get(7)).isEqualTo(2);
            assertThat(remote.effects).hasSize(20);
            assertThat(captures()).isEqualTo(originalCaptures);
            assertThat(ready()).isEqualTo(20);
            assertThat(reserved()).isZero();
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints={1,4})
    void failure_after_reader_update_rolls_back_ledger_and_persisted_checkpoint(int workers) throws Exception {
        FakeRemote remote = new FakeRemote();
        AtomicBoolean registered = new AtomicBoolean();
        AtomicInteger callbacks = new AtomicInteger();
        AtomicInteger checkpointBeforeFailure = new AtomicInteger(-1);
        JobExecution failed;
        try (RefreshWorkRepository work = preparedWork()) {
            failed = launch(work, remote.client, step -> {
                if (!registered.compareAndSet(false,true)) return;
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void beforeCommit(boolean readOnly) {
                        callbacks.incrementAndGet();
                        checkpointBeforeFailure.set(checkpoint(step));
                        throw new IllegalStateException("Injected failure after ItemStream.update");
                    }
                });
            },5,workers);

            assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
            assertThat(callbacks).hasValue(1);
            assertThat(checkpointBeforeFailure).hasValue(5);
            assertThat(checkpoint(persisted(failed))).isZero();
            assertThat(ready()).isZero();
            assertThat(reserved()).isEqualTo(20);
            assertThat(remote.effects).hasSize(5);
        }

        try (RefreshWorkRepository work = preparedWork()) {
            JobExecution resumed = launch(work, remote.client, ignored -> {},5,workers);
            assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
            assertThat(resumed.getJobInstance().getId()).isEqualTo(failed.getJobInstance().getId());
            assertThat(checkpoint(persisted(resumed))).isEqualTo(20);
            assertThat(remote.effects).hasSize(20);
            assertThat(remote.deliveries.get(1)).isEqualTo(2);
            assertThat(ready()).isEqualTo(20);
        }
    }

    @Test
    void lost_owner_connection_cannot_complete_items_or_release_their_reservations() throws Exception {
        FakeRemote remote = new FakeRemote();
        Connection owner = source.getConnection();
        AtomicReference<JobExecution> execution = new AtomicReference<>();
        try (RefreshWorkRepository work = new RefreshWorkRepository(owner)) {
            prepare(work);
            remote.closeOwner = owner;

            Throwable failure = catchThrowable(() -> execution.set(launch(work, remote.client, ignored -> {})));

            assertThat(owner.isClosed()).isTrue();
            assertThat(remote.effects).hasSize(5);
            assertThat(failure != null || execution.get().getStatus() != BatchStatus.COMPLETED).isTrue();
            assertThat(ready()).isZero();
            assertThat(reserved()).isEqualTo(20);
            JobExecution stored = observer.getLastJobExecution("refresh-chunk-test", parameters().toJobParameters());
            assertThat(stored).isNotNull();
            StepExecution step = observer.getLastStepExecution(stored.getJobInstance(), "refresh-items");
            assertThat(checkpoint(step)).isZero();
        }
        try (RefreshWorkRepository successor = new RefreshWorkRepository(source.getConnection())) {
            assertThat(successor.counts(runId)).containsEntry("pending",20L);
        }
    }

    @Test
    void writer_requires_the_owner_transaction_before_any_remote_side_effect() throws Exception {
        RefreshWorkerClient client = mock(RefreshWorkerClient.class);
        try (RefreshWorkRepository work = preparedWork()) {
            RefreshWorkerClient.Prepared prepared = new RefreshWorkerClient.Prepared(work.nextAfter(runId,0).orElseThrow(), "a".repeat(64));

            assertThatThrownBy(() -> new RefreshItemWriter(client,work,runId).write(new Chunk<>(List.of(prepared))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("owning connection");

            verifyNoInteractions(client);
            assertThat(ready()).isZero();
            assertThat(reserved()).isEqualTo(20);
        }
    }

    private RefreshWorkRepository preparedWork() throws Exception {
        RefreshWorkRepository work = new RefreshWorkRepository(source.getConnection());
        try { prepare(work); return work; }
        catch (Exception failure) { work.close(); throw failure; }
    }

    static java.util.stream.Stream<Arguments> concurrencyConfigurations() {
        return java.util.stream.Stream.of(1,5,10).flatMap(chunk ->
            java.util.stream.Stream.of(1,2,4).map(workers -> Arguments.of(chunk,workers)));
    }

    @ParameterizedTest
    @MethodSource("concurrencyConfigurations")
    void concurrent_collection_preserves_transaction_and_restarts_remote_partial_success(int chunk, int workers) throws Exception {
        FakeRemote remote = new FakeRemote();
        remote.failAt = 8;
        Thread owner = Thread.currentThread();
        org.mockito.Mockito.doAnswer(invocation -> {
            assertThat(Thread.currentThread()).isSameAs(owner);
            return null;
        }).when(remote.client).validateCollection(any());
        when(remote.client.collectValidated(any())).thenAnswer(invocation -> {
            assertThat(Thread.currentThread()).isNotSameAs(owner);
            RefreshWorkRepository.Work target = invocation.getArgument(0);
            return new RefreshWorkerClient.Prepared(target,"a".repeat(64));
        });
        JobExecution failed;
        List<Map<String,Object>> identities;
        try (RefreshWorkRepository work = preparedWork()) {
            identities = captures();
            failed = launch(work,remote.client,ignored -> {},chunk,workers);
            assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
            assertThat(checkpoint(persisted(failed))).isEqualTo(7/chunk*chunk);
            assertThat(ready()).isEqualTo(7/chunk*chunk);
            assertThat(remote.effects).hasSize(7);
        }
        try (RefreshWorkRepository work = preparedWork()) {
            JobExecution completed = launch(work,remote.client,ignored -> {},chunk,workers);
            assertThat(completed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
            assertThat(completed.getJobInstance().getId()).isEqualTo(failed.getJobInstance().getId());
            assertThat(checkpoint(persisted(completed))).isEqualTo(20);
            assertThat(ready()).isEqualTo(20);
            assertThat(reserved()).isZero();
            assertThat(remote.effects).hasSize(20);
            assertThat(captures()).isEqualTo(identities);
        }
    }

    private void prepare(RefreshWorkRepository work) {
        work.plan(runId,20,"http://localhost:1",workDir);
        work.prepareClaims(runId);
    }

    @Test
    void interrupted_shutdown_persists_failure_and_does_not_run_reconciliation() throws Exception {
        RefreshAsyncProcessor processor = new RefreshAsyncProcessor(mock(RefreshWorkerClient.class), 2, 5);
        AtomicBoolean reconciled = new AtomicBoolean();
        try (RefreshWorkRepository work = new RefreshWorkRepository(source.getConnection())) {
            JobRepository repository = RefreshBatchConfiguration.repository(work.dataSource(), work.transactionManager());
            StepExecutionListener interruptBeforeShutdown = new StepExecutionListener() {
                @Override public ExitStatus afterStep(StepExecution execution) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            };
            StepExecutionListener clearAfterShutdown = new StepExecutionListener() {
                @Override public ExitStatus afterStep(StepExecution execution) {
                    Thread.interrupted();
                    return null;
                }
            };
            // afterStep은 등록 역순으로 호출한다. 상태 판정 후 테스트의 JDBC 관측을 위해 interrupt만 지운다.
            Step process = new StepBuilder("refresh-items", repository)
                .tasklet((contribution, context) -> RepeatStatus.FINISHED, work.transactionManager())
                .listener(clearAfterShutdown)
                .listener((StepExecutionListener)processor)
                .listener(interruptBeforeShutdown)
                .build();
            Step reconcile = new StepBuilder("reconcile-completion", repository)
                .tasklet((contribution, context) -> {
                    reconciled.set(true);
                    return RepeatStatus.FINISHED;
                }, work.transactionManager()).build();
            Job job = new JobBuilder("refresh-shutdown-test", repository).start(process).next(reconcile).build();

            JobExecution execution = launchJob(repository, job);

            assertThat(execution.getStatus()).isEqualTo(BatchStatus.FAILED);
            assertThat(execution.getExitStatus().getExitCode()).isEqualTo("FAILED");
            assertThat(persisted(execution).getStatus()).isEqualTo(BatchStatus.FAILED);
            assertThat(reconciled).isFalse();
        } finally {
            Thread.interrupted();
            processor.afterStep(new StepExecution(1L, "cleanup", mock(JobExecution.class)));
        }
    }

    @SuppressWarnings("removal")
    private JobExecution launch(RefreshWorkRepository work, RefreshWorkerClient client, Consumer<StepExecution> afterWrite) throws Exception {
        return launch(work,client,afterWrite,5,1);
    }

    @SuppressWarnings("removal")
    private JobExecution launch(RefreshWorkRepository work, RefreshWorkerClient client, Consumer<StepExecution> afterWrite,
                                int chunkSize, int workers) throws Exception {
        JobRepository repository = RefreshBatchConfiguration.repository(work.dataSource(),work.transactionManager());
        RefreshItemReader reader = new RefreshItemReader(work,runId);
        RefreshItemWriter writer = new RefreshItemWriter(client,work,runId);
        AtomicReference<StepExecution> executing = new AtomicReference<>();
        StepExecutionListener listener = new StepExecutionListener() {
            @Override public void beforeStep(StepExecution stepExecution) { executing.set(stepExecution); }
        };
        Step step;
        if (workers == 1) {
            step = new StepBuilder("refresh-items",repository)
                .<RefreshWorkRepository.Work,RefreshWorkerClient.Prepared>chunk(chunkSize,work.transactionManager())
                .reader(reader).processor(new RefreshItemProcessor(client))
                .writer(chunk -> { writer.write(chunk); afterWrite.accept(executing.get()); })
                .listener(listener).build();
        } else {
            RefreshAsyncProcessor processor = new RefreshAsyncProcessor(client,workers,chunkSize);
            RefreshAsyncWriter asyncWriter = new RefreshAsyncWriter(writer);
            step = new StepBuilder("refresh-items",repository)
                .<RefreshWorkRepository.Work,java.util.concurrent.Future<RefreshWorkerClient.Prepared>>chunk(chunkSize,work.transactionManager())
                .reader(reader).processor(processor)
                .writer(chunk -> { asyncWriter.write(chunk); afterWrite.accept(executing.get()); })
                .listener(listener).listener((StepExecutionListener)processor).build();
        }
        assertThat(step).isInstanceOf(TaskletStep.class);
        Job job = new JobBuilder("refresh-chunk-test",repository).start(step).build();
        return launchJob(repository, job);
    }

    private JobExecution launchJob(JobRepository repository, Job job) throws Exception {
        MapJobRegistry registry = new MapJobRegistry();
        registry.register(job);
        TaskExecutorJobOperator operator = new TaskExecutorJobOperator();
        operator.setJobRepository(repository);
        operator.setJobRegistry(registry);
        operator.setTaskExecutor(new SyncTaskExecutor());
        operator.afterPropertiesSet();
        return operator.start(job,parameters().toJobParameters());
    }

    private JobParametersBuilder parameters() { return new JobParametersBuilder().addString("runId",runId.toString()); }
    private StepExecution persisted(JobExecution execution) {
        return observer.getStepExecution(execution.getStepExecutions().iterator().next().getId());
    }
    private static int checkpoint(StepExecution step) { return step.getExecutionContext().getInt(RefreshItemReader.CHECKPOINT_KEY,0); }
    private long ready() { return jdbc.queryForObject("SELECT count(*) FROM refresh_run_item WHERE outcome='READY'",Long.class); }
    private long reserved() { return jdbc.queryForObject("SELECT count(*) FROM store_sync_state WHERE refresh_run_id IS NOT NULL",Long.class); }
    private List<Map<String,Object>> captures() { return jdbc.queryForList("SELECT ordinal,capture_id,attempt_seq FROM refresh_run_item ORDER BY ordinal"); }

    private static final class FakeRemote {
        private final RefreshWorkerClient client = mock(RefreshWorkerClient.class);
        private final List<Integer> collected = new ArrayList<>();
        private final Map<Integer,Integer> deliveries = new HashMap<>();
        private final Set<UUID> effects = new HashSet<>();
        private int failAt;
        private Connection closeOwner;

        private FakeRemote() throws Exception {
            when(client.collectValidated(any())).thenAnswer(invocation ->
                new RefreshWorkerClient.Prepared(invocation.getArgument(0),"a".repeat(64)));
            when(client.collect(any())).thenAnswer(invocation -> {
                RefreshWorkRepository.Work target = invocation.getArgument(0);
                collected.add(target.ordinal());
                return new RefreshWorkerClient.Prepared(target,"a".repeat(64));
            });
            when(client.submit(any())).thenAnswer(invocation -> {
                RefreshWorkerClient.Prepared prepared = invocation.getArgument(0);
                RefreshWorkRepository.Work target = prepared.target();
                if (target.ordinal() == failAt) {
                    failAt = 0;
                    throw new IllegalStateException("Injected remote failure");
                }
                deliveries.merge(target.ordinal(),1,Integer::sum);
                boolean applied = effects.add(target.captureId());
                String captureId = target.captureId().toString();
                String receipt = CyclePlan.JSON.writeValueAsString(Map.of("captureId",captureId,"assessment","READY","changed",true,
                    "automaticApply",Map.of("captureId",captureId,"applied",applied ? 1 : 0,"alreadyApplied",applied ? 0 : 1,
                        "held",0,"failed",0,"unknown",0,"items",List.of(Map.of("status",applied ? "APPLIED" : "ALREADY_APPLIED")))));
                if (closeOwner != null && target.ordinal() == 5) closeOwner.close();
                return new RefreshWorkerClient.Completed(target,RefreshReceipt.outcome(captureId,CyclePlan.JSON.readTree(receipt)),receipt);
            });
        }
    }
}

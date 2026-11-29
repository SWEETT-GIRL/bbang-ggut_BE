package sweetgirl.dataops.refresh;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.configuration.support.MapJobRegistry;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.builder.FlowBuilder;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.flow.Flow;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.support.TaskExecutorJobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.interceptor.DefaultTransactionAttribute;

public final class CycleBatchMain {
    private static final Logger log = LoggerFactory.getLogger(CycleBatchMain.class);

    private CycleBatchMain() {}

    public static void main(String[] args) {
        int code = 1;
        try {
            if (args.length != 5) throw new IllegalArgumentException("Expected manifest, run ID, Python, stage worker and parent PID");
            Path manifest = Path.of(args[0]).toAbsolutePath();
            CyclePlan plan = CyclePlan.read(manifest);
            DataSource source = new DriverManagerDataSource(required("DATAOPS_DB_URL"), required("DATAOPS_DB_USERNAME"), required("DATAOPS_DB_PASSWORD"));
            UUID runId = UUID.fromString(args[1]);
            try (CycleWorkRepository work = new CycleWorkRepository(source.getConnection(), runId, plan)) {
                StageRunner runner = stageRunner(plan.root(), manifest, args[2], args[3], Long.parseLong(args[4]));
                code = execute(plan, work, source, runId, runner);
            }
        } catch (Exception failure) {
            log.error("Cycle batch failed", failure);
        }
        System.exit(code);
    }

    private static StageRunner stageRunner(Path root, Path manifest, String python, String worker, long parent) {
        return stage -> {
            if (!ProcessHandle.of(parent).map(ProcessHandle::isAlive).orElse(false))
                throw new IllegalStateException("Launcher no longer owns this execution");
            ProcessBuilder builder = new ProcessBuilder(python, worker, manifest.toString(), stage.name());
            builder.environment().put("DATAOPS_COORDINATOR_PID", Long.toString(ProcessHandle.current().pid()));
            builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(root.resolve(stage.name() + ".log").toFile()));
            Process child = builder.start();
            try {
                // 개별 수집 예산과 별개로, 응답 없이 멈춘 자식 프로세스에도 상한을 둔다.
                long deadline = System.nanoTime() + TimeUnit.HOURS.toNanos(8);
                while (!child.waitFor(1, TimeUnit.SECONDS)) {
                    if (System.nanoTime() > deadline || !ProcessHandle.of(parent).map(ProcessHandle::isAlive).orElse(false))
                        throw new IllegalStateException("Stage interrupted or timed out");
                }
                return child.exitValue();
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    child.waitFor(10, TimeUnit.SECONDS);
                }
            }
        };
    }

    static int execute(CyclePlan plan, CycleWorkRepository work, DataSource source, UUID runId, StageRunner runner) throws Exception {
        JdbcTransactionManager manager = new JdbcTransactionManager(source);
        JobRepository repository = RefreshBatchConfiguration.repository(source, manager);
        List<Step> steps = new ArrayList<>();
        for (CyclePlan.Stage stage : plan.stages()) {
            steps.add(stageStep(stage, work, runner, repository, manager));
        }
        Step reconcile = reconcileStep(work, repository, manager);
        // 독립 분기를 각각 Flow로 감싸야 한쪽 실패가 다른 분기를 막지 않고, 재시작할 실패 Step도 보존된다.
        Job job = new JobBuilder("dataops-" + plan.track(), repository)
            .start(branch(plan, steps, 0)).next(reconcile).end().build();
        return launch(job, plan, work, repository, runId);
    }

    private static Step stageStep(CyclePlan.Stage stage, CycleWorkRepository work, StageRunner runner,
                                  JobRepository repository, JdbcTransactionManager manager) {
        return new StepBuilder(stage.name(), repository).tasklet((contribution, context) -> {
            verifyCompleted(work);
            if (work.code(stage.name()) == 0) return RepeatStatus.FINISHED;
            int code = executeStage(stage, work, runner);
            // DB에 확정된 결과가 기준이다. 체크포인트 발행 실패로 성공 기록을 덮어쓰지 않는다.
            work.checkpoint();
            contribution.getStepExecution().getExecutionContext().putInt("sourceExitCode", code);
            if (code != 0) throw new IllegalStateException("Stage " + stage.name() + " incomplete: source exit " + code);
            contribution.incrementWriteCount(1);
            return RepeatStatus.FINISHED;
        }, manager).transactionAttribute(withoutTransaction()).build();
    }

    private static int executeStage(CyclePlan.Stage stage, CycleWorkRepository work, StageRunner runner) {
        try {
            int code = stage.depends().stream().anyMatch(dependency -> work.code(dependency) != 0) ? 4 : runner.run(stage);
            work.record(stage, code);
            return code;
        } catch (Exception failure) {
            try {
                work.record(stage, 1);
            } catch (Exception recordingFailure) {
                failure.addSuppressed(recordingFailure);
            }
            throw new IllegalStateException("Stage execution failed: " + stage.name(), failure);
        }
    }

    private static Step reconcileStep(CycleWorkRepository work, JobRepository repository, JdbcTransactionManager manager) {
        return new StepBuilder("reconcile-cycle", repository).tasklet((contribution, context) -> {
            verifyCompleted(work);
            if (work.aggregate() != 0) throw new IllegalStateException("Required cycle stages remain incomplete");
            work.checkpoint();
            return RepeatStatus.FINISHED;
        }, manager).transactionAttribute(withoutTransaction()).build();
    }

    private static void verifyCompleted(CycleWorkRepository work) {
        try {
            work.verifyCompleted();
        } catch (Exception failure) {
            // 파일 검사 오류도 즉시 Step 실패로 전달한다. 체크 예외가 반복 처리에 삼켜지지 않게 한다.
            throw new IllegalStateException("Completed cycle artifact verification failed", failure);
        }
    }

    private static DefaultTransactionAttribute withoutTransaction() {
        return new DefaultTransactionAttribute(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    }

    private static int launch(Job job, CyclePlan plan, CycleWorkRepository work, JobRepository repository, UUID runId) throws Exception {
        MapJobRegistry registry = new MapJobRegistry();
        registry.register(job);
        TaskExecutorJobOperator operator = new TaskExecutorJobOperator();
        operator.setJobRepository(repository);
        operator.setJobRegistry(registry);
        operator.setTaskExecutor(new SyncTaskExecutor());
        operator.afterPropertiesSet();
        JobParameters parameters = new JobParametersBuilder().addString("runId", runId.toString()).toJobParameters();
        JobExecution previous = repository.getLastJobExecution(job.getName(), parameters);
        if (previous != null) previous = repository.getJobExecution(previous.getId());
        boolean recovered = previous != null && previous.isRunning();
        // CycleWorkRepository가 배타적인 DB 세션 잠금을 확보한 뒤에만 이전 실행을 복구한다.
        if (recovered) operator.recover(previous);
        long started = System.nanoTime();
        JobExecution execution = previous != null && previous.getStatus() == BatchStatus.COMPLETED
            ? previous : operator.start(job, parameters);
        work.verifyCompleted();
        work.checkpoint();
        int code = work.aggregate();
        if (code == 0 && execution.getStatus() != BatchStatus.COMPLETED) code = 1;
        Map<String, Object> result = Map.of("runId", runId, "jobExecutionId", execution.getId(), "jobStatus", execution.getStatus().name(),
            "reusedCompletedExecution", previous != null && previous == execution,
            "steps", stepDiagnostics(execution),
            "exitCode", code, "recoveredOrphan", recovered, "seconds", (System.nanoTime() - started) / 1_000_000_000.0);
        CycleWorkRepository.atomicJson(plan.root().resolve("batch-summary.json"), result);
        System.out.println("CYCLE_RESULT " + CyclePlan.JSON.writeValueAsString(result));
        return code;
    }

    @FunctionalInterface
    interface StageRunner {
        int run(CyclePlan.Stage stage) throws Exception;
    }

    static List<Map<String, Object>> stepDiagnostics(JobExecution execution) {
        return execution.getStepExecutions().stream().map(step -> {
            int code = step.getStatus() == BatchStatus.COMPLETED ? 0 : step.getExecutionContext().getInt("sourceExitCode", 1);
            double seconds = step.getStartTime() == null || step.getEndTime() == null ? 0
                : Duration.between(step.getStartTime(), step.getEndTime()).toMillis() / 1000.0;
            return Map.<String, Object>ofEntries(
                Map.entry("name", step.getStepName()),
                Map.entry("status", step.getStatus().name()),
                Map.entry("exit_code", code),
                Map.entry("duration_seconds", seconds),
                Map.entry("read_count", step.getReadCount()),
                Map.entry("write_count", step.getWriteCount()),
                Map.entry("commit_count", step.getCommitCount()),
                Map.entry("rollback_count", step.getRollbackCount()),
                Map.entry("filter_count", step.getFilterCount()),
                Map.entry("read_skip_count", step.getReadSkipCount()),
                Map.entry("process_skip_count", step.getProcessSkipCount()),
                Map.entry("write_skip_count", step.getWriteSkipCount()),
                Map.entry("checkpoint_ordinal", step.getExecutionContext().getInt("refreshReader.lastCommittedOrdinal", 0)));
        }).toList();
    }

    private static Flow branch(CyclePlan plan, List<Step> steps, int index) {
        String name = plan.stages().get(index).name();
        List<Flow> children = new ArrayList<>();
        for (int next = index + 1; next < steps.size(); next++) {
            if (plan.stages().get(next).depends().contains(name)) children.add(branch(plan, steps, next));
        }
        FlowBuilder<Flow> flow = new FlowBuilder<Flow>("branch-" + name).start(steps.get(index));
        if (children.size() == 1) flow.next(children.get(0));
        else if (!children.isEmpty()) flow.next(new FlowBuilder<Flow>("split-" + name)
            .split(new SyncTaskExecutor()).add(children.toArray(Flow[]::new)).build());
        return flow.build();
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + name);
        return value;
    }
}

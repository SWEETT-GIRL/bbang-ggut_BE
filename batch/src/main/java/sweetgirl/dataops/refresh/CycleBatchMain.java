package sweetgirl.dataops.refresh;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.configuration.support.MapJobRegistry;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.builder.FlowBuilder;
import org.springframework.batch.core.job.flow.Flow;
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

/** Public/discovery stages use native restartable Batch Steps while retaining source-specific parsers. */
public final class CycleBatchMain {
    private CycleBatchMain() {}
    public static void main(String[] args) {
        int code = 1;
        try {
            if (args.length != 5) throw new IllegalArgumentException("Expected manifest, run ID, Python, stage worker and parent PID");
            Path manifest = Path.of(args[0]).toAbsolutePath();
            var plan = CyclePlan.read(manifest);
            var source = new DriverManagerDataSource(required("DATAOPS_DB_URL"), required("DATAOPS_DB_USERNAME"), required("DATAOPS_DB_PASSWORD"));
            try (var work = new CycleWorkRepository(source.getConnection(), UUID.fromString(args[1]), plan)) {
                long parent = Long.parseLong(args[4]);
                code = execute(plan, work, source, UUID.fromString(args[1]), stage -> {
                    if (!ProcessHandle.of(parent).map(ProcessHandle::isAlive).orElse(false))
                        throw new IllegalStateException("Launcher no longer owns this execution");
                    var builder = new ProcessBuilder(args[2], args[3], manifest.toString(), stage.name());
                    builder.environment().put("DATAOPS_COORDINATOR_PID", Long.toString(ProcessHandle.current().pid()));
                    builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(plan.root().resolve(stage.name() + ".log").toFile()));
                    Process child = builder.start();
                    try {
                        // Bound a wedged source; normal budgets are smaller and checkpointed by each script.
                        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.HOURS.toNanos(8);
                        while (!child.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) {
                            if (System.nanoTime() > deadline || !ProcessHandle.of(parent).map(ProcessHandle::isAlive).orElse(false))
                                throw new IllegalStateException("Stage interrupted or timed out");
                        }
                        return child.exitValue();
                    } finally {
                        if (child.isAlive()) { child.destroyForcibly(); child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS); }
                    }
                });
            }
        } catch (Exception failure) {
            System.err.println("Cycle batch failed: " + failure.getClass().getSimpleName() + ": " + failure.getMessage());
        }
        System.exit(code);
    }

    static int execute(CyclePlan plan, CycleWorkRepository work, javax.sql.DataSource source, UUID runId, StageRunner runner) throws Exception {
        var manager = new JdbcTransactionManager(source);
        JobRepository repository = RefreshBatchMain.repository(source, manager);
        var noTransaction = new DefaultTransactionAttribute(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        var steps = new ArrayList<Step>();
        for (var stage : plan.stages()) steps.add(new StepBuilder(stage.name(), repository).tasklet((contribution, context) -> {
            work.verifyCompleted();
            if (work.code(stage.name()) == 0) return RepeatStatus.FINISHED;
            int code = 1;
            try {
                code = stage.depends().stream().anyMatch(dependency -> work.code(dependency) != 0) ? 4 : runner.run(stage);
                work.record(stage, code);
            } catch (Exception failure) {
                work.record(stage, 1);
                throw failure;
            }
            contribution.getStepExecution().getExecutionContext().putInt("sourceExitCode", code);
            if (code != 0) throw new IllegalStateException("Stage " + stage.name() + " incomplete: source exit " + code);
            contribution.incrementWriteCount(1);
            return RepeatStatus.FINISHED;
        }, manager).transactionAttribute(noTransaction).build());
        Step reconcile = new StepBuilder("reconcile-cycle", repository).tasklet((contribution, context) -> {
            work.verifyCompleted();
            if (work.aggregate() != 0) throw new IllegalStateException("Required cycle stages remain incomplete");
            work.checkpoint();
            return RepeatStatus.FINISHED;
        }, manager).transactionAttribute(noTransaction).build();
        // Keep each complete independent branch inside its own Flow. A failure of either
        // closures or new-store verification must not suppress the other branch.
        // FAILED -> next transitions would abandon the failed Step on restart.
        Job job = new JobBuilder("dataops-" + plan.track(), repository)
            .start(branch(plan,steps,0)).next(reconcile).end().build();
        var registry = new MapJobRegistry(); registry.register(job);
        var operator = new TaskExecutorJobOperator();
        operator.setJobRepository(repository); operator.setJobRegistry(registry); operator.setTaskExecutor(new SyncTaskExecutor()); operator.afterPropertiesSet();
        var parameters = new JobParametersBuilder().addString("runId", runId.toString()).toJobParameters();
        var previous = repository.getLastJobExecution(job.getName(), parameters);
        boolean recovered = previous != null && previous.isRunning();
        if (recovered) operator.recover(previous); // The exclusive DB session lock was acquired first.
        long started = System.nanoTime();
        var execution = previous != null && previous.getStatus() == BatchStatus.COMPLETED ? previous : operator.start(job, parameters);
        work.verifyCompleted(); work.checkpoint();
        int code = work.aggregate();
        if (code == 0 && execution.getStatus() != BatchStatus.COMPLETED) code = 1;
        var result = Map.of("runId", runId, "jobExecutionId", execution.getId(), "jobStatus", execution.getStatus().name(),
            "reusedCompletedExecution", previous != null && previous == execution,
            "steps", stepDiagnostics(execution),
            "exitCode", code, "recoveredOrphan", recovered, "seconds", (System.nanoTime() - started) / 1_000_000_000.0);
        CycleWorkRepository.atomicJson(plan.root().resolve("batch-summary.json"), result);
        System.out.println("CYCLE_RESULT " + CyclePlan.JSON.writeValueAsString(result));
        return code;
    }

    @FunctionalInterface interface StageRunner { int run(CyclePlan.Stage stage) throws Exception; }
    static java.util.List<Map<String, Object>> stepDiagnostics(org.springframework.batch.core.job.JobExecution execution) {
        return execution.getStepExecutions().stream().map(step -> {
            int code = step.getStatus() == BatchStatus.COMPLETED ? 0 : step.getExecutionContext().getInt("sourceExitCode",1);
            double seconds = step.getStartTime() == null || step.getEndTime() == null ? 0
                : java.time.Duration.between(step.getStartTime(),step.getEndTime()).toMillis()/1000.0;
            return Map.<String,Object>of("name",step.getStepName(),"status",step.getStatus().name(),"exit_code",code,"duration_seconds",seconds);
        }).toList();
    }
    private static Flow branch(CyclePlan plan, java.util.List<Step> steps, int index) {
        String name = plan.stages().get(index).name();
        var children = new ArrayList<Flow>();
        for (int next = index + 1; next < steps.size(); next++)
            if (plan.stages().get(next).depends().contains(name)) children.add(branch(plan, steps, next));
        var flow = new FlowBuilder<Flow>("branch-" + name).start(steps.get(index));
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

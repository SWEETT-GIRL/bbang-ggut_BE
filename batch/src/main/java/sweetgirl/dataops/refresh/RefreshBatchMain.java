package sweetgirl.dataops.refresh;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.configuration.support.MapJobRegistry;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.support.TaskExecutorJobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.JdbcJobRepositoryFactoryBean;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.interceptor.DefaultTransactionAttribute;
import tools.jackson.databind.ObjectMapper;

/** Separate sequential coordinator JVM. DataOps HTTP server keeps parsing/serving ownership. */
public final class RefreshBatchMain {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RefreshBatchMain.class);
    private RefreshBatchMain() {}

    public static void main(String[] args) {
        int exit = 1;
        try { exit = execute(Options.parse(args)); }
        catch (Exception failure) { log.error("Refresh batch failed", failure); }
        System.exit(exit);
    }

    static int execute(Options options) throws Exception {
        var source = new DriverManagerDataSource(required("DATAOPS_DB_URL"), required("DATAOPS_DB_USERNAME"), required("DATAOPS_DB_PASSWORD"));
        try (var work = new RefreshWorkRepository(source.getConnection())) {
            Files.createDirectories(options.workDir());
            work.plan(options.runId(), options.limit(), options.server(), options.workDir(), options.selected(), options.spool());
            var manager = new JdbcTransactionManager(source);
            JobRepository repository = repository(source, manager);
            var noTransaction = new DefaultTransactionAttribute(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
            long deadline = System.nanoTime() + (long)(options.maxSeconds() * 1_000_000_000);
            var sourceExit = new java.util.concurrent.atomic.AtomicInteger(1);
            var recovery = new StepBuilder("recover-retained", repository).tasklet((contribution, context) -> {
                if (options.recoveryWorker() != null) {
                    int code = runProcess(options, new ProcessBuilder(options.python(), options.recoveryWorker().toString(),
                        "--server", options.server(), "--limit", "5", "--max", Integer.toString(options.limit()), "--max-cooldowns", "0",
                        "--max-hours", Double.toString(options.maxSeconds()/3600), "--summary", options.workDir().resolve("recovery-summary.json").toString()),
                        (long)options.maxSeconds() + 180);
                    if (code != 0) { sourceExit.set(code); throw new IllegalStateException("Retained recovery incomplete: " + code); }
                }
                return RepeatStatus.FINISHED;
            }, manager).transactionAttribute(noTransaction).build();
            var prepareContext = new StepBuilder("prepare-recovery-context", repository).tasklet((contribution, context) -> {
                prepareContexts(options, work);
                return RepeatStatus.FINISHED;
            },manager).transactionAttribute(noTransaction).allowStartIfComplete(true).build();
            var process = new StepBuilder("refresh-items", repository).tasklet((contribution, context) -> {
                if (System.nanoTime() >= deadline && ((Number)work.counts(options.runId()).get("pending")).longValue() > 0) {
                    sourceExit.set(4); throw new IllegalStateException("Refresh budget exhausted; original worklist retained");
                }
                var next = work.next(options.runId());
                if (next.isEmpty()) return RepeatStatus.FINISHED;
                var item = next.get();
                work.requireRetainedEvidence(item, options.spool());
                var receipt = runItem(options, item);
                if (RefreshReceipt.requiresRenewal(item.captureId().toString(), receipt)) {
                    Path request = options.workDir().resolve("renew-request.json");
                    Path response = options.workDir().resolve("renew-response.json");
                    write(request, Map.of("runId",options.runId(),"ordinal",item.ordinal(),"captureId",item.captureId(),
                        "attemptSeq",item.attemptSeq(),"receipt",receipt));
                    int code = runProcess(options, new ProcessBuilder(options.python(),options.worker().toString(),"--server",options.server(),
                        "--renew-expired",request.toString(),"--receipt",response.toString()),180);
                    if (code != 0) throw new IllegalStateException("Expired observation renewal incomplete; original evidence retained");
                    work.requireRenewed(options.runId(), item, MAPPER.readTree(Files.readString(response)));
                    prepareContexts(options, work);
                    return RepeatStatus.CONTINUABLE;
                }
                String outcome = RefreshReceipt.outcome(item.captureId().toString(), receipt);
                work.complete(options.runId(), item, outcome, MAPPER.writeValueAsString(receipt));
                contribution.incrementReadCount();
                contribution.incrementWriteCount(1);
                contribution.getStepExecution().getExecutionContext().putInt("lastCompletedOrdinal", item.ordinal());
                return RepeatStatus.CONTINUABLE;
            }, manager).transactionAttribute(noTransaction).build();
            var reconcile = new StepBuilder("reconcile-completion", repository).tasklet((contribution, context) -> {
                work.finish(options.runId());
                return RepeatStatus.FINISHED;
            }, manager).transactionAttribute(noTransaction).build();
            var jobBuilder = new JobBuilder("dataops-refresh", repository);
            Job job = (options.recoveryWorker() == null ? jobBuilder.start(prepareContext) : jobBuilder.start(recovery).next(prepareContext))
                .next(process).next(reconcile).build();
            var registry = new MapJobRegistry(); registry.register(job);
            var operator = new TaskExecutorJobOperator();
            operator.setJobRepository(repository); operator.setJobRegistry(registry);
            operator.setTaskExecutor(new SyncTaskExecutor()); operator.afterPropertiesSet();
            var parameters = new JobParametersBuilder().addString("runId", options.runId().toString()).toJobParameters();
            var previous = repository.getLastJobExecution(job.getName(), parameters);
            // This is safe only after obtaining the exclusive DB session lock; never reset a live owner by age.
            boolean recovered = previous != null && previous.isRunning();
            if (recovered) operator.recover(previous);
            long started = System.nanoTime();
            var beforeItems = work.metrics(options.runId());
            write(options.workDir().resolve("phase-start.json"), Map.of("epochMillis", System.currentTimeMillis(), "recoveredOrphan", recovered));
            var execution = previous != null && previous.getStatus() == BatchStatus.COMPLETED
                ? previous : operator.start(job, parameters);
            var counts = work.counts(options.runId());
            boolean completed = execution.getStatus() == BatchStatus.COMPLETED;
            if (completed) RefreshWorkRepository.requireComplete(counts);
            var result = new HashMap<String, Object>(counts);
            var items = work.metrics(options.runId());
            var currentItems = new HashMap<String, Object>();
            items.forEach((key, value) -> currentItems.put(key, ((Number)value).longValue() - ((Number)beforeItems.get(key)).longValue()));
            result.put("items", items); result.put("itemsCurrent", currentItems);
            result.put("steps", CycleBatchMain.stepDiagnostics(execution));
            result.put("runId", options.runId()); result.put("jobExecutionId", execution.getId());
            result.put("reusedCompletedExecution", previous != null && previous == execution);
            result.put("jobStatus", execution.getStatus().name()); result.put("jobExitStatus", execution.getExitStatus().getExitCode());
            result.put("recoveredOrphan", recovered); result.put("seconds", (System.nanoTime()-started)/1_000_000_000.0);
            result.put("completedAt", Instant.now().toString());
            write(options.workDir().resolve("summary.json"), result);
            System.out.println("REFRESH_RESULT " + MAPPER.writeValueAsString(result));
            return completed ? 0 : sourceExit.get();
        }
    }

    static JobRepository repository(DataSource source, JdbcTransactionManager manager) throws Exception {
        var factory = new JdbcJobRepositoryFactoryBean();
        factory.setDataSource(source); factory.setTransactionManager(manager); factory.afterPropertiesSet();
        return factory.getObject();
    }

    private static tools.jackson.databind.JsonNode runItem(Options options, RefreshWorkRepository.Work item) throws Exception {
        Path request = options.workDir().resolve("item-request.json");
        Path receipt = options.workDir().resolve("receipt-" + item.captureId() + ".json");
        write(request, Map.of("storeId", item.storeId(), "source", "NAVER", "externalId", item.externalId(),
            "observationId", item.captureId().toString(), "attemptSeq", item.attemptSeq()));
        var builder = new ProcessBuilder(options.python(), options.worker().toString(), "--server", options.server(),
            "--request", request.toString(), "--receipt", receipt.toString(),
            "--context-file", options.workDir().resolve("context").resolve(item.captureId() + ".json").toString());
        if (runProcess(options, builder, 180) != 0)
            throw new IllegalStateException("Item worker incomplete; evidence retained for restart, store=" + item.storeId());
        return MAPPER.readTree(Files.readString(receipt));
    }

    private static void prepareContexts(Options options, RefreshWorkRepository work) throws Exception {
        Path targets=options.workDir().resolve("recovery-targets.json");
        write(targets,work.pendingTargets(options.runId()));
        int code=runProcess(options,new ProcessBuilder(options.python(),options.worker().toString(),
            "--server",options.server(),"--prepare-context",targets.toString(),"--context-dir",options.workDir().resolve("context").toString()),
            (long)options.maxSeconds()+180);
        if(code!=0) throw new IllegalStateException("Recovery context preparation failed");
    }

    private static int runProcess(Options options, ProcessBuilder builder, long timeoutSeconds) throws Exception {
        builder.environment().put("DATAOPS_CAPTURE_DIR", options.spool().toString());
        builder.environment().put("DATAOPS_COORDINATOR_PID", Long.toString(ProcessHandle.current().pid()));
        builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(options.workDir().resolve("worker.log").toFile()));
        Process child = builder.start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            while (!child.waitFor(1, TimeUnit.SECONDS)) {
                String launcher = System.getenv("DATAOPS_LAUNCHER_PID");
                if (System.nanoTime() > deadline || launcher != null
                        && !ProcessHandle.of(Long.parseLong(launcher)).map(ProcessHandle::isAlive).orElse(false))
                    throw new IllegalStateException("Refresh worker interrupted or timed out");
            }
            return child.exitValue();
        } finally {
            if (child.isAlive()) { child.destroyForcibly(); child.waitFor(10, TimeUnit.SECONDS); }
        }
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }

    private static void write(Path path, Object value) throws java.io.IOException {
        // Only diagnostics/requests use these files. Durable identity/outcome lives in PostgreSQL and CaptureSpool.
        Files.writeString(path, MAPPER.writeValueAsString(value));
    }

    record Options(UUID runId, int limit, String server, Path workDir, String python, Path worker,
                   java.util.List<Long> selected, Path spool, double maxSeconds, Path recoveryWorker) {
        static Options parse(String[] args) {
            Map<String, String> values = new HashMap<>();
            for (int index=0; index<args.length; index+=2) {
                if (index+1 == args.length || !java.util.Set.of("--run-id","--limit","--server","--work-dir","--python","--worker",
                        "--store-ids","--spool-dir","--max-seconds","--recovery-worker").contains(args[index])
                        || values.put(args[index],args[index+1]) != null) throw new IllegalArgumentException("Invalid arguments");
            }
            int limit = Integer.parseInt(values.getOrDefault("--limit", "20"));
            if (limit < 1 || limit > 10000) throw new IllegalArgumentException("Limit must be 1..10000");
            var uri = java.net.URI.create(values.get("--server"));
            if (!java.util.Set.of("http","https").contains(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null
                    || uri.getQuery()!=null || uri.getFragment()!=null || !uri.getPath().isEmpty())
                throw new IllegalArgumentException("Invalid DataOps server origin");
            Path workDir = Path.of(values.get("--work-dir")).toAbsolutePath().normalize();
            var selected = values.containsKey("--store-ids") ? java.util.Arrays.stream(values.get("--store-ids").split(",")).map(Long::parseLong).distinct().sorted().toList()
                : java.util.List.<Long>of();
            double maxSeconds = Double.parseDouble(values.getOrDefault("--max-seconds","28800"));
            if (selected.size() > 50 || selected.size() > limit || selected.stream().anyMatch(id -> id < 1)
                    || !Double.isFinite(maxSeconds) || maxSeconds <= 0) throw new IllegalArgumentException("Invalid refresh scope or budget");
            return new Options(UUID.fromString(values.get("--run-id")), limit, uri.toString(), workDir, values.getOrDefault("--python","python3"),
                Path.of(values.get("--worker")).toAbsolutePath().normalize(), selected,
                Path.of(values.getOrDefault("--spool-dir",workDir.resolve("spool").toString())).toAbsolutePath().normalize(), maxSeconds,
                selected.isEmpty() && values.containsKey("--recovery-worker") ? Path.of(values.get("--recovery-worker")).toAbsolutePath() : null);
        }
    }
}

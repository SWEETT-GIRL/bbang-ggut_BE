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
    private RefreshBatchMain() {}

    public static void main(String[] args) {
        int exit = 1;
        try { exit = execute(Options.parse(args)); }
        catch (Exception failure) { System.err.println("Refresh batch failed: " + failure.getClass().getSimpleName() + ": " + failure.getMessage()); }
        System.exit(exit);
    }

    static int execute(Options options) throws Exception {
        var source = new DriverManagerDataSource(required("DATAOPS_DB_URL"), required("DATAOPS_DB_USERNAME"), required("DATAOPS_DB_PASSWORD"));
        try (var work = new RefreshWorkRepository(source.getConnection())) {
            Files.createDirectories(options.workDir());
            work.plan(options.runId(), options.limit(), options.server(), options.workDir());
            var manager = new JdbcTransactionManager(source);
            JobRepository repository = repository(source, manager);
            var noTransaction = new DefaultTransactionAttribute(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
            var process = new StepBuilder("refresh-items", repository).tasklet((contribution, context) -> {
                var next = work.next(options.runId());
                if (next.isEmpty()) return RepeatStatus.FINISHED;
                var item = next.get();
                work.requireRetainedEvidence(item, options.workDir().resolve("spool"));
                var receipt = runItem(options, item);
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
            Job job = new JobBuilder("dataops-refresh", repository).start(process).next(reconcile).build();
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
            write(options.workDir().resolve("phase-start.json"), Map.of("epochMillis", System.currentTimeMillis(), "recoveredOrphan", recovered));
            var execution = previous != null && previous.getStatus() == BatchStatus.COMPLETED
                ? previous : operator.start(job, parameters);
            var counts = work.counts(options.runId());
            boolean completed = execution.getStatus() == BatchStatus.COMPLETED;
            if (completed) RefreshWorkRepository.requireComplete(counts);
            var result = new HashMap<String, Object>(counts);
            result.put("runId", options.runId()); result.put("jobExecutionId", execution.getId());
            result.put("jobStatus", execution.getStatus().name()); result.put("jobExitStatus", execution.getExitStatus().getExitCode());
            result.put("recoveredOrphan", recovered); result.put("seconds", (System.nanoTime()-started)/1_000_000_000.0);
            result.put("completedAt", Instant.now().toString());
            write(options.workDir().resolve("summary.json"), result);
            System.out.println("REFRESH_RESULT " + MAPPER.writeValueAsString(result));
            return completed ? 0 : 1;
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
            "--request", request.toString(), "--receipt", receipt.toString());
        builder.environment().put("DATAOPS_CAPTURE_DIR", options.workDir().resolve("spool").toString());
        builder.environment().put("DATAOPS_COORDINATOR_PID", Long.toString(ProcessHandle.current().pid()));
        builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(options.workDir().resolve("worker.log").toFile()));
        Process child = builder.start();
        try {
            if (!child.waitFor(180, TimeUnit.SECONDS) || child.exitValue() != 0)
                throw new IllegalStateException("Item worker incomplete; evidence retained for restart, store=" + item.storeId());
            return MAPPER.readTree(Files.readString(receipt));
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

    record Options(UUID runId, int limit, String server, Path workDir, String python, Path worker) {
        static Options parse(String[] args) {
            Map<String, String> values = new HashMap<>();
            for (int index=0; index<args.length; index+=2) {
                if (index+1 == args.length || !java.util.Set.of("--run-id","--limit","--server","--work-dir","--python","--worker").contains(args[index])
                        || values.put(args[index],args[index+1]) != null) throw new IllegalArgumentException("Invalid arguments");
            }
            int limit = Integer.parseInt(values.getOrDefault("--limit", "20"));
            if (limit < 1 || limit > 10000) throw new IllegalArgumentException("Limit must be 1..10000");
            var uri = java.net.URI.create(values.get("--server"));
            if (!java.util.Set.of("http","https").contains(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null
                    || uri.getQuery()!=null || uri.getFragment()!=null || !uri.getPath().isEmpty())
                throw new IllegalArgumentException("Invalid DataOps server origin");
            return new Options(UUID.fromString(values.get("--run-id")), limit, uri.toString(),
                Path.of(values.get("--work-dir")).toAbsolutePath().normalize(), values.getOrDefault("--python","python3"),
                Path.of(values.get("--worker")).toAbsolutePath().normalize());
        }
    }
}

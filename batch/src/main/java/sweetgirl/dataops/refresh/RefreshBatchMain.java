package sweetgirl.dataops.refresh;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.configuration.JobRegistry;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.JdbcJobRepositoryFactoryBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RefreshBatchMain {
    private static final Logger log = LoggerFactory.getLogger(RefreshBatchMain.class);
    private RefreshBatchMain() {}

    public static void main(String[] args) {
        int exit = 1;
        try { exit = execute(Options.parse(args)); }
        catch (Exception failure) { log.error("Refresh batch failed", failure); }
        System.exit(exit);
    }

    static int execute(Options options) throws Exception {
        return execute(options,new DriverManagerDataSource(required("DATAOPS_DB_URL"),
            required("DATAOPS_DB_USERNAME"),required("DATAOPS_DB_PASSWORD")));
    }

    static int execute(Options options, DataSource source) throws Exception {
        try (RefreshWorkRepository workRepository = new RefreshWorkRepository(source.getConnection());
             AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            Files.createDirectories(options.workDir());
            workRepository.plan(options.runId(),options.limit(),options.server(),options.workDir(),options.selected(),options.spool());
            context.getEnvironment().setActiveProfiles("dataops-refresh-coordinator");
            context.registerBean(Options.class,() -> options);
            context.registerBean(RefreshWorkRepository.class,() -> workRepository,definition -> definition.setDestroyMethodName(""));
            context.register(RefreshBatchConfiguration.class);
            context.refresh();
            return launch(options,workRepository,context);
        }
    }

    private static int launch(Options options, RefreshWorkRepository workRepository,
                              AnnotationConfigApplicationContext context) throws Exception {
        Job job = context.getBean("refreshJob",Job.class);
        JobRepository repository = context.getBean(JobRepository.class);
        JobOperator operator = context.getBean(JobOperator.class);
        JobRegistry registry = context.getBean(JobRegistry.class);
        if (registry.getJob(job.getName()) == null) registry.register(job);
        JobParameters parameters = new JobParametersBuilder().addString("runId",options.runId().toString()).toJobParameters();
        JobExecution previous = repository.getLastJobExecution(job.getName(),parameters);
        if (previous != null) previous = repository.getJobExecution(previous.getId());
        // coordinator의 DB 세션 잠금을 획득한 뒤에만 이전 실행을 회수한다.
        boolean recovered = previous!=null && previous.isRunning();
        if (recovered) operator.recover(previous);
        long started = System.nanoTime();
        Map<String,Object> beforeItems = workRepository.metrics(options.runId());
        write(options.workDir().resolve("phase-start.json"),Map.of("epochMillis",System.currentTimeMillis(),"recoveredOrphan",recovered));
        JobExecution execution = previous!=null && previous.getStatus()==BatchStatus.COMPLETED ? previous : operator.start(job,parameters);
        boolean completed = execution.getStatus()==BatchStatus.COMPLETED;
        Map<String,Object> result = result(options,workRepository,execution,beforeItems);
        result.put("reusedCompletedExecution",previous!=null && previous==execution);
        result.put("recoveredOrphan",recovered);
        result.put("seconds",(System.nanoTime()-started)/1_000_000_000.0);
        write(options.workDir().resolve("summary.json"),result);
        System.out.println("REFRESH_RESULT " + CyclePlan.JSON.writeValueAsString(result));
        return completed ? 0 : execution.getStepExecutions().stream()
            .filter(step -> step.getStatus()!=BatchStatus.COMPLETED)
            .mapToInt(step -> step.getExecutionContext().getInt("sourceExitCode",1)).max().orElse(1);
    }

    private static Map<String,Object> result(Options options, RefreshWorkRepository workRepository,
                                             JobExecution execution, Map<String,Object> beforeItems) {
        Map<String,Object> counts = workRepository.counts(options.runId());
        if (execution.getStatus()==BatchStatus.COMPLETED) RefreshWorkRepository.requireComplete(counts);
        Map<String,Object> result = new HashMap<>(counts);
        Map<String,Object> metrics = workRepository.metrics(options.runId());
        Map<String,Object> current = new HashMap<>();
        metrics.forEach((key,value) -> current.put(key,((Number)value).longValue()-((Number)beforeItems.get(key)).longValue()));
        result.put("items",metrics);
        result.put("itemsCurrent",current);
        result.put("steps",CycleBatchMain.stepDiagnostics(execution));
        result.put("runId",options.runId());
        result.put("jobExecutionId",execution.getId());
        result.put("jobStatus",execution.getStatus().name());
        result.put("jobExitStatus",execution.getExitStatus().getExitCode());
        result.put("processingModel","CHUNK");
        result.put("requestedChunkSize",options.chunkSize());
        result.put("requestedCollectionWorkers",options.collectionWorkers());
        result.put("chunkSize",options.chunkSize());
        result.put("collectionWorkers",options.collectionWorkers());
        result.put("effectiveConfigurationKnown",false);
        execution.getStepExecutions().stream().filter(step -> "refresh-items".equals(step.getStepName())).findFirst()
            .ifPresent(step -> {
                result.put("chunkSize",step.getExecutionContext().getInt("chunkSize",options.chunkSize()));
                result.put("collectionWorkers",step.getExecutionContext().getInt("collectionWorkers",1));
                result.put("effectiveConfigurationKnown",step.getExecutionContext().containsKey("collectionWorkers"));
            });
        result.put("completedAt",Instant.now().toString());
        return result;
    }

    static JobRepository repository(DataSource source, JdbcTransactionManager manager) throws Exception {
        JdbcJobRepositoryFactoryBean factory = new JdbcJobRepositoryFactoryBean();
        factory.setDataSource(source);
        factory.setTransactionManager(manager);
        factory.afterPropertiesSet();
        return factory.getObject();
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value==null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }

    private static void write(Path path, Object content) throws java.io.IOException {
        Files.writeString(path,CyclePlan.JSON.writeValueAsString(content));
    }

    record Options(UUID runId, int limit, String server, Path workDir, String python, Path worker,
                   java.util.List<Long> selected, Path spool, double maxSeconds, Path recoveryWorker, int chunkSize,
                   int collectionWorkers) {
        Options(UUID runId, int limit, String server, Path workDir, String python, Path worker,
                java.util.List<Long> selected, Path spool, double maxSeconds, Path recoveryWorker, int chunkSize) {
            this(runId,limit,server,workDir,python,worker,selected,spool,maxSeconds,recoveryWorker,chunkSize,1);
        }
        Options(UUID runId, int limit, String server, Path workDir, String python, Path worker,
                java.util.List<Long> selected, Path spool, double maxSeconds, Path recoveryWorker) {
            this(runId,limit,server,workDir,python,worker,selected,spool,maxSeconds,recoveryWorker,5);
        }
        static Options parse(String[] args) {
            Map<String, String> values = new HashMap<>();
            for (int index=0; index<args.length; index+=2) {
                if (index+1 == args.length || !java.util.Set.of("--run-id","--limit","--server","--work-dir","--python","--worker",
                        "--store-ids","--spool-dir","--max-seconds","--recovery-worker","--chunk-size","--collection-workers").contains(args[index])
                        || values.put(args[index],args[index+1]) != null) throw new IllegalArgumentException("Invalid arguments");
            }
            int limit = Integer.parseInt(values.getOrDefault("--limit", "20"));
            if (limit < 1 || limit > 10000) throw new IllegalArgumentException("Limit must be 1..10000");
            java.net.URI uri = java.net.URI.create(values.get("--server"));
            if (!java.util.Set.of("http","https").contains(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null
                    || uri.getQuery()!=null || uri.getFragment()!=null || !uri.getPath().isEmpty())
                throw new IllegalArgumentException("Invalid DataOps server origin");
            Path workDir = Path.of(values.get("--work-dir")).toAbsolutePath().normalize();
            java.util.List<Long> selected = values.containsKey("--store-ids") ? java.util.Arrays.stream(values.get("--store-ids").split(",")).map(Long::parseLong).distinct().sorted().toList()
                : java.util.List.<Long>of();
            double maxSeconds = Double.parseDouble(values.getOrDefault("--max-seconds","28800"));
            if (selected.size() > 50 || selected.size() > limit || selected.stream().anyMatch(id -> id < 1)
                    || !Double.isFinite(maxSeconds) || maxSeconds <= 0) throw new IllegalArgumentException("Invalid refresh scope or budget");
            int chunkSize = Integer.parseInt(values.getOrDefault("--chunk-size","5"));
            if (chunkSize<1 || chunkSize>100) throw new IllegalArgumentException("Chunk size must be 1..100");
            int collectionWorkers = Integer.parseInt(values.getOrDefault("--collection-workers","1"));
            if (collectionWorkers<1 || collectionWorkers>4) throw new IllegalArgumentException("Collection workers must be 1..4");
            return new Options(UUID.fromString(values.get("--run-id")), limit, uri.toString(), workDir, values.getOrDefault("--python","python3"),
                Path.of(values.get("--worker")).toAbsolutePath().normalize(), selected,
                Path.of(values.getOrDefault("--spool-dir",workDir.resolve("spool").toString())).toAbsolutePath().normalize(), maxSeconds,
                selected.isEmpty() && values.containsKey("--recovery-worker") ? Path.of(values.get("--recovery-worker")).toAbsolutePath() : null,
                chunkSize, collectionWorkers);
        }
    }
}

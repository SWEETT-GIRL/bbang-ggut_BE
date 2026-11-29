package sweetgirl.dataops.refresh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.ExecutionContext;

final class RefreshExecutionReport {
    private final RefreshOptions options;
    private final RefreshWorkRepository workRepository;

    RefreshExecutionReport(RefreshOptions options, RefreshWorkRepository workRepository) {
        this.options = options;
        this.workRepository = workRepository;
    }

    void started(boolean recovered) throws IOException {
        write(options.workDir().resolve("phase-start.json"),
            Map.of("epochMillis", System.currentTimeMillis(), "recoveredOrphan", recovered));
    }

    void finished(JobExecution execution, Map<String, Object> beforeItems,
                  boolean reused, boolean recovered, long started) throws IOException {
        Map<String, Object> result = result(execution, beforeItems);
        result.put("reusedCompletedExecution", reused);
        result.put("recoveredOrphan", recovered);
        result.put("seconds", (System.nanoTime() - started) / 1_000_000_000.0);
        write(options.workDir().resolve("summary.json"), result);
        System.out.println("REFRESH_RESULT " + CyclePlan.JSON.writeValueAsString(result));
    }

    private Map<String, Object> result(JobExecution execution, Map<String, Object> beforeItems) {
        Map<String, Object> counts = workRepository.counts(options.runId());
        if (execution.getStatus() == BatchStatus.COMPLETED) {
            RefreshWorkRepository.requireComplete(counts);
        }
        Map<String, Object> result = new HashMap<>(counts);
        Map<String, Object> metrics = workRepository.metrics(options.runId());
        result.put("items", metrics);
        result.put("itemsCurrent", difference(metrics, beforeItems));
        result.put("steps", CycleBatchMain.stepDiagnostics(execution));
        result.put("runId", options.runId());
        result.put("jobExecutionId", execution.getId());
        result.put("jobStatus", execution.getStatus().name());
        result.put("jobExitStatus", execution.getExitStatus().getExitCode());
        result.put("processingModel", "CHUNK");
        addConfiguration(result, execution);
        result.put("completedAt", Instant.now().toString());
        return result;
    }

    private Map<String, Object> difference(Map<String, Object> current, Map<String, Object> previous) {
        Map<String, Object> delta = new HashMap<>();
        current.forEach((key, value) -> delta.put(key,
            ((Number)value).longValue() - ((Number)previous.get(key)).longValue()));
        return delta;
    }

    private void addConfiguration(Map<String, Object> result, JobExecution execution) {
        result.put("requestedChunkSize", options.chunkSize());
        result.put("requestedCollectionWorkers", options.collectionWorkers());
        result.put("chunkSize", options.chunkSize());
        result.put("collectionWorkers", options.collectionWorkers());
        result.put("effectiveConfigurationKnown", false);
        execution.getStepExecutions().stream()
            .filter(step -> "refresh-items".equals(step.getStepName()))
            .findFirst().ifPresent(step -> addEffectiveConfiguration(result, step));
    }

    private void addEffectiveConfiguration(Map<String, Object> result, StepExecution step) {
        ExecutionContext context = step.getExecutionContext();
        result.put("chunkSize", context.getInt("chunkSize", options.chunkSize()));
        result.put("collectionWorkers", context.getInt("collectionWorkers", 1));
        result.put("effectiveConfigurationKnown", context.containsKey("collectionWorkers"));
    }

    private void write(Path path, Object content) throws IOException {
        Files.writeString(path, CyclePlan.JSON.writeValueAsString(content));
    }
}

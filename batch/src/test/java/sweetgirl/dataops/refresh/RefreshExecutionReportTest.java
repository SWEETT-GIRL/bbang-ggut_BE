package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import tools.jackson.databind.JsonNode;

class RefreshExecutionReportTest {
    @TempDir Path root;

    @Test
    void completed_rerun_reports_persisted_configuration_and_zero_current_effects() throws Exception {
        UUID runId = UUID.randomUUID();
        RefreshWorkRepository repository = mock(RefreshWorkRepository.class);
        when(repository.counts(runId)).thenReturn(counts(0));
        when(repository.metrics(runId)).thenReturn(Map.of("attempted", 1L, "auto_apply_applied", 2L));
        JobExecution execution = completedExecution();
        StepExecution step = mock(StepExecution.class);
        ExecutionContext context = new ExecutionContext();
        context.putInt("chunkSize", 5);
        context.putInt("collectionWorkers", 2);
        when(step.getExecutionContext()).thenReturn(context);
        when(step.getStepName()).thenReturn("refresh-items");
        when(step.getStatus()).thenReturn(BatchStatus.COMPLETED);
        when(execution.getStepExecutions()).thenReturn(Set.of(step));

        report(runId, repository).finished(execution, Map.of("attempted", 1L, "auto_apply_applied", 2L),
            true, false, System.nanoTime());

        JsonNode summary = CyclePlan.JSON.readTree(Files.readString(root.resolve("summary.json")));
        assertThat(summary.path("requestedChunkSize").asInt()).isEqualTo(10);
        assertThat(summary.path("requestedCollectionWorkers").asInt()).isEqualTo(4);
        assertThat(summary.path("chunkSize").asInt()).isEqualTo(5);
        assertThat(summary.path("collectionWorkers").asInt()).isEqualTo(2);
        assertThat(summary.path("effectiveConfigurationKnown").asBoolean()).isTrue();
        assertThat(summary.path("itemsCurrent").path("attempted").asLong()).isZero();
        assertThat(summary.path("itemsCurrent").path("auto_apply_applied").asLong()).isZero();
        assertThat(summary.path("reusedCompletedExecution").asBoolean()).isTrue();
    }

    @Test
    void completed_batch_metadata_cannot_hide_pending_original_work() {
        UUID runId = UUID.randomUUID();
        RefreshWorkRepository repository = mock(RefreshWorkRepository.class);
        when(repository.counts(runId)).thenReturn(counts(1));

        assertThatThrownBy(() -> report(runId, repository).finished(completedExecution(), Map.of(),
            false, false, System.nanoTime())).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Original worklist is incomplete");
        assertThat(root.resolve("summary.json")).doesNotExist();
    }

    private RefreshExecutionReport report(UUID runId, RefreshWorkRepository repository) {
        RefreshOptions options = new RefreshOptions(runId, 20, "http://localhost:1", root, "python3",
            root.resolve("worker.py"), List.of(), root.resolve("spool"), 60, null, 10, 4);
        return new RefreshExecutionReport(options, repository);
    }

    private JobExecution completedExecution() {
        JobExecution execution = mock(JobExecution.class);
        when(execution.getStatus()).thenReturn(BatchStatus.COMPLETED);
        when(execution.getExitStatus()).thenReturn(ExitStatus.COMPLETED);
        return execution;
    }

    private Map<String, Object> counts(long pending) {
        return Map.of("planned_count", 1L, "actual_count", 1L, "ready", 1L - pending,
            "partial", 0L, "held", 0L, "pending", pending);
    }
}

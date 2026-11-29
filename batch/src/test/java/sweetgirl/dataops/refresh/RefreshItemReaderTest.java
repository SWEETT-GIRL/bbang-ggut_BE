package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class RefreshItemReaderTest {
    private final RefreshWorkRepository work = mock(RefreshWorkRepository.class);
    private final UUID runId = UUID.randomUUID();
    private final RefreshItemReader reader = new RefreshItemReader(work, runId);

    @AfterEach
    void clearTransaction() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            complete(TransactionSynchronization.STATUS_ROLLED_BACK);
        }
        reader.close();
    }

    @Test
    void reads_distinct_pending_ordinals_without_offset_and_checkpoints_the_chunk() {
        ExecutionContext context = new ExecutionContext();
        RefreshWorkRepository.Work first = item(1);
        RefreshWorkRepository.Work third = item(3);
        when(work.nextAfter(runId, 0)).thenReturn(Optional.of(first));
        when(work.nextAfter(runId, 1)).thenReturn(Optional.of(third));
        when(work.nextAfter(runId, 3)).thenReturn(Optional.empty());
        reader.open(context);
        begin();

        assertThat(reader.read()).isEqualTo(first);
        assertThat(reader.read()).isEqualTo(third);
        assertThat(reader.read()).isNull();
        assertThat(context.containsKey(RefreshItemReader.CHECKPOINT_KEY)).isFalse();
        reader.update(context);

        assertThat(context.getInt(RefreshItemReader.CHECKPOINT_KEY)).isEqualTo(3);
        assertThat(TransactionSynchronizationManager.getSynchronizations()).hasSize(1);
        complete(TransactionSynchronization.STATUS_COMMITTED);
        verify(work).requireCheckpoint(runId, 0);
    }

    @Test
    void rollback_after_update_restores_checkpoint_and_reader_position() {
        ExecutionContext context = checkpoint(5);
        RefreshWorkRepository.Work sixth = item(6);
        when(work.nextAfter(runId, 5)).thenReturn(Optional.of(sixth));
        when(work.nextAfter(runId, 6)).thenReturn(Optional.of(item(7)));
        reader.open(context);
        begin();
        reader.read();
        reader.read();
        reader.update(context);
        context.putInt("sourceExitCode", 4);

        complete(TransactionSynchronization.STATUS_ROLLED_BACK);

        assertThat(context.getInt(RefreshItemReader.CHECKPOINT_KEY)).isEqualTo(5);
        assertThat(context.getInt("sourceExitCode")).isEqualTo(4);
        begin();
        assertThat(reader.read()).isEqualTo(sixth);
        verify(work, times(2)).nextAfter(runId, 5);
    }

    @Test
    void rollback_removes_new_checkpoint_and_preserves_legacy_fallback() {
        ExecutionContext context = new ExecutionContext();
        context.putInt("lastCompletedOrdinal", 5);
        when(work.nextAfter(runId, 5)).thenReturn(Optional.of(item(6)));
        reader.open(context);
        begin();
        reader.read();
        reader.update(context);

        complete(TransactionSynchronization.STATUS_ROLLED_BACK);

        assertThat(context.containsKey(RefreshItemReader.CHECKPOINT_KEY)).isFalse();
        assertThat(context.getInt("lastCompletedOrdinal")).isEqualTo(5);
        verify(work).requireCheckpoint(runId, 5);
        begin();
        assertThat(reader.read().ordinal()).isEqualTo(6);
    }

    @Test
    void committed_chunk_becomes_the_next_rollback_boundary() {
        ExecutionContext context = new ExecutionContext();
        when(work.nextAfter(runId, 0)).thenReturn(Optional.of(item(1)));
        when(work.nextAfter(runId, 1)).thenReturn(Optional.of(item(2)));
        reader.open(context);
        begin();
        reader.read();
        reader.update(context);
        complete(TransactionSynchronization.STATUS_COMMITTED);
        begin();
        reader.read();
        reader.update(context);

        complete(TransactionSynchronization.STATUS_ROLLED_BACK);

        assertThat(context.getInt(RefreshItemReader.CHECKPOINT_KEY)).isEqualTo(1);
        begin();
        assertThat(reader.read().ordinal()).isEqualTo(2);
    }

    @Test
    void read_failure_before_update_restores_the_initial_chunk_cursor() {
        ExecutionContext context = new ExecutionContext();
        when(work.nextAfter(runId, 0)).thenReturn(Optional.of(item(1)));
        when(work.nextAfter(runId, 1)).thenThrow(new IllegalStateException("Ownership changed"));
        reader.open(context);
        begin();
        reader.read();
        assertThatThrownBy(reader::read).isInstanceOf(IllegalStateException.class);

        complete(TransactionSynchronization.STATUS_ROLLED_BACK);

        begin();
        assertThat(reader.read().ordinal()).isEqualTo(1);
        assertThat(context.containsKey(RefreshItemReader.CHECKPOINT_KEY)).isFalse();
    }

    @Test
    void checkpoint_validation_stops_ahead_of_unfinished_or_missing_work() {
        ExecutionContext context = checkpoint(8);
        doThrow(new IllegalStateException("Checkpoint crosses pending work"))
            .when(work).requireCheckpoint(runId, 8);

        assertThatThrownBy(() -> reader.open(context))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("pending work");

        verify(work).requireCheckpoint(runId, 8);
        verifyNoMoreInteractions(work);
    }

    @Test
    void native_checkpoint_takes_precedence_over_legacy_position() {
        ExecutionContext context = checkpoint(3);
        context.putInt("lastCompletedOrdinal", 5);

        reader.open(context);

        verify(work).requireCheckpoint(runId, 3);
    }

    @Test
    void rollback_restores_the_context_supplied_to_update() {
        ExecutionContext opened = checkpoint(2);
        ExecutionContext updated = new ExecutionContext();
        when(work.nextAfter(runId, 2)).thenReturn(Optional.of(item(3)));
        reader.open(opened);
        begin();
        reader.read();
        reader.update(updated);

        complete(TransactionSynchronization.STATUS_UNKNOWN);

        assertThat(opened.getInt(RefreshItemReader.CHECKPOINT_KEY)).isEqualTo(2);
        assertThat(updated.containsKey(RefreshItemReader.CHECKPOINT_KEY)).isFalse();
    }

    private static RefreshWorkRepository.Work item(int ordinal) {
        return new RefreshWorkRepository.Work(ordinal, ordinal, "place-" + ordinal, UUID.randomUUID(), 1);
    }

    private static ExecutionContext checkpoint(int ordinal) {
        ExecutionContext context = new ExecutionContext();
        context.putInt(RefreshItemReader.CHECKPOINT_KEY, ordinal);
        return context;
    }

    private static void begin() {
        TransactionSynchronizationManager.initSynchronization();
    }

    private static void complete(int status) {
        List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();
        try {
            for (TransactionSynchronization synchronization : synchronizations) synchronization.afterCompletion(status);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}

package sweetgirl.dataops.refresh;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemStreamReader;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public class RefreshItemReader implements ItemStreamReader<RefreshWorkRepository.Work> {
    public static final String CHECKPOINT_KEY = "refreshReader.lastCommittedOrdinal";
    private final RefreshWorkRepository work;
    private final UUID runId;
    private ExecutionContext openedContext;
    private int ordinal;
    private CursorTransaction currentTransaction;

    public RefreshItemReader(RefreshWorkRepository work, UUID runId) {
        this.work = Objects.requireNonNull(work);
        this.runId = Objects.requireNonNull(runId);
    }

    @Override
    public void open(ExecutionContext context) {
        int restored = context.containsKey(CHECKPOINT_KEY)
            ? context.getInt(CHECKPOINT_KEY)
            : context.getInt("lastCompletedOrdinal", 0);
        work.requireCheckpoint(runId, restored);
        openedContext = context;
        ordinal = restored;
        currentTransaction = null;
    }

    @Override
    public RefreshWorkRepository.Work read() {
        requireOpen();
        registerTransaction();
        Optional<RefreshWorkRepository.Work> next = work.nextAfter(runId, ordinal);
        if (next.isEmpty()) return null;
        RefreshWorkRepository.Work item = next.get();
        if (item.ordinal() <= ordinal) throw new IllegalStateException("Work order did not advance");
        ordinal = item.ordinal();
        return item;
    }

    @Override
    public void update(ExecutionContext context) {
        requireOpen();
        registerTransaction();
        if (currentTransaction != null) currentTransaction.remember(context);
        context.putInt(CHECKPOINT_KEY, ordinal);
    }

    @Override
    public void close() {
        openedContext = null;
    }

    private void requireOpen() {
        if (openedContext == null) throw new IllegalStateException("Refresh reader is not open");
    }

    private void registerTransaction() {
        if (!TransactionSynchronizationManager.isSynchronizationActive() || currentTransaction != null) return;
        CursorTransaction checkpoint = new CursorTransaction(ordinal);
        checkpoint.remember(openedContext);
        currentTransaction = checkpoint;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                // 커밋 실패 후 Step 종료 처리가 진행된 체크포인트를 다시 저장하지 않도록 되돌린다.
                if (status != STATUS_COMMITTED) {
                    ordinal = checkpoint.ordinal;
                    checkpoint.previousValues.forEach((context, previous) -> {
                        if (previous.present()) context.put(CHECKPOINT_KEY, previous.value());
                        else context.remove(CHECKPOINT_KEY);
                    });
                }
                if (currentTransaction == checkpoint) currentTransaction = null;
            }
        });
    }

    private static final class CursorTransaction {
        private final int ordinal;
        private final Map<ExecutionContext, PreviousValue> previousValues = new IdentityHashMap<>();

        private CursorTransaction(int ordinal) {
            this.ordinal = ordinal;
        }

        private void remember(ExecutionContext context) {
            previousValues.computeIfAbsent(context,
                key -> new PreviousValue(key.containsKey(CHECKPOINT_KEY), key.get(CHECKPOINT_KEY)));
        }
    }

    private record PreviousValue(boolean present, Object value) {}
}

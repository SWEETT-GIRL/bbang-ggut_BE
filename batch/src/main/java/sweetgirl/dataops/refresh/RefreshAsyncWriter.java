package sweetgirl.dataops.refresh;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ItemWriter;

public class RefreshAsyncWriter implements ItemWriter<Future<RefreshWorkerClient.Prepared>> {
    private final RefreshItemWriter delegate;

    public RefreshAsyncWriter(RefreshItemWriter delegate) { this.delegate = delegate; }

    @Override
    public void write(Chunk<? extends Future<RefreshWorkerClient.Prepared>> chunk) throws Exception {
        List<RefreshWorkerClient.Prepared> prepared = new ArrayList<>(chunk.size());
        try {
            // 모든 수집을 확인한 후 입력 순서로 제출한다. 일부 수집 실패를 완료로 확정하지 않는다.
            for (Future<RefreshWorkerClient.Prepared> pending : chunk) prepared.add(pending.get());
            delegate.write(new Chunk<>(prepared));
        } catch (ExecutionException failure) {
            cancel(chunk);
            if (failure.getCause() instanceof Exception cause) throw cause;
            if (failure.getCause() instanceof Error cause) throw cause;
            throw new IllegalStateException("Collection failed", failure);
        } catch (Exception | Error failure) {
            cancel(chunk);
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw failure;
        }
    }

    private void cancel(Chunk<? extends Future<RefreshWorkerClient.Prepared>> chunk) {
        for (Future<RefreshWorkerClient.Prepared> pending : chunk) pending.cancel(true);
    }
}

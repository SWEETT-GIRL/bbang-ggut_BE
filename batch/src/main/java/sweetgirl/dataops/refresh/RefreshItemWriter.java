package sweetgirl.dataops.refresh;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public class RefreshItemWriter implements ItemWriter<RefreshWorkerClient.Prepared> {
    private final RefreshWorkerClient workerClient;
    private final RefreshWorkRepository workRepository;
    private final UUID runId;

    public RefreshItemWriter(RefreshWorkerClient workerClient, RefreshWorkRepository workRepository, UUID runId) {
        this.workerClient=workerClient;
        this.workRepository=workRepository;
        this.runId=runId;
    }

    @Override
    public void write(Chunk<? extends RefreshWorkerClient.Prepared> chunk) throws Exception {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(workRepository.dataSource()))
            throw new IllegalStateException("Writer requires the checkpoint transaction on the owning connection");
        List<RefreshWorkerClient.Completed> completed = new ArrayList<>(chunk.size());
        // 원격 요청이 모두 확정된 뒤 DB 행을 잠근다. 원격 효과는 같은 capture로 멱등 재대사한다.
        for (RefreshWorkerClient.Prepared prepared : chunk) completed.add(workerClient.submit(prepared));
        for (RefreshWorkerClient.Completed result : completed)
            workRepository.complete(runId,result.target(),result.outcome(),result.receipt());
    }
}

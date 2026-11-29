package sweetgirl.dataops.refresh;

import org.springframework.batch.infrastructure.item.ItemProcessor;

public class RefreshItemProcessor implements ItemProcessor<RefreshWorkRepository.Work, RefreshWorkerClient.Prepared> {
    private final RefreshWorkerClient workerClient;

    public RefreshItemProcessor(RefreshWorkerClient workerClient) { this.workerClient=workerClient; }

    @Override
    public RefreshWorkerClient.Prepared process(RefreshWorkRepository.Work target) throws Exception {
        return workerClient.collect(target);
    }
}

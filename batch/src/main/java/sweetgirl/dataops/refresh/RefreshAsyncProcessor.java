package sweetgirl.dataops.refresh;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.listener.StepExecutionListener;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.ItemProcessor;

public class RefreshAsyncProcessor implements
        ItemProcessor<RefreshWorkRepository.Work, Future<RefreshWorkerClient.Prepared>>, StepExecutionListener {
    private final RefreshWorkerClient workerClient;
    private final ThreadPoolExecutor executor;

    public RefreshAsyncProcessor(RefreshWorkerClient workerClient, int workers, int chunkSize) {
        if (workers < 1 || workers > 4 || chunkSize < 1 || chunkSize > 100)
            throw new IllegalArgumentException("Invalid collection concurrency or chunk size");
        this.workerClient = workerClient;
        executor = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(chunkSize), task -> new Thread(task, "refresh-collect"),
            new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public Future<RefreshWorkerClient.Prepared> process(RefreshWorkRepository.Work target) {
        workerClient.validateCollection(target);
        return executor.submit(() -> workerClient.collectValidated(target));
    }

    @Override
    public ExitStatus afterStep(StepExecution stepExecution) {
        // 실패한 청크의 수집이 다음 실행과 겹치지 않도록 자식 프로세스 종료까지 기다린다.
        executor.shutdownNow();
        boolean interrupted = Thread.interrupted();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        try {
            while (!executor.isTerminated()) {
                try {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0 || !executor.awaitTermination(remaining,TimeUnit.NANOSECONDS))
                        return ExitStatus.FAILED.addExitDescription("Collection workers did not terminate");
                } catch (InterruptedException failure) { interrupted = true; }
            }
            return interrupted ? ExitStatus.FAILED.addExitDescription("Interrupted while stopping collection workers")
                : stepExecution.getExitStatus();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}

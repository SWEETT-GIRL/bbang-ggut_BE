package sweetgirl.dataops.refresh;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.listener.StepExecutionListener;
import org.springframework.batch.core.step.StepExecution;

public class RefreshStepListener implements StepExecutionListener {
    private final int chunkSize;
    private final int collectionWorkers;

    public RefreshStepListener(int chunkSize, int collectionWorkers) {
        this.chunkSize = chunkSize;
        this.collectionWorkers = collectionWorkers;
    }

    @Override
    public void beforeStep(StepExecution execution) {
        if ("refresh-items".equals(execution.getStepName())) {
            execution.getExecutionContext().putInt("chunkSize",chunkSize);
            execution.getExecutionContext().putInt("collectionWorkers",collectionWorkers);
        }
    }

    @Override
    public ExitStatus afterStep(StepExecution execution) {
        int code = execution.getStatus()==BatchStatus.COMPLETED ? 0 : 1;
        for (Throwable failure : execution.getFailureExceptions()) {
            for (Throwable cause=failure; cause!=null; cause=cause.getCause()) {
                if (cause instanceof RefreshWorkerClient.WorkerFailure workerFailure) {
                    code=workerFailure.exitCode();
                    break;
                }
            }
        }
        execution.getExecutionContext().putInt("sourceExitCode",code);
        return execution.getExitStatus();
    }
}

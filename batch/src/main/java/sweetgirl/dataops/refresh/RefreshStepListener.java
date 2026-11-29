package sweetgirl.dataops.refresh;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.listener.StepExecutionListener;
import org.springframework.batch.core.step.StepExecution;

public class RefreshStepListener implements StepExecutionListener {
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

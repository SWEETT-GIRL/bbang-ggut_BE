package sweetgirl.dataops.refresh;

import java.nio.file.Files;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.configuration.JobRegistry;
import org.springframework.batch.core.configuration.DuplicateJobException;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

final class RefreshJobRunner {
    int execute(RefreshOptions options, DataSource source) throws Exception {
        try (RefreshWorkRepository workRepository = new RefreshWorkRepository(source.getConnection());
             AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            Files.createDirectories(options.workDir());
            workRepository.plan(options.runId(), options.limit(), options.server(), options.workDir(),
                options.selected(), options.spool());
            configure(context, options, workRepository);
            return launch(options, workRepository, context);
        }
    }

    private void configure(AnnotationConfigApplicationContext context, RefreshOptions options,
                           RefreshWorkRepository workRepository) {
        context.getEnvironment().setActiveProfiles("dataops-refresh-coordinator");
        context.registerBean(RefreshOptions.class, () -> options);
        // 세션 잠금은 컨텍스트 종료 후 execute의 자원 정리에서 해제한다.
        context.registerBean(RefreshWorkRepository.class, () -> workRepository,
            definition -> definition.setDestroyMethodName(""));
        context.register(RefreshBatchConfiguration.class);
        context.refresh();
    }

    private int launch(RefreshOptions options, RefreshWorkRepository workRepository,
                       AnnotationConfigApplicationContext context) throws Exception {
        Job job = context.getBean("refreshJob", Job.class);
        JobRepository repository = context.getBean(JobRepository.class);
        JobOperator operator = context.getBean(JobOperator.class);
        register(context.getBean(JobRegistry.class), job);
        JobParameters parameters = new JobParametersBuilder()
            .addString("runId", options.runId().toString()).toJobParameters();
        JobExecution previous = previousExecution(repository, job, parameters);
        boolean recovered = recoverOrphan(operator, previous);
        long started = System.nanoTime();
        Map<String, Object> beforeItems = workRepository.metrics(options.runId());
        RefreshExecutionReport report = new RefreshExecutionReport(options, workRepository);
        report.started(recovered);
        boolean reuseCompleted = previous != null && previous.getStatus() == BatchStatus.COMPLETED;
        JobExecution execution = reuseCompleted ? previous : operator.start(job, parameters);
        report.finished(execution, beforeItems, reuseCompleted, recovered, started);
        return exitCode(execution);
    }

    private void register(JobRegistry registry, Job job) throws DuplicateJobException {
        if (registry.getJob(job.getName()) == null) {
            registry.register(job);
        }
    }

    private JobExecution previousExecution(JobRepository repository, Job job, JobParameters parameters) {
        JobExecution previous = repository.getLastJobExecution(job.getName(), parameters);
        return previous == null ? null : repository.getJobExecution(previous.getId());
    }

    private boolean recoverOrphan(JobOperator operator, JobExecution previous) throws Exception {
        if (previous == null || !previous.isRunning()) {
            return false;
        }
        // execute가 DB 세션 잠금을 확보한 상태에서만 고아 실행을 회수한다.
        operator.recover(previous);
        return true;
    }

    private int exitCode(JobExecution execution) {
        if (execution.getStatus() == BatchStatus.COMPLETED) {
            return 0;
        }
        return execution.getStepExecutions().stream()
            .filter(step -> step.getStatus() != BatchStatus.COMPLETED)
            .mapToInt(step -> step.getExecutionContext().getInt("sourceExitCode", 1))
            .max().orElse(1);
    }
}

package sweetgirl.dataops.refresh;

import java.util.UUID;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.springframework.batch.core.configuration.JobRegistry;
import org.springframework.batch.core.configuration.annotation.EnableBatchProcessing;
import org.springframework.batch.core.configuration.annotation.EnableJdbcJobRepository;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.configuration.support.MapJobRegistry;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.listener.StepExecutionListener;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.JdbcJobRepositoryFactoryBean;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.core.step.builder.TaskletStepBuilder;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.core.task.TaskExecutor;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.interceptor.DefaultTransactionAttribute;

@Configuration(proxyBeanMethods = false)
@Profile("dataops-refresh-coordinator")
@EnableBatchProcessing(jobRegistryRef = "jobRegistry", taskExecutorRef = "batchTaskExecutor", transactionManagerRef = "transactionManager")
@EnableJdbcJobRepository(dataSourceRef = "dataSource", transactionManagerRef = "transactionManager")
public class RefreshBatchConfiguration {
    static JobRepository repository(DataSource source, JdbcTransactionManager manager) throws Exception {
        JdbcJobRepositoryFactoryBean factory = new JdbcJobRepositoryFactoryBean();
        factory.setDataSource(source);
        factory.setTransactionManager(manager);
        factory.afterPropertiesSet();
        return factory.getObject();
    }

    @Bean
    DataSource dataSource(RefreshWorkRepository workRepository) {
        return workRepository.dataSource();
    }

    @Bean
    JdbcTransactionManager transactionManager(RefreshWorkRepository workRepository) {
        return workRepository.transactionManager();
    }

    @Bean
    JobRegistry jobRegistry() {
        return new MapJobRegistry();
    }

    @Bean
    TaskExecutor batchTaskExecutor() {
        return new SyncTaskExecutor();
    }

    @Bean
    RefreshStepListener refreshStepListener(RefreshOptions options) {
        return new RefreshStepListener(options.chunkSize(), options.collectionWorkers());
    }

    @Bean
    RefreshWorkerClient refreshWorkerClient(RefreshOptions options, RefreshWorkRepository workRepository) {
        return new RefreshWorkerClient(options, workRepository);
    }

    @Bean
    @StepScope
    RefreshItemReader refreshItemReader(RefreshWorkRepository workRepository, @Value("#{jobParameters['runId']}") String runId) {
        return new RefreshItemReader(workRepository, UUID.fromString(runId));
    }

    @Bean
    @StepScope
    RefreshItemProcessor refreshItemProcessor(RefreshWorkerClient workerClient) {
        return new RefreshItemProcessor(workerClient);
    }

    @Bean
    @StepScope
    RefreshAsyncProcessor refreshAsyncProcessor(RefreshWorkerClient workerClient, RefreshOptions options) {
        return new RefreshAsyncProcessor(workerClient, options.collectionWorkers(), options.chunkSize());
    }

    @Bean
    @StepScope
    RefreshItemWriter refreshItemWriter(RefreshWorkerClient workerClient, RefreshWorkRepository workRepository,
                                        @Value("#{jobParameters['runId']}") String runId) {
        return new RefreshItemWriter(workerClient, workRepository, UUID.fromString(runId));
    }

    // 6.0.3의 새 청크 구현은 커밋 실패 시 메타데이터 버전이 남아 UNKNOWN이 된다.
    // 롤백 회귀 테스트를 통과하는 기존 청크 구현을 사용한다.
    @SuppressWarnings("removal")
    @Bean
    Step refreshItemsStep(JobRepository jobRepository, JdbcTransactionManager transactionManager,
                          RefreshOptions options, RefreshItemReader reader, RefreshItemProcessor processor,
                          RefreshItemWriter writer, RefreshStepListener listener, RefreshAsyncProcessor asyncProcessor) {
        if (options.collectionWorkers() > 1) {
            return new StepBuilder("refresh-items", jobRepository)
                .<RefreshWorkRepository.Work, Future<RefreshWorkerClient.Prepared>>chunk(options.chunkSize(), transactionManager)
                .reader(reader)
                .processor(asyncProcessor)
                .writer(new RefreshAsyncWriter(writer))
                .listener(listener)
                .listener((StepExecutionListener)asyncProcessor)
                .build();
        }
        return new StepBuilder("refresh-items", jobRepository)
            .<RefreshWorkRepository.Work, RefreshWorkerClient.Prepared>chunk(options.chunkSize(), transactionManager)
            .reader(reader)
            .processor(processor)
            .writer(writer)
            .listener(listener)
            .build();
    }

    @Bean
    Step prepareRefreshStep(JobRepository jobRepository, JdbcTransactionManager transactionManager,
                            RefreshOptions options, RefreshWorkRepository workRepository,
                            RefreshWorkerClient workerClient, RefreshStepListener listener) {
        return tasklet("prepare-recovery-context", jobRepository, transactionManager, listener, (contribution, context) -> {
            workRepository.prepareClaims(options.runId());
            workerClient.prepareContexts();
            return RepeatStatus.FINISHED;
        }).allowStartIfComplete(true).build();
    }

    @Bean
    Step recoverRetainedStep(JobRepository jobRepository, JdbcTransactionManager transactionManager,
                             RefreshWorkerClient workerClient, RefreshStepListener listener) {
        return tasklet("recover-retained", jobRepository, transactionManager, listener, (contribution, context) -> {
            workerClient.recoverRetained();
            return RepeatStatus.FINISHED;
        }).build();
    }

    @Bean
    Step reconcileRefreshStep(JobRepository jobRepository, JdbcTransactionManager transactionManager,
                              RefreshOptions options, RefreshWorkRepository workRepository, RefreshStepListener listener) {
        return tasklet("reconcile-completion", jobRepository, transactionManager, listener, (contribution, context) -> {
            workRepository.finish(options.runId());
            return RepeatStatus.FINISHED;
        }).build();
    }

    @Bean
    Job refreshJob(JobRepository jobRepository, RefreshOptions options,
                   @Qualifier("prepareRefreshStep") Step prepare, @Qualifier("refreshItemsStep") Step process,
                   @Qualifier("recoverRetainedStep") Step recover, @Qualifier("reconcileRefreshStep") Step reconcile) {
        JobBuilder builder = new JobBuilder("dataops-refresh", jobRepository);
        return (options.recoveryWorker() == null ? builder.start(prepare) : builder.start(recover).next(prepare))
            .next(process).next(reconcile).build();
    }

    private TaskletStepBuilder tasklet(String name, JobRepository repository,
            JdbcTransactionManager manager, RefreshStepListener listener, Tasklet tasklet) {
        return new StepBuilder(name, repository).tasklet((contribution, context) -> {
            try {
                return tasklet.execute(contribution, context);
            } catch (RuntimeException failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IllegalStateException("Refresh preparation failed", failure);
            }
        }, manager).transactionAttribute(new DefaultTransactionAttribute(TransactionDefinition.PROPAGATION_NOT_SUPPORTED))
            .listener(listener);
    }
}

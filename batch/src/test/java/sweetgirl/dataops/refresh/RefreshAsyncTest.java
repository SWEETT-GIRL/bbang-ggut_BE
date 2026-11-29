package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.Chunk;

@Timeout(10)
class RefreshAsyncTest {
    private RefreshWorkRepository.Work target(int ordinal) {
        return new RefreshWorkRepository.Work(ordinal,ordinal,"place-" + ordinal,UUID.randomUUID(),1);
    }

    @Test
    void database_validation_stays_on_owner_and_concurrency_is_bounded() throws Exception {
        RefreshWorkerClient client = mock(RefreshWorkerClient.class);
        Thread owner = Thread.currentThread();
        CountDownLatch active = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        doAnswer(call -> { assertThat(Thread.currentThread()).isSameAs(owner); return null; })
            .when(client).validateCollection(any());
        when(client.collectValidated(any())).thenAnswer(call -> {
            assertThat(Thread.currentThread()).isNotSameAs(owner);
            started.incrementAndGet(); active.countDown();
            assertThat(release.await(5,TimeUnit.SECONDS)).isTrue();
            return new RefreshWorkerClient.Prepared(call.getArgument(0),"a".repeat(64));
        });
        RefreshAsyncProcessor processor = new RefreshAsyncProcessor(client,2,5);
        try {
            List<Future<RefreshWorkerClient.Prepared>> pending = List.of(
                processor.process(target(1)),processor.process(target(2)),processor.process(target(3)));
            assertThat(active.await(5,TimeUnit.SECONDS)).isTrue();
            assertThat(started).hasValue(2);
            release.countDown();
            for (Future<RefreshWorkerClient.Prepared> result : pending) assertThat(result.get()).isNotNull();
        } finally { release.countDown(); processor.afterStep(step()); }
    }

    @Test
    void failed_collection_cancels_peers_without_submitting_partial_chunk() throws Exception {
        RefreshItemWriter delegate = mock(RefreshItemWriter.class);
        CompletableFuture<RefreshWorkerClient.Prepared> blocked = new CompletableFuture<>();
        CompletableFuture<RefreshWorkerClient.Prepared> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("source blocked"));
        assertThatThrownBy(() -> new RefreshAsyncWriter(delegate).write(new Chunk<>(List.of(failed,blocked))))
            .isInstanceOf(IllegalStateException.class).hasMessage("source blocked");
        assertThat(blocked.isCancelled()).isTrue();
        verifyNoInteractions(delegate);
    }

    @Test
    void out_of_order_completion_is_submitted_in_input_order() throws Exception {
        RefreshItemWriter delegate = mock(RefreshItemWriter.class);
        RefreshWorkerClient.Prepared first = new RefreshWorkerClient.Prepared(target(1),"a".repeat(64));
        RefreshWorkerClient.Prepared second = new RefreshWorkerClient.Prepared(target(2),"b".repeat(64));
        CompletableFuture<RefreshWorkerClient.Prepared> pending = new CompletableFuture<>();
        CompletableFuture<RefreshWorkerClient.Prepared> done = CompletableFuture.completedFuture(second);
        pending.complete(first);
        new RefreshAsyncWriter(delegate).write(new Chunk<>(List.of(pending,done)));
        verify(delegate).write(argThat(chunk -> chunk.getItems().equals(List.of(first,second))));
    }

    @Test
    void step_failure_interrupts_running_collection_and_drains_workers() throws Exception {
        RefreshWorkerClient client = mock(RefreshWorkerClient.class);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        when(client.collectValidated(any())).thenAnswer(call -> {
            started.countDown();
            try { new CountDownLatch(1).await(); }
            catch (InterruptedException expected) { interrupted.countDown(); throw expected; }
            throw new AssertionError("Unexpected completion");
        });
        RefreshAsyncProcessor processor = new RefreshAsyncProcessor(client,2,5);
        try {
            processor.process(target(1));
            assertThat(started.await(5,TimeUnit.SECONDS)).isTrue();
        } finally {
            processor.afterStep(step());
        }
        assertThat(interrupted.getCount()).isZero();
    }

    @Test
    void invalid_bounds_are_rejected() {
        RefreshWorkerClient client = mock(RefreshWorkerClient.class);
        for (int workers : List.of(0,5))
            assertThatThrownBy(() -> new RefreshAsyncProcessor(client,workers,5)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void command_line_keeps_serial_default_and_rejects_excess_concurrency() {
        List<String> base = List.of("--run-id",UUID.randomUUID().toString(),"--server","http://localhost:8090",
            "--work-dir","/tmp/refresh-options-test","--worker","/tmp/refresh-options-test/worker.py");
        RefreshOptions defaults = RefreshOptions.parse(base.toArray(String[]::new));
        assertThat(defaults.collectionWorkers()).isEqualTo(1);
        assertThat(defaults.chunkSize()).isEqualTo(5);
        for (String value : List.of("0","5")) {
            java.util.ArrayList<String> arguments = new java.util.ArrayList<>(base);
            arguments.addAll(List.of("--collection-workers",value));
            assertThatThrownBy(() -> RefreshOptions.parse(arguments.toArray(String[]::new)))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void interrupted_owner_still_waits_for_worker_cleanup_and_preserves_interrupt() throws Exception {
        RefreshWorkerClient client = mock(RefreshWorkerClient.class);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        when(client.collectValidated(any())).thenAnswer(call -> {
            started.countDown();
            try { new CountDownLatch(1).await(); }
            catch (InterruptedException expected) {
                new CountDownLatch(1).await(100,TimeUnit.MILLISECONDS);
                throw expected;
            } finally { stopped.countDown(); }
            throw new AssertionError("Unexpected completion");
        });
        RefreshAsyncProcessor processor = new RefreshAsyncProcessor(client,2,5);
        StepExecution execution = step();
        try {
            processor.process(target(1));
            assertThat(started.await(5,TimeUnit.SECONDS)).isTrue();
            Thread.currentThread().interrupt();
            assertThat(processor.afterStep(execution).getExitCode()).isEqualTo("FAILED");
            assertThat(execution.getStatus()).isEqualTo(BatchStatus.FAILED);
            assertThat(stopped.getCount()).isZero();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
            processor.afterStep(step());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 4})
    void later_failure_stops_queued_collection_before_writer_reaches_it(int exitCode) throws Exception {
        RefreshWorkerClient client = mock(RefreshWorkerClient.class);
        RefreshItemWriter delegate = mock(RefreshItemWriter.class);
        CountDownLatch active = new CountDownLatch(2);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch failSecond = new CountDownLatch(1);
        AtomicInteger collected = new AtomicInteger();
        RefreshWorkerClient.WorkerFailure sourceFailure =
            new RefreshWorkerClient.WorkerFailure(exitCode, "Injected source failure");
        when(client.collectValidated(any())).thenAnswer(call -> {
            RefreshWorkRepository.Work work = call.getArgument(0);
            collected.incrementAndGet();
            active.countDown();
            if (work.ordinal() == 1) {
                assertThat(releaseFirst.await(5, TimeUnit.SECONDS)).isTrue();
            } else if (work.ordinal() == 2) {
                assertThat(failSecond.await(5, TimeUnit.SECONDS)).isTrue();
                throw sourceFailure;
            }
            return new RefreshWorkerClient.Prepared(work, "a".repeat(64));
        });
        RefreshAsyncProcessor processor = new RefreshAsyncProcessor(client, 2, 10);
        try {
            List<Future<RefreshWorkerClient.Prepared>> pending = new ArrayList<>();
            for (int ordinal = 1; ordinal <= 10; ordinal++) {
                pending.add(processor.process(target(ordinal)));
            }
            assertThat(active.await(5, TimeUnit.SECONDS)).isTrue();
            failSecond.countDown();
            assertThatThrownBy(() -> pending.get(9).get(3, TimeUnit.SECONDS))
                .hasRootCause(sourceFailure);
            assertThat(collected.get()).isEqualTo(2);
            assertThat(pending.get(0).isDone()).isFalse();
            releaseFirst.countDown();
            assertThatThrownBy(() -> new RefreshAsyncWriter(delegate).write(new Chunk<>(pending)))
                .isSameAs(sourceFailure);
            verifyNoInteractions(delegate);
        } finally {
            releaseFirst.countDown();
            failSecond.countDown();
            processor.afterStep(step());
        }
    }

    private StepExecution step() {
        StepExecution step = new StepExecution(1L, "refresh-items", mock(JobExecution.class));
        step.setStatus(BatchStatus.COMPLETED);
        step.setExitStatus(ExitStatus.COMPLETED);
        return step;
    }
}

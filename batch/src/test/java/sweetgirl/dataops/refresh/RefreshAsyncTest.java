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

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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
        processor.process(target(1));
        assertThat(started.await(5,TimeUnit.SECONDS)).isTrue();
        processor.afterStep(step());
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
        RefreshBatchMain.Options defaults = RefreshBatchMain.Options.parse(base.toArray(String[]::new));
        assertThat(defaults.collectionWorkers()).isEqualTo(1);
        assertThat(defaults.chunkSize()).isEqualTo(5);
        for (String value : List.of("0","5")) {
            java.util.ArrayList<String> arguments = new java.util.ArrayList<>(base);
            arguments.addAll(List.of("--collection-workers",value));
            assertThatThrownBy(() -> RefreshBatchMain.Options.parse(arguments.toArray(String[]::new)))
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
        processor.process(target(1));
        assertThat(started.await(5,TimeUnit.SECONDS)).isTrue();
        try {
            Thread.currentThread().interrupt();
            processor.afterStep(step());
            assertThat(stopped.getCount()).isZero();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
            processor.afterStep(step());
        }
    }

    private StepExecution step() {
        StepExecution step = mock(StepExecution.class);
        when(step.getExitStatus()).thenReturn(ExitStatus.COMPLETED);
        return step;
    }
}

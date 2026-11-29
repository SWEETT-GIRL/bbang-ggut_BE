package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(15)
class RefreshWorkerProcessTest {
    @TempDir Path root;

    @Test
    void retains_exit_code_environment_and_combined_log() throws Exception {
        int exitCode = runner().run(new ProcessBuilder("/bin/sh", "-c",
            "printf '%s\\n' \"$DATAOPS_CAPTURE_DIR\" \"$DATAOPS_COORDINATOR_PID\"; echo failure >&2; exit 3"), 5);

        assertThat(exitCode).isEqualTo(3);
        assertThat(Files.readString(root.resolve("worker.log")))
            .contains(root.resolve("spool").toString(), Long.toString(ProcessHandle.current().pid()), "failure");
    }

    @Test
    void timed_out_child_is_stopped_before_returning_failure() throws Exception {
        Path pidFile = root.resolve("timeout.pid");
        assertThatThrownBy(() -> runner().run(sleepingChild(pidFile), 0))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("timed out");
        assertThat(childAlive(pidFile)).isFalse();
    }

    @Test
    void interruption_stops_child_before_propagating_to_collection_thread() throws Exception {
        Path pidFile = root.resolve("interrupted.pid");
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                runner().run(sleepingChild(pidFile), 60);
            } catch (Exception exception) {
                failure.set(exception);
            }
        });
        caller.start();
        try {
            awaitChild(pidFile);
            caller.interrupt();
            caller.join(5000);
            assertThat(caller.isAlive()).isFalse();
            assertThat(failure.get()).isInstanceOf(InterruptedException.class);
            assertThat(childAlive(pidFile)).isFalse();
        } finally {
            caller.interrupt();
            caller.join(5000);
        }
    }

    private RefreshWorkerProcess runner() {
        RefreshOptions options = new RefreshOptions(UUID.randomUUID(), 20, "http://localhost:1", root,
            "python3", root.resolve("worker.py"), List.of(), root.resolve("spool"), 60, null);
        return new RefreshWorkerProcess(options);
    }

    private ProcessBuilder sleepingChild(Path pidFile) {
        return new ProcessBuilder("/bin/sh", "-c", "echo $$ > \"$1\"; exec sleep 60", "worker", pidFile.toString());
    }

    private void awaitChild(Path pidFile) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!Files.exists(pidFile) || Files.size(pidFile) == 0) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private boolean childAlive(Path pidFile) throws Exception {
        long pid = Long.parseLong(Files.readString(pidFile).trim());
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }
}

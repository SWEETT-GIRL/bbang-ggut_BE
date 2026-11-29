package sweetgirl.dataops.refresh;

import java.util.concurrent.TimeUnit;

final class RefreshWorkerProcess {
    private final RefreshOptions options;

    RefreshWorkerProcess(RefreshOptions options) {
        this.options = options;
    }

    int run(ProcessBuilder builder, long timeoutSeconds) throws Exception {
        configure(builder);
        Process child = builder.start();
        try {
            return awaitExit(child, timeoutSeconds);
        } finally {
            stop(child);
        }
    }

    private void configure(ProcessBuilder builder) {
        builder.environment().put("DATAOPS_CAPTURE_DIR", options.spool().toString());
        builder.environment().put("DATAOPS_COORDINATOR_PID", Long.toString(ProcessHandle.current().pid()));
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(options.workDir().resolve("worker.log").toFile()));
    }

    private int awaitExit(Process child, long timeoutSeconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (!child.waitFor(1, TimeUnit.SECONDS)) {
            if (System.nanoTime() > deadline || launcherStopped()) {
                throw new IllegalStateException("Refresh worker interrupted or timed out");
            }
        }
        return child.exitValue();
    }

    private boolean launcherStopped() {
        String launcher = System.getenv("DATAOPS_LAUNCHER_PID");
        return launcher != null && !ProcessHandle.of(Long.parseLong(launcher))
            .map(ProcessHandle::isAlive).orElse(false);
    }

    private void stop(Process child) throws InterruptedException {
        if (child.isAlive()) {
            child.destroyForcibly();
            child.waitFor(10, TimeUnit.SECONDS);
        }
    }
}

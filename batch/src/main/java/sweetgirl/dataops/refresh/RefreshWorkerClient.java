package sweetgirl.dataops.refresh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;

public class RefreshWorkerClient {
    private final RefreshBatchMain.Options options;
    private final RefreshWorkRepository workRepository;
    private final long deadline;

    public RefreshWorkerClient(RefreshBatchMain.Options options, RefreshWorkRepository workRepository) {
        this.options = options;
        this.workRepository = workRepository;
        deadline = System.nanoTime() + (long)(options.maxSeconds() * 1_000_000_000);
    }

    public Prepared collect(RefreshWorkRepository.Work target) throws Exception {
        validateCollection(target);
        return collectValidated(target);
    }

    public void validateCollection(RefreshWorkRepository.Work target) {
        requireBudget();
        workRepository.requireRetainedEvidence(target, options.spool());
    }

    // DB 근거 검사를 마친 작업의 외부 I/O만 수행한다. JDBC 연결은 소유 스레드에 남긴다.
    public Prepared collectValidated(RefreshWorkRepository.Work target) throws Exception {
        requireBudget();
        JsonNode collected = invoke(target, "collect", null);
        String digest = collected.path("requestDigest").asString("");
        if (!collected.path("collected").asBoolean() || !target.captureId().toString().equals(collected.path("captureId").asString())
                || collected.path("storeId").asLong() != target.storeId() || collected.path("attemptSeq").asLong() != target.attemptSeq()
                || !digest.matches("[0-9a-f]{64}"))
            throw new IllegalStateException("Collected capture does not match planned work");
        return new Prepared(target, digest);
    }

    public Completed submit(Prepared prepared) throws Exception {
        requireBudget();
        JsonNode receipt = invoke(prepared.target(), "submit", prepared.digest());
        if (RefreshReceipt.requiresRenewal(prepared.target().captureId().toString(), receipt)) {
            RefreshWorkRepository.Work renewed = renew(prepared.target(), receipt);
            prepared = collect(renewed);
            receipt = invoke(renewed, "submit", prepared.digest());
        }
        String outcome = RefreshReceipt.outcome(prepared.target().captureId().toString(), receipt);
        return new Completed(prepared.target(), outcome, CyclePlan.JSON.writeValueAsString(receipt));
    }

    public void recoverRetained() throws Exception {
        if (options.recoveryWorker() == null) return;
        requireSuccess(run(new ProcessBuilder(options.python(), options.recoveryWorker().toString(),
            "--server", options.server(), "--limit", "5", "--max", Integer.toString(options.limit()), "--max-cooldowns", "0",
            "--max-hours", Double.toString(options.maxSeconds()/3600),
            "--summary", options.workDir().resolve("recovery-summary.json").toString()), (long)options.maxSeconds()+180),
            "Retained recovery incomplete");
    }

    public void prepareContexts() throws Exception {
        prepareContexts(workRepository.pendingTargets(options.runId()));
    }

    private void prepareContexts(List<Map<String, Object>> pending) throws Exception {
        Path targets = options.workDir().resolve("recovery-targets.json");
        write(targets, pending);
        requireSuccess(run(new ProcessBuilder(options.python(), options.worker().toString(), "--server", options.server(),
            "--prepare-context", targets.toString(), "--context-dir", options.workDir().resolve("context").toString()),
            (long)options.maxSeconds()+180), "Recovery context preparation failed");
    }

    private RefreshWorkRepository.Work renew(RefreshWorkRepository.Work previous, JsonNode receipt) throws Exception {
        Path request = options.workDir().resolve("renew-request.json");
        Path response = options.workDir().resolve("renew-response.json");
        write(request, Map.of("runId",options.runId(),"ordinal",previous.ordinal(),"captureId",previous.captureId(),
            "attemptSeq",previous.attemptSeq(),"receipt",receipt));
        requireSuccess(run(new ProcessBuilder(options.python(),options.worker().toString(),"--server",options.server(),
            "--renew-expired",request.toString(),"--receipt",response.toString()),180), "Expired observation renewal incomplete");
        workRepository.requireRenewed(options.runId(),previous,read(response));
        RefreshWorkRepository.Work renewed = workRepository.workAtOrdinal(options.runId(),previous.ordinal());
        prepareContexts(List.of(Map.of("storeId",renewed.storeId(),"source","NAVER", "externalId",renewed.externalId(),
            "observationId",renewed.captureId().toString())));
        return renewed;
    }

    private JsonNode invoke(RefreshWorkRepository.Work target, String phase, String digest) throws Exception {
        Path request = options.workDir().resolve("item-request-" + target.captureId() + ".json");
        Path receipt = options.workDir().resolve(phase + "-" + target.captureId() + ".json");
        write(request, Map.of("storeId",target.storeId(),"source","NAVER","externalId",target.externalId(),
            "observationId",target.captureId().toString(),"attemptSeq",target.attemptSeq()));
        ProcessBuilder builder = new ProcessBuilder(options.python(),options.worker().toString(),"--server",options.server(),
            "--phase",phase,"--request",request.toString(),"--receipt",receipt.toString(),
            "--context-file",options.workDir().resolve("context").resolve(target.captureId()+".json").toString());
        if (digest != null) builder.command().addAll(List.of("--expected-digest",digest));
        requireSuccess(run(builder,180), "Store " + target.storeId() + " " + phase + " incomplete");
        return read(receipt);
    }

    private void requireBudget() {
        if (System.nanoTime() >= deadline) throw new WorkerFailure(4,"Refresh budget exhausted; original worklist retained");
    }

    private int run(ProcessBuilder builder, long timeoutSeconds) throws Exception {
        builder.environment().put("DATAOPS_CAPTURE_DIR",options.spool().toString());
        builder.environment().put("DATAOPS_COORDINATOR_PID",Long.toString(ProcessHandle.current().pid()));
        builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(options.workDir().resolve("worker.log").toFile()));
        Process child = builder.start();
        try {
            long processDeadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(timeoutSeconds);
            while (!child.waitFor(1,TimeUnit.SECONDS)) {
                String launcher = System.getenv("DATAOPS_LAUNCHER_PID");
                if (System.nanoTime()>processDeadline || launcher!=null
                        && !ProcessHandle.of(Long.parseLong(launcher)).map(ProcessHandle::isAlive).orElse(false))
                    throw new IllegalStateException("Refresh worker interrupted or timed out");
            }
            return child.exitValue();
        } finally {
            if (child.isAlive()) { child.destroyForcibly(); child.waitFor(10,TimeUnit.SECONDS); }
        }
    }

    private static void requireSuccess(int code, String message) {
        if (code!=0) throw new WorkerFailure(code,message);
    }

    private static JsonNode read(Path path) throws IOException { return CyclePlan.JSON.readTree(Files.readString(path)); }
    private static void write(Path path, Object content) throws IOException { Files.writeString(path,CyclePlan.JSON.writeValueAsString(content)); }

    public record Prepared(RefreshWorkRepository.Work target, String digest) {}
    public record Completed(RefreshWorkRepository.Work target, String outcome, String receipt) {}

    static final class WorkerFailure extends IllegalStateException {
        private final int exitCode;
        WorkerFailure(int exitCode, String message) { super(message + ": source exit " + exitCode); this.exitCode=exitCode; }
        int exitCode() { return exitCode; }
    }
}

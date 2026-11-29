package sweetgirl.dataops.refresh;

import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

public class RefreshWorkerClient {
    private final RefreshOptions options;
    private final RefreshWorkRepository workRepository;
    private final PythonRefreshWorker worker;
    private final long deadline;

    public RefreshWorkerClient(RefreshOptions options, RefreshWorkRepository workRepository) {
        this(options, workRepository, new PythonRefreshWorker(options, new RefreshWorkerProcess(options)));
    }

    RefreshWorkerClient(RefreshOptions options, RefreshWorkRepository workRepository, PythonRefreshWorker worker) {
        this.options = options;
        this.workRepository = workRepository;
        this.worker = worker;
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
        JsonNode collected = worker.collect(target);
        requireMatchingCapture(target, collected);
        return new Prepared(target, collected.path("requestDigest").asString());
    }

    public Completed submit(Prepared prepared) throws Exception {
        requireBudget();
        JsonNode receipt = worker.submit(prepared);
        if (RefreshReceipt.requiresRenewal(prepared.target().captureId().toString(), receipt)) {
            prepared = collect(renew(prepared.target(), receipt));
            receipt = worker.submit(prepared);
        }
        String outcome = RefreshReceipt.outcome(prepared.target().captureId().toString(), receipt);
        return new Completed(prepared.target(), outcome, CyclePlan.JSON.writeValueAsString(receipt));
    }

    public void recoverRetained() throws Exception {
        worker.recoverRetained();
    }

    public void prepareContexts() throws Exception {
        worker.prepareContexts(workRepository.pendingTargets(options.runId()));
    }

    private RefreshWorkRepository.Work renew(RefreshWorkRepository.Work previous, JsonNode receipt) throws Exception {
        JsonNode renewal = worker.renew(previous, receipt);
        workRepository.requireRenewed(options.runId(), previous, renewal);
        RefreshWorkRepository.Work renewed = workRepository.workAtOrdinal(options.runId(), previous.ordinal());
        worker.prepareContexts(List.of(Map.of(
            "storeId", renewed.storeId(), "source", "NAVER", "externalId", renewed.externalId(),
            "observationId", renewed.captureId().toString())));
        return renewed;
    }

    private void requireMatchingCapture(RefreshWorkRepository.Work target, JsonNode collected) {
        boolean sameIdentity = target.captureId().toString().equals(collected.path("captureId").asString())
            && collected.path("storeId").asLong() == target.storeId()
            && collected.path("attemptSeq").asLong() == target.attemptSeq();
        boolean validDigest = collected.path("requestDigest").asString("").matches("[0-9a-f]{64}");
        if (!collected.path("collected").asBoolean() || !sameIdentity || !validDigest) {
            throw new IllegalStateException("Collected capture does not match planned work");
        }
    }

    private void requireBudget() {
        if (System.nanoTime() >= deadline) {
            throw new WorkerFailure(4, "Refresh budget exhausted; original worklist retained");
        }
    }

    public record Prepared(RefreshWorkRepository.Work target, String digest) {}
    public record Completed(RefreshWorkRepository.Work target, String outcome, String receipt) {}

    static final class WorkerFailure extends IllegalStateException {
        private final int exitCode;

        WorkerFailure(int exitCode, String message) {
            super(message + ": source exit " + exitCode);
            this.exitCode = exitCode;
        }

        int exitCode() {
            return exitCode;
        }
    }
}

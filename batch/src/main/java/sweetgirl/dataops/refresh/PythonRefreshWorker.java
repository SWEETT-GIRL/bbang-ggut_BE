package sweetgirl.dataops.refresh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

final class PythonRefreshWorker {
    private static final long ITEM_TIMEOUT_SECONDS = 180;
    private final RefreshOptions options;
    private final RefreshWorkerProcess process;

    PythonRefreshWorker(RefreshOptions options, RefreshWorkerProcess process) {
        this.options = options;
        this.process = process;
    }

    JsonNode collect(RefreshWorkRepository.Work target) throws Exception {
        return invoke(target, "collect", null);
    }

    JsonNode submit(RefreshWorkerClient.Prepared prepared) throws Exception {
        return invoke(prepared.target(), "submit", prepared.digest());
    }

    void recoverRetained() throws Exception {
        if (options.recoveryWorker() == null) {
            return;
        }
        ProcessBuilder command = new ProcessBuilder(options.python(), options.recoveryWorker().toString(),
            "--server", options.server(), "--limit", "5", "--max", Integer.toString(options.limit()),
            "--max-cooldowns", "0", "--max-hours", Double.toString(options.maxSeconds() / 3600),
            "--summary", options.workDir().resolve("recovery-summary.json").toString());
        execute(command, (long)options.maxSeconds() + ITEM_TIMEOUT_SECONDS, "Retained recovery incomplete");
    }

    void prepareContexts(List<Map<String, Object>> pending) throws Exception {
        Path targets = options.workDir().resolve("recovery-targets.json");
        write(targets, pending);
        ProcessBuilder command = command("--prepare-context", targets.toString(),
            "--context-dir", options.workDir().resolve("context").toString());
        execute(command, (long)options.maxSeconds() + ITEM_TIMEOUT_SECONDS, "Recovery context preparation failed");
    }

    JsonNode renew(RefreshWorkRepository.Work previous, JsonNode receipt) throws Exception {
        Path request = options.workDir().resolve("renew-request.json");
        Path response = options.workDir().resolve("renew-response.json");
        write(request, Map.of("runId", options.runId(), "ordinal", previous.ordinal(),
            "captureId", previous.captureId(), "attemptSeq", previous.attemptSeq(), "receipt", receipt));
        execute(command("--renew-expired", request.toString(), "--receipt", response.toString()),
            ITEM_TIMEOUT_SECONDS, "Expired observation renewal incomplete");
        return read(response);
    }

    private JsonNode invoke(RefreshWorkRepository.Work target, String phase, String digest) throws Exception {
        Path request = options.workDir().resolve("item-request-" + target.captureId() + ".json");
        Path receipt = options.workDir().resolve(phase + "-" + target.captureId() + ".json");
        write(request, Map.of("storeId", target.storeId(), "source", "NAVER", "externalId", target.externalId(),
            "observationId", target.captureId().toString(), "attemptSeq", target.attemptSeq()));
        ProcessBuilder command = command("--phase", phase, "--request", request.toString(),
            "--receipt", receipt.toString(), "--context-file", contextPath(target).toString());
        if (digest != null) {
            command.command().addAll(List.of("--expected-digest", digest));
        }
        execute(command, ITEM_TIMEOUT_SECONDS, "Store " + target.storeId() + " " + phase + " incomplete");
        return read(receipt);
    }

    private Path contextPath(RefreshWorkRepository.Work target) {
        return options.workDir().resolve("context").resolve(target.captureId() + ".json");
    }

    private ProcessBuilder command(String... arguments) {
        ProcessBuilder command = new ProcessBuilder(options.python(), options.worker().toString(),
            "--server", options.server());
        command.command().addAll(List.of(arguments));
        return command;
    }

    private void execute(ProcessBuilder command, long timeoutSeconds, String message) throws Exception {
        int exitCode = process.run(command, timeoutSeconds);
        if (exitCode != 0) {
            throw new RefreshWorkerClient.WorkerFailure(exitCode, message);
        }
    }

    private JsonNode read(Path path) throws IOException {
        return CyclePlan.JSON.readTree(Files.readString(path));
    }

    private void write(Path path, Object content) throws IOException {
        Files.writeString(path, CyclePlan.JSON.writeValueAsString(content));
    }
}

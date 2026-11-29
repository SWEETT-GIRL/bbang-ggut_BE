package sweetgirl.dataops.refresh;

import java.net.URI;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

record RefreshOptions(
        UUID runId, int limit, String server, Path workDir, String python, Path worker,
        List<Long> selected, Path spool, double maxSeconds, Path recoveryWorker,
        int chunkSize, int collectionWorkers) {
    private static final Set<String> ARGUMENTS = Set.of(
        "--run-id", "--limit", "--server", "--work-dir", "--python", "--worker",
        "--store-ids", "--spool-dir", "--max-seconds", "--recovery-worker", "--chunk-size", "--collection-workers");

    RefreshOptions(UUID runId, int limit, String server, Path workDir, String python, Path worker,
                   List<Long> selected, Path spool, double maxSeconds, Path recoveryWorker, int chunkSize) {
        this(runId, limit, server, workDir, python, worker, selected, spool, maxSeconds, recoveryWorker, chunkSize, 1);
    }

    RefreshOptions(UUID runId, int limit, String server, Path workDir, String python, Path worker,
                   List<Long> selected, Path spool, double maxSeconds, Path recoveryWorker) {
        this(runId, limit, server, workDir, python, worker, selected, spool, maxSeconds, recoveryWorker, 5);
    }

    static RefreshOptions parse(String[] args) {
        Map<String, String> values = arguments(args);
        int limit = boundedInteger(values, "--limit", 20, 10000, "Limit must be 1..10000");
        String server = serverOrigin(values.get("--server"));
        Path workDir = absolutePath(values.get("--work-dir"));
        List<Long> selected = selectedStores(values, limit);
        double maxSeconds = budget(values);
        int chunkSize = boundedInteger(values, "--chunk-size", 5, 100, "Chunk size must be 1..100");
        int collectionWorkers = boundedInteger(values, "--collection-workers", 1, 4, "Collection workers must be 1..4");
        Path recoveryWorker = selected.isEmpty() && values.containsKey("--recovery-worker")
            ? Path.of(values.get("--recovery-worker")).toAbsolutePath() : null;
        return new RefreshOptions(UUID.fromString(values.get("--run-id")), limit, server, workDir,
            values.getOrDefault("--python", "python3"), absolutePath(values.get("--worker")), selected,
            absolutePath(values.getOrDefault("--spool-dir", workDir.resolve("spool").toString())),
            maxSeconds, recoveryWorker, chunkSize, collectionWorkers);
    }

    private static Map<String, String> arguments(String[] args) {
        Map<String, String> values = new HashMap<>();
        for (int index = 0; index < args.length; index += 2) {
            if (index + 1 == args.length || !ARGUMENTS.contains(args[index])) {
                throw new IllegalArgumentException("Invalid arguments");
            }
            if (values.put(args[index], args[index + 1]) != null) {
                throw new IllegalArgumentException("Invalid arguments");
            }
        }
        return values;
    }

    private static String serverOrigin(String value) {
        URI uri = URI.create(value);
        boolean http = Set.of("http", "https").contains(uri.getScheme());
        boolean originOnly = uri.getHost() != null && uri.getUserInfo() == null
            && uri.getQuery() == null && uri.getFragment() == null && uri.getPath().isEmpty();
        if (!http || !originOnly) {
            throw new IllegalArgumentException("Invalid DataOps server origin");
        }
        return uri.toString();
    }

    private static List<Long> selectedStores(Map<String, String> values, int limit) {
        if (!values.containsKey("--store-ids")) {
            return List.of();
        }
        List<Long> selected = Arrays.stream(values.get("--store-ids").split(","))
            .map(Long::parseLong).distinct().sorted().toList();
        if (selected.size() > 50 || selected.size() > limit || selected.stream().anyMatch(id -> id < 1)) {
            throw new IllegalArgumentException("Invalid refresh scope or budget");
        }
        return selected;
    }

    private static double budget(Map<String, String> values) {
        double maxSeconds = Double.parseDouble(values.getOrDefault("--max-seconds", "28800"));
        if (!Double.isFinite(maxSeconds) || maxSeconds <= 0) {
            throw new IllegalArgumentException("Invalid refresh scope or budget");
        }
        return maxSeconds;
    }

    private static int boundedInteger(Map<String, String> values, String key, int fallback, int maximum, String message) {
        int value = Integer.parseInt(values.getOrDefault(key, Integer.toString(fallback)));
        if (value < 1 || value > maximum) {
            throw new IllegalArgumentException(message);
        }
        return value;
    }

    private static Path absolutePath(String value) {
        return Path.of(value).toAbsolutePath().normalize();
    }
}

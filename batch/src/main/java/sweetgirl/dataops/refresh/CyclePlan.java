package sweetgirl.dataops.refresh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.StringNode;

record CyclePlan(String track, Path root, JsonNode scope, List<Stage> stages) {
    static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> SCRIPTS = Set.of("cloud_baseline.py", "cloud_public_pull.py",
        "localdata_new_delta.py", "localdata_new_verify.py", "localdata_bread_check.py",
        "localdata_new_confirmed.py", "cloud_candidates.py", "localdata_status_delta.py",
        "naver_bakery_sweep.py", "naver_sweep_match.py");
    private static final Set<String> BUDGETS = Set.of("--max", "--max-pages", "--max-seconds", "--max-regions");

    CyclePlan {
        if (!Set.of("public", "discovery", "baseline").contains(track) || !root.isAbsolute()
                || scope == null || !scope.isObject() || stages.isEmpty()) throw new IllegalArgumentException("Invalid cycle plan");
        root = root.normalize();
        Set<String> previous = new HashSet<>();
        int roots = 0;
        for (Stage stage : stages) {
            if (stage.depends.isEmpty()) roots++;
            if (!stage.name.matches("[a-z][a-z-]{0,49}") || !SCRIPTS.contains(stage.script)
                    || stage.depends.size() > 1 || !previous.containsAll(stage.depends) || !previous.add(stage.name) || stage.outputs.isEmpty())
                throw new IllegalArgumentException("Invalid stage graph");
            for (String output : stage.outputs) {
                Path path = Path.of(output);
                if (path.isAbsolute() || !root.resolve(path).normalize().startsWith(root) || path.toString().isBlank())
                    throw new IllegalArgumentException("Output outside cycle directory");
            }
        }
        if (roots != 1) throw new IllegalArgumentException("Expected one rooted stage tree");
    }

    static CyclePlan read(Path path) throws IOException {
        JsonNode node = JSON.readTree(Files.readString(path));
        List<Stage> stages = new ArrayList<>();
        for (JsonNode stage : node.required("stages")) stages.add(new Stage(stage.required("name").asText(),
            stage.required("script").asText(), strings(stage.required("arguments")),
            strings(stage.required("outputs")), strings(stage.required("depends"))));
        return new CyclePlan(node.required("track").asText(), Path.of(node.required("root").asText()), node.required("scope"), List.copyOf(stages));
    }

    JsonNode identity() {
        JsonNode node = JSON.valueToTree(this);
        for (JsonNode stage : node.required("stages")) {
            ArrayNode arguments = (ArrayNode)stage.required("arguments");
            for (int i = 0; i < arguments.size(); i++) {
                if (BUDGETS.contains(arguments.get(i).asText())) {
                    if (++i >= arguments.size()) throw new IllegalArgumentException("Missing budget");
                    if (Integer.parseInt(arguments.get(i).asText()) < 1) throw new IllegalArgumentException("Invalid budget");
                    // 재시작 때 실행 예산은 늘릴 수 있지만 처리 대상과 출처는 바뀌면 안 된다.
                    arguments.set(i, StringNode.valueOf("<per-attempt-budget>"));
                }
            }
        }
        return node;
    }

    private static List<String> strings(JsonNode node) {
        if (!node.isArray()) throw new IllegalArgumentException("Expected array");
        List<String> values = new ArrayList<>();
        node.forEach(value -> values.add(value.asText()));
        return List.copyOf(values);
    }
    record Stage(String name, String script, List<String> arguments, List<String> outputs, List<String> depends) {}
}

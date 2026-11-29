package sweetgirl.dataops.refresh;

import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.JsonNode;

/** Batch가 완료 Step을 건너뛰어도 파일 근거가 유지됐는지 원장과 대사한다. */
final class CycleWorkRepository implements AutoCloseable {
    private final Connection connection;
    private final JdbcTemplate jdbc;
    private final UUID runId;
    private final CyclePlan plan;

    CycleWorkRepository(Connection connection, UUID runId, CyclePlan plan) throws Exception {
        this.connection = connection; this.runId = runId; this.plan = plan;
        jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        try {
            if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_lock(1072,1)", Boolean.class)))
                throw new IllegalStateException("Another freshness coordinator owns the database");
            String identity = CyclePlan.JSON.writeValueAsString(plan.identity());
            jdbc.update("INSERT INTO freshness_batch_run(run_id,identity) VALUES(?,CAST(? AS jsonb)) ON CONFLICT DO NOTHING", runId, identity);
            JsonNode stored = CyclePlan.JSON.readTree(jdbc.queryForObject("SELECT identity::text FROM freshness_batch_run WHERE run_id=?", String.class, runId));
            if (!stored.equals(plan.identity())) throw new IllegalArgumentException("Cycle input identity changed; use a new cycle");
            verifyCompleted();
        } catch (Exception error) { connection.close(); throw error; }
    }

    int code(String name) {
        List<Integer> values = jdbc.queryForList("SELECT exit_code FROM freshness_batch_stage WHERE run_id=? AND name=?", Integer.class, runId, name);
        return values.isEmpty() ? 4 : values.get(0);
    }

    void record(CyclePlan.Stage stage, int code) throws Exception {
        Map<String, String> outputs = new LinkedHashMap<>();
        if (code == 0) for (String filename : stage.outputs()) {
            Path path = plan.root().resolve(filename);
            if (!Files.isRegularFile(path)) throw new IllegalStateException("Missing stage output: " + filename);
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) { channel.force(true); }
            outputs.put(filename, hash(path));
        }
        jdbc.update("""
            INSERT INTO freshness_batch_stage(run_id,name,exit_code,outputs) VALUES(?,?,?,CAST(? AS jsonb))
            ON CONFLICT(run_id,name) DO UPDATE SET exit_code=excluded.exit_code,outputs=excluded.outputs,updated_at=now()
            WHERE freshness_batch_stage.exit_code <> 0
            """, runId, stage.name(), code, CyclePlan.JSON.writeValueAsString(outputs));
    }

    void verifyCompleted() throws Exception {
        for (CyclePlan.Stage stage : plan.stages()) {
            List<String> values = jdbc.queryForList("SELECT outputs::text FROM freshness_batch_stage WHERE run_id=? AND name=? AND exit_code=0", String.class, runId, stage.name());
            if (values.isEmpty()) continue;
            JsonNode outputs = CyclePlan.JSON.readTree(values.get(0));
            if (outputs.size() != stage.outputs().size()) throw new IllegalStateException("Incomplete output evidence");
            for (String filename : stage.outputs()) {
                Path path = plan.root().resolve(filename);
                if (!Files.isRegularFile(path) || !hash(path).equals(outputs.path(filename).asText()))
                    throw new IllegalStateException("Completed stage artifact changed: " + filename);
            }
        }
    }

    int aggregate() {
        List<Integer> codes = plan.stages().stream().map(stage -> code(stage.name())).toList();
        if (codes.stream().anyMatch(code -> code != 0 && code != 3 && code != 4)) return 1;
        return codes.contains(3) ? 3 : codes.contains(4) ? 4 : 0;
    }

    void checkpoint() throws Exception {
        Map<String, Object> stages = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT name,exit_code,outputs::text,updated_at FROM freshness_batch_stage WHERE run_id=? ORDER BY name", runId))
            stages.put((String)row.get("name"), Map.of("exit_code", row.get("exit_code"), "outputs", CyclePlan.JSON.readTree((String)row.get("outputs")), "at", row.get("updated_at").toString()));
        try { atomicJson(plan.root().resolve("checkpoint.json"), Map.of("schema_version",1,"stages",stages)); }
        catch (Exception failure) { throw new IllegalStateException("Could not publish cycle checkpoint; committed stage results retained",failure); }
    }

    static void atomicJson(Path path, Object value) throws Exception {
        Files.createDirectories(path.getParent());
        Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(temporary, CyclePlan.JSON.writeValueAsString(value));
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
        Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        try (FileChannel directory = FileChannel.open(path.getParent(), StandardOpenOption.READ)) { directory.force(true); }
    }

    private static String hash(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream stream = Files.newInputStream(path)) {
            byte[] buffer = new byte[65536]; int length;
            while ((length = stream.read(buffer)) != -1) digest.update(buffer, 0, length);
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }
    @Override public void close() throws SQLException { connection.close(); }
}

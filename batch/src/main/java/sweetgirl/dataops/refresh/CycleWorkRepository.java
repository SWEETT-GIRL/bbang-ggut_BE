package sweetgirl.dataops.refresh;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** One session owns the cycle ledger; completed files are checked even when Batch skips a Step. */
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
            var stored = CyclePlan.JSON.readTree(jdbc.queryForObject("SELECT identity::text FROM freshness_batch_run WHERE run_id=?", String.class, runId));
            if (!stored.equals(plan.identity())) throw new IllegalArgumentException("Cycle input identity changed; use a new cycle");
            verifyCompleted();
        } catch (Exception error) { connection.close(); throw error; }
    }

    int code(String name) {
        var values = jdbc.queryForList("SELECT exit_code FROM freshness_batch_stage WHERE run_id=? AND name=?", Integer.class, runId, name);
        return values.isEmpty() ? 4 : values.get(0);
    }

    void record(CyclePlan.Stage stage, int code) throws Exception {
        var outputs = new LinkedHashMap<String, String>();
        if (code == 0) for (String filename : stage.outputs()) {
            Path path = plan.root().resolve(filename);
            if (!Files.isRegularFile(path)) throw new IllegalStateException("Missing stage output: " + filename);
            try (var channel = java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.WRITE)) { channel.force(true); }
            outputs.put(filename, hash(path));
        }
        jdbc.update("""
            INSERT INTO freshness_batch_stage(run_id,name,exit_code,outputs) VALUES(?,?,?,CAST(? AS jsonb))
            ON CONFLICT(run_id,name) DO UPDATE SET exit_code=excluded.exit_code,outputs=excluded.outputs,updated_at=now()
            """, runId, stage.name(), code, CyclePlan.JSON.writeValueAsString(outputs));
        checkpoint();
    }

    void verifyCompleted() throws Exception {
        for (var stage : plan.stages()) {
            var values = jdbc.queryForList("SELECT outputs::text FROM freshness_batch_stage WHERE run_id=? AND name=? AND exit_code=0", String.class, runId, stage.name());
            if (values.isEmpty()) continue;
            var outputs = CyclePlan.JSON.readTree(values.get(0));
            if (outputs.size() != stage.outputs().size()) throw new IllegalStateException("Incomplete output evidence");
            for (String filename : stage.outputs()) {
                Path path = plan.root().resolve(filename);
                if (!Files.isRegularFile(path) || !hash(path).equals(outputs.path(filename).asText()))
                    throw new IllegalStateException("Completed stage artifact changed: " + filename);
            }
        }
    }

    int aggregate() {
        var codes = plan.stages().stream().map(stage -> code(stage.name())).toList();
        if (codes.stream().anyMatch(code -> code != 0 && code != 3 && code != 4)) return 1;
        return codes.contains(3) ? 3 : codes.contains(4) ? 4 : 0;
    }

    void checkpoint() throws Exception {
        var stages = new LinkedHashMap<String, Object>();
        for (var row : jdbc.queryForList("SELECT name,exit_code,outputs::text,updated_at FROM freshness_batch_stage WHERE run_id=? ORDER BY name", runId))
            stages.put((String)row.get("name"), Map.of("exit_code", row.get("exit_code"), "outputs", CyclePlan.JSON.readTree((String)row.get("outputs")), "at", row.get("updated_at").toString()));
        atomicJson(plan.root().resolve("checkpoint.json"), Map.of("schema_version",1,"stages",stages));
    }

    static void atomicJson(Path path, Object value) throws Exception {
        Files.createDirectories(path.getParent());
        Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(temporary, CyclePlan.JSON.writeValueAsString(value));
        try (var channel = java.nio.channels.FileChannel.open(temporary, java.nio.file.StandardOpenOption.WRITE)) { channel.force(true); }
        Files.move(temporary, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        try (var directory = java.nio.channels.FileChannel.open(path.getParent(), java.nio.file.StandardOpenOption.READ)) { directory.force(true); }
    }

    private static String hash(Path path) throws Exception {
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        try (var stream = Files.newInputStream(path)) {
            byte[] buffer = new byte[65536]; int length;
            while ((length = stream.read(buffer)) != -1) digest.update(buffer, 0, length);
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }
    @Override public void close() throws SQLException { connection.close(); }
}

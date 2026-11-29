package sweetgirl.dataops.refresh;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

public final class RefreshWorkRepository implements AutoCloseable {
    private final Connection connection;
    private final SingleConnectionDataSource dataSource;
    private final JdbcTransactionManager transactionManager;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public RefreshWorkRepository(Connection connection) throws SQLException {
        this.connection = connection;
        dataSource = new SingleConnectionDataSource(connection, true);
        jdbc = new JdbcTemplate(dataSource);
        transactionManager = new JdbcTransactionManager(dataSource);
        transaction = new TransactionTemplate(transactionManager);
        // 운영 반영 장벽의 bigint 잠금과 겹치지 않는 coordinator 전용 키다.
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_lock(1072, 1)", Boolean.class))) {
            connection.close();
            throw new IllegalStateException("Another refresh coordinator owns the database");
        }
    }

    DataSource dataSource() { return dataSource; }
    JdbcTransactionManager transactionManager() { return transactionManager; }

    public void prepareClaims(UUID runId) {
        // 외부 수집 서버가 읽을 attempt는 청크 트랜잭션 시작 전에 확정한다.
        transaction.executeWithoutResult(status -> {
            List<Map<String, Object>> pending = jdbc.queryForList("""
                SELECT ordinal,sync_state_id,external_id FROM refresh_run_item
                WHERE run_id=? AND outcome='PENDING' AND attempt_seq IS NULL ORDER BY ordinal
                """, runId);
            for (Map<String, Object> target : pending) {
                Long sequence = jdbc.queryForObject("""
                    UPDATE store_sync_state SET attempt_seq=attempt_seq+1,claim_token=?,
                        last_attempt_at=localtimestamp,claimed_at=localtimestamp
                    WHERE id=? AND external_id=? AND source='NAVER' AND state='ACTIVE' AND refresh_run_id=?
                    RETURNING attempt_seq
                    """, Long.class, runId,target.get("sync_state_id"),target.get("external_id"),runId);
                jdbc.update("UPDATE refresh_run_item SET attempt_seq=? WHERE run_id=? AND ordinal=?",
                    sequence,runId,target.get("ordinal"));
            }
        });
    }

    public Optional<Work> nextAfter(UUID runId, int ordinal) {
        List<Integer> positions = jdbc.queryForList("""
            SELECT ordinal FROM refresh_run_item WHERE run_id=? AND outcome='PENDING' AND ordinal>?
            ORDER BY ordinal LIMIT 1
            """, Integer.class,runId,ordinal);
        return positions.isEmpty() ? Optional.empty() : Optional.of(workAtOrdinal(runId,positions.get(0)));
    }

    public Work workAtOrdinal(UUID runId, int ordinal) {
        return jdbc.queryForObject("""
            SELECT i.* FROM refresh_run_item i JOIN store_sync_state s ON s.id=i.sync_state_id
            WHERE i.run_id=? AND i.ordinal=? AND i.outcome='PENDING'
              AND s.external_id=i.external_id AND s.state='ACTIVE' AND s.attempt_seq=i.attempt_seq
              AND s.claim_token=i.run_id AND s.refresh_run_id=i.run_id
            """, (row,index) -> new Work(row.getInt("ordinal"),row.getLong("store_id"),
                row.getString("external_id"),row.getObject("capture_id",UUID.class),row.getLong("attempt_seq")),runId,ordinal);
    }

    public void requireCheckpoint(UUID runId, int ordinal) {
        Integer planned = jdbc.queryForObject("SELECT planned_count FROM refresh_run WHERE run_id=?",Integer.class,runId);
        Long unfinished = jdbc.queryForObject("""
            SELECT count(*) FROM refresh_run_item WHERE run_id=? AND ordinal<=? AND outcome='PENDING'
            """,Long.class,runId,ordinal);
        if (ordinal<0 || planned==null || ordinal>planned || unfinished==null || unfinished!=0)
            throw new IllegalStateException("Reader checkpoint is ahead of committed work");
    }

    public void plan(UUID runId, int limit, String server, Path workDir) {
        plan(runId, limit, server, workDir, List.of(), workDir.resolve("spool"));
    }

    public void plan(UUID runId, int limit, String server, Path workDir, List<Long> selected, Path spool) {
        String selection = CyclePlan.JSON.writeValueAsString(selected.stream().distinct().sorted().toList());
        transaction.executeWithoutResult(status -> {
            List<Map<String, Object>> existing = jdbc.queryForList("SELECT * FROM refresh_run WHERE run_id=?", runId);
            if (!existing.isEmpty()) {
                Map<String, Object> run = existing.get(0);
                if (!Integer.valueOf(limit).equals(run.get("requested_limit"))
                        || !server.equals(run.get("server_url")) || !workDir.toString().equals(run.get("work_dir"))
                        || !selection.equals(run.get("selected_store_ids"))
                        || !spool.toString().equals(run.get("spool_dir").equals("") ? workDir.resolve("spool").toString() : run.get("spool_dir")))
                    throw new IllegalArgumentException("Existing run parameters are immutable");
                return;
            }
            jdbc.update("INSERT INTO refresh_run(run_id, requested_limit, server_url, work_dir,selected_store_ids,spool_dir) VALUES(?,?,?,?,?,?)",
                runId, limit, server, workDir.toString(),selection,spool.toString());
            List<Map<String, Object>> targets = jdbc.queryForList("""
                SELECT s.id, s.store_id, s.external_id FROM store_sync_state s
                WHERE s.state='ACTIVE' AND s.source='NAVER' AND s.external_id IS NOT NULL
                  AND s.refresh_run_id IS NULL
                  AND (CAST(? AS jsonb)='[]'::jsonb OR s.store_id IN (SELECT value::bigint FROM jsonb_array_elements_text(CAST(? AS jsonb))))
                  AND s.next_due_at <= localtimestamp
                  AND (s.last_attempt_at IS NULL OR s.last_attempt_at < localtimestamp-interval '2 hours')
                  AND NOT EXISTS (SELECT 1 FROM refresh_run_item i WHERE i.sync_state_id=s.id AND i.outcome='PENDING')
                ORDER BY s.next_due_at, s.id LIMIT ? FOR UPDATE OF s SKIP LOCKED
                """, selection, selection, limit);
            if (!selected.isEmpty() && targets.size() != selected.stream().distinct().count())
                throw new IllegalStateException("Selected stores are not all eligible; no partial plan accepted");
            int ordinal = 0;
            for (Map<String, Object> target : targets) {
                jdbc.update("UPDATE store_sync_state SET refresh_run_id=? WHERE id=?", runId, target.get("id"));
                jdbc.update("""
                    INSERT INTO refresh_run_item(run_id,ordinal,sync_state_id,store_id,external_id,capture_id)
                    VALUES(?,?,?,?,?,?)
                    """, runId, ++ordinal, target.get("id"), target.get("store_id"), target.get("external_id"), UUID.randomUUID());
            }
            jdbc.update("UPDATE refresh_run SET planned_count=? WHERE run_id=?", ordinal, runId);
        });
    }

    public Optional<Work> next(UUID runId) {
        return transaction.execute(status -> {
            List<Map<String, Object>> pending = jdbc.queryForList("""
                SELECT * FROM refresh_run_item WHERE run_id=? AND outcome='PENDING' ORDER BY ordinal LIMIT 5
                """, runId);
            if (pending.isEmpty()) return Optional.empty();
            for (Map<String, Object> item : pending) {
                if (pending.get(0).get("attempt_seq") != null) break;
                if (item.get("attempt_seq") != null) continue;
                Long sequence = jdbc.queryForObject("""
                    UPDATE store_sync_state SET attempt_seq=attempt_seq+1, claim_token=?,
                        last_attempt_at=localtimestamp, claimed_at=localtimestamp
                    WHERE id=? AND source='NAVER' AND external_id=? AND state='ACTIVE' AND refresh_run_id=? RETURNING attempt_seq
                    """, Long.class, runId, item.get("sync_state_id"), item.get("external_id"), runId);
                jdbc.update("UPDATE refresh_run_item SET attempt_seq=? WHERE run_id=? AND ordinal=?",
                    sequence, runId, item.get("ordinal"));
            }
            Map<String, Object> first = pending.get(0);
            return Optional.of(jdbc.queryForObject("""
                SELECT i.* FROM refresh_run_item i JOIN store_sync_state s ON s.id=i.sync_state_id
                WHERE i.run_id=? AND i.ordinal=? AND s.external_id=i.external_id AND s.state='ACTIVE'
                  AND s.attempt_seq=i.attempt_seq AND s.claim_token=i.run_id AND s.refresh_run_id=i.run_id
                """, (row, index) -> new Work(row.getInt("ordinal"), row.getLong("store_id"),
                    row.getString("external_id"), row.getObject("capture_id", UUID.class), row.getLong("attempt_seq")),
                runId, first.get("ordinal")));
        });
    }

    public void complete(UUID runId, Work work, String outcome, String receipt) {
        if (!List.of("READY", "PARTIAL", "HELD").contains(outcome)) throw new IllegalArgumentException("Invalid outcome");
        transaction.executeWithoutResult(status -> {
        int changed = jdbc.update("""
            UPDATE refresh_run_item i SET outcome=?, receipt=CAST(? AS jsonb), completed_at=now()
            FROM store_sync_state s WHERE i.run_id=? AND i.ordinal=? AND i.capture_id=? AND i.outcome='PENDING'
              AND s.id=i.sync_state_id AND s.attempt_seq=i.attempt_seq AND s.claim_token=i.run_id
              AND s.external_id=i.external_id AND s.state='ACTIVE'
              AND s.refresh_run_id=i.run_id
            """, outcome, receipt, runId, work.ordinal(), work.captureId());
        if (changed != 1) throw new IllegalStateException("Lost work ownership; refusing completion");
        jdbc.update("UPDATE store_sync_state SET refresh_run_id=NULL WHERE store_id=? AND source='NAVER' AND refresh_run_id=?",
            work.storeId(), runId);
        });
    }

    public void requireRetainedEvidence(Work work, Path spool) {
        if (!java.nio.file.Files.exists(spool.resolve(work.captureId() + ".json"))
                && jdbc.queryForObject("SELECT count(*) FROM response_capture WHERE capture_id=?", Long.class,
                    work.captureId().toString()) > 0)
            throw new IllegalStateException("Server capture exists but local evidence is missing; refusing refetch");
    }

    public Map<String, Object> counts(UUID runId) {
        return jdbc.queryForMap("""
            SELECT r.planned_count, count(i.ordinal) AS actual_count,
                count(*) FILTER (WHERE outcome='PENDING') AS pending,
                count(*) FILTER (WHERE outcome='READY') AS ready,
                count(*) FILTER (WHERE outcome='PARTIAL') AS partial,
                count(*) FILTER (WHERE outcome='HELD') AS held
            FROM refresh_run r LEFT JOIN refresh_run_item i ON i.run_id=r.run_id WHERE r.run_id=? GROUP BY r.planned_count
            """, runId);
    }

    public Map<String, Object> metrics(UUID runId) {
        Map<String, Object> metrics = new HashMap<>();
        for (String key : List.of("attempted","changed","unchanged","partial","held","failed",
                "auto_apply_applied","auto_apply_already_applied","auto_apply_held","auto_apply_failed","auto_apply_unknown","auto_apply_excluded",
                "image_sync_requested","image_sync_pending","image_sync_completed","image_sync_held","image_sync_not_provided",
                "store_image_sync_requested","store_image_sync_pending","store_image_sync_completed","store_image_sync_held","store_image_sync_not_provided")) metrics.put(key,0L);
        for (Map<String, Object> row : jdbc.queryForList("SELECT outcome,receipt::text FROM refresh_run_item WHERE run_id=? AND receipt IS NOT NULL",runId)) {
            JsonNode receipt = CyclePlan.JSON.readTree((String)row.get("receipt"));
            String outcome = (String)row.get("outcome");
            String key = outcome.equals("HELD") ? "held" : outcome.equals("PARTIAL") ? "partial"
                : outcome.equals("READY") && receipt.path("changed").asBoolean() ? "changed" : "unchanged";
            metrics.put("attempted",(Long)metrics.get("attempted")+1);
            metrics.put(key,(Long)metrics.get(key)+1);
            for (Map.Entry<String, String> entry : Map.of("applied","applied","already_applied","alreadyApplied","held","held","failed","failed","unknown","unknown","excluded","excluded").entrySet()) {
                String name="auto_apply_"+entry.getKey();
                metrics.put(name,(Long)metrics.get(name)+receipt.path("automaticApply").path(entry.getValue()).asLong());
            }
            for (Map.Entry<String, String> entry : Map.of("requested","requested","pending","pending",
                    "completed","completed","held","held","not_provided","notProvided").entrySet()) {
                String name = "image_sync_" + entry.getKey();
                metrics.put(name,(Long)metrics.get(name)+receipt.path("imageSync").path(entry.getValue()).asLong());
                String storeName = "store_" + name;
                metrics.put(storeName,(Long)metrics.get(storeName)+receipt.path("imageSync").path("byTarget").path("store").path(entry.getValue()).asLong());
            }
        }
        Map<String, Object> retired = jdbc.queryForMap("""
            SELECT count(*) AS renewals, COALESCE(sum(applied_count),0) AS applied,
                COALESCE(sum(already_applied_count),0) AS already_applied FROM refresh_run_attempt WHERE run_id=?
            """, runId);
        metrics.put("expired_observation_renewals", ((Number)retired.get("renewals")).longValue());
        metrics.put("auto_apply_applied", (Long)metrics.get("auto_apply_applied") + ((Number)retired.get("applied")).longValue());
        metrics.put("auto_apply_already_applied", (Long)metrics.get("auto_apply_already_applied") + ((Number)retired.get("already_applied")).longValue());
        return metrics;
    }

    public void requireRenewed(UUID runId, Work previous, JsonNode response) {
        Work renewed = workAtOrdinal(runId,previous.ordinal());
        if (renewed.ordinal()!=previous.ordinal() || renewed.attemptSeq()!=previous.attemptSeq()+1
                || renewed.captureId().equals(previous.captureId())
                || !renewed.captureId().toString().equals(response.path("captureId").asString())
                || !previous.captureId().toString().equals(response.path("previousCaptureId").asString())
                || renewed.attemptSeq()!=response.path("attemptSeq").asLong())
            throw new IllegalStateException("Renewal result does not match the committed work item");
    }

    public List<Map<String, Object>> pendingTargets(UUID runId) {
        return jdbc.query("SELECT store_id,external_id,capture_id FROM refresh_run_item WHERE run_id=? AND outcome='PENDING' ORDER BY ordinal",
            (row,index) -> Map.<String,Object>of("storeId",row.getLong("store_id"),"source","NAVER", "externalId",row.getString("external_id"),
                "observationId",row.getObject("capture_id",UUID.class).toString()),runId);
    }

    public Map<String, Object> finish(UUID runId) {
        return transaction.execute(status -> {
            Map<String, Object> counts = counts(runId);
            requireComplete(counts);
            jdbc.update("UPDATE refresh_run SET status=?, completed_at=now() WHERE run_id=?",
                ((Number)counts.get("held")).longValue() > 0 ? "COMPLETED_WITH_HOLDS" : "COMPLETED", runId);
            return counts;
        });
    }

    static void requireComplete(Map<String, Object> counts) {
        long planned = ((Number)counts.get("planned_count")).longValue();
        long terminal = ((Number)counts.get("ready")).longValue() + ((Number)counts.get("partial")).longValue()
            + ((Number)counts.get("held")).longValue();
        if (planned < 0 || planned != ((Number)counts.get("actual_count")).longValue()
                || planned != terminal || ((Number)counts.get("pending")).longValue() != 0)
            throw new IllegalStateException("Original worklist is incomplete: " + counts);
    }

    @Override public void close() throws SQLException { connection.close(); }

    public record Work(int ordinal, long storeId, String externalId, UUID captureId, long attemptSeq) {}
}

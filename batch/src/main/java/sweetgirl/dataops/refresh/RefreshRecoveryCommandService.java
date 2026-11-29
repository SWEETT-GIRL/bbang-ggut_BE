package sweetgirl.dataops.refresh;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import sweetgirl.dataops.autoapply.AutomaticApplyCommandService;
import sweetgirl.dataops.snapshot.concurrency.StoreObservationBarrier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Retire expired evidence without applying, deleting, or resetting any serving effect. */
@Service
@ConditionalOnProperty(name = "dataops.auto-apply.enabled", havingValue = "true")
public class RefreshRecoveryCommandService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ObjectMapper mapper;
    private final StoreObservationBarrier barrier;
    private final AutomaticApplyCommandService automaticApply;

    public RefreshRecoveryCommandService(DataSource source, PlatformTransactionManager manager, ObjectMapper mapper,
            StoreObservationBarrier barrier, AutomaticApplyCommandService automaticApply) {
        this.jdbc = new JdbcTemplate(source);
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.mapper = mapper;
        this.barrier = barrier;
        this.automaticApply = automaticApply;
    }

    public record Request(UUID captureId, long attemptSeq, JsonNode receipt) {}
    public record Result(UUID previousCaptureId, UUID captureId, long attemptSeq, boolean replayed) {}

    public Result renew(UUID runId, int ordinal, Request request) {
        require(runId != null && ordinal > 0 && request != null && request.captureId() != null
            && request.attemptSeq() > 0 && request.receipt() != null, "Invalid renewal identity");
        try {
            require(RefreshReceipt.requiresRenewal(request.captureId().toString(), request.receipt()), "Receipt is not expired");
        } catch (IllegalStateException invalid) {
            throw new RefreshRecoveryException(invalid.getMessage());
        }
        return transaction.execute(status -> renewLocked(runId, ordinal, request));
    }

    private Result renewLocked(UUID runId, int ordinal, Request request) {
        var before = single("SELECT store_id FROM refresh_run_item WHERE run_id=? AND ordinal=?", runId, ordinal);
        long storeId = number(before, "store_id");
        // Same transaction/connection as the updates. Never reacquire the caller's coordinator lock.
        barrier.lockObservation(storeId);
        var current = single("""
            SELECT i.*, s.state, s.source, s.external_id AS current_external_id,
                s.attempt_seq AS current_attempt_seq, s.claim_token, s.refresh_run_id
            FROM refresh_run_item i JOIN store_sync_state s ON s.id=i.sync_state_id
            WHERE i.run_id=? AND i.ordinal=? FOR UPDATE OF s,i
            """, runId, ordinal);
        require("PENDING".equals(current.get("outcome")) && "ACTIVE".equals(current.get("state"))
            && "NAVER".equals(current.get("source")) && runId.equals(current.get("claim_token"))
            && runId.equals(current.get("refresh_run_id"))
            && Objects.equals(current.get("external_id"), current.get("current_external_id"))
            && Objects.equals(current.get("attempt_seq"), current.get("current_attempt_seq")), "Work ownership changed");
        var previous = jdbc.queryForList("SELECT * FROM refresh_run_attempt WHERE run_id=? AND ordinal=? AND capture_id=?",
            runId, ordinal, request.captureId());
        if (!previous.isEmpty()) return replay(current, previous.get(0), request);
        require(request.captureId().equals(current.get("capture_id"))
            && request.attemptSeq() == number(current, "attempt_seq"), "Stale renewal request");
        validateCapture(current, request);
        require(jdbc.queryForList("""
            SELECT id FROM change_proposal WHERE store_id=? AND status IN ('APPLYING','UNKNOWN','FAILED') FOR UPDATE
            """, storeId).isEmpty(), "Store has unresolved serving effects");
        var effects = inspectPlan(current, request);
        return rotate(runId, ordinal, current, request, effects);
    }

    private Result replay(Map<String,Object> current, Map<String,Object> previous, Request request) {
        require(number(previous, "attempt_seq") == request.attemptSeq()
            && Objects.equals(previous.get("replacement_capture_id"), current.get("capture_id"))
            && number(previous, "replacement_attempt_seq") == number(current, "attempt_seq"), "Renewal was superseded");
        return new Result(request.captureId(), (UUID)previous.get("replacement_capture_id"),
            number(previous, "replacement_attempt_seq"), true);
    }

    private void validateCapture(Map<String,Object> current, Request request) {
        var capture = single("""
            SELECT *, observed_at < now()-interval '6 hours' AS expired
            FROM response_capture WHERE capture_id=? FOR UPDATE
            """, request.captureId().toString());
        require(number(capture, "store_id") == number(current, "store_id") && "NAVER".equals(capture.get("source"))
            && Objects.equals(capture.get("external_id"), current.get("external_id"))
            && Objects.equals(capture.get("attempt_seq"), current.get("attempt_seq"))
            && Boolean.TRUE.equals(capture.get("target_verified")) && Boolean.TRUE.equals(capture.get("expired"))
            && List.of("READY", "PARTIAL").contains(capture.get("status")), "Capture is not eligible expired evidence");
        JsonNode processed = json(capture.get("processed_response"));
        require(List.of("READY", "PARTIAL").contains(processed.path("assessment").asString(""))
            && processed.path("assessment").equals(request.receipt().path("assessment"))
            && request.captureId().toString().equals(processed.path("captureId").asString("")), "Capture assessment changed");
        for (var reason : processed.path("reasons"))
            require(!List.of("STALE_ATTEMPT", "STALE_EVIDENCE", "STALE_OBSERVATION", "POLICY_CHANGED").contains(reason.asString("")), "Stale assessment");
        require(Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT NOT EXISTS (SELECT 1 FROM response_capture newer JOIN response_capture current ON current.capture_id=?
            WHERE newer.store_id=current.store_id AND newer.source=current.source AND newer.capture_id<>current.capture_id
            AND (newer.received_at>=current.received_at OR newer.observed_at>current.observed_at))
            """, Boolean.class, request.captureId().toString())), "Newer observation exists");
    }

    private record Effects(List<Map<String,Object>> states, int applied, int alreadyApplied) {}

    private Effects inspectPlan(Map<String,Object> current, Request request) {
        var plans = jdbc.queryForList("SELECT * FROM response_auto_apply WHERE capture_id=? FOR UPDATE", request.captureId().toString());
        JsonNode response = request.receipt().path("automaticApply");
        if (plans.isEmpty()) {
            require(response.path("items").isEmpty() && "OBSERVATION_EXPIRED".equals(response.path("observationHold").asString("")),
                "Unexpected effects without an apply plan");
            return new Effects(List.of(), 0, 0);
        }
        var plan = plans.get(0);
        require(automaticApply.currentPolicyVersion().equals(plan.get("policy_version")), "Apply policy changed");
        JsonNode candidates = json(plan.get("candidates"));
        JsonNode results = json(plan.get("results"));
        require(candidates.isArray() && results.isObject() && candidates.size()==response.path("items").size(), "Plan/receipt size mismatch");
        var reported = new HashMap<Long, JsonNode>();
        for (JsonNode result : response.path("items"))
            require(result.path("proposalId").isIntegralNumber() && reported.put(result.path("proposalId").asLong(), result)==null,
                "Invalid or duplicate proposal receipt");
        var states = new ArrayList<Map<String,Object>>();
        var ids = new HashSet<Long>();
        int applied=0, already=0;
        for (JsonNode candidate : candidates) {
            long id = candidate.path("proposalId").asLong();
            require(id>0 && ids.add(id) && reported.containsKey(id), "Candidate identity mismatch");
            var proposal = single("SELECT * FROM change_proposal WHERE id=? FOR UPDATE", id);
            require(number(proposal,"store_id")==number(current,"store_id")
                && candidate.path("target").asString().equals(proposal.get("target"))
                && candidate.path("source").asString().equals(proposal.get("source"))
                && json(candidate.path("oldValue").asString(null)).equals(json(proposal.get("old_value")))
                && json(candidate.path("newValue").asString(null)).equals(json(proposal.get("new_value"))), "Candidate evidence changed");
            String state = Objects.toString(proposal.get("status"));
            JsonNode observed = reported.get(id);
            JsonNode saved = results.path(Long.toString(id));
            require(!saved.isMissingNode() && (saved.path("reason").equals(observed.path("reason"))
                    && saved.path("status").equals(observed.path("status"))
                || "APPLIED".equals(saved.path("status").asString()) && "ALREADY_APPLIED".equals(observed.path("status").asString())
                    && "REPLAY".equals(observed.path("reason").asString())),
                "Saved apply result disagrees with receipt");
            String reportedStatus = observed.path("status").asString();
            if ("EXCLUDED".equals(state) || "EXCLUDED".equals(reportedStatus)) {
                require("EXCLUDED".equals(state) && "EXCLUDED".equals(reportedStatus), "Excluded proposal/result mismatch");
            } else if ("APPROVED".equals(state)) {
                if ("APPLIED".equals(observed.path("status").asString())) applied++; else already++;
            } else {
                require("PENDING".equals(state) && "HELD".equals(observed.path("status").asString())
                    && "OBSERVATION_EXPIRED".equals(observed.path("reason").asString()), "Unresolved or changed proposal");
            }
            states.add(Map.of("proposalId",id,"status",state));
        }
        require(results.size()==ids.size(), "Unexpected saved apply result");
        return new Effects(states, applied, already);
    }

    private Result rotate(UUID runId, int ordinal, Map<String,Object> current, Request request, Effects effects) {
        UUID replacement = UUID.randomUUID();
        long generation = Math.addExact(request.attemptSeq(), 1);
        jdbc.update("""
            INSERT INTO refresh_run_attempt(run_id,ordinal,capture_id,attempt_seq,replacement_capture_id,
                replacement_attempt_seq,receipt,proposal_states,applied_count,already_applied_count,reason)
            VALUES(?,?,?,?,?,?,CAST(? AS jsonb),CAST(? AS jsonb),?,?,'OBSERVATION_EXPIRED')
            """, runId,ordinal,request.captureId(),request.attemptSeq(),replacement,generation,
            mapper.writeValueAsString(request.receipt()),mapper.writeValueAsString(effects.states()),effects.applied(),effects.alreadyApplied());
        require(jdbc.update("""
            UPDATE store_sync_state SET attempt_seq=?, claimed_at=localtimestamp,last_attempt_at=localtimestamp
            WHERE id=? AND attempt_seq=? AND claim_token=? AND refresh_run_id=? AND state='ACTIVE'
            """,generation,current.get("sync_state_id"),request.attemptSeq(),runId,runId)==1, "Lost reservation");
        require(jdbc.update("""
            UPDATE refresh_run_item SET capture_id=?,attempt_seq=? WHERE run_id=? AND ordinal=? AND capture_id=? AND outcome='PENDING'
            """,replacement,generation,runId,ordinal,request.captureId())==1, "Lost pending item");
        return new Result(request.captureId(), replacement, generation, false);
    }

    private Map<String,Object> single(String sql, Object... parameters) {
        var rows = jdbc.queryForList(sql, parameters);
        require(rows.size()==1, "Recovery evidence missing");
        return rows.get(0);
    }
    private JsonNode json(Object value) { return mapper.readTree(value==null ? "null" : value.toString()); }
    private static long number(Map<String,Object> row, String key) {
        require(row.get(key) instanceof Number, "Missing generation or identity");
        return ((Number)row.get(key)).longValue();
    }
    private static void require(boolean condition, String reason) {
        if (!condition) throw new RefreshRecoveryException(reason);
    }
}

package sweetgirl.dataops.refresh;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/** 정책 보류는 판정 완료지만, 실패·오래된 근거·미확정 반영을 완료로 처리하면 재시작 대상에서 빠진다. */
public final class RefreshReceipt {
    private static final Set<String> UNRESOLVED = Set.of("STALE_ATTEMPT", "STALE_EVIDENCE",
        "STALE_OBSERVATION", "OBSERVATION_EXPIRED", "POLICY_CHANGED", "CAPTURE_MISSING");

    private RefreshReceipt() {}

    public static String outcome(String captureId, JsonNode receipt) {
        validate(captureId, receipt, false);
        JsonNode apply = receipt.path("automaticApply");
        if (receipt.path("imageSync").path("held").asLong() > 0) return "HELD";
        if (apply.path("held").asLong() > 0 || !apply.path("observationHold").isNull()
                && !apply.path("observationHold").isMissingNode()) return "HELD";
        return receipt.path("assessment").asString();
    }

    public static boolean requiresRenewal(String captureId, JsonNode receipt) {
        validate(captureId, receipt, true);
        JsonNode apply = receipt.path("automaticApply");
        if ("OBSERVATION_EXPIRED".equals(apply.path("observationHold").asString(""))) return true;
        for (JsonNode candidate : apply.path("items")) {
            if ("OBSERVATION_EXPIRED".equals(candidate.path("reason").asString(""))) return true;
        }
        return false;
    }

    private static void validate(String captureId, JsonNode receipt, boolean allowExpiry) {
        if (receipt.has("imageSync")) {
            JsonNode images = receipt.path("imageSync");
            if (!captureId.equals(images.path("captureId").asString()) || !images.path("pending").isIntegralNumber()
                    || images.path("pending").asLong() != 0 || !images.path("items").isArray())
                throw new IllegalStateException("Unresolved image synchronization");
            for (JsonNode image : images.path("items")) {
                if (!Set.of("COMPLETED", "HELD", "SUPERSEDED").contains(image.path("status").asString())
                        || image.path("cleanupPending").asLong(-1) != 0)
                    throw new IllegalStateException("Unresolved image operation");
            }
        }
        JsonNode apply = receipt.path("automaticApply");
        if (!captureId.equals(receipt.path("captureId").asString())
                || !captureId.equals(apply.path("captureId").asString()))
            throw new IllegalStateException("Receipt identity mismatch");
        for (String counter : Set.of("applied", "alreadyApplied", "held", "failed", "unknown")) {
            if (!apply.path(counter).isIntegralNumber() || apply.path(counter).asLong() < 0)
                throw new IllegalStateException("Incomplete apply receipt");
        }
        if (apply.has("excluded") && (!apply.path("excluded").isIntegralNumber() || apply.path("excluded").asLong() < 0))
            throw new IllegalStateException("Invalid excluded count");
        if (apply.path("failed").asLong() != 0 || apply.path("unknown").asLong() != 0)
            throw new IllegalStateException("Unresolved serving writes");
        if (!apply.path("items").isArray()) throw new IllegalStateException("Missing item outcomes");
        Map<String, Long> statuses = new HashMap<>();
        for (JsonNode item : apply.path("items")) {
            String status = item.path("status").asString("");
            if (!Set.of("APPLIED", "ALREADY_APPLIED", "HELD", "EXCLUDED").contains(status))
                throw new IllegalStateException("Unresolved item outcome");
            statuses.merge(status, 1L, Long::sum);
        }
        for (Map.Entry<String, String> entry : Map.of("applied", "APPLIED", "alreadyApplied", "ALREADY_APPLIED", "held", "HELD", "excluded", "EXCLUDED").entrySet()) {
            if (apply.path(entry.getKey()).asLong() != statuses.getOrDefault(entry.getValue(), 0L))
                throw new IllegalStateException("Apply totals disagree with item outcomes");
        }
        for (JsonNode reason : receipt.path("reasons")) requireResolved(reason.asString(), allowExpiry);
        requireResolved(apply.path("observationHold").asString(""), allowExpiry);
        for (JsonNode item : apply.path("items")) requireResolved(item.path("reason").asString(""), allowExpiry);
        String assessment = receipt.path("assessment").asString("");
        if (!Set.of("READY", "PARTIAL", "HELD").contains(assessment))
            throw new IllegalStateException("Unrecognised assessment");
    }

    private static void requireResolved(String reason, boolean allowExpiry) {
        if (UNRESOLVED.contains(reason) && !(allowExpiry && reason.equals("OBSERVATION_EXPIRED")))
            throw new IllegalStateException("Unresolved observation: " + reason);
    }
}

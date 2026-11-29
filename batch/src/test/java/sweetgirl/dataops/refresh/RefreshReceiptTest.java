package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class RefreshReceiptTest {
    @Test void images_must_finish_before_the_item_checkpoint() {
        tools.jackson.databind.node.ObjectNode receipt = receipt();
        tools.jackson.databind.node.ObjectNode images = receipt.putObject("imageSync");
        images.put("captureId", "one").put("pending", 1).put("held", 0);
        images.putArray("items");
        assertThatThrownBy(() -> RefreshReceipt.outcome("one", receipt)).isInstanceOf(IllegalStateException.class);
        images.put("pending", 0);
        images.withArray("items").addObject().put("status", "CLEANUP").put("cleanupPending", 1);
        assertThatThrownBy(() -> RefreshReceipt.outcome("one", receipt)).isInstanceOf(IllegalStateException.class);
        images.putArray("items").addObject().put("status", "COMPLETED").put("cleanupPending", 0);
        assertThat(RefreshReceipt.outcome("one", receipt)).isEqualTo("READY");
        images.put("held", 1);
        assertThat(RefreshReceipt.outcome("one", receipt)).isEqualTo("HELD");
    }
    private final ObjectMapper mapper = new ObjectMapper();
    private tools.jackson.databind.node.ObjectNode receipt() {
        return (tools.jackson.databind.node.ObjectNode)mapper.readTree("""
            {"captureId":"one","assessment":"READY","reasons":[],"automaticApply":
            {"captureId":"one","applied":2,"alreadyApplied":0,"held":0,"failed":0,"unknown":0,
            "items":[{"status":"APPLIED"},{"status":"APPLIED"}]}}
            """);
    }
    @Test void exclusions_are_completed_decisions_not_holds_and_totals_must_match() {
        tools.jackson.databind.node.ObjectNode receipt = receipt();
        tools.jackson.databind.node.ObjectNode apply = (tools.jackson.databind.node.ObjectNode)receipt.path("automaticApply");
        apply.put("excluded", 1);
        apply.withArray("items").addObject().put("status", "EXCLUDED").put("reason", "BEVERAGE_MENU_EXCLUDED");
        assertThat(RefreshReceipt.outcome("one", receipt)).isEqualTo("READY");
        apply.remove("excluded");
        assertThatThrownBy(() -> RefreshReceipt.outcome("one", receipt)).hasMessage("Apply totals disagree with item outcomes");
        apply.put("excluded", -1);
        assertThatThrownBy(() -> RefreshReceipt.outcome("one", receipt)).hasMessage("Invalid excluded count");
    }

    @Test void ready_and_structural_holds_are_distinct_terminal_results() {
        var receipt = receipt();
        assertThat(RefreshReceipt.outcome("one", receipt)).isEqualTo("READY");
        receipt.put("assessment", "HELD"); receipt.putArray("reasons").add("PRICE_SHAPE_UNSUPPORTED");
        assertThat(RefreshReceipt.outcome("one", receipt)).isEqualTo("HELD");
    }
    @Test void unknown_stale_and_incomplete_receipts_never_finish_work() {
        var receipt = receipt();
        ((tools.jackson.databind.node.ObjectNode)receipt.path("automaticApply")).put("unknown", 1);
        assertThatThrownBy(() -> RefreshReceipt.outcome("one", receipt)).isInstanceOf(IllegalStateException.class);
        var stale = receipt(); stale.putArray("reasons").add("STALE_ATTEMPT");
        assertThatThrownBy(() -> RefreshReceipt.outcome("one", stale)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> RefreshReceipt.outcome("other", receipt())).isInstanceOf(IllegalStateException.class);
        var missing = receipt(); ((tools.jackson.databind.node.ObjectNode)missing.path("automaticApply")).remove("failed");
        assertThatThrownBy(() -> RefreshReceipt.outcome("one", missing)).isInstanceOf(IllegalStateException.class);
    }
    @Test void no_pending_or_deleted_item_can_be_hidden_as_completion() {
        assertThatCode(() -> RefreshWorkRepository.requireComplete(Map.of("planned_count",20,"actual_count",20,
            "ready",16,"partial",2,"held",2,"pending",0))).doesNotThrowAnyException();
        assertThatThrownBy(() -> RefreshWorkRepository.requireComplete(Map.of("planned_count",20,"actual_count",20,
            "ready",14,"partial",2,"held",2,"pending",2))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> RefreshWorkRepository.requireComplete(Map.of("planned_count",20,"actual_count",18,
            "ready",14,"partial",2,"held",2,"pending",0))).isInstanceOf(IllegalStateException.class);
    }

    @Test void expired_observation_requires_recovery_but_is_never_a_completed_receipt() {
        var expired=receipt();
        var apply=(tools.jackson.databind.node.ObjectNode)expired.path("automaticApply");
        apply.put("applied",0);apply.putArray("items");apply.put("observationHold","OBSERVATION_EXPIRED");
        assertThat(RefreshReceipt.requiresRenewal("one",expired)).isTrue();
        assertThatThrownBy(() -> RefreshReceipt.outcome("one",expired)).isInstanceOf(IllegalStateException.class);
        expired.putArray("reasons").add("STALE_ATTEMPT");
        assertThatThrownBy(() -> RefreshReceipt.requiresRenewal("one",expired)).isInstanceOf(IllegalStateException.class);
        assertThat(RefreshReceipt.requiresRenewal("one",receipt())).isFalse();
    }
}

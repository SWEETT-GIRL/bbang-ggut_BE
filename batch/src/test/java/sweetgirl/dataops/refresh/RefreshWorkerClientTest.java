package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class RefreshWorkerClientTest {
    @TempDir Path root;
    private final RefreshWorkRepository repository = mock(RefreshWorkRepository.class);
    private final PythonRefreshWorker worker = mock(PythonRefreshWorker.class);
    private final UUID runId = UUID.randomUUID();
    private final RefreshWorkRepository.Work target = new RefreshWorkRepository.Work(1, 101, "place-101", UUID.randomUUID(), 1);

    @Test
    void checks_retained_evidence_before_external_collection() throws Exception {
        when(worker.collect(target)).thenReturn(collected(target));
        RefreshWorkerClient.Prepared prepared = client().collect(target);

        InOrder order = inOrder(repository, worker);
        order.verify(repository).requireRetainedEvidence(target, root.resolve("spool"));
        order.verify(worker).collect(target);
        assertThat(prepared).isEqualTo(new RefreshWorkerClient.Prepared(target, "a".repeat(64)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"captureId", "storeId", "attemptSeq", "requestDigest", "collected"})
    void mismatched_collection_cannot_produce_work_for_writer(String field) throws Exception {
        ObjectNode response = collected(target);
        response.remove(field);
        when(worker.collect(target)).thenReturn(response);

        assertThatThrownBy(() -> client().collectValidated(target))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("does not match");
        verifyNoInteractions(repository);
    }

    @Test
    void renewal_verifies_database_identity_and_prepares_context_before_recollection() throws Exception {
        RefreshWorkRepository.Work renewed = new RefreshWorkRepository.Work(1, 101, "place-101", UUID.randomUUID(), 2);
        RefreshWorkerClient.Prepared original = new RefreshWorkerClient.Prepared(target, "a".repeat(64));
        JsonNode expired = receipt(target, "OBSERVATION_EXPIRED");
        JsonNode renewal = CyclePlan.JSON.readTree("{}");
        when(worker.submit(original)).thenReturn(expired);
        when(worker.renew(target, expired)).thenReturn(renewal);
        when(repository.workAtOrdinal(runId, 1)).thenReturn(renewed);
        when(worker.collect(renewed)).thenReturn(collected(renewed));
        when(worker.submit(new RefreshWorkerClient.Prepared(renewed, "a".repeat(64))))
            .thenReturn(receipt(renewed, null));

        RefreshWorkerClient.Completed completed = client().submit(original);

        assertThat(completed.target()).isEqualTo(renewed);
        assertThat(completed.outcome()).isEqualTo("READY");
        InOrder order = inOrder(repository, worker);
        order.verify(worker).renew(target, expired);
        order.verify(repository).requireRenewed(runId, target, renewal);
        order.verify(repository).workAtOrdinal(runId, 1);
        order.verify(worker).prepareContexts(List.of(Map.of("storeId", 101L, "source", "NAVER",
            "externalId", "place-101", "observationId", renewed.captureId().toString())));
        order.verify(repository).requireRetainedEvidence(renewed, root.resolve("spool"));
        order.verify(worker).collect(renewed);
        order.verify(worker).submit(new RefreshWorkerClient.Prepared(renewed, "a".repeat(64)));
    }

    @Test
    void unresolved_remote_apply_cannot_be_marked_complete() throws Exception {
        ObjectNode response = (ObjectNode)receipt(target, null);
        ((ObjectNode)response.path("automaticApply")).put("unknown", 1);
        when(worker.submit(any())).thenReturn(response);

        assertThatThrownBy(() -> client().submit(new RefreshWorkerClient.Prepared(target, "a".repeat(64))))
            .isInstanceOf(IllegalStateException.class).hasMessage("Unresolved serving writes");
        verifyNoInteractions(repository);
    }

    private RefreshWorkerClient client() {
        RefreshOptions options = new RefreshOptions(runId, 20, "http://localhost:1", root, "python3",
            root.resolve("worker.py"), List.of(), root.resolve("spool"), 60, null);
        return new RefreshWorkerClient(options, repository, worker);
    }

    private ObjectNode collected(RefreshWorkRepository.Work work) {
        return CyclePlan.JSON.createObjectNode().put("collected", true)
            .put("captureId", work.captureId().toString()).put("storeId", work.storeId())
            .put("attemptSeq", work.attemptSeq()).put("requestDigest", "a".repeat(64));
    }

    private JsonNode receipt(RefreshWorkRepository.Work work, String hold) {
        ObjectNode receipt = CyclePlan.JSON.createObjectNode();
        receipt.put("captureId", work.captureId().toString()).put("assessment", "READY");
        ObjectNode apply = receipt.putObject("automaticApply");
        apply.put("captureId", work.captureId().toString()).put("applied", 0).put("alreadyApplied", 0)
            .put("held", 0).put("failed", 0).put("unknown", 0).put("observationHold", hold);
        apply.putArray("items");
        return receipt;
    }
}

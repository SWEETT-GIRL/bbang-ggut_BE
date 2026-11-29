package sweetgirl.dataops.autoapply;

import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
@ConditionalOnProperty(name = {"dataops.auto-apply.enabled", "dataops.kafka.enabled"}, havingValue = "true")
class AutomaticApplyResultQueryService {
    private final AutomaticApplyOutbox outbox;

    AutomaticApplyResultQueryService(AutomaticApplyOutbox outbox) {
        this.outbox = outbox;
    }

    record ApplyResult(Optional<AutomaticApplyResponseDto> completed) {}

    Optional<ApplyResult> find(String captureId) {
        return outbox.find(captureId)
            .map(entry -> new ApplyResult(Optional.ofNullable(entry.result())));
    }
}

package sweetgirl.dataops.autoapply;

import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import sweetgirl.dataops.global.response.ApiResponse;

@RestController
@Tag(name = "[Admin] 수집 변경 자동 반영")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "dataops.auto-apply.enabled", havingValue = "true")
public class AutomaticApplyController {
	private final AutomaticApplyCommandService service;
	private final ObjectProvider<AutomaticApplyOutbox> kafka;
	@Operation(summary = "수집 변경 자동 반영", description = "수집 식별자에 연결된 변경 후보를 검증하고 운영 반영 결과를 반환합니다.")
	@PostMapping("/api/snapshots/{captureId}/auto-apply")
	public ResponseEntity<?> apply(@PathVariable String captureId) {
		AutomaticApplyOutbox outbox = kafka.getIfAvailable();
		if (outbox == null) return completed(service.apply(captureId));
		return response(captureId, service.enqueue(captureId, outbox));
	}

	@GetMapping("/api/snapshots/{captureId}/auto-apply")
	public ResponseEntity<?> result(@PathVariable String captureId) {
		AutomaticApplyOutbox outbox = kafka.getIfAvailable();
		if (outbox == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
		return outbox.find(captureId).map(entry -> response(captureId, Optional.ofNullable(entry.result())))
			.orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).build());
	}

	private ResponseEntity<?> response(String captureId, Optional<AutomaticApplyResponseDto> result) {
		return result.map(this::completed).orElseGet(() -> ResponseEntity.accepted()
			.body(ApiResponse.ok(new Admission(captureId, "QUEUED"))));
	}

	private ResponseEntity<?> completed(AutomaticApplyResponseDto result) {
		return ResponseEntity.ok(ApiResponse.ok(AutomaticApplyResponse.from(result)));
	}

	public record Admission(String captureId, String status) {}
}

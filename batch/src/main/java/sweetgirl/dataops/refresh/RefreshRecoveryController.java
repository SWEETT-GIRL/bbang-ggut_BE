package sweetgirl.dataops.refresh;

import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import sweetgirl.dataops.global.response.ApiResponse;
import tools.jackson.databind.JsonNode;

@RestController
@RequiredArgsConstructor
@Tag(name="[Admin] 최신화 만료 원본 복구")
@ConditionalOnProperty(name="dataops.auto-apply.enabled", havingValue="true")
public class RefreshRecoveryController {
    private final RefreshRecoveryCommandService service;

    public record RenewalRequest(@NotNull UUID captureId, @Positive long attemptSeq, @NotNull JsonNode receipt) {
        RefreshRecoveryCommandService.Request toDto() { return new RefreshRecoveryCommandService.Request(captureId,attemptSeq,receipt); }
    }
    public record RenewalResponse(UUID previousCaptureId, UUID captureId, long attemptSeq, boolean replayed) {
        static RenewalResponse from(RefreshRecoveryCommandService.Result result) {
            return new RenewalResponse(result.previousCaptureId(),result.captureId(),result.attemptSeq(),result.replayed());
        }
    }
    @PostMapping("/api/refresh-runs/{runId}/items/{ordinal}/renew-expired")
    @Operation(summary="만료 원본의 재수집 전환", description="이전 반영 결과와 소유권을 확인한 뒤 같은 작업의 다음 수집 시도를 기록합니다.")
    public ApiResponse<RenewalResponse> renew(@PathVariable UUID runId, @PathVariable int ordinal,
            @Valid @RequestBody RenewalRequest request) {
        return ApiResponse.ok(RenewalResponse.from(service.renew(runId,ordinal,request.toDto())));
    }
}

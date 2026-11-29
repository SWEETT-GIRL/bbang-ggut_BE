package sweetgirl.dataops.imagesync;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import lombok.RequiredArgsConstructor;
import sweetgirl.dataops.global.response.ApiResponse;

@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name="DATAOPS_IMAGE_SYNC_ENABLED", havingValue="true")
public class MenuImagePlanController {
    private final ImagePlanCommandService service;

    @PostMapping("/api/snapshots/{captureId}/image-plan")
    public ApiResponse<ImagePlanResponse> plan(@PathVariable String captureId) {
        return ApiResponse.ok(ImagePlanResponse.from(service.plan(captureId)));
    }
}

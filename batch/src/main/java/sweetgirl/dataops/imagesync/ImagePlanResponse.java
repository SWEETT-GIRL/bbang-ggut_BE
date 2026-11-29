package sweetgirl.dataops.imagesync;

import java.util.List;

import sweetgirl.croissant.imagesync.dto.MenuImageSyncRequest;
import sweetgirl.croissant.imagesync.dto.StoreImageSyncRequest;

public record ImagePlanResponse(String captureId, List<MenuImageSyncRequest> requests, List<MenuHold> holds, String reason,
        List<StoreImageSyncRequest> storeRequests, List<StoreHold> storeHolds) {
    public record MenuHold(Long menuId, String name, String reason) {}
    public record StoreHold(long storeId, String reason) {}
    public static ImagePlanResponse from(ImagePlanCommandService.PlanResponseDto plan) {
        return new ImagePlanResponse(plan.captureId(), plan.requests(),
            plan.holds().stream().map(hold -> new MenuHold(hold.menuId(), hold.name(), hold.reason())).toList(), plan.reason(),
            plan.storeRequests(), plan.storeHolds().stream().map(hold -> new StoreHold(hold.storeId(), hold.reason())).toList());
    }
}

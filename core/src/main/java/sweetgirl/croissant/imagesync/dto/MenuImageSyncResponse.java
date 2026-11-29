package sweetgirl.croissant.imagesync.dto;

import java.util.UUID;

public record MenuImageSyncResponse(UUID requestId, long menuId, String status, String reason,
		int prepared, int ready, int cleanupPending) {
	public static MenuImageSyncResponse from(ImageSyncResponseDto result) {
		return new MenuImageSyncResponse(result.requestId(), result.menuId(), result.status(), result.reason(),
			result.prepared(), result.ready(), result.cleanupPending());
	}
}

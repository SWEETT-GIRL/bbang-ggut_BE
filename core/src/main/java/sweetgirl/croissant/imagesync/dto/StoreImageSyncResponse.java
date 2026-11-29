package sweetgirl.croissant.imagesync.dto;

import java.util.UUID;

public record StoreImageSyncResponse(UUID requestId, long storeId, String status, String reason,
		int prepared, int ready, int cleanupPending) {
	public static StoreImageSyncResponse from(ImageSyncResponseDto result) {
		return new StoreImageSyncResponse(result.requestId(), result.storeId(), result.status(), result.reason(),
			result.prepared(), result.ready(), result.cleanupPending());
	}
}

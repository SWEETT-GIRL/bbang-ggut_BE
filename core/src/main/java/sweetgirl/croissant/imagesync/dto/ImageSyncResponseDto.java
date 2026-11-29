package sweetgirl.croissant.imagesync.dto;

import java.util.UUID;

public record ImageSyncResponseDto(UUID requestId, Long menuId, String status, String reason,
		int prepared, int ready, int cleanupPending, long storeId, ImageSyncTarget targetType) {
	public ImageSyncResponseDto(UUID requestId, long menuId, String status, String reason,
			int prepared, int ready, int cleanupPending) {
		this(requestId, menuId, status, reason, prepared, ready, cleanupPending, 0, ImageSyncTarget.MENU);
	}
}

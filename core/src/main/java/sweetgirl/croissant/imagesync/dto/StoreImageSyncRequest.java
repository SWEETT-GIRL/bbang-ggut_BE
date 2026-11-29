package sweetgirl.croissant.imagesync.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record StoreImageSyncRequest(@NotNull UUID requestId, @Positive long storeId,
		@NotBlank @Size(max = 100) String externalId, @NotNull OffsetDateTime observedAt,
		@NotNull @Size(max = 5) List<String> sourceUrls, boolean replaceMissing) {
	public StoreImageSyncRequest {
		if (observedAt != null) {
			observedAt = observedAt.withOffsetSameInstant(java.time.ZoneOffset.UTC);
		}
		if (sourceUrls != null) {
			sourceUrls = List.copyOf(sourceUrls);
		}
	}

	public ImageSyncRequestDto toDto() {
		return new ImageSyncRequestDto(requestId, storeId, null, externalId, null, observedAt,
			false, sourceUrls, ImageSyncTarget.STORE, replaceMissing);
	}
}

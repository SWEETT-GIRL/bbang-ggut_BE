package sweetgirl.croissant.imagesync.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record MenuImageSyncRequest(
		@NotNull UUID requestId,
		@Positive long storeId,
		@Positive long menuId,
		@NotBlank @Size(max = 100) String externalId,
		@NotBlank @Size(max = 300) String menuName,
		@NotNull OffsetDateTime observedAt,
		boolean deleted,
		@NotNull @Size(max = 2) List<String> sourceUrls) {

	public MenuImageSyncRequest {
		if (observedAt != null) {
			observedAt = observedAt.withOffsetSameInstant(java.time.ZoneOffset.UTC);
		}
		if (sourceUrls != null) {
			sourceUrls = List.copyOf(sourceUrls);
		}
	}

	public ImageSyncRequestDto toDto() {
		return new ImageSyncRequestDto(requestId, storeId, menuId, externalId, menuName, observedAt, deleted,
			sourceUrls);
	}

}

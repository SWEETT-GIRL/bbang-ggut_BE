package sweetgirl.croissant.imagesync.dto;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import sweetgirl.croissant.imagesync.ImageSourcePolicy;
import sweetgirl.croissant.imagesync.exception.ImageSyncException;

public record ImageSyncRequestDto(UUID requestId, long storeId, Long menuId, String externalId,
		String menuName, OffsetDateTime observedAt, boolean deleted, List<String> sourceUrls,
		ImageSyncTarget targetType, boolean replaceMissing) {
	public ImageSyncRequestDto {
		if (observedAt != null) {
			observedAt = observedAt.withOffsetSameInstant(ZoneOffset.UTC);
		}
		if (sourceUrls != null) {
			sourceUrls = List.copyOf(sourceUrls);
		}
	}

	public ImageSyncRequestDto(UUID requestId, long storeId, long menuId, String externalId,
			String menuName, OffsetDateTime observedAt, boolean deleted, List<String> sourceUrls) {
		this(requestId, storeId, menuId, externalId, menuName, observedAt, deleted, sourceUrls, ImageSyncTarget.MENU,
			true);
	}

	public long targetId() {
		return targetType == ImageSyncTarget.STORE ? storeId : menuId;
	}

	public void verify() {
		if (requestId == null || storeId <= 0 || targetType == null || externalId == null || externalId.isBlank()
			|| externalId.length() > 100 || observedAt == null
			|| observedAt.isAfter(OffsetDateTime.now().plusMinutes(5))
			|| sourceUrls == null || sourceUrls.size() > targetType.limit()
			|| new HashSet<>(sourceUrls).size() != sourceUrls.size() || (deleted && !sourceUrls.isEmpty())) {
			throw new ImageSyncException.InvalidRequest("이미지 동기화 요청이 올바르지 않습니다");
		}
		if (targetType == ImageSyncTarget.MENU && (menuId == null || menuId <= 0 || menuName == null
			|| menuName.isBlank() || menuName.length() > 300 || !replaceMissing)
			|| targetType == ImageSyncTarget.STORE && (menuId != null || deleted)) {
			throw new ImageSyncException.InvalidRequest("이미지 대상이 올바르지 않습니다");
		}
		sourceUrls.forEach(ImageSourcePolicy::verify);
	}
}

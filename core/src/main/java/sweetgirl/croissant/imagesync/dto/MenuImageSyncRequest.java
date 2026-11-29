package sweetgirl.croissant.imagesync.dto;

import java.net.URI;
import java.time.OffsetDateTime;
import java.util.HashSet;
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

	public void verify() {
		if (requestId == null || storeId <= 0 || menuId <= 0 || externalId == null || externalId.isBlank()
			|| externalId.length() > 100 || menuName == null || menuName.isBlank() || menuName.length() > 300
			|| observedAt == null || observedAt.isAfter(OffsetDateTime.now().plusMinutes(5))
			|| sourceUrls == null || sourceUrls.size() > 2
			|| new HashSet<>(sourceUrls).size() != sourceUrls.size() || (deleted && !sourceUrls.isEmpty())) {
			throw new IllegalArgumentException("이미지 동기화 요청이 올바르지 않습니다");
		}
		sourceUrls.forEach(MenuImageSyncRequest::verifySource);
	}

	public static void verifySource(String sourceUrl) {
		URI source = URI.create(sourceUrl == null ? "" : sourceUrl);
		if (!"https".equals(source.getScheme()) || !"ldb-phinf.pstatic.net".equals(source.getHost())
			|| source.getUserInfo() != null || source.getFragment() != null
			|| (source.getPort() != -1 && source.getPort() != 443) || sourceUrl.length() > 500) {
			throw new IllegalArgumentException("허용된 메뉴 원본 이미지 주소가 아닙니다");
		}
	}
}

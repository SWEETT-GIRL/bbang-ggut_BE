package sweetgirl.croissant.imagesync;

import java.net.URI;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import sweetgirl.croissant.imagesync.exception.ImageSyncException;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class ImageSourcePolicy {

	public static void verify(String sourceUrl) {
		URI source;
		try {
			source = URI.create(sourceUrl == null ? "" : sourceUrl);
		} catch (IllegalArgumentException invalid) {
			throw new ImageSyncException.InvalidRequest("원본 이미지 주소 형식이 올바르지 않습니다");
		}
		if (!"https".equals(source.getScheme()) || !"ldb-phinf.pstatic.net".equals(source.getHost())
			|| source.getUserInfo() != null || source.getFragment() != null || source.getPath() == null
			|| !source.getPath().startsWith("/")
			|| (source.getPort() != -1 && source.getPort() != 443) || sourceUrl.length() > 500) {
			throw new ImageSyncException.InvalidRequest("허용된 원본 이미지 주소가 아닙니다");
		}
	}
}

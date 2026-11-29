package sweetgirl.croissant.imagesync;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

@Configuration
public class MenuImageSyncConfig {
	@Bean
	public FilterRegistrationBean<MenuImageSyncFilter> menuImageSyncFilter(
			@Value("${DATAOPS_IMAGE_SYNC_API_KEY:}") String key,
			@Value("${DATAOPS_IMAGE_SYNC_ENABLED:false}") boolean enabled,
			@Value("${admin.api-key:}") String adminKey) {
		if (enabled && (key.trim().length() < 32 || key.trim().equals(adminKey.trim()))) {
			throw new IllegalStateException("이미지 동기화는 별도의 32자 이상 배치 전용 키가 필요합니다");
		}
		FilterRegistrationBean<MenuImageSyncFilter> registration = new FilterRegistrationBean<>();
		registration.setFilter(new MenuImageSyncFilter(key, enabled));
		registration.addUrlPatterns("/*");
		registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 9);
		return registration;
	}
}

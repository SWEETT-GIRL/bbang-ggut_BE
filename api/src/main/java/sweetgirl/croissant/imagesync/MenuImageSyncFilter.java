package sweetgirl.croissant.imagesync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.springframework.http.server.RequestPath;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

public class MenuImageSyncFilter extends OncePerRequestFilter {
	public static final String HEADER = "X-DataOps-Image-Key";
	public static final String PATH = "/internal/dataops/menu-images";
	public static final String STORE_PATH = "/internal/dataops/store-images";
	private static final PathPattern MENU_PATTERN = PathPatternParser.defaultInstance.parse(PATH + "/**");
	private static final PathPattern STORE_PATTERN = PathPatternParser.defaultInstance.parse(STORE_PATH + "/**");
	private final String key;
	private final boolean enabled;

	public MenuImageSyncFilter(String key, boolean enabled) {
		this.key = key == null ? "" : key.trim();
		this.enabled = enabled;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return !imagePath(request) && request.getHeader(HEADER) == null;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (!imagePath(request)) {
			response.sendError(403);
			return;
		}
		if (!enabled || key.length() < 32) {
			response.sendError(503);
			return;
		}
		String supplied = request.getHeader(HEADER);
		if (supplied == null || !MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8),
			supplied.getBytes(StandardCharsets.UTF_8))) {
			response.sendError(401);
			return;
		}
		chain.doFilter(request, response);
	}

	private boolean imagePath(HttpServletRequest request) {
		RequestPath path = RequestPath.parse(request.getRequestURI(), request.getContextPath());
		return MENU_PATTERN.matches(path.pathWithinApplication())
			|| STORE_PATTERN.matches(path.pathWithinApplication());
	}
}

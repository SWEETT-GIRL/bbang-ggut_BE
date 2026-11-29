package sweetgirl.croissant.imagesync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

public class MenuImageSyncFilter extends OncePerRequestFilter {
	public static final String HEADER = "X-DataOps-Image-Key";
	public static final String PATH = "/internal/dataops/menu-images";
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
		return PATH.equals(request.getRequestURI()) || request.getRequestURI().startsWith(PATH + "/");
	}
}

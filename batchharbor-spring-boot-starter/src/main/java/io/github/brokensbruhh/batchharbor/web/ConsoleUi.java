package io.github.brokensbruhh.batchharbor.web;

import java.net.URI;
import java.time.Duration;
import java.util.regex.Pattern;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

/**
 * Serves the user interface from the jar. Does not depend on the static resource settings of
 * the host application.
 */
public class ConsoleUi {

	private static final String LOCATION = "io/github/brokensbruhh/batchharbor/ui/";

	/** Vite puts a hash of the content into every name. */
	private static final Pattern ASSET_NAME = Pattern.compile("[A-Za-z0-9_-]+\\.(js|css|svg|woff2)");

	private static final String CONTENT_SECURITY_POLICY = "default-src 'none'; script-src 'self'; style-src 'self'; "
			+ "font-src 'self'; img-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; "
			+ "frame-ancestors 'none'";

	/**
	 * @param consolePath path of the console, for example {@code /batchharbor}
	 */
	public RouterFunction<ServerResponse> routes(String consolePath) {
		// Relative, so it is right behind a proxy that changes the path.
		URI withSlash = URI.create(consolePath.substring(consolePath.lastIndexOf('/') + 1) + "/");
		return RouterFunctions.route()
			.GET(consolePath, (request) -> ServerResponse.temporaryRedirect(withSlash).build())
			.GET(consolePath + "/", (request) -> page())
			.GET(consolePath + "/assets/{name}", this::asset)
			.build();
	}

	private ServerResponse page() {
		return ServerResponse.ok()
			.contentType(MediaType.TEXT_HTML)
			.cacheControl(CacheControl.noCache())
			.header("Content-Security-Policy", CONTENT_SECURITY_POLICY)
			.header("X-Content-Type-Options", "nosniff")
			.header("Referrer-Policy", "no-referrer")
			.body(new ClassPathResource(LOCATION + "index.html"));
	}

	private ServerResponse asset(ServerRequest request) {
		String name = request.pathVariable("name");
		Resource asset = new ClassPathResource(LOCATION + "assets/" + name);
		if (!ASSET_NAME.matcher(name).matches() || !asset.exists()) {
			return ServerResponse.status(HttpStatus.NOT_FOUND).build();
		}
		MediaType type = name.endsWith(".woff2") ? new MediaType("font", "woff2")
				: MediaTypeFactory.getMediaType(name).orElse(MediaType.APPLICATION_OCTET_STREAM);
		return ServerResponse.ok()
			.contentType(type)
			.cacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable())
			.header("X-Content-Type-Options", "nosniff")
			.body(asset);
	}

}

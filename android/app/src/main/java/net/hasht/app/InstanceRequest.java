package net.hasht.app;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;

/** Native requests never follow an instance or relay redirect to another host. */
final class InstanceRequest {
    private InstanceRequest() {}

    static HttpURLConnection open(String raw, boolean httpsOnly) throws IOException {
        URL url = url(raw, httpsOnly);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        return connection;
    }

    private static URL url(String raw, boolean httpsOnly) throws IOException {
        try {
            URI uri = new URI(raw);
            String scheme = uri.getScheme();
            if (!(httpsOnly ? "https".equalsIgnoreCase(scheme)
                    : "https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                || uri.getHost() == null || uri.getHost().isEmpty()
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null)
                throw new IOException("Invalid instance URL.");
            return uri.toURL();
        } catch (java.net.URISyntaxException | IllegalArgumentException e) {
            throw new IOException("Invalid instance URL.", e);
        }
    }

    /** A signed image path is confined to the sending instance, even with URL quirks. */
    static String imageUrl(String backend, String path) {
        if (path == null || !path.startsWith("/") || path.startsWith("//")
            || path.indexOf('\\') != -1) return null;
        try {
            URI base = url(backend, false).toURI();
            URI image = base.resolve(path);
            if (!base.getScheme().equalsIgnoreCase(image.getScheme())
                || !base.getHost().equalsIgnoreCase(image.getHost())
                || base.getPort() != image.getPort()
                || image.getRawUserInfo() != null || image.getRawFragment() != null)
                return null;
            return url(image.toString(), false).toString();
        } catch (Exception invalid) {
            return null;
        }
    }
}

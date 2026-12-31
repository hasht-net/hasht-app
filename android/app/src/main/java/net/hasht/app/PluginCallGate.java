package net.hasht.app;

import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.MessageHandler;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.net.URI;

final class PluginCallGate {
    private static final Set<String> BLOCKED = new HashSet<>(Arrays.asList(
        "WebView", "CapacitorHttp", "CapacitorCookies", "Preferences", "Browser", "NativeAuth"));
    private static final Set<String> INSTANCE_PLUGINS = new HashSet<>(Arrays.asList(
        "ServerConfig", "NativePush", "AppShortcuts",
        "CallSession", "ScreenShare", "ShareTarget", "NativeSpeech", "ScreenAwake"));
    private static final Set<String> PICKER_ONLY = new HashSet<>(Arrays.asList(
        "list", "add", "remove", "rename", "setDefault", "connect", "probe"));

    private PluginCallGate() {}

    static boolean allows(boolean instance, String plugin, String method) {
        if (plugin == null || method == null || BLOCKED.contains(plugin)) return false;
        if ("App".equals(plugin)) return "getInfo".equals(method);
        if (instance && "ServerConfig".equals(plugin) && PICKER_ONLY.contains(method)) return false;
        return !instance || INSTANCE_PLUGINS.contains(plugin);
    }

    static boolean allowsDocument(String expectedOrigin, String documentUrl) {
        if (expectedOrigin == null || documentUrl == null) return false;
        try {
            URI expected = URI.create(expectedOrigin);
            URI document = URI.create(documentUrl);
            if (expected.getScheme() == null || expected.getHost() == null
                || document.getScheme() == null || document.getHost() == null) return false;
            return expected.getScheme().equalsIgnoreCase(document.getScheme())
                && expected.getHost().equalsIgnoreCase(document.getHost())
                && effectivePort(expected) == effectivePort(document);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443
            : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : -1;
    }

    static void install(Bridge bridge, String launchOrigin) {
        // Only the WebMessageListener can verify which frame sent a call.
        bridge.getWebView().removeJavascriptInterface("androidBridge");
        MessageHandler.Interceptor capacitor = bridge.getCallInterceptor("message");
        String origin = launchOrigin != null ? launchOrigin : bridge.getLocalUrl();
        bridge.registerInterceptor("message", data -> {
            String plugin = data.getString("pluginId");
            String method = data.getString("methodName");
            if (allowsDocument(origin, bridge.getWebView().getUrl())
                && allows(launchOrigin != null, plugin, method)) {
                capacitor.intercept(data);
                return;
            }
            String callback = data.getString("callbackId");
            if (callback == null) return;
            JSObject result = new JSObject()
                .put("callbackId", callback).put("pluginId", plugin).put("methodName", method)
                .put("success", false)
                .put("error", new JSObject().put("message", "This native capability is not available here.")
                    .put("code", "FORBIDDEN"));
            android.webkit.WebView view = bridge.getWebView();
            view.post(() -> {
                String current = view.getUrl();
                if (allowsDocument(origin, current)) {
                    view.evaluateJavascript("window.Capacitor?.fromNative?.(" + result + ")", null);
                }
            });
        });
    }
}

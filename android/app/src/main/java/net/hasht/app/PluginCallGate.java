package net.hasht.app;

import android.net.Uri;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.MessageHandler;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

final class PluginCallGate {
    private static final Set<String> BLOCKED = new HashSet<>(Arrays.asList(
        "WebView", "CapacitorHttp", "CapacitorCookies", "Preferences", "Browser"));
    private static final Set<String> INSTANCE_PLUGINS = new HashSet<>(Arrays.asList(
        "ServerConfig", "NativeAuth", "NativePush", "AppShortcuts",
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

    static void install(Bridge bridge, String launchOrigin) {
        MessageHandler.Interceptor capacitor = bridge.getCallInterceptor("message");
        String origin = launchOrigin != null ? launchOrigin : bridge.getLocalUrl();
        bridge.registerInterceptor("message", data -> {
            String plugin = data.getString("pluginId");
            String method = data.getString("methodName");
            if (allows(launchOrigin != null, plugin, method)) {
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
                if (current != null && origin.equals(ServerConfigPlugin.originKey(Uri.parse(current)))) {
                    view.evaluateJavascript("window.Capacitor?.fromNative?.(" + result + ")", null);
                }
            });
        });
    }
}

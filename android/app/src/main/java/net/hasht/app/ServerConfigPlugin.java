package net.hasht.app;

import android.app.AlertDialog;
import android.app.Activity;
import android.provider.DocumentsContract;
import android.content.ActivityNotFoundException;
import android.os.Handler;
import android.os.Looper;
import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.browser.auth.AuthTabIntent;
import androidx.browser.customtabs.CustomTabsClient;
import androidx.browser.customtabs.CustomTabsIntent;
import com.getcapacitor.annotation.ActivityCallback;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.view.Window;

import com.getcapacitor.CapConfig;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import androidx.core.app.NotificationManagerCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The servers the user has added, and which one the webview is pointed at.
 *
 * Capacitor's server.url is static config, so the instance a self-hoster types
 * in has to be injected into that config before the bridge starts. MainActivity
 * asks runtimeConfig() for a CapConfig carrying the active server, so Capacitor
 * treats it as the app origin: it intercepts that host and injects the bridge,
 * which a plain webView.loadUrl() to a remote origin never gets. With no active
 * server the bundled wizard is what the user sees.
 *
 * Switching servers therefore recreates the activity rather than navigating -
 * the config is read once, at bridge construction.
 *
 * Mirrors hasht-desktop's serverStore.ts. Holds only which servers the user
 * added. Sign-in storage and push registrations are scoped to each entry.
 */
@CapacitorPlugin(name = "ServerConfig")
public class ServerConfigPlugin extends Plugin {

    private static final String PREFS = "net.hasht.app";
    private static final String KEY_REMOVED = "removedAccounts";
    private static final String KEY_SERVERS = "servers";
    private static final String KEY_ACTIVE = "activeServerId";
    /** Where a link goes when several entries share its origin. Links only. */
    private static final String KEY_DEFAULT = "defaultServerId";

    /** A link to load once the activity is back up on the entry it belongs to. */
    private static volatile String pendingLinkUrl;

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, 0);
    }

    private SharedPreferences prefs() {
        return prefs(getContext());
    }

    static JSONArray storedServers(Context context) {
        try {
            JSONArray entries = new JSONArray(prefs(context).getString(KEY_SERVERS, "[]"));
            java.util.Set<String> claimed = new java.util.HashSet<>();
            boolean changed = false;
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                String origin = originKey(Uri.parse(entry.getString("url")));
                if (!entry.has("legacySession")) {
                    entry.put("legacySession", claimed.add(origin));
                    changed = true;
                } else if (entry.optBoolean("legacySession")) {
                    claimed.add(origin);
                }
            }
            if (changed) prefs(context).edit().putString(KEY_SERVERS, entries.toString()).apply();
            JSONArray kept = new JSONArray();
            JSONArray removed = new JSONArray(prefs(context).getString(KEY_REMOVED, "[]"));
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                boolean forgotten = false;
                for (int j = 0; j < removed.length(); j++)
                    if (entry.optString("id").equals(removed.getJSONObject(j).optString("id"))) forgotten = true;
                if (!forgotten) kept.put(entry);
            }
            return kept;
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    static String removedStorageKeys(Context context, String origin) {
        JSONArray keys = new JSONArray();
        try {
            JSONArray removed = new JSONArray(prefs(context).getString(KEY_REMOVED, "[]"));
            for (int i = 0; i < removed.length(); i++) {
                JSONObject entry = removed.getJSONObject(i);
                if (origin.equals(entry.optString("origin"))) keys.put(entry.getString("key"));
            }
        } catch (JSONException ignored) { }
        return keys.toString();
    }

    private JSONArray servers() { return storedServers(getContext()); }

    @Override
    public void load() {
        // Has to be registered before the activity starts, which load() is.
        stepUpTab = AuthTabIntent.registerActivityResultLauncher(getActivity(), this::onStepUpTabResult);
        bridge.injectScriptBeforeLoad("native/account-session.js");
        String pending = pendingLinkUrl;
        // Parsed once per activity, in MainActivity.onCreate.
        JSONObject active = getActivity() instanceof MainActivity
            ? ((MainActivity) getActivity()).launchEntry() : activeServer(getContext());
        if (pending != null && active != null
            && originKey(Uri.parse(pending)).equals(originKey(Uri.parse(active.optString("url"))))) {
            pendingLinkUrl = null;
            // Posted: runs after the bridge's own first load, and replaces it.
            bridge.getWebView().post(() -> bridge.getWebView().loadUrl(pending));
        }
    }

    // --- Links: App Links, hasht://open, and links tapped in the webview

    /** BridgeActivity also routes the launch intent through here on a cold start. */
    @Override
    protected void handleOnNewIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction()) || intent.getData() == null) return;
        DeepLinks.StepUpCallback stepUp = DeepLinks.stepUpCallback(intent.getData().toString());
        if (stepUp != null) {
            // Consumed like any link; nothing waits for it after a cold start.
            // An Auth Tab reports its own result, so a link from elsewhere
            // never settles that one, nor one without this request's state.
            intent.setData(null);
            if (!stepUpViaAuthTab && isOwnStepUp(stepUp)) finishStepUp(stepUp.code);
            return;
        }
        DeepLinks.Target target = DeepLinks.target(intent.getData().toString());
        if (target == null) return;
        // Consumed: recreate() reuses this intent, and must not replay it.
        intent.setData(null);
        route(target);
    }

    /** For HashtWebViewClient: routes the link if it belongs to a saved server or the hosted one. */
    boolean routeIfOwned(Uri url) {
        if (!DeepLinks.isRoutedPath(url.getEncodedPath())) return false;
        DeepLinks.Target target = DeepLinks.target(url.toString());
        if (target == null) return false;
        boolean owned = DeepLinks.HOSTED_ORIGIN.equals(target.origin);
        for (DeepLinks.Entry entry : entries()) {
            if (target.origin.equals(originKey(Uri.parse(entry.url)))) owned = true;
        }
        if (!owned) return false;
        route(target);
        return true;
    }

    private List<DeepLinks.Entry> entries() {
        List<DeepLinks.Entry> entries = new ArrayList<>();
        JSONArray all = servers();
        for (int i = 0; i < all.length(); i++) {
            JSONObject entry = all.optJSONObject(i);
            if (entry != null) entries.add(new DeepLinks.Entry(entry.optString("id"), entry.optString("url")));
        }
        return entries;
    }

    private void route(DeepLinks.Target target) {
        DeepLinks.Decision decision = DeepLinks.decide(target, entries(), prefs().getString(KEY_DEFAULT, null));
        getActivity().runOnUiThread(() -> {
            switch (decision.kind) {
                case OPEN:
                    open(target, decision.id);
                    break;
                case ADD_HOSTED:
                    addAndOpen(target);
                    break;
                case CONFIRM_ADD:
                    String host = Uri.parse(target.origin).getHost();
                    new AlertDialog.Builder(getActivity())
                        .setTitle("Open " + host + "?")
                        .setMessage("Add " + host + " to your servers and open this link?")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Add and open", (dialog, which) -> addAndOpen(target))
                        .show();
                    break;
                case CHOOSE:
                    choose(target, decision.ids, false);
                    break;
            }
        });
    }

    /** Picking an entry opens there; "Always use…" asks again and saves the pick as the default. */
    private void choose(DeepLinks.Target target, List<String> ids, boolean remember) {
        List<String> labels = new ArrayList<>();
        List<String> order = new ArrayList<>();
        JSONArray all = servers();
        for (int i = 0; i < all.length(); i++) {
            JSONObject entry = all.optJSONObject(i);
            if (entry == null || !ids.contains(entry.optString("id"))) continue;
            String username = entry.optString("username", "");
            labels.add(entry.optString("name") + " · " + (username.isEmpty() ? "Not signed in" : "@" + username));
            order.add(entry.optString("id"));
        }
        AlertDialog.Builder dialog = new AlertDialog.Builder(getActivity())
            .setTitle(remember ? "Always open links in" : "Open in which account?")
            .setItems(labels.toArray(new String[0]), (d, which) -> {
                if (remember) prefs().edit().putString(KEY_DEFAULT, order.get(which)).apply();
                open(target, order.get(which));
            })
            .setNegativeButton("Cancel", null);
        if (!remember) dialog.setNeutralButton("Always use…", (d, which) -> choose(target, ids, true));
        dialog.show();
    }

    private void open(DeepLinks.Target target, String id) {
        if (id.equals(activeId())) {
            if (!OngoingCallService.isCallActive()) {
                bridge.getWebView().loadUrl(target.url);
                return;
            }
            CallGuard.confirmLeave(getActivity(), serverName(getContext(), id), () -> {
                pendingLinkUrl = target.url;
                restart();
            });
            return;
        }
        CallGuard.confirmLeave(getActivity(), serverName(getContext(), id), () -> {
            setActiveId(id);
            pendingLinkUrl = target.url;
            restart();
        });
    }

    private void addAndOpen(DeepLinks.Target target) {
        new Thread(() -> {
            String fetched = fetchName(target.origin);
            String name = fetched != null ? fetched : Uri.parse(target.origin).getHost();
            CallGuard.confirmLeave(getActivity(), name, () -> {
                try {
                    addAndActivate(getContext(), target.origin, name);
                    pendingLinkUrl = target.url;
                    restart();
                } catch (JSONException e) {
                    // Couldn't store it: the link just doesn't open.
                }
            });
        }).start();
    }

    /** The entry's label for prompts; null if it's gone. */
    static String serverName(Context context, String id) {
        JSONArray all = storedServers(context);
        for (int i = 0; i < all.length(); i++) {
            JSONObject entry = all.optJSONObject(i);
            if (entry != null && id != null && id.equals(entry.optString("id"))) return entry.optString("name", null);
        }
        return null;
    }

    static String activeServerId(Context context) {
        return prefs(context).getString(KEY_ACTIVE, null);
    }

    /**
     * Managing saved servers is the bundled picker's job alone. A remote page
     * that got the bridge (the instance, or anything it navigated the webview
     * to) must not list every account, add one, or remove one.
     */
    private boolean fromPicker(PluginCall call) {
        if (bridge.getConfig().getServerUrl() == null) {
            String url = currentUrl();
            String local = bridge.getLocalUrl();
            if (url != null && local != null && originKey(Uri.parse(url)).equals(originKey(Uri.parse(local)))) return true;
        }
        call.reject("Only the server picker can do that.", "FORBIDDEN");
        return false;
    }

    /** WebView.getUrl() is main-thread only; plugin methods run on the bridge's thread. */
    private String currentUrl() {
        java.util.concurrent.FutureTask<String> task = new java.util.concurrent.FutureTask<>(() -> bridge.getWebView().getUrl());
        getActivity().runOnUiThread(task);
        try {
            return task.get(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            return null;
        }
    }

    /** The page reports who is signed in on the active entry; null names clear it. */
    @PluginMethod
    public void setAccount(PluginCall call) {
        String id = activeId();
        if (id != null) setAccount(id, call.getString("username"), call.getString("displayName"));
        call.resolve();
    }

    private void setAccount(String id, String username, String displayName) {
        try {
            JSONArray all = servers();
            for (int i = 0; i < all.length(); i++) {
                JSONObject entry = all.getJSONObject(i);
                if (!entry.getString("id").equals(id)) continue;
                boolean signedIn = username != null && !username.isEmpty();
                if (!java.util.Objects.equals(entry.optString("username", null), signedIn ? username : null))
                    attachmentGeneration.incrementAndGet();
                entry.put("username", signedIn ? username : JSONObject.NULL);
                entry.put("displayName", signedIn && displayName != null && !displayName.isEmpty() ? displayName : JSONObject.NULL);
            }
            saveServers(all);
        } catch (JSONException e) {
            // Names only: losing one just shows "Not signed in".
        }
    }

    @PluginMethod
    public void setDefault(PluginCall call) {
        if (!fromPicker(call)) return;
        String id = call.getString("id");
        try {
            if (id != null && find(id) == null) {
                call.reject("unknown server");
                return;
            }
        } catch (JSONException e) {
            call.reject("unknown server");
            return;
        }
        SharedPreferences.Editor editor = prefs().edit();
        if (id == null) editor.remove(KEY_DEFAULT); else editor.putString(KEY_DEFAULT, id);
        editor.apply();
        call.resolve();
    }

    static String pushKey(JSONObject entry) {
        return entry.optBoolean("legacySession") ? originKey(Uri.parse(entry.optString("url"))) : entry.optString("id");
    }

    static String serverIdForPushKey(Context context, String key) {
        JSONArray entries = storedServers(context);
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry != null && key.equals(pushKey(entry))) return entry.optString("id");
        }
        return null;
    }

    private void saveServers(JSONArray servers) {
        prefs().edit().putString(KEY_SERVERS, servers.toString()).apply();
    }

    private String activeId() {
        return prefs().getString(KEY_ACTIVE, null);
    }

    private void setActiveId(String id) {
        SharedPreferences.Editor editor = prefs().edit();
        if (id == null) {
            editor.remove(KEY_ACTIVE);
        } else {
            editor.putString(KEY_ACTIVE, id);
        }
        editor.apply();
    }

    private JSONObject find(String id) throws JSONException {
        JSONArray all = servers();
        for (int i = 0; i < all.length(); i++) {
            JSONObject entry = all.getJSONObject(i);
            if (entry.getString("id").equals(id)) return entry;
        }
        return null;
    }

    /**
     * The Capacitor config the activity should start the bridge with: the
     * bundled config with server.url pointed at the active instance, or without
     * one so the bundled wizard loads. Null only if it couldn't be written.
     *
     * Written to and reloaded from the app's file-space because CapConfig can
     * only be built from a Builder (which would silently drop every key we did
     * not re-list) or from a file. Round-tripping the real capacitor.config.json
     * keeps the two in sync on their own.
     *
     * The shared config's allowNavigation ['*'] is dropped here (picker too).
     * Capacitor turns each entry into an origin rule for the bridge's message
     * listener, and "https://*" either exposes plugins to every https page the
     * webview reaches or, rejected as a rule, falls back to a JavaScript
     * interface open to every frame. server.url alone scopes the bridge to the
     * instance; HashtWebViewClient keeps other-origin redirects in the webview.
     */
    static CapConfig runtimeConfig(Context context, JSONObject active) {
        String url = active == null ? null : active.optString("url", null);
        try {
            String bundled = bundledConfig;
            if (bundled == null) bundledConfig = bundled = readAsset(context, "capacitor.config.json");
            JSONObject config = new JSONObject(bundled);
            JSONObject server = config.optJSONObject("server");
            if (server == null) server = new JSONObject();
            server.remove("allowNavigation");
            // An origin: Capacitor also uses server.url verbatim as an origin rule.
            if (url != null) server.put("url", originKey(Uri.parse(url)));
            else server.remove("url");
            config.put("server", server);

            File dir = context.getFilesDir();
            File file = new File(dir, "capacitor.config.json");
            String text = config.toString();
            // Every launch and server switch lands here, on the main thread;
            // most rebuild the config this process last wrote.
            if (!text.equals(writtenConfig) || !file.isFile()) {
                try (Writer writer = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
                    writer.write(text);
                }
                writtenConfig = text;
            }
            return CapConfig.loadFromFile(context, dir.getAbsolutePath());
        } catch (Exception e) {
            // Stay in the picker without restoring any privileged core plugins.
            return new CapConfig.Builder(context)
                .setPluginsConfiguration(new JSObject()
                    .put("CapacitorCookies", new JSObject().put("disabled", true))
                    .put("CapacitorHttp", new JSObject().put("disabled", true)))
                .create();
        }
    }

    /** The packaged config, which can't change while the process lives. */
    private static volatile String bundledConfig;
    /** What this process last wrote to filesDir; null until it writes once. */
    private static volatile String writtenConfig;

    private static String readAsset(Context context, String name) throws java.io.IOException {
        try (InputStream in = context.getAssets().open(name);
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder out = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) out.append(line);
            return out.toString();
        }
    }

    // --- For NativeAuth. Static because switching servers recreates the
    // activity, and every plugin instance with it.

    static JSONObject activeServer(Context context) {
        SharedPreferences prefs = prefs(context);
        String id = prefs.getString(KEY_ACTIVE, null);
        if (id == null) return null;
        try {
            JSONArray all = storedServers(context);
            for (int i = 0; i < all.length(); i++) {
                JSONObject entry = all.getJSONObject(i);
                if (id.equals(entry.getString("id"))) return entry;
            }
        } catch (JSONException e) {
            // Corrupt store: the user picks again.
        }
        return null;
    }

    /** Adds and activates; the caller recreates the activity to load it. */
    static String addAndActivate(Context context, String url, String name) throws JSONException {
        SharedPreferences prefs = prefs(context);
        JSONArray all = storedServers(context);
        JSONObject entry = new JSONObject();
        entry.put("id", UUID.randomUUID().toString());
        entry.put("url", url);
        entry.put("name", name);
        entry.put("legacySession", false);
        all.put(entry);
        prefs.edit()
            .putString(KEY_SERVERS, all.toString())
            .putString(KEY_ACTIVE, entry.getString("id"))
            .apply();
        return entry.getString("id");
    }

    static void activate(Context context, String id) {
        prefs(context).edit().putString(KEY_ACTIVE, id).apply();
    }

    /** Best-effort, off the main thread: null when the name can't be read. */
    static String fetchName(String base) {
        return fetchName(base, 8000);
    }

    static String fetchName(String base, int timeoutMs) {
        try {
            String appName = new JSONObject(get(base + "/api/instance-settings", timeoutMs)).optString("app_name");
            return appName.isEmpty() ? null : appName;
        } catch (Exception e) {
            return null;
        }
    }

    static String originKey(Uri url) {
        String port = url.getPort() == -1 ? "" : ":" + url.getPort();
        return (url.getScheme() + "://" + url.getHost() + port).toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Confirms an origin is a Hasht instance and reports its name.
     *
     * Native rather than a fetch from the wizard: that page is served from a
     * local scheme, and no instance will have it in CORS_ALLOWED_ORIGINS.
     */
    @PluginMethod
    public void probe(PluginCall call) {
        if (!fromPicker(call)) return;
        final String base = call.getString("url");
        if (base == null) {
            call.reject("That doesn't look like a valid address.");
            return;
        }
        // Alongside the health check, not after it: one after the other cost a
        // second connection's latency, and a stalled name its full timeout.
        ProbeName name = new ProbeName(call.getBoolean("wantName", true));
        if (name.wanted) new Thread(() -> name.finish(fetchName(base, (int) ProbeName.BUDGET_MS))).start();
        new Thread(() -> {
            String failure = checkHealth(base + "/api/health");
            if (failure != null) {
                call.reject(failure);
                return;
            }

            // Best-effort: a reachable instance with an unreadable name is
            // still fine to connect to.
            String found = name.await();

            JSObject result = new JSObject();
            result.put("name", found != null ? found : Uri.parse(base).getHost());
            call.resolve(result);
        }).start();
    }

    /** The probe's best-effort name, fetched alongside the health check. As iOS's ProbeName. */
    static final class ProbeName {
        /** From the probe's start: a slow name never holds up a healthy server longer. */
        static final long BUDGET_MS = 3000;

        final boolean wanted;
        private final long deadline;
        private final java.util.concurrent.CountDownLatch arrived = new java.util.concurrent.CountDownLatch(1);
        private volatile String value;

        ProbeName(boolean wanted) {
            this(wanted, nowMs());
        }

        ProbeName(boolean wanted, long start) {
            this.wanted = wanted;
            deadline = start + BUDGET_MS;
            if (!wanted) arrived.countDown();
        }

        synchronized void finish(String name) {
            if (!wanted || arrived.getCount() == 0) return;
            value = name;
            arrived.countDown();
        }

        /** Monotonic; also runs in host unit tests, unlike SystemClock. */
        static long nowMs() {
            return System.nanoTime() / 1_000_000;
        }

        /** Blocks until the name arrives or the budget runs out. */
        String await() {
            try {
                arrived.await(Math.max(0, deadline - nowMs()),
                    java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return value;
        }
    }

    /**
     * Null when health answers ok, else the picker's error; copy matches iOS.
     * Redirects are reported, never followed: an origin that only redirects
     * would pass, be saved as server.url, and then load another host the
     * bridge isn't scoped to.
     */
    private static String checkHealth(String health) {
        HttpURLConnection connection = null;
        try {
            connection = InstanceRequest.open(health, false);
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(8000);
            int status = connection.getResponseCode();
            if (status >= 300 && status < 400)
                return probeRedirectMessage(health, connection.getHeaderField("Location"), status);
            if (status != 200) return "That server returned " + status + ".";
            StringBuilder body = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                     new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = reader.readLine()) != null; ) body.append(line);
            }
            if ("ok".equals(new JSONObject(body.toString()).optString("status"))) return null;
            return NOT_HASHT;
        } catch (JSONException e) {
            // E.g. an app that answers every path with its HTML index.
            return NOT_HASHT;
        } catch (Exception e) {
            String reason = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return "Couldn't reach that server: " + reason;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static final String NOT_HASHT = "That address doesn't look like a Hasht server.";

    /** The probe's error for a 3xx. Same cases and copy as iOS's ProbeRedirect. */
    static String probeRedirectMessage(String request, String location, int status) {
        String fallback = "That server returned " + status + ".";
        if (location == null || location.trim().isEmpty()) return fallback;
        try {
            java.net.URI from = new java.net.URI(request);
            String origin = displayOrigin(from.resolve(location.trim()));
            if (origin == null) return fallback;
            // Same origin: something other than the health endpoint answered.
            if (origin.equals(displayOrigin(from))) return NOT_HASHT;
            return "That address redirects to " + origin + " — use that address instead.";
        } catch (java.net.URISyntaxException | IllegalArgumentException e) {
            return fallback;
        }
    }

    /** scheme://host[:port] the way the picker would save it. */
    private static String displayOrigin(java.net.URI url) {
        String scheme = url.getScheme() == null ? null : url.getScheme().toLowerCase(java.util.Locale.ROOT);
        String host = url.getHost() == null ? null : url.getHost().toLowerCase(java.util.Locale.ROOT);
        if (!"https".equals(scheme) && !"http".equals(scheme) || host == null) return null;
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty()) return null;
        int port = url.getPort();
        boolean defaultPort = port == -1 || ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80);
        return scheme + "://" + host + (defaultPort ? "" : ":" + port);
    }

    private static String get(String url, int timeoutMs) throws Exception {
        HttpURLConnection connection = InstanceRequest.open(url, false);
        connection.setConnectTimeout(timeoutMs);
        connection.setReadTimeout(timeoutMs);
        try {
            if (connection.getResponseCode() != 200) {
                throw new Exception("server returned " + connection.getResponseCode());
            }
            StringBuilder body = new StringBuilder();
            try (BufferedReader reader =
                     new BufferedReader(new InputStreamReader(connection.getInputStream()))) {
                for (String line; (line = reader.readLine()) != null; ) body.append(line);
            }
            return body.toString();
        } finally {
            connection.disconnect();
        }
    }

    /**
     * The frontend signed the user out. Drops session-scoped native state and
     * deliberately does not navigate — signing out leaves you on the same
     * instance's login screen, as it does on the web.
     *
     * Ends this instance's push registration too, so a page that forgets to
     * call NativePush.unregister doesn't leave the next user's phone receiving
     * the last one's messages.
     */
    @PluginMethod
    public void signOut(PluginCall call) {
        attachmentGeneration.incrementAndGet();
        String active = activeId();
        if (active != null) {
            setAccount(active, null, null);
            AppShortcutsPlugin.forget(getContext(), active);
        }
        String origin = NativePushPlugin.activeAccountKey(getContext());
        try {
            if (origin != null) NativePushPlugin.unregister(getContext(), origin);
            call.resolve();
        } catch (IllegalStateException failure) {
            call.reject(failure.getMessage(), "storage", failure);
        }
    }

    @PluginMethod
    public void list(PluginCall call) {
        if (!fromPicker(call)) return;
        JSObject result = new JSObject();
        result.put("servers", servers());
        result.put("activeId", activeId());
        String defaultId = prefs().getString(KEY_DEFAULT, null);
        result.put("defaultId", defaultId != null ? defaultId : JSONObject.NULL);
        call.resolve(result);
    }

    @PluginMethod
    public void add(PluginCall call) {
        if (!fromPicker(call)) return;
        attachmentGeneration.incrementAndGet();
        String url = call.getString("url");
        Uri parsed = url == null ? null : Uri.parse(url);
        if (parsed == null || parsed.getScheme() == null || parsed.getHost() == null) {
            call.reject("a valid absolute URL is required");
            return;
        }

        String name = call.getString("name");
        if (name == null || name.trim().isEmpty()) name = parsed.getHost();

        try {
            JSONObject entry = new JSONObject();
            entry.put("id", UUID.randomUUID().toString());
            entry.put("url", url);
            entry.put("name", name.trim());
            entry.put("legacySession", false);

            JSONArray all = servers();
            all.put(entry);
            saveServers(all);
            setActiveId(entry.getString("id"));
            beginHandOff();
            restart();

            JSObject result = new JSObject();
            result.put("server", JSObject.fromJSONObject(entry));
            call.resolve(result);
        } catch (JSONException e) {
            call.reject("could not store that server");
        }
    }

    @PluginMethod
    public void connect(PluginCall call) {
        if (!fromPicker(call)) return;
        attachmentGeneration.incrementAndGet();
        try {
            String id = call.getString("id");
            JSONObject entry = id == null ? null : find(id);
            if (entry == null) {
                call.reject("unknown server");
                return;
            }
            setActiveId(id);
            beginHandOff();
            restart();
            call.resolve();
        } catch (JSONException e) {
            call.reject("unknown server");
        }
    }

    @Override
    protected void handleOnDestroy() {
        attachmentGeneration.incrementAndGet();
        super.handleOnDestroy();
    }

    private final AtomicInteger attachmentGeneration = new AtomicInteger();
    private final AtomicBoolean attachmentSaving = new AtomicBoolean();

    private String attachmentAccount(PluginCall call) throws Exception {
        JSONObject active = activeServer(getContext());
        if (active == null || bridge.getAppUrl() == null
            || !originKey(Uri.parse(active.optString("url"))).equals(originKey(Uri.parse(bridge.getAppUrl()))))
            throw new IllegalArgumentException("Connect to a server before opening attachments.");
        AttachmentFiles.url(call.getString("url"), "https".equalsIgnoreCase(Uri.parse(active.optString("url")).getScheme()));
        return active.getString("id");
    }

    @PluginMethod
    public void openAttachment(PluginCall call) {
        try {
            attachmentAccount(call);
            Uri url = Uri.parse(call.getString("url"));
            int generation = attachmentGeneration.get();
            getActivity().runOnUiThread(() -> {
                try {
                    if (generation != attachmentGeneration.get()) { call.reject("The active account changed. Open the attachment again."); return; }
                    // Select a browser explicitly: an instance URL must not route back into this app.
                    String browser = androidx.browser.customtabs.CustomTabsClient.getPackageName(getContext(), null);
                    if (browser == null) { call.reject("Install a browser to open attachments."); return; }
                    if (LinkOpener.SYSTEM.equals(LinkOpener.mode(getContext()))) {
                        getActivity().startActivity(new Intent(Intent.ACTION_VIEW, url).setPackage(browser));
                    } else {
                        androidx.browser.customtabs.CustomTabsIntent tab = new androidx.browser.customtabs.CustomTabsIntent.Builder().build();
                        tab.intent.setPackage(browser);
                        tab.launchUrl(getActivity(), url);
                    }
                    call.resolve();
                } catch (Exception error) { call.reject("Could not open the attachment in a browser.", error); }
            });
        } catch (Exception error) { call.reject(error.getMessage(), error); }
    }

    @PluginMethod
    public void saveAttachment(PluginCall call) {
        boolean admitted = false;
        try {
            String account = attachmentAccount(call);
            if (!attachmentSaving.compareAndSet(false, true)) { call.reject("Finish the current attachment save first."); return; }
            admitted = true;
            call.getData().put("attachmentAccount", account);
            call.getData().put("attachmentGeneration", attachmentGeneration.get());
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, AttachmentFiles.filename(call.getString("filename")));
            startActivityForResult(call, intent, "attachmentDestination");
        } catch (Exception error) { if (admitted) attachmentSaving.set(false); call.reject("Could not open the save dialog.", error); }
    }

    @ActivityCallback
    private void attachmentDestination(PluginCall call, ActivityResult result) {
        if (call == null) { attachmentSaving.set(false); return; }
        Uri destination = result.getData() == null ? null : result.getData().getData();
        if (result.getResultCode() != Activity.RESULT_OK || destination == null) {
            attachmentSaving.set(false);
            JSObject cancelled = new JSObject(); cancelled.put("cancelled", true); call.resolve(cancelled); return;
        }
        try {
            if (!attachmentAccount(call).equals(call.getString("attachmentAccount"))
                || attachmentGeneration.get() != call.getInt("attachmentGeneration", -1))
                throw new IllegalStateException("The active account changed. Save the attachment again.");
        } catch (Exception error) {
            try { DocumentsContract.deleteDocument(getContext().getContentResolver(), destination); } catch (Exception ignored) { }
            attachmentSaving.set(false); call.reject(error.getMessage(), error); return;
        }
        // Do not block Capacitor's shared plugin thread during a large transfer.
        new Thread(() -> {
            try (OutputStream output = getContext().getContentResolver().openOutputStream(destination, "wt")) {
                if (output == null) throw new java.io.IOException("Could not open the selected file.");
                AttachmentFiles.download(call.getString("url"), output,
                    () -> attachmentGeneration.get() == call.getInt("attachmentGeneration", -1));
                call.resolve();
            } catch (Exception error) {
                try { DocumentsContract.deleteDocument(getContext().getContentResolver(), destination); } catch (Exception ignored) { }
                call.reject("Could not save the attachment. " + error.getMessage(), error);
            } finally { attachmentSaving.set(false); }
        }, "hasht-attachment-save").start();
    }

    /**
     * A fixed same-instance destination; credentials never go in the URL.
     * Rejects the call and returns null when there is none.
     */
    private Uri securityManagementUri(PluginCall call) {
        return securityManagementUri(call, null);
    }

    private Uri securityManagementUri(PluginCall call, String state) {
        String ticket = call.getString("ticket");
        JSONObject active = activeServer(getContext());
        if (ticket == null || !ticket.matches("[0-9a-fA-F]{64}") || active == null) {
            call.reject("A server and valid management ticket are required.");
            return null;
        }
        Uri base = Uri.parse(active.optString("url"));
        if (!"https".equals(base.getScheme())) { call.reject("A secure server is required."); return null; }
        return Uri.parse(originKey(base)).buildUpon().path("/")
            .appendQueryParameter("security_management", "1")
            .fragment("ticket=" + ticket + (state != null ? "&state=" + state : "")).build();
    }

    @PluginMethod
    public void openSecurityManagement(PluginCall call) {
        Uri target = securityManagementUri(call);
        if (target == null) return;
        getActivity().runOnUiThread(() -> {
            try {
                new androidx.browser.customtabs.CustomTabsIntent.Builder().build().launchUrl(getActivity(), target);
                call.resolve();
            } catch (android.content.ActivityNotFoundException error) {
                call.reject("Install a browser to manage passkeys.");
            }
        });
    }

    // --- Browser passkey step-up
    //
    // The security page checks the passkey and returns over hasht://step-up.
    // An Auth Tab hands that back as an activity result, so no other app sees
    // it; a Custom Tab sends it as an intent, which an app claiming the scheme
    // could take, but the code is useless without the page's own session. The
    // page echoes this request's random state, and a callback without it is
    // ignored. The user never copies a code either way.

    private ActivityResultLauncher<Intent> stepUpTab;
    /** The page waiting for a step-up callback, and its state. UI thread only. */
    private PluginCall stepUpCall;
    private String stepUpState;
    private boolean stepUpViaAuthTab;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** Resolves { code }, with null when the user cancels; a newer step-up replaces an open one. */
    @PluginMethod
    public void runSecurityStepUp(PluginCall call) {
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        StringBuilder hex = new StringBuilder();
        for (byte b : bytes) hex.append(String.format(java.util.Locale.ROOT, "%02x", b));
        String state = hex.toString();
        Uri target = securityManagementUri(call, state);
        if (target == null) return;
        getActivity().runOnUiThread(() -> {
            finishStepUp(null);
            String provider = CustomTabsClient.getPackageName(getContext(), null);
            stepUpViaAuthTab = provider != null && CustomTabsClient.isAuthTabSupported(getContext(), provider);
            stepUpCall = call;
            stepUpState = state;
            try {
                if (stepUpViaAuthTab) {
                    AuthTabIntent tab = new AuthTabIntent.Builder().build();
                    tab.intent.setPackage(provider);
                    tab.launch(stepUpTab, target, "hasht");
                } else {
                    CustomTabsIntent tab = new CustomTabsIntent.Builder().build();
                    if (provider != null) tab.intent.setPackage(provider);
                    tab.launchUrl(getActivity(), target);
                }
            } catch (RuntimeException error) {
                stepUpCall = null;
                stepUpState = null;
                call.reject(error instanceof ActivityNotFoundException
                    ? "Install a browser to confirm with a passkey." : "Could not open the passkey check.");
            }
        });
    }

    /** The page stopped waiting. A browser tab can't be closed from here; its late callback is ignored. */
    @PluginMethod
    public void cancelSecurityStepUp(PluginCall call) {
        getActivity().runOnUiThread(() -> {
            finishStepUp(null);
            call.resolve();
        });
    }

    private void onStepUpTabResult(AuthTabIntent.AuthResult result) {
        if (!stepUpViaAuthTab) return;
        DeepLinks.StepUpCallback callback = result.resultCode == AuthTabIntent.RESULT_OK && result.resultUri != null
            ? DeepLinks.stepUpCallback(result.resultUri.toString()) : null;
        // The tab has closed either way, so anything but this request's own
        // callback is a cancel. (Never ignore it: nothing else would settle.)
        finishStepUp(isOwnStepUp(callback) ? callback.code : null);
    }

    private boolean isOwnStepUp(DeepLinks.StepUpCallback callback) {
        return callback != null && stepUpState != null && stepUpState.equals(callback.state);
    }

    /**
     * A Custom Tab gives no result when it closes, so coming back without the
     * callback means the user backed out. Its intent arrives before onResume.
     */
    @Override
    protected void handleOnResume() {
        PluginCall waiting = stepUpCall;
        if (waiting == null || stepUpViaAuthTab) return;
        main.postDelayed(() -> { if (stepUpCall == waiting) finishStepUp(null); }, 1000);
    }

    private void finishStepUp(String code) {
        PluginCall call = stepUpCall;
        if (call == null) return;
        stepUpCall = null;
        stepUpState = null;
        JSObject result = new JSObject();
        result.put("code", code != null ? code : JSONObject.NULL);
        call.resolve(result);
    }

    @PluginMethod
    public void openSecuritySettings(PluginCall call) {
        String userId = call.getString("userId");
        JSONObject active = activeServer(getContext());
        if (userId == null || !userId.matches("[0-9a-fA-F-]{36}") || active == null) {
            call.reject("An account and server are required.");
            return;
        }
        Uri base = Uri.parse(active.optString("url"));
        if (!"https".equals(base.getScheme())) { call.reject("A secure server is required."); return; }
        Uri target = Uri.parse(originKey(base)).buildUpon().path("/")
            .appendQueryParameter("manage_security", userId).build();
        getActivity().runOnUiThread(() -> {
            try {
                new androidx.browser.customtabs.CustomTabsIntent.Builder().build().launchUrl(getContext(), target);
                call.resolve();
            } catch (android.content.ActivityNotFoundException error) {
                call.reject("Install a browser to manage passkeys.");
            }
        });
    }

    @PluginMethod
    public void remove(PluginCall call) {
        if (!fromPicker(call)) return;
        attachmentGeneration.incrementAndGet();
        String id = call.getString("id");
        if (id == null) {
            call.reject("id is required");
            return;
        }
        try {
            JSONArray all = servers();
            JSONArray kept = new JSONArray();
            for (int i = 0; i < all.length(); i++) {
                JSONObject entry = all.getJSONObject(i);
                if (!entry.getString("id").equals(id)) kept.put(entry);
                else {
                    String origin = originKey(Uri.parse(entry.getString("url")));
                    String key = entry.optBoolean("legacySession") ? "chat_auth" : "hasht.account." + id + ".auth";
                    JSONArray removed = new JSONArray(prefs().getString(KEY_REMOVED, "[]"));
                    removed.put(new JSONObject().put("id", id).put("origin", origin).put("key", key));
                    if (!prefs().edit().putString(KEY_REMOVED, removed.toString()).commit()) {
                        call.reject("Could not save server removal."); return;
                    }
                    try {
                        NativePushPlugin.unregister(getContext(), entry.optBoolean("legacySession") ? origin : id);
                    } catch (IllegalStateException failure) {
                        // The tombstone is committed; the entry must still leave
                        // the list, the active slot and the default below.
                        android.util.Log.w("ServerConfig", "push cleanup failed for a removed server", failure);
                    }
                    getActivity().runOnUiThread(() -> clearSavedAccount(origin, key));
                }
            }
            NativeAuthPlugin.forgetAccount(id);
            saveServers(kept);
            AppShortcutsPlugin.forget(getContext(), id);
            if (id.equals(activeId())) setActiveId(null);
            if (id.equals(prefs().getString(KEY_DEFAULT, null))) prefs().edit().remove(KEY_DEFAULT).apply();
            call.resolve();
        } catch (JSONException e) {
            call.reject("could not remove that server");
        }
    }

    private void clearSavedAccount(String origin, String key) {
        android.webkit.WebView cleanup = new android.webkit.WebView(getContext());
        cleanup.getSettings().setJavaScriptEnabled(true);
        cleanup.getSettings().setDomStorageEnabled(true);
        final boolean[] finished = { false };
        Runnable finish = () -> {
            if (!finished[0]) { finished[0] = true; cleanup.stopLoading(); cleanup.destroy(); }
        };
        cleanup.setWebViewClient(new android.webkit.WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(android.webkit.WebView view, android.webkit.WebResourceRequest request) {
                return !origin.equals(originKey(request.getUrl()));
            }
            // Unhandled, a dead renderer here would take the app down with it.
            @Override public boolean onRenderProcessGone(android.webkit.WebView view, android.webkit.RenderProcessGoneDetail detail) {
                finish.run();
                return true;
            }
            @Override public void onPageFinished(android.webkit.WebView view, String url) {
                if (finished[0] || !origin.equals(originKey(Uri.parse(url)))) return;
                String script = "(() => { const key = " + JSONObject.quote(key) + "; "
                    + "const raw = localStorage.getItem(key); localStorage.removeItem(key); "
                    + "try { return JSON.parse(raw || 'null')?.token || ''; } catch (_) { return ''; } })()";
                view.evaluateJavascript(script, value -> {
                    if (finished[0]) return;
                    try {
                        String token = new JSONArray("[" + value + "]").optString(0);
                        if (!token.isEmpty()) new Thread(() -> revokeRemovedSession(origin, token)).start();
                    } catch (JSONException ignored) { }
                    finish.run();
                });
            }
        });
        cleanup.loadUrl(origin + "/api/health");
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(finish, 12000);
    }

    private void revokeRemovedSession(String origin, String token) {
        HttpURLConnection connection = null;
        try {
            connection = InstanceRequest.open(origin + "/api/auth/logout", false);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(10000);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Authorization", "Bearer " + token);
            connection.getResponseCode();
        } catch (java.io.IOException ignored) { }
        finally { if (connection != null) connection.disconnect(); }
    }

    @PluginMethod
    public void rename(PluginCall call) {
        if (!fromPicker(call)) return;
        String id = call.getString("id");
        String name = call.getString("name");
        if (id == null || name == null || name.trim().isEmpty()) {
            call.reject("id and a non-empty name are required");
            return;
        }
        try {
            JSONArray all = servers();
            for (int i = 0; i < all.length(); i++) {
                JSONObject entry = all.getJSONObject(i);
                if (entry.getString("id").equals(id)) entry.put("name", name.trim());
            }
            saveServers(all);
            call.resolve();
        } catch (JSONException e) {
            call.reject("could not rename that server");
        }
    }

    /**
     * Paints the chrome the webview does not cover to match the page.
     *
     * The DayNight resources only get this right while the user is on "match
     * device"; pinning a theme is a page-level choice the system knows nothing
     * about. The page passes its own resolved color so the shade is defined in
     * exactly one place.
     */
    @PluginMethod
    public void setTheme(PluginCall call) {
        final boolean dark = "dark".equals(call.getString("theme"));
        final int color;
        try {
            color = Color.parseColor(call.getString("color", dark ? "#131417" : "#ffffff"));
        } catch (IllegalArgumentException e) {
            call.reject("not a color");
            return;
        }
        // Kept for the next launch into this entry, which otherwise starts on
        // the system's light/dark until the page reports a theme pinned the
        // other way. Not the picker's (no server.url): its colours are its own.
        String active = activeId();
        boolean picker = bridge.getConfig().getServerUrl() == null;
        if (picker) pickerDark = dark;
        // The page now paints its own colours; the hand-off's are done.
        else handOffTheme.clear();
        if (!picker && active != null)
            prefs().edit().putString(KEY_THEME_ID, active)
                .putBoolean(KEY_THEME_DARK, dark).putInt(KEY_THEME_COLOR, color).apply();
        getActivity().runOnUiThread(() -> paint(getActivity(), getBridge().getWebView(), dark, color));
        call.resolve();
    }

    private static final String KEY_THEME_DARK = "themeDark";
    private static final String KEY_THEME_COLOR = "themeColor";
    /** The entry that reported it: another entry's pinned theme must not replay. As iOS savedTheme(). */
    private static final String KEY_THEME_ID = "themeServerId";

    private static boolean hasSavedTheme(SharedPreferences prefs) {
        String active = prefs.getString(KEY_ACTIVE, null);
        return active != null && prefs.contains(KEY_THEME_COLOR) && active.equals(prefs.getString(KEY_THEME_ID, null));
    }

    /**
     * At startup: the last theme the active entry reported, or the night-mode
     * resource before any, for another entry, and for the picker.
     */
    static void applySavedTheme(Activity activity, android.webkit.WebView webView, boolean instance) {
        SharedPreferences prefs = prefs(activity);
        Boolean handOff = handOffTheme.darkFor(instance ? prefs.getString(KEY_ACTIVE, null) : null);
        if (handOff != null) {
            paint(activity, webView, handOff, handOff ? SPLASH_DARK : SPLASH_LIGHT);
        } else if (instance && hasSavedTheme(prefs)) {
            paint(activity, webView, prefs.getBoolean(KEY_THEME_DARK, false), prefs.getInt(KEY_THEME_COLOR, Color.BLACK));
        } else {
            // The config's backgroundColor is one fixed shade for both modes.
            webView.setBackgroundColor(androidx.core.content.ContextCompat.getColor(activity, R.color.hasht_window_background));
        }
    }

    private static void paint(Activity activity, android.webkit.WebView webView, boolean dark, int color) {
        Window window = activity.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(color));
        webView.setBackgroundColor(color);
        WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(window, window.getDecorView());
        bars.setAppearanceLightStatusBars(!dark);
        bars.setAppearanceLightNavigationBars(!dark);
    }

    // chat's splash.css --splash-bg, which the picker's hand-off splash copies.
    private static final int SPLASH_DARK = 0xFF141518;
    private static final int SPLASH_LIGHT = 0xFFF7F8F9;
    /** What the picker last painted (its setTheme), in memory only. */
    private static volatile Boolean pickerDark;
    /**
     * Set by a picker connect/add, until that entry reports its theme or changes: the
     * recreated activity paints the splash colour in the picker's light/dark,
     * not the target entry's saved theme, so nothing flashes the other shade
     * before the page's splash. Never saved.
     */
    private static final HandOffTheme handOffTheme = new HandOffTheme();

    /** Entry IDs, not origins: two accounts on one server must not share this override. */
    static final class HandOffTheme {
        private String entryId;
        private Boolean dark;

        synchronized void begin(String entryId, boolean dark) {
            this.entryId = entryId;
            this.dark = dark;
        }

        synchronized Boolean darkFor(String activeId) {
            if (activeId == null || !activeId.equals(entryId)) clear();
            return dark;
        }

        synchronized void clear() {
            entryId = null;
            dark = null;
        }
    }

    private void beginHandOff() {
        Boolean dark = pickerDark;
        if (dark == null) {
            int mode = getContext().getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            dark = mode == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        }
        handOffTheme.begin(activeId(), dark);
        LoadRecovery.quietNextStart();
    }

    static boolean savedThemeDark(Context context, boolean fallback) {
        SharedPreferences prefs = prefs(context);
        Boolean handOff = handOffTheme.darkFor(prefs.getString(KEY_ACTIVE, null));
        if (handOff != null) return handOff;
        return hasSavedTheme(prefs) ? prefs.getBoolean(KEY_THEME_DARK, fallback) : fallback;
    }

    /**
     * Back to the wizard without forgetting anything — sign-out, or an instance
     * that no longer answers and would otherwise leave the app pinned to a dead
     * origin.
     */
    @PluginMethod
    public void reset(PluginCall call) {
        attachmentGeneration.incrementAndGet();
        returnToWizard();
        call.resolve();
    }

    private void returnToWizard() {
        returnToWizard(getActivity());
    }

    static void returnToWizard(android.app.Activity activity) {
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_ACTIVE).apply();
        activity.runOnUiThread(activity::recreate);
    }

    /** Where links leaving the instance open; see LinkOpener. */
    @PluginMethod
    public void getLinkMode(PluginCall call) {
        JSObject result = new JSObject();
        result.put("mode", LinkOpener.mode(getContext()));
        call.resolve(result);
    }

    @PluginMethod
    public void setLinkMode(PluginCall call) {
        String mode = call.getString("mode");
        if (!LinkOpener.IN_APP.equals(mode) && !LinkOpener.SYSTEM.equals(mode)) {
            call.reject("mode must be \"in-app\" or \"system\"");
            return;
        }
        LinkOpener.setMode(getContext(), mode);
        call.resolve();
    }

    /** Rebuilds the bridge against the config the new active server implies. */
    private void restart() {
        getActivity().runOnUiThread(() -> getActivity().recreate());
    }
}

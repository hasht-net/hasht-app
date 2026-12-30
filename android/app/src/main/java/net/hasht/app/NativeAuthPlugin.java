package net.hasht.app;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.activity.result.ActivityResultLauncher;
import androidx.appcompat.app.AlertDialog;
import androidx.browser.auth.AuthTabIntent;
import androidx.browser.customtabs.CustomTabsClient;
import androidx.browser.customtabs.CustomTabsIntent;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Passkey sign-in handed off to the browser.
 *
 * Android WebView can only run WebAuthn for a relying party linked to the app
 * through Digital Asset Links, which no arbitrary self-hosted instance is. The
 * browser can, so the instance's approve page runs there and sends a one-time
 * code back over hasht://auth, which is redeemed here for a session.
 *
 * Opens an Auth Tab where the browser supports one (Chrome 137+), which hands
 * the callback straight back as an activity result. Otherwise a Custom Tab, and
 * the callback arrives as a hasht:// intent; any app can claim that scheme, but
 * the code is useless without the verifier, which never leaves this process.
 *
 * The server side is auth::native in the chat repo; mirrors hasht-desktop's
 * nativeAuth.ts. Two ways in:
 * - signIn(), from the instance's own login screen.
 * - hasht://signin?server=origin, from the web app's settings on this device.
 *   Any page can send that link naming any host, so it never adds or switches
 *   a server until the user confirms and sign-in succeeds. The auth is then
 *   parked for that server and collected by the page via takePendingAuth().
 */
@CapacitorPlugin(name = "NativeAuth")
public class NativeAuthPlugin extends Plugin {

    private static final String SCHEME = "hasht";

    /**
     * Auth for a server the activity is about to load, keyed by server id.
     * Static: loading a server recreates the activity and this plugin with it.
     */
    private static final Map<String, JSObject> pendingAuth = new HashMap<>();

    private interface Outcome {
        void signedIn(JSObject auth);

        void cancelled();

        void failed(String message);
    }

    private static final class Handoff {
        final String base;
        final Outcome outcome;
        final boolean confirmHost;
        /** Register tab and invite from the page; they only shape the browser's form. */
        String invite;
        boolean register;
        /** What the page's Register form already had, so the browser's is filled in. */
        String username;
        String displayName;
        /** Email and birth date, already form-encoded for the URL fragment. */
        String signupFragment;
        String requestId;
        String verifier;
        boolean inBrowser;
        boolean viaAuthTab;
        String browserKey;
        /** What to restore the outcome as if the process dies while the browser is open. */
        String kind;
        String serverId;
        String continuation;
        /** From a previous process: nothing on screen is waiting for it. */
        boolean restored;
        /** When the browser first opened; restoring keeps it, so the TTL can't renew itself. */
        long savedAt;

        Handoff(String base, Outcome outcome, boolean confirmHost) {
            this.base = base;
            this.outcome = outcome;
            this.confirmHost = confirmHost;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private Handoff current;

    @Override
    public void load() {
        bridge.injectScriptBeforeLoad("native/native-auth.js");
        if (getActivity() instanceof MainActivity) installDocumentChannel((MainActivity) getActivity());
        // Before BridgeActivity hands this plugin the launch intent, which may be the callback.
        restore();
    }

    // --- Surviving process death
    //
    // Android may kill the app while the browser is in front. The callback then
    // starts a fresh process, and without the verifier the code is useless. The
    // handoff is kept in private storage (backups are off) for as long as an
    // approval plausibly takes, and dropped as soon as it ends.

    private static final String STATE_PREFS = "net.hasht.app.nativeAuth";
    private static final String KEY_HANDOFF = "handoff";
    private static final long HANDOFF_TTL_MS = 10 * 60 * 1000;
    private static final String KIND_SIGN_IN = "signIn";
    private static final String KIND_LINK = "link";

    private android.content.SharedPreferences state() {
        return getContext().getSharedPreferences(STATE_PREFS, android.content.Context.MODE_PRIVATE);
    }

    private void persist(Handoff handoff) {
        try {
            JSONObject saved = new JSONObject()
                .put("kind", handoff.kind)
                .put("base", handoff.base)
                .put("requestId", handoff.requestId)
                .put("verifier", handoff.verifier)
                .put("confirmHost", handoff.confirmHost)
                .put("viaAuthTab", handoff.viaAuthTab)
                .put("browserKey", handoff.browserKey)
                .put("serverId", handoff.serverId == null ? JSONObject.NULL : handoff.serverId)
                .put("continuation", handoff.continuation == null ? JSONObject.NULL : handoff.continuation)
                .put("savedAt", handoff.savedAt);
            state().edit().putString(KEY_HANDOFF, saved.toString()).commit();
        } catch (org.json.JSONException ignored) {
            // Only lost if the process dies too, and then it reports as interrupted.
        }
    }

    private void forgetPersisted() {
        state().edit().remove(KEY_HANDOFF).apply();
    }

    private void restore() {
        String raw = state().getString(KEY_HANDOFF, null);
        if (raw == null || current != null) return;
        forgetPersisted();
        try {
            JSONObject saved = new JSONObject(raw);
            long savedAt = saved.getLong("savedAt");
            long age = System.currentTimeMillis() - savedAt;
            if (age < 0 || age > HANDOFF_TTL_MS) return;
            String kind = saved.getString("kind");
            String base = saved.getString("base");
            Outcome outcome;
            if (KIND_SIGN_IN.equals(kind)) {
                outcome = restoredSignIn(saved.isNull("serverId") ? null : saved.getString("serverId"));
            } else if (KIND_LINK.equals(kind)) {
                Uri origin = httpsOrigin(base);
                if (origin == null) return;
                outcome = linkOutcome(origin, saved.isNull("continuation") ? "/" : saved.getString("continuation"));
            } else {
                return;
            }
            Handoff handoff = new Handoff(base, outcome, saved.optBoolean("confirmHost"));
            handoff.kind = kind;
            handoff.serverId = saved.isNull("serverId") ? null : saved.getString("serverId");
            handoff.continuation = saved.isNull("continuation") ? null : saved.getString("continuation");
            handoff.requestId = saved.getString("requestId");
            handoff.verifier = saved.getString("verifier");
            handoff.viaAuthTab = saved.optBoolean("viaAuthTab");
            handoff.browserKey = saved.optString("browserKey", null);
            handoff.inBrowser = true;
            handoff.restored = true;
            handoff.savedAt = savedAt;
            current = handoff;
            if (handoff.browserKey != null) registerBrowserResult(handoff);
            // Still in flight: kept until it ends, in case the process goes again.
            persist(handoff);
        } catch (org.json.JSONException ignored) {
            // Unreadable: the callback reports the sign-in as interrupted.
        }
    }

    /** The page that asked is gone; the auth waits for the entry's page to collect it. */
    private Outcome restoredSignIn(String serverId) {
        return new Outcome() {
            @Override
            public void signedIn(JSObject auth) {
                if (serverId == null) return;
                pendingAuth.put(serverId, auth);
                // It may have loaded and asked already, before the exchange finished.
                if (serverId.equals(ServerConfigPlugin.activeServerId(getContext()))) bridge.getWebView().reload();
            }

            @Override
            public void cancelled() {}

            @Override
            public void failed(String message) {
                showMessage(getContext().getString(R.string.signin_failed_title), message);
            }
        };
    }

    private void showInterrupted() {
        main.post(() -> showMessage(getContext().getString(R.string.signin_failed_title),
            getContext().getString(R.string.signin_interrupted)));
    }

    /** BridgeActivity also routes the launch intent through here on a cold start. */
    @Override
    protected void handleOnNewIntent(Intent intent) {
        handleIntent(intent);
    }

    /** A minimized Custom Tab resumes the app without delivering an activity result. */
    @Override
    protected void handleOnResume() {
        final Handoff handoff = current;
        if (handoff == null || !handoff.inBrowser || handoff.viaAuthTab) return;
        main.postDelayed(() -> {
            if (current == handoff && handoff.inBrowser) finish(handoff, h -> h.outcome.cancelled());
        }, 1000);
    }

    // --- From the page

    private void installDocumentChannel(MainActivity activity) {
        MainDocument document = activity.mainDocument();
        String origin = document.launchOrigin;
        if (origin == null || !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return;
        try {
            WebViewCompat.addWebMessageListener(bridge.getWebView(), "hashtNativeAuth", Collections.singleton(origin),
                (view, message, sourceOrigin, isMainFrame, sender) -> {
                    if (!isMainFrame || message.getType() != WebMessageCompat.TYPE_STRING
                        || message.getData() == null || !PluginCallGate.allowsDocument(origin, sourceOrigin.toString())) return;
                    final JSObject request;
                    try {
                        request = new JSObject(message.getData());
                    } catch (org.json.JSONException ignored) {
                        return;
                    }
                    String id = request.getString("id");
                    if (id == null) return;
                    // The reply proxy belongs to this message's JavaScript object, not the latest bridge caller.
                    DocumentReply reply = response -> sender.postMessage(response.put("id", id).toString());
                    long generation = document.generation();
                    if (!document.matches(generation, view.getUrl())) {
                        reply.reject("Sign-in context changed.", "FORBIDDEN");
                        return;
                    }
                    String method = request.getString("method");
                    if ("signIn".equals(method)) {
                        JSObject options = request.getJSObject("options");
                        beginSignIn(options != null ? options : new JSObject(), document, generation, reply);
                    } else if ("takePendingAuth".equals(method)) {
                        takePendingAuth(reply);
                    } else {
                        reply.reject("Unknown native sign-in method.", "UNIMPLEMENTED");
                    }
                });
        } catch (IllegalArgumentException ignored) {
            // No legacy transport can authenticate the calling document.
        }
    }

    private interface DocumentReply {
        void send(JSObject response);

        default void resolve(JSObject result) { send(new JSObject().put("data", result)); }

        default void reject(String message, String code) {
            send(new JSObject().put("error", new JSObject().put("message", message).put("code", code)));
        }
    }

    @PluginMethod
    public void signIn(PluginCall call) {
        call.reject("A document-bound native sign-in channel is required.", "FORBIDDEN");
    }

    @PluginMethod
    public void takePendingAuth(PluginCall call) {
        call.reject("A document-bound native sign-in channel is required.", "FORBIDDEN");
    }

    private void beginSignIn(JSObject options, MainDocument document, long generation, DocumentReply reply) {
        JSONObject active = ServerConfigPlugin.activeServer(getContext());
        if (active == null) {
            reply.reject("No server is selected.", "FORBIDDEN");
            return;
        }
        String initiatingServerId = active.optString("id");
        String base = active.optString("url");
        if (!hasLaunchServer(initiatingServerId)) {
            reply.reject("Sign-in context changed.", "FORBIDDEN");
            return;
        }
        String invite = options.getString("invite");
        final String validInvite = invite != null && invite.matches("[A-Za-z0-9]{1,32}") ? invite : null;
        final boolean register = Boolean.TRUE.equals(options.getBool("register"));
        final String username = prefillName(options.getString("username"));
        final String displayName = prefillName(options.getString("displayName"));
        final String fragment = register
            ? signupFragment(
                prefillEmail(options.getString("email")),
                prefillBirthday(options.getString("birthday")),
                prefillVisibility(options.getString("birthdayVisibility")))
            : null;
        // The user just tapped Sign in on this server's own page: nothing to confirm.
        run(base, false, handoff -> {
            handoff.kind = KIND_SIGN_IN;
            handoff.serverId = initiatingServerId;
            handoff.invite = validInvite;
            handoff.register = register;
            handoff.username = username;
            handoff.displayName = displayName;
            handoff.signupFragment = fragment;
        }, new Outcome() {
            @Override
            public void signedIn(JSObject auth) {
                if (!initiatingServerId.equals(ServerConfigPlugin.activeServerId(getContext()))
                    || !hasLaunchServer(initiatingServerId)
                    || document.generation() != generation
                    || !document.matches(generation, bridge.getWebView().getUrl())) {
                    reply.reject("Sign-in context changed.", "FORBIDDEN");
                    return;
                }
                JSObject result = new JSObject();
                result.put("auth", auth);
                reply.resolve(result);
            }

            @Override
            public void cancelled() {
                reply.reject("Sign-in cancelled.", "cancelled");
            }

            @Override
            public void failed(String message) {
                reply.reject(message, "FAILED");
            }
        });
    }

    static void forgetAccount(String id) { pendingAuth.remove(id); }

    private void takePendingAuth(DocumentReply reply) {
        JSONObject active = ServerConfigPlugin.activeServer(getContext());
        if (active == null || !hasLaunchServer(active.optString("id")) || !PluginCallGate.allowsDocument(
            active.optString("url"), bridge.getWebView().getUrl())) {
            reply.reject("Sign-in context changed.", "FORBIDDEN");
            return;
        }
        JSObject auth = pendingAuth.remove(active.optString("id"));
        JSObject result = new JSObject();
        result.put("auth", auth != null ? auth : JSONObject.NULL);
        reply.resolve(result);
    }

    private boolean hasLaunchServer(String serverId) {
        if (!(getActivity() instanceof MainActivity) || serverId.isEmpty()) return false;
        JSONObject launchEntry = ((MainActivity) getActivity()).launchEntry();
        return launchEntry != null && serverId.equals(launchEntry.optString("id"));
    }

    // --- Deep links

    private void handleIntent(Intent intent) {
        Uri data = intent == null ? null : intent.getData();
        if (data == null || !SCHEME.equals(data.getScheme())) return;
        // Only its own hosts: hasht://open is ServerConfig's.
        if ("auth".equals(data.getHost())) {
            // Consumed: recreate() reuses this intent, and must not replay it.
            intent.setData(null);
            if (!onCallback(data) && current == null && data.getQueryParameter("code") != null) showInterrupted();
        } else if ("signin".equals(data.getHost())) {
            intent.setData(null);
            onSignInLink(data);
        }
    }

    private void onSignInLink(Uri link) {
        final Uri origin = httpsOrigin(link.getQueryParameter("server"));
        if (origin == null) return;
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            showMessage(getContext().getString(R.string.signin_failed_title),
                getContext().getString(R.string.signin_webview_update_required));
            return;
        }
        final String path = DeepLinks.continuationPath(link.getQueryParameter("path"));
        run(origin.toString(), true, handoff -> {
            handoff.kind = KIND_LINK;
            handoff.continuation = path;
            if (path.startsWith("/invite/")) handoff.invite = path.substring(8);
        }, linkOutcome(origin, path));
    }

    private Outcome linkOutcome(Uri origin, String path) {
        return new Outcome() {
            @Override
            public void signedIn(JSObject auth) {
                auth.put("continuation_path", path);
                adopt(auth, origin);
            }

            @Override
            public void cancelled() {}

            @Override
            public void failed(String message) {
                showMessage(getContext().getString(R.string.signin_failed_title), message);
            }
        };
    }

    /** A browser handoff creates an account without replacing a saved one. */
    private void adopt(JSObject auth, Uri origin) {
        new Thread(() -> {
            String fetched = ServerConfigPlugin.fetchName(origin.toString());
            String name = fetched != null ? fetched : origin.getHost();
            CallGuard.confirmLeave(getActivity(), name, () -> {
                try {
                    String serverId = ServerConfigPlugin.addAndActivate(getContext(), origin.toString(), name);
                    pendingAuth.put(serverId, auth);
                    getActivity().recreate();
                } catch (Exception e) {
                    showMessage(getContext().getString(R.string.signin_failed_title), "Couldn't add that server.");
                }
            }, () -> {
                // Staying in the call: the sign-in still happened, so the account
                // is added for later instead of throwing the session away.
                String before = ServerConfigPlugin.activeServerId(getContext());
                try {
                    String serverId = ServerConfigPlugin.addAndActivate(getContext(), origin.toString(), name);
                    pendingAuth.put(serverId, auth);
                } catch (Exception ignored) {
                    // Then it's simply not added.
                }
                if (before != null) ServerConfigPlugin.activate(getContext(), before);
            });
        }).start();
    }

    /** https only, reduced to its origin: the link's sender is untrusted. */
    private static Uri httpsOrigin(String raw) {
        if (raw == null) return null;
        Uri url = Uri.parse(raw);
        if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null || url.getHost().isEmpty()) {
            return null;
        }
        String port = url.getPort() == -1 ? "" : ":" + url.getPort();
        return Uri.parse("https://" + url.getHost() + port);
    }

    // --- The handoff

    private void run(String base, boolean confirmHost, Report setup, Outcome outcome) {
        main.post(() -> prepare(base, confirmHost, setup, outcome));
    }

    private void prepare(String base, boolean confirmHost, Report setup, Outcome outcome) {
        if (getActivity().isFinishing() || getActivity().isDestroyed()) {
            outcome.cancelled();
            return;
        }
        // An Auth Tab gone with the old process may never report back; a new
        // sign-in the user starts wins over it.
        if (current != null && current.restored) {
            current = null;
            forgetPersisted();
        }
        if (current != null) {
            outcome.failed("A sign-in is already in progress.");
            return;
        }
        final Handoff handoff = new Handoff(base, outcome, confirmHost);
        setup.to(handoff);
        current = handoff;
        if (confirmHost) confirm(handoff);
        else start(handoff);
    }

    private void start(Handoff handoff) {
        new Thread(() -> {
            try {
                handoff.verifier = hex(randomBytes(32));
                JSONObject body = new JSONObject();
                body.put("challenge", hex(sha256(handoff.verifier)));
                body.put("device_label", "Hasht on " + deviceName());

                Response res = post(handoff.base + "/api/auth/native/start", body);
                if (res.status == 404) {
                    finish(handoff, h -> h.outcome.failed(
                        "This server hasn't enabled app sign-in. Ask the admin to turn it on, or sign in with a password."));
                    return;
                }
                JSONObject json = res.status == 200 ? new JSONObject(res.body) : null;
                // match_code is deprecated and ignored: Authorize now asks for a step-up.
                if (json == null || !json.has("request_id")) {
                    finish(handoff, h -> h.outcome.failed("Couldn't start sign-in (" + res.status + ")."));
                    return;
                }
                handoff.requestId = json.getString("request_id");
                main.post(() -> {
                    if (current == handoff && !getActivity().isFinishing() && !getActivity().isDestroyed()) openBrowser(handoff);
                });
            } catch (Exception e) {
                finish(handoff, h -> h.outcome.failed("Couldn't reach that server."));
            }
        }).start();
    }

    /** The confirm a hasht://signin link must never skip: any page can send one naming any host. */
    private void confirm(Handoff handoff) {
        String host = Uri.parse(handoff.base).getHost();
        new AlertDialog.Builder(getActivity())
            .setTitle("Sign in to " + host + "?")
            .setMessage("Your browser will open so you can sign in and approve.")
            .setNegativeButton("Cancel", (dialog, which) -> finish(handoff, h -> h.outcome.cancelled()))
            .setOnCancelListener(dialog -> finish(handoff, h -> h.outcome.cancelled()))
            .setPositiveButton("Continue", (dialog, which) -> start(handoff))
            .show();
    }

    private void openBrowser(Handoff handoff) {
        Uri.Builder builder = Uri.parse(handoff.base).buildUpon()
            .path("/")
            .clearQuery()
            .appendQueryParameter("native_auth", handoff.requestId);
        if (handoff.invite != null) builder.appendQueryParameter("invite", handoff.invite);
        if (handoff.register) builder.appendQueryParameter("register", "1");
        if (handoff.username != null) builder.appendQueryParameter("username", handoff.username);
        if (handoff.displayName != null) builder.appendQueryParameter("display_name", handoff.displayName);
        // Never in the query, which servers log.
        if (handoff.signupFragment != null) builder.encodedFragment(handoff.signupFragment);
        Uri url = builder.build();
        String provider = CustomTabsClient.getPackageName(getContext(), null);
        handoff.inBrowser = true;
        handoff.viaAuthTab = provider != null && CustomTabsClient.isAuthTabSupported(getContext(), provider);
        handoff.browserKey = "native-auth:" + UUID.randomUUID();
        handoff.savedAt = System.currentTimeMillis();
        persist(handoff);
        ActivityResultLauncher<Intent> launcher = null;
        try {
            launcher = registerBrowserResult(handoff);
            if (handoff.viaAuthTab) {
                AuthTabIntent tab = new AuthTabIntent.Builder().build();
                tab.intent.setPackage(provider);
                tab.launch(launcher, url, SCHEME);
            } else {
                CustomTabsIntent tab = new CustomTabsIntent.Builder().build();
                if (provider != null) tab.intent.setPackage(provider);
                launcher.launch(tab.intent.setData(url));
            }
        } catch (RuntimeException e) {
            if (launcher != null) launcher.unregister();
            finish(handoff, h -> h.outcome.failed(e instanceof ActivityNotFoundException
                ? "No browser is available to sign in with." : "Could not open sign-in."));
        }
    }

    private ActivityResultLauncher<Intent> registerBrowserResult(Handoff handoff) {
        return BrowserResultLauncher.register(getActivity(), handoff.browserKey, result -> {
            if (handoff.viaAuthTab) {
                Intent data = result.getData();
                onAuthTabResult(handoff, result.getResultCode(), data != null ? data.getData() : null);
            } else {
                main.postDelayed(() -> {
                    if (current == handoff && handoff.inBrowser) finish(handoff, h -> h.outcome.cancelled());
                }, 1000);
            }
        });
    }

    private void onAuthTabResult(Handoff handoff, int resultCode, Uri uri) {
        if (current != handoff || !handoff.inBrowser) return;
        if (resultCode == AuthTabIntent.RESULT_OK && uri != null) {
            if (!onCallback(uri)) {
                finish(handoff, h -> h.outcome.failed("That sign-in didn't complete. Try again."));
            }
        } else {
            finish(handoff, h -> h.outcome.cancelled());
        }
    }

    /**
     * Redeems a hasht://auth callback. Returns false for anything this
     * handoff isn't waiting for, so a stray or forged link is a no-op.
     */
    private boolean onCallback(Uri callback) {
        final Handoff handoff = current;
        final String code = callback.getQueryParameter("code");
        if (handoff != null && handoff.requestId != null
            && handoff.requestId.equals(callback.getQueryParameter("request_id"))
            && "1".equals(callback.getQueryParameter("cancelled"))) {
            finish(handoff, h -> h.outcome.cancelled());
            return true;
        }
        if (handoff == null || handoff.requestId == null || code == null
            || !handoff.requestId.equals(callback.getQueryParameter("request_id"))) {
            return false;
        }
        handoff.inBrowser = false;
        new Thread(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("request_id", handoff.requestId);
                body.put("code", code);
                body.put("verifier", handoff.verifier);
                Response res = post(handoff.base + "/api/auth/native/exchange", body);
                if (res.status != 200) throw new Exception("exchange returned " + res.status);
                JSObject auth = new JSObject(res.body);
                finish(handoff, h -> h.outcome.signedIn(auth));
            } catch (Exception e) {
                finish(handoff, h -> h.outcome.failed("That sign-in didn't work. Try again from the app."));
            }
        }).start();
        return true;
    }

    /** What the backend accepts for a name (trimmed, 1-255 chars), minus control characters. */
    static String prefillName(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.length() > 255) return null;
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) return null;
        }
        return trimmed;
    }

    static String prefillEmail(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (trimmed.length() < 3 || trimmed.length() > 254 || trimmed.indexOf('@') < 0) return null;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isISOControl(c) || Character.isWhitespace(c)) return null;
        }
        return trimmed;
    }

    /** A real calendar date written YYYY-MM-DD. java.time needs API 26. */
    static String prefillBirthday(String value) {
        if (value == null || !value.matches("\\d{4}-\\d{2}-\\d{2}")) return null;
        int year = Integer.parseInt(value.substring(0, 4));
        int month = Integer.parseInt(value.substring(5, 7));
        int day = Integer.parseInt(value.substring(8, 10));
        java.util.GregorianCalendar calendar = new java.util.GregorianCalendar();
        if (month < 1 || month > 12 || day < 1) return null;
        calendar.clear();
        calendar.set(year, month - 1, 1);
        return day <= calendar.getActualMaximum(java.util.Calendar.DAY_OF_MONTH) ? value : null;
    }

    static String prefillVisibility(String value) {
        return "full".equals(value) || "month_day".equals(value) || "hidden".equals(value) ? value : null;
    }

    /**
     * Email and birth date for the browser's Register form, form-encoded like
     * URLSearchParams for the URL fragment: it never reaches a server or proxy
     * log, and the page clears it once read. Null when there's nothing.
     */
    static String signupFragment(String email, String birthday, String visibility) {
        StringBuilder out = new StringBuilder();
        String[][] pairs = {{"email", email}, {"birthday", birthday}, {"birthday_visibility", visibility}};
        for (String[] pair : pairs) {
            if (pair[1] == null) continue;
            if (out.length() > 0) out.append('&');
            try {
                out.append(pair[0]).append('=').append(java.net.URLEncoder.encode(pair[1], "UTF-8"));
            } catch (java.io.UnsupportedEncodingException e) {
                return null; // UTF-8 is always supported.
            }
        }
        return out.length() == 0 ? null : out.toString();
    }

    private interface Report {
        void to(Handoff handoff);
    }

    /** Ends the handoff once, on the main thread. */
    private void finish(Handoff handoff, Report report) {
        main.post(() -> {
            if (current != handoff) return;
            current = null;
            forgetPersisted();
            report.to(handoff);
        });
    }

    // --- Plumbing

    private void showMessage(String title, String message) {
        if (getActivity().isFinishing() || getActivity().isDestroyed()) return;
        new AlertDialog.Builder(getActivity())
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show();
    }

    private static String deviceName() {
        String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER;
        String model = Build.MODEL == null ? "Android" : Build.MODEL;
        if (maker.isEmpty() || model.toLowerCase(Locale.ROOT).startsWith(maker.toLowerCase(Locale.ROOT))) {
            return model;
        }
        return Character.toUpperCase(maker.charAt(0)) + maker.substring(1) + " " + model;
    }

    private static final class Response {
        final int status;
        final String body;

        Response(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static Response post(String url, JSONObject body) throws Exception {
        HttpURLConnection connection = InstanceRequest.open(url, false);
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(15000);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        try {
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            InputStream stream = status < 400 ? connection.getInputStream() : connection.getErrorStream();
            StringBuilder text = new StringBuilder();
            if (stream != null) {
                try (BufferedReader reader =
                         new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    for (String line; (line = reader.readLine()) != null; ) text.append(line);
                }
            }
            return new Response(status, text.toString());
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] randomBytes(int count) {
        byte[] bytes = new byte[count];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    private static byte[] sha256(String text) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b));
        return out.toString();
    }
}

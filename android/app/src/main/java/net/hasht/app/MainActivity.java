package net.hasht.app;

import android.webkit.WebView;

import androidx.activity.OnBackPressedCallback;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    private LoadRecovery loadRecovery;
    private final android.os.Handler backHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    @Override
    protected void load() {
        android.webkit.WebView webView = findViewById(com.getcapacitor.android.R.id.webview);
        org.json.JSONObject entry = ServerConfigPlugin.activeServer(this);
        if (entry != null) exposeAccount(webView, new AccountContext(this, entry));
        super.load();
    }

    /**
     * For native/account-session.js, and only on the instance's origin: a
     * JavaScript interface would hand every frame and every page the webview
     * reaches this account's id and storage keys. Added before super.load(),
     * so it runs ahead of Capacitor's document-start script that carries
     * account-session.js (scripts run in the order they were added).
     */
    private void exposeAccount(android.webkit.WebView webView, AccountContext account) {
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(webView, account.script(),
                    java.util.Collections.singleton(account.origin));
                return;
            } catch (IllegalArgumentException invalidOrigin) {
                // Falls back to the interface, which checks the page's origin itself.
            }
        }
        webView.addJavascriptInterface(new GuardedAccount(webView, account), "HashtAccount");
    }

    static final class AccountContext {
        final String origin;
        final String id;
        final String storageKey;
        final String removedKeys;

        AccountContext(android.content.Context context, org.json.JSONObject entry) {
            origin = ServerConfigPlugin.originKey(android.net.Uri.parse(entry.optString("url")));
            id = entry.optString("id");
            removedKeys = ServerConfigPlugin.removedStorageKeys(context, origin);
            storageKey = entry.optBoolean("legacySession") ? "chat_auth" : "hasht.account." + id + ".auth";
        }

        /** The same getters the JavaScript interface had, so account-session.js reads either. */
        String script() {
            String q = org.json.JSONObject.quote(origin);
            return "(function () {"
                + "var v = {origin: " + q + ", id: " + org.json.JSONObject.quote(id)
                + ", key: " + org.json.JSONObject.quote(storageKey)
                + ", removed: " + org.json.JSONObject.quote(removedKeys) + "};"
                + "if (location.origin !== v.origin) return;"
                + "Object.defineProperty(window, 'HashtAccount', {value: Object.freeze({"
                + "getOrigin: function () { return v.origin; },"
                + "getAccountID: function () { return v.id; },"
                + "getStorageKey: function () { return v.key; },"
                + "getRemovedStorageKeys: function () { return v.removed; }"
                + "})});"
                + "})();";
        }
    }

    /**
     * WebViews without document-start scripts. An interface can't tell which
     * frame calls it, so this answers only while the main frame is on the
     * instance; account-session.js checks its own frame's origin.
     */
    public static final class GuardedAccount {
        private final android.webkit.WebView webView;
        private final AccountContext account;

        GuardedAccount(android.webkit.WebView webView, AccountContext account) {
            this.webView = webView;
            this.account = account;
        }

        private boolean onInstance() {
            java.util.concurrent.FutureTask<String> url = new java.util.concurrent.FutureTask<>(webView::getUrl);
            webView.post(url);
            try {
                String current = url.get(1, java.util.concurrent.TimeUnit.SECONDS);
                return current != null && account.origin.equals(ServerConfigPlugin.originKey(android.net.Uri.parse(current)));
            } catch (Exception e) {
                return false;
            }
        }

        @android.webkit.JavascriptInterface public String getRemovedStorageKeys() { return onInstance() ? account.removedKeys : "[]"; }
        @android.webkit.JavascriptInterface public String getOrigin() { return onInstance() ? account.origin : ""; }
        @android.webkit.JavascriptInterface public String getAccountID() { return onInstance() ? account.id : ""; }
        @android.webkit.JavascriptInterface public String getStorageKey() { return onInstance() ? account.storageKey : ""; }
    }

    @Override
    public void onCreate(android.os.Bundle savedInstanceState) {
        // Before super: BridgeActivity builds the bridge from `config` during
        // onCreate, and the active server has to be in it by then for Capacitor
        // to treat that origin as the app and inject the bridge into it.
        NativePushPlugin.prepareLaunch(this);
        ShareTargetPlugin.prepareLaunch(this, getIntent(), savedInstanceState != null);
        AppShortcutsPlugin.prepareLaunch(this);
        config = ServerConfigPlugin.runtimeConfig(this);
        registerPlugin(ServerConfigPlugin.class);
        registerPlugin(CallSessionPlugin.class);
        registerPlugin(ScreenSharePlugin.class);
        registerPlugin(NativeAuthPlugin.class);
        registerPlugin(NativePushPlugin.class);
        registerPlugin(ShareTargetPlugin.class);
        registerPlugin(AppShortcutsPlugin.class);
        registerPlugin(NativeSpeechPlugin.class);
        registerPlugin(ScreenAwakePlugin.class);
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            // Let the system splash leave on the first frame; the web app owns loading.
            androidx.core.splashscreen.SplashScreen.installSplashScreen(this);
        }
        super.onCreate(savedInstanceState);
        ServerConfigPlugin.applySavedTheme(this, getBridge().getWebView());
        KeyboardDismissAnimation.install(getWindow().getDecorView(), getBridge().getWebView());
        loadRecovery = new LoadRecovery(this, getBridge().getWebView());
        getBridge().setWebViewClient(new HashtWebViewClient(getBridge(), loadRecovery));
        loadRecovery.started(getBridge().getAppUrl());
        loadRecovery.finished(getBridge().getAppUrl());

        // The App plugin's own back handler is off (capacitor.config.ts); it
        // swallowed back with no history, which left users stuck on the picker.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (loadRecovery.handleBack()) return;
                WebView webView = getBridge().getWebView();
                final boolean[] settled = { false };
                Runnable fallThrough = () -> {
                    if (settled[0]) return;
                    settled[0] = true;
                    if (webView.canGoBack()) {
                        webView.goBack();
                    } else {
                        // Leave like any other app, but keep the process: finish()
                        // would drop a live call's webview.
                        moveTaskToBack(true);
                    }
                };
                // A hung renderer never answers, and back must still work.
                backHandler.postDelayed(fallThrough, 300);
                webView.evaluateJavascript(DISMISS_TOP_LAYER, handled -> {
                    if (settled[0]) return;
                    backHandler.removeCallbacks(fallThrough);
                    if ("true".equals(handled)) settled[0] = true;
                    else fallThrough.run();
                });
            }
        });
    }

    /**
     * Back closes whatever the page has open first, the way Escape does on
     * desktop. The frontend cancels an Escape it acted on, so that is the
     * signal; a page that ignores it (the picker, an older instance) falls
     * through to history and then leaving.
     */
    private static final String DISMISS_TOP_LAYER =
        "(function () {"
            + "var e = new KeyboardEvent('keydown', {key: 'Escape', code: 'Escape',"
            + " keyCode: 27, bubbles: true, cancelable: true});"
            + "(document.activeElement || document.body || document).dispatchEvent(e);"
            + "return e.defaultPrevented;"
            + "})()";

    @Override
    public void onDestroy() {
        if (loadRecovery != null) loadRecovery.destroy();
        backHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    /** Whether the app is on screen; pushes for the instance shown are skipped. */
    private static volatile boolean visible;

    static boolean isVisible() {
        return visible;
    }

    @Override
    public void onStart() {
        super.onStart();
        visible = true;
    }

    @Override
    public void onStop() {
        super.onStop();
        visible = false;
    }
}

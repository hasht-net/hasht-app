package net.hasht.app;

import android.webkit.WebView;

import androidx.activity.OnBackPressedCallback;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    private LoadRecovery loadRecovery;
    private final android.os.Handler backHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    /**
     * The active entry this activity is built for, read once in onCreate:
     * switching servers recreates the activity, so it can't change under it.
     */
    private org.json.JSONObject launchEntry;
    private String launchOrigin;
    /** Whether the tap-highlight style runs at document start; else HashtWebViewClient adds it. */
    private boolean tapStyleAtStart;

    org.json.JSONObject launchEntry() {
        return launchEntry;
    }

    @Override
    protected void load() {
        android.webkit.WebView webView = findViewById(com.getcapacitor.android.R.id.webview);
        if (launchEntry != null) exposeAccount(webView, new AccountContext(this, launchEntry));
        tapStyleAtStart = addDocumentStartScript(webView, NO_TAP_HIGHLIGHT, "*");
        if (launchOrigin != null) signalAppReady(webView, launchOrigin);
        super.load();
    }

    /** False where this WebView has no document-start scripts, or rejects the origin rule. */
    private static boolean addDocumentStartScript(android.webkit.WebView webView, String script, String origin) {
        if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) return false;
        try {
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(webView, script, java.util.Collections.singleton(origin));
            return true;
        } catch (IllegalArgumentException invalidOrigin) {
            return false;
        }
    }

    /**
     * The frontend is remote, so its stylesheet can't be changed from here.
     * Without this Chromium paints a hard blue rectangle over whatever is
     * tapped, which reads as a web page rather than an app. At document start
     * it applies before first paint, once per page; the HTML parser may not
     * have made the root element yet.
     */
    static final String NO_TAP_HIGHLIGHT =
        "(function(){if(document.getElementById('hasht-no-tap-highlight'))return;"
            + "var s=document.createElement('style');s.id='hasht-no-tap-highlight';"
            + "s.textContent='*{-webkit-tap-highlight-color:transparent}';"
            + "var add=function(){(document.head||document.documentElement).appendChild(s);};"
            + "if(document.documentElement)add();"
            + "else new MutationObserver(function(r,o){if(document.documentElement){o.disconnect();add();}})"
            + ".observe(document,{childList:true});})();";

    /**
     * Tells LoadRecovery the moment the instance's #app mounts, so it needn't
     * wait for its next poll (still the fallback, as on WebViews without these
     * features). Scoped to the instance's origin; main frame only.
     */
    private void signalAppReady(android.webkit.WebView webView, String origin) {
        if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.WEB_MESSAGE_LISTENER)) return;
        try {
            androidx.webkit.WebViewCompat.addWebMessageListener(webView, "hashtAppReady", java.util.Collections.singleton(origin),
                (view, message, sourceOrigin, isMainFrame, reply) -> {
                    if (isMainFrame && loadRecovery != null) loadRecovery.appMounted();
                });
        } catch (IllegalArgumentException invalidOrigin) {
            return;
        }
        addDocumentStartScript(webView, APP_READY, origin);
    }

    private static final String APP_READY =
        "(function(){if(window!==window.top||typeof hashtAppReady==='undefined')return;"
            + "var mounted=function(){var a=document.getElementById('app');return !!(a&&a.childElementCount);};"
            + "var post=function(){try{hashtAppReady.postMessage('mounted');}catch(_){}};"
            + "if(mounted())return post();"
            + "var o=new MutationObserver(function(){if(!mounted())return;o.disconnect();post();});"
            + "o.observe(document,{childList:true,subtree:true});})();";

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
     * frame calls it, so this withholds the account only while the main frame
     * is known to be elsewhere. When that can't be told it answers anyway:
     * account-session.js checks its own frame's origin, and an empty answer
     * would leave the instance reading the shared legacy key.
     */
    public static final class GuardedAccount {
        private static final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        private final android.webkit.WebView webView;
        private final AccountContext account;

        GuardedAccount(android.webkit.WebView webView, AccountContext account) {
            this.webView = webView;
            this.account = account;
        }

        /** Called on WebView's JavaBridge thread, so the main thread is free to answer. */
        private boolean elsewhere() {
            java.util.concurrent.FutureTask<String> url = new java.util.concurrent.FutureTask<>(webView::getUrl);
            main.post(url);
            try {
                String current = url.get(1, java.util.concurrent.TimeUnit.SECONDS);
                return current != null && !account.origin.equals(ServerConfigPlugin.originKey(android.net.Uri.parse(current)));
            } catch (Exception e) {
                return false;
            }
        }

        @android.webkit.JavascriptInterface public String getRemovedStorageKeys() { return elsewhere() ? "[]" : account.removedKeys; }
        @android.webkit.JavascriptInterface public String getOrigin() { return elsewhere() ? "" : account.origin; }
        @android.webkit.JavascriptInterface public String getAccountID() { return elsewhere() ? "" : account.id; }
        @android.webkit.JavascriptInterface public String getStorageKey() { return elsewhere() ? "" : account.storageKey; }
    }

    @Override
    public void onCreate(android.os.Bundle savedInstanceState) {
        getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, MODE_PRIVATE)
            .edit().remove(com.getcapacitor.plugin.WebView.CAP_SERVER_PATH).apply();
        // Before super: BridgeActivity builds the bridge from `config` during
        // onCreate, and the active server has to be in it by then for Capacitor
        // to treat that origin as the app and inject the bridge into it.
        NativePushPlugin.prepareLaunch(this);
        ShareTargetPlugin.prepareLaunch(this, getIntent(), savedInstanceState != null);
        AppShortcutsPlugin.prepareLaunch(this);
        // After the prepareLaunch calls, which may switch the active entry.
        launchEntry = ServerConfigPlugin.activeServer(this);
        launchOrigin = launchEntry == null ? null
            : ServerConfigPlugin.originKey(android.net.Uri.parse(launchEntry.optString("url")));
        config = ServerConfigPlugin.runtimeConfig(this, launchEntry);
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
        PluginCallGate.install(getBridge(), launchOrigin);
        HashtWebChromeClient chrome = new HashtWebChromeClient(getBridge(), launchOrigin);
        getBridge().getWebView().setWebChromeClient(chrome);
        ServerConfigPlugin.applySavedTheme(this, getBridge().getWebView(), getBridge().getConfig().getServerUrl() != null);
        loadRecovery = new LoadRecovery(this, getBridge().getWebView(), launchOrigin);
        getBridge().setWebViewClient(new HashtWebViewClient(getBridge(), loadRecovery, !tapStyleAtStart, chrome));
        if (HashtWebViewClient.holdAfterCrash) {
            HashtWebViewClient.holdAfterCrash = false;
            // Still in this task, before the bridge's first load can commit.
            getBridge().getWebView().stopLoading();
            loadRecovery.crashed(getBridge().getAppUrl());
        } else {
            loadRecovery.started(getBridge().getAppUrl());
            loadRecovery.finished(getBridge().getAppUrl());
        }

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
                // Long enough that a merely busy page still answers first; a
                // late answer after this is ignored, but its Escape still lands.
                backHandler.postDelayed(fallThrough, 1500);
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
        destroyWebView();
        super.onDestroy();
    }

    private boolean webViewDestroyed;

    void destroyWebView() {
        if (webViewDestroyed || getBridge() == null) return;
        webViewDestroyed = true;
        // The WebView, not the foreground service, owns WebRTC capture.
        WebView view = getBridge().getWebView();
        if (view.getParent() instanceof android.view.ViewGroup) {
            ((android.view.ViewGroup) view.getParent()).removeView(view);
        }
        view.removeAllViews();
        view.destroy();
    }

    @Override
    public void onDetachedFromWindow() {
        // The activity explicitly destroys the old WebView after removing it.
        destroyWebView();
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

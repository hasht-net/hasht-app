package net.hasht.app;

import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeWebViewClient;

/**
 * Links that leave the instance open per LinkOpener. Everything else that
 * leaves it (SSO redirects, iframes) loads here, even though allowNavigation
 * is empty so that the bridge stays on the instance (see
 * ServerConfigPlugin.runtimeConfig); Capacitor alone would send those to an
 * external browser.
 */
class HashtWebViewClient extends BridgeWebViewClient {
    private final Bridge bridge;
    private final LoadRecovery recovery;
    /** Only where MainActivity couldn't add the style as a document-start script. */
    private final boolean injectTapStyle;

    private final HashtWebChromeClient chrome;
    private final MainDocument document;

    HashtWebViewClient(Bridge bridge, LoadRecovery recovery, boolean injectTapStyle, HashtWebChromeClient chrome,
                       MainDocument document) {
        super(bridge);
        this.bridge = bridge;
        this.recovery = recovery;
        this.injectTapStyle = injectTapStyle;
        this.chrome = chrome;
        this.document = document;
    }

    @Override
    public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
        document.navigatingTo(url);
        chrome.pageStarted(url);
        super.onPageStarted(view, url, favicon);
        recovery.started(url);
    }

    @Override
    public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
        super.onReceivedHttpError(view, request, response);
        if (request.isForMainFrame() && response.getStatusCode() >= 400)
            recovery.error(request.getUrl().toString(),
                view.getContext().getString(R.string.recovery_http_error, response.getStatusCode()));
    }

    @Override
    public void onReceivedError(WebView view, WebResourceRequest request, android.webkit.WebResourceError error) {
        super.onReceivedError(view, request, error);
        // Aborted loads (stopLoading, a navigation this client took over, a
        // 204) aren't failures. Current WebView drops net::ERR_ABORTED before
        // this callback; it has no constant of its own, so this is belt and braces.
        boolean aborted = error.getErrorCode() == ERROR_UNKNOWN
            && error.getDescription() != null && error.getDescription().toString().contains("ERR_ABORTED");
        if (request.isForMainFrame() && !aborted)
            recovery.error(request.getUrl().toString(), view.getContext().getString(R.string.recovery_unreachable));
    }

    @Override
    public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler, android.net.http.SslError error) {
        super.onReceivedSslError(view, handler, error);
        recovery.error(error.getUrl(), view.getContext().getString(R.string.recovery_insecure));
    }

    /** When the renderer last crashed; a second crash soon after is a loop. */
    private static long lastCrash;
    /**
     * Read once by the next MainActivity: it keeps the instance but waits on
     * the recovery panel instead of loading a page that keeps crashing.
     */
    static boolean holdAfterCrash;

    /**
     * Unhandled, a dead renderer kills the whole app. The WebView can't be
     * reused, so it's taken out and destroyed and the activity is rebuilt
     * around a new one. Any call died with the page, so its foreground
     * service goes now rather than whenever the plugins notice.
     */
    @Override
    public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
        super.onRenderProcessGone(view, detail);
        android.app.Activity activity = bridge.getActivity();
        OngoingCallService.stopScreen(activity);
        OngoingCallService.stopCall(activity);
        recovery.destroy();
        ((MainActivity) activity).destroyWebView();
        // Only real crashes: the system also reclaims a background renderer
        // for memory, and that says nothing about the page.
        if (detail.didCrash()) {
            long now = android.os.SystemClock.elapsedRealtime();
            holdAfterCrash = lastCrash != 0 && now - lastCrash < 15000;
            lastCrash = now;
        }
        androidx.lifecycle.Lifecycle lifecycle = ((androidx.lifecycle.LifecycleOwner) activity).getLifecycle();
        if (lifecycle.getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            activity.recreate();
        } else {
            // In the background nobody is looking; rebuild when the user comes back.
            lifecycle.addObserver(new androidx.lifecycle.DefaultLifecycleObserver() {
                @Override
                public void onStart(androidx.lifecycle.LifecycleOwner owner) {
                    owner.getLifecycle().removeObserver(this);
                    activity.recreate();
                }
            });
        }
        return true;
    }

    // MainActivity.NO_TAP_HIGHLIGHT, for WebViews without document-start scripts.
    @Override
    public void onPageCommitVisible(WebView view, String url) {
        super.onPageCommitVisible(view, url);
        chrome.pageCommitted(url);
        if (injectTapStyle) view.evaluateJavascript(MainActivity.NO_TAP_HIGHLIGHT, null);
    }

    @Override
    public void onPageFinished(WebView view, String url) {
        super.onPageFinished(view, url);
        if (injectTapStyle) view.evaluateJavascript(MainActivity.NO_TAP_HIGHLIGHT, null);
        recovery.finished(url);
    }

    @Override
    public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
        Uri url = request.getUrl();
        String path = url.getPath();
        if (path != null && path.startsWith(ShareTargetPlugin.PATH_PREFIX)
            && "GET".equals(request.getMethod()) && isAppOrigin(url)) {
            return ShareTargetPlugin.serve(url);
        }
        return super.shouldInterceptRequest(view, request);
    }

    private boolean isAppOrigin(Uri url) {
        Uri app = Uri.parse(bridge.getAppUrl());
        return ServerConfigPlugin.originKey(url).equals(ServerConfigPlugin.originKey(app));
    }

    @Override
    public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
        Uri url = request.getUrl();
        if (!LinkOpener.leavesApp(url, Uri.parse(bridge.getAppUrl()))) {
            boolean handled = super.shouldOverrideUrlLoading(view, request);
            if (!handled && request.isForMainFrame()) document.navigatingTo(url.toString());
            return handled;
        }
        // Server-side redirects stay in the webview so an instance can bounce
        // through its own SSO; only a navigation the page started is a "link".
        if (request.isForMainFrame() && !request.isRedirect()) {
            // An invite or message link for a saved server (or the hosted one)
            // opens in that server, not a browser tab.
            com.getcapacitor.PluginHandle handle = bridge.getPlugin("ServerConfig");
            Object plugin = handle == null ? null : handle.getInstance();
            if (plugin instanceof ServerConfigPlugin && ((ServerConfigPlugin) plugin).routeIfOwned(url)) return true;
            LinkOpener.open(bridge.getActivity(), url);
            return true;
        }
        // Not super: Bridge.launchIntent hands any host outside allowNavigation
        // to an external app. The bridge isn't injected there (its origin rules
        // and document-start script are the instance's), and Capacitor's local
        // server refuses its proxy routes on other origins.
        if (request.isForMainFrame()) document.navigatingTo(url.toString());
        return false;
    }
}

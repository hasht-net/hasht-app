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

    HashtWebViewClient(Bridge bridge, LoadRecovery recovery) {
        super(bridge);
        this.bridge = bridge;
        this.recovery = recovery;
    }

    @Override
    public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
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
        // No code to filter for aborted loads (stopLoading, a navigation this
        // client took over, a 204): WebView drops net::ERR_ABORTED before this
        // callback, and has no WebViewClient constant for it.
        if (request.isForMainFrame())
            recovery.error(request.getUrl().toString(), view.getContext().getString(R.string.recovery_unreachable));
    }

    @Override
    public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler, android.net.http.SslError error) {
        super.onReceivedSslError(view, handler, error);
        recovery.error(error.getUrl(), view.getContext().getString(R.string.recovery_insecure));
    }

    /** When the last crash recreated the activity; a second one soon after is a loop. */
    private static long lastCrashRecovery;

    /**
     * Unhandled, a dead renderer kills the whole app. The WebView can't be
     * reused, so the activity is rebuilt around a new one (BridgeActivity
     * destroys the old one on detach). Any call died with the page, so its
     * foreground service goes now rather than whenever the plugins notice.
     */
    @Override
    public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
        super.onRenderProcessGone(view, detail);
        android.app.Activity activity = bridge.getActivity();
        OngoingCallService.stopScreen(activity);
        OngoingCallService.stopCall(activity);
        recovery.destroy();
        long now = android.os.SystemClock.elapsedRealtime();
        boolean looping = lastCrashRecovery != 0 && now - lastCrashRecovery < 15000;
        lastCrashRecovery = now;
        // An instance page that crashes the renderer as soon as it loads would
        // otherwise recreate forever; the picker is local and gets the user out.
        if (looping) ServerConfigPlugin.returnToWizard(activity);
        else activity.recreate();
        return true;
    }

    // The frontend is remote, so its stylesheet can't be changed from here.
    // Without this Chromium paints a hard blue rectangle over whatever is
    // tapped, which reads as a web page rather than an app.
    private static final String NO_TAP_HIGHLIGHT =
        "(function(){if(document.getElementById('hasht-no-tap-highlight'))return;"
            + "var s=document.createElement('style');s.id='hasht-no-tap-highlight';"
            + "s.textContent='*{-webkit-tap-highlight-color:transparent}';"
            + "(document.head||document.documentElement).appendChild(s);})();";

    @Override
    public void onPageCommitVisible(WebView view, String url) {
        super.onPageCommitVisible(view, url);
        view.evaluateJavascript(NO_TAP_HIGHLIGHT, null);
    }

    @Override
    public void onPageFinished(WebView view, String url) {
        super.onPageFinished(view, url);
        view.evaluateJavascript(NO_TAP_HIGHLIGHT, null);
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
        if (!LinkOpener.leavesApp(url, Uri.parse(bridge.getAppUrl()))) return super.shouldOverrideUrlLoading(view, request);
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
        return false;
    }
}

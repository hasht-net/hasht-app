package net.hasht.app;

import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Native escape hatch: it must work even when the remote document has no JavaScript. */
final class LoadRecovery {
    private final MainActivity activity;
    private final WebView webView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LinearLayout panel;
    private final TextView message;
    private final Button retry;
    private String url;
    private int generation;
    private boolean pending;
    private boolean failed;
    /** Static: connect and add recreate the activity, and with it this object. */
    private static volatile boolean quietNext;
    /**
     * For this activity's hand-off load, which onCreate and onPageStarted both
     * report; cleared once it settles, so a Retry shows the panel again.
     */
    private boolean quiet;
    /** The instance this activity was built for, or null on the picker; recreate() changes it. */
    private final String instanceOrigin;
    /** finished() ran for the current load and the poll is waiting for #app. */
    private boolean awaitingMount;

    /**
     * The next load leaves the picker, handing off in the splash colour
     * (ServerConfigPlugin.beginHandOff): no "Connecting…" panel over it. The
     * timeout and errors still apply. As iOS MainViewController.quietNextLoad.
     */
    static void quietNextStart() {
        quietNext = true;
    }

    LoadRecovery(MainActivity activity, WebView webView, String instanceOrigin) {
        quiet = quietNext;
        quietNext = false;
        this.instanceOrigin = instanceOrigin;
        this.activity = activity;
        this.webView = webView;
        panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        int spacing = Math.round(16 * activity.getResources().getDisplayMetrics().density);
        panel.setPadding(spacing, spacing, spacing, spacing);
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(panel, (view, insets) -> {
            androidx.core.graphics.Insets bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars()
                    | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
            panel.setPadding(spacing + bars.left, spacing, spacing + bars.right, spacing + bars.bottom);
            return insets;
        });
        android.content.Context themed = themed(activity);
        panel.setBackgroundColor(androidx.core.content.ContextCompat.getColor(themed, R.color.hasht_window_background));
        message = new TextView(activity);
        message.setTextColor(androidx.core.content.ContextCompat.getColor(themed, R.color.hasht_text));
        panel.addView(message);
        retry = new Button(activity);
        retry.setText(R.string.recovery_retry);
        retry.setOnClickListener(v -> {
            String target = url;
            webView.stopLoading();
            started(target);
            webView.loadUrl(target);
        });
        panel.addView(retry);
        Button servers = new Button(activity);
        servers.setText(R.string.recovery_servers);
        servers.setOnClickListener(v -> returnToServers());
        panel.addView(servers);
        android.widget.FrameLayout.LayoutParams layout = new android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        activity.addContentView(panel, layout);
        androidx.core.view.ViewCompat.requestApplyInsets(panel);
        panel.setVisibility(View.GONE);
    }

    void started(String target) {
        if (target == null || !remote(target)) return;
        url = target;
        pending = true;
        failed = false;
        awaitingMount = false;
        int attempt = ++generation;
        panel.setVisibility(View.GONE);
        if (!quiet) handler.postDelayed(() -> {
            if (attempt != generation || !pending) return;
            message.setText(activity.getString(R.string.recovery_connecting, android.net.Uri.parse(url).getHost()));
            retry.setVisibility(View.GONE);
            panel.setVisibility(View.VISIBLE);
        }, 1500);
        handler.postDelayed(() -> {
            if (attempt == generation && pending) error(url, activity.getString(R.string.recovery_timeout));
        }, 20000);
    }

    /**
     * Resources for the page's last reported light or dark, which can be
     * pinned against the system's; the system's until the page reports one.
     */
    private static android.content.Context themed(android.app.Activity activity) {
        android.content.res.Configuration config = new android.content.res.Configuration(activity.getResources().getConfiguration());
        boolean systemDark = (config.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
            == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        boolean dark = ServerConfigPlugin.savedThemeDark(activity, systemDark);
        if (dark == systemDark) return activity;
        config.uiMode = (config.uiMode & ~android.content.res.Configuration.UI_MODE_NIGHT_MASK)
            | (dark ? android.content.res.Configuration.UI_MODE_NIGHT_YES : android.content.res.Configuration.UI_MODE_NIGHT_NO);
        return activity.createConfigurationContext(config);
    }

    private boolean remote(String target) {
        return instanceOrigin != null
            && (target.startsWith("https://") || target.startsWith("http://"));
    }

    void error(String target, String reason) {
        if (!pending || target == null) return;
        if (!target.equals(url)) {
            // WebView may report the final redirect URL without another start.
            if (!target.equals(webView.getUrl())) return;
            url = target;
        }
        pending = false;
        failed = true;
        quiet = false;
        awaitingMount = false;
        ++generation;
        webView.stopLoading();
        message.setText(activity.getString(R.string.recovery_failed, android.net.Uri.parse(url).getHost(), reason));
        retry.setVisibility(View.VISIBLE);
        panel.setVisibility(View.VISIBLE);
    }

    void finished(String target) {
        if (!pending || target == null || !target.equals(webView.getUrl())) return;
        // Redirect chains do not always produce another onPageStarted callback.
        url = target;
        checkReady(generation);
    }

    private void checkReady(int attempt) {
        checkReady(attempt, true);
    }

    /** `poll`: check again in 250 ms if not ready; the mount signal's one-off check doesn't. */
    private void checkReady(int attempt, boolean poll) {
        if (attempt != generation || !pending) return;
        boolean instancePage = instanceOrigin != null
            && ServerConfigPlugin.originKey(android.net.Uri.parse(url)).equals(instanceOrigin);
        if (poll) awaitingMount = instancePage;
        // An SSO redirect is a real document but does not mount Hasht's Vue root.
        String readiness = instancePage
            ? "!!(document.getElementById('app') && document.getElementById('app').childElementCount)"
            : "document.readyState === 'complete'";
        webView.evaluateJavascript(readiness, ready -> {
                if (attempt != generation || !pending) return;
                String current = webView.getUrl();
                if ("true".equals(ready) && current != null && ServerConfigPlugin.originKey(android.net.Uri.parse(url)).equals(
                    ServerConfigPlugin.originKey(android.net.Uri.parse(current)))) {
                    pending = false;
                    quiet = false;
                    awaitingMount = false;
                    panel.setVisibility(View.GONE);
                    ++generation;
                } else if (poll) handler.postDelayed(() -> checkReady(attempt), 250);
            });
    }

    /**
     * The instance's #app just mounted (MainActivity's document-start signal).
     * Checks now rather than at the next poll, which stays as the fallback. A
     * check, not trust: a message can arrive from the document being replaced.
     */
    void appMounted() {
        if (awaitingMount) checkReady(generation, false);
    }

    /** After repeated renderer crashes: offer Retry and the picker instead of loading again. */
    void crashed(String target) {
        if (target == null || !remote(target)) return;
        url = target;
        pending = false;
        failed = true;
        ++generation;
        message.setText(activity.getString(R.string.recovery_failed, android.net.Uri.parse(url).getHost(),
            activity.getString(R.string.recovery_crashed)));
        retry.setVisibility(View.VISIBLE);
        panel.setVisibility(View.VISIBLE);
    }

    boolean handleBack() {
        if (!pending && !failed) return false;
        returnToServers();
        return true;
    }

    private void returnToServers() {
        ++generation;
        pending = false;
        failed = false;
        webView.stopLoading();
        ServerConfigPlugin.returnToWizard(activity);
    }

    void destroy() {
        awaitingMount = false;
        ++generation;
        handler.removeCallbacksAndMessages(null);
    }
}

package net.hasht.app;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;

import androidx.activity.result.ActivityResult;
import androidx.annotation.Nullable;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebMessagePortCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Screen sharing for the page, which the WebView can't do itself: it has no
 * getDisplayMedia. The shell captures the screen with MediaProjection and
 * sends JPEG frames over a message channel; the page turns them back into a
 * video track and publishes it like any other share.
 *
 * Capture runs under OngoingCallService's mediaProjection type, so it carries
 * on with the app in the background — the point of sharing a screen from a
 * phone is usually to show another app.
 */
@CapacitorPlugin(name = "ScreenShare")
public class ScreenSharePlugin extends Plugin {

    /** Frames the page hasn't acknowledged yet. More than this and it's behind. */
    private static final int MAX_IN_FLIGHT = 2;
    private static final String ACK = "ack";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger inFlight = new AtomicInteger();
    @Nullable private ScreenCapture capture;
    @Nullable private WebMessagePortCompat port;
    @Nullable private String session;
    private boolean starting;

    public static boolean supported() {
        return WebViewFeature.isFeatureSupported(WebViewFeature.CREATE_WEB_MESSAGE_CHANNEL)
            && WebViewFeature.isFeatureSupported(WebViewFeature.POST_WEB_MESSAGE)
            && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_PORT_POST_MESSAGE)
            && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_PORT_SET_MESSAGE_CALLBACK)
            && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER);
    }

    @PluginMethod
    public void available(PluginCall call) {
        JSObject result = new JSObject();
        result.put("available", supported());
        call.resolve(result);
    }

    /**
     * Shows the system consent dialog, then starts capturing. Before resolving,
     * posts the frame port to the page as `hasht-screen-share:<session>`.
     */
    @PluginMethod
    public void start(PluginCall call) {
        String requested = call.getString("session");
        if (requested == null || requested.isEmpty()) {
            call.reject("A session is required", "INVALID");
            return;
        }
        if (!supported()) {
            call.reject("Update Android System WebView to share your screen", "UNAVAILABLE");
            return;
        }
        if (starting || capture != null) {
            call.reject("Already sharing the screen", "BUSY");
            return;
        }
        starting = true;
        MediaProjectionManager manager = getContext().getSystemService(MediaProjectionManager.class);
        startActivityForResult(call, manager.createScreenCaptureIntent(), "consentResult");
    }

    @ActivityCallback
    private void consentResult(PluginCall call, ActivityResult result) {
        if (call == null) {
            starting = false;
            return;
        }
        Intent data = result.getData();
        if (result.getResultCode() != Activity.RESULT_OK || data == null) {
            starting = false;
            call.reject("Screen sharing was cancelled", "CANCELLED");
            return;
        }
        // Android 14 hands out the projection only once the service holds the
        // mediaProjection type, which it takes asynchronously.
        OngoingCallService.startScreen(getContext(), () -> begin(call, result.getResultCode(), data));
    }

    private void begin(PluginCall call, int resultCode, Intent data) {
        starting = false;
        try {
            MediaProjectionManager manager = getContext().getSystemService(MediaProjectionManager.class);
            MediaProjection projection = manager.getMediaProjection(resultCode, data);
            if (projection == null) throw new IllegalStateException("The system refused screen capture");
            String id = call.getString("session");
            openPort(id);
            ScreenCapture next = new ScreenCapture(getContext(), projection,
                call.getInt("width", 1280), call.getInt("height", 720), call.getInt("frameRate", 15),
                new ScreenCapture.Sink() {
                    @Override
                    public boolean frame(byte[] jpeg) {
                        return post(jpeg);
                    }

                    @Override
                    public void stopped() {
                        main.post(() -> ended(id));
                    }
                });
            capture = next;
            session = id;
            next.start();
            JSObject size = new JSObject();
            size.put("width", next.width());
            size.put("height", next.height());
            call.resolve(size);
        } catch (RuntimeException e) {
            finish();
            call.reject(e.getMessage(), "START_FAILED", e);
        }
    }

    @PluginMethod
    public void stop(PluginCall call) {
        finish();
        call.resolve();
    }

    /** The WebView is going away, and the share with it. */
    @Override
    protected void handleOnDestroy() {
        finish();
    }

    /** The system ended the share: the user's "Stop sharing", or another app's projection. */
    private void ended(String id) {
        if (!id.equals(session)) return;
        capture = null;
        finish();
        JSObject data = new JSObject();
        data.put("session", id);
        notifyListeners("stopped", data);
    }

    private void finish() {
        if (capture != null) capture.stop();
        capture = null;
        session = null;
        if (port != null) port.close();
        port = null;
        inFlight.set(0);
        OngoingCallService.stopScreen(getContext());
    }

    private void openPort(String id) {
        WebView webView = getBridge().getWebView();
        Uri page = Uri.parse(webView.getUrl());
        WebMessagePortCompat[] channel = WebViewCompat.createWebMessageChannel(webView);
        port = channel[0];
        inFlight.set(0);
        port.setWebMessageCallback(main, new WebMessagePortCompat.WebMessageCallbackCompat() {
            @Override
            public void onMessage(WebMessagePortCompat source, @Nullable WebMessageCompat message) {
                if (message != null && message.getType() == WebMessageCompat.TYPE_STRING
                    && ACK.equals(message.getData())) {
                    inFlight.updateAndGet(n -> Math.max(0, n - 1));
                }
            }
        });
        // Only the page's own origin can receive the port, so only it sees the screen.
        Uri origin = Uri.parse(page.getScheme() + "://" + page.getEncodedAuthority());
        WebViewCompat.postWebMessage(webView,
            new WebMessageCompat("hasht-screen-share:" + id, new WebMessagePortCompat[] { channel[1] }), origin);
    }

    /** From the capture thread. */
    private boolean post(byte[] jpeg) {
        if (inFlight.get() >= MAX_IN_FLIGHT) return false;
        inFlight.incrementAndGet();
        main.post(() -> {
            if (port == null) return;
            port.postMessage(new WebMessageCompat(jpeg));
        });
        return true;
    }
}

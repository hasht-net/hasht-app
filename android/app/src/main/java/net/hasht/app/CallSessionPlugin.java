package net.hasht.app;

import android.Manifest;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;

import androidx.core.content.ContextCompat;

import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.WebViewListener;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * Lets the frontend tell the shell a call is live, so OngoingCallService can
 * keep the mic open while the app is backgrounded. The frontend owns the call;
 * this only mirrors its lifetime.
 */
@CapacitorPlugin(name = "CallSession")
public class CallSessionPlugin extends Plugin {

    private final Handler main = new Handler(Looper.getMainLooper());
    private CallAudioRoute route;

    @Override
    public void load() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            route = new CallAudioRoute(getContext().getSystemService(AudioManager.class));
        }
        bridge.addWebViewListener(new WebViewListener() {
            /** A new document has no call, and the old one can no longer stop it. */
            @Override
            public void onPageStarted(WebView webView) {
                stopService();
            }
        });
    }

    @PluginMethod
    public void start(PluginCall call) {
        // Android 14 refuses a microphone foreground service without the
        // runtime grant, which the WebView requests when the call opens the mic.
        if (ContextCompat.checkSelfPermission(getContext(), Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            call.reject("Microphone permission not granted", "NO_MIC_PERMISSION");
            return;
        }
        main.post(() -> {
            try {
                OngoingCallService.startCall(getContext(), call.getString("title"));
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) route.start();
                call.resolve();
            } catch (RuntimeException e) {
                // Starting from the background is disallowed on 12+; the page
                // should only call this while the user is looking at it.
                call.reject(e.getMessage(), "START_FAILED", e);
            }
        });
    }

    @PluginMethod
    public void stop(PluginCall call) {
        main.post(() -> {
            stopService();
            call.resolve();
        });
    }

    /** The WebView is going away — switching servers, or the activity dying — and the call with it. */
    @Override
    protected void handleOnDestroy() {
        stopService();
    }

    private void stopService() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) route.stop();
        OngoingCallService.stopCall(getContext());
    }
}

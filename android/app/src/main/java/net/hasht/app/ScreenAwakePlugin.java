package net.hasht.app;

import android.app.Activity;
import android.content.Context;
import android.view.WindowManager;
import android.webkit.WebView;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.WebViewListener;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * Whether the screen stays on while the app is in front.
 *
 * The default leaves it to the system's screen timeout (and, where the phone
 * has it, screen attention), except during a call with video, which stays on
 * as video calling apps do. "calls" keeps it on for voice calls too, and
 * "always" for as long as the app is open. The choice is per device, shared
 * by every saved server.
 *
 * Uses FLAG_KEEP_SCREEN_ON rather than a wake lock: it needs no permission
 * and the system drops it whenever the activity isn't visible.
 *
 * The page reports whether it is in a call; this only decides. A new document
 * starts with no call, so a reload can't leave the screen held on.
 */
@CapacitorPlugin(name = "ScreenAwake")
public class ScreenAwakePlugin extends Plugin {
    static final String SYSTEM = "system";
    static final String CALLS = "calls";
    static final String ALWAYS = "always";

    private static final String KEY_MODE = "screenAwakeMode";

    // UI thread only.
    private boolean inCall;
    private boolean videoInCall;

    static String mode(Context context) {
        String stored = ServerConfigPlugin.prefs(context).getString(KEY_MODE, SYSTEM);
        return CALLS.equals(stored) || ALWAYS.equals(stored) ? stored : SYSTEM;
    }

    @Override
    public void load() {
        bridge.addWebViewListener(new WebViewListener() {
            @Override
            public void onPageStarted(WebView webView) {
                inCall = false;
                videoInCall = false;
                apply();
            }
        });
        onUiThread(this::apply);
    }

    @PluginMethod
    public void getMode(PluginCall call) {
        JSObject result = new JSObject();
        result.put("mode", mode(getContext()));
        call.resolve(result);
    }

    @PluginMethod
    public void setMode(PluginCall call) {
        String mode = call.getString("mode");
        if (!SYSTEM.equals(mode) && !CALLS.equals(mode) && !ALWAYS.equals(mode)) {
            call.reject("mode must be \"system\", \"calls\" or \"always\"");
            return;
        }
        ServerConfigPlugin.prefs(getContext()).edit().putString(KEY_MODE, mode).apply();
        onUiThread(() -> {
            apply();
            call.resolve();
        });
    }

    /** {@code call}: the page is in a call. {@code video}: someone in it has video on. */
    @PluginMethod
    public void setActivity(PluginCall call) {
        boolean active = call.getBoolean("call", false);
        boolean video = active && call.getBoolean("video", false);
        onUiThread(() -> {
            inCall = active;
            videoInCall = video;
            apply();
            call.resolve();
        });
    }

    private void onUiThread(Runnable work) {
        Activity activity = getActivity();
        // Without an activity there is no window to change, only a call to settle.
        if (activity != null) activity.runOnUiThread(work);
        else work.run();
    }

    private void apply() {
        Activity activity = getActivity();
        if (activity == null) return;
        String mode = mode(activity);
        boolean awake = ALWAYS.equals(mode) || (CALLS.equals(mode) ? inCall : videoInCall);
        if (awake) {
            activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }
}

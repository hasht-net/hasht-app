package net.hasht.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import androidx.core.app.NotificationManagerCompat;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.FirebaseApp;
import com.google.firebase.messaging.FirebaseMessaging;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * Native push through the Hasht push relay (`Hasht-net/hasht-push-relay`).
 *
 * The page calls `register`; this gets an FCM token, creates a relay
 * registration and a P-256 keypair for the active instance, and returns the
 * triple the instance's `/api/push/subscribe` takes. The instance then sends
 * ordinary Web Push to the relay, the relay hands ciphertext to FCM, and
 * `HashtMessagingService` decrypts it on the device.
 */
@CapacitorPlugin(
    name = "NativePush",
    permissions = @Permission(alias = "notifications", strings = { Manifest.permission.POST_NOTIFICATIONS })
)
public class NativePushPlugin extends Plugin {
    private static final ExecutorService executor = Executors.newSingleThreadExecutor();
    /** Registration waits on FCM and the relay; reads must still clear meanwhile. */
    private static final ExecutorService network = Executors.newSingleThreadExecutor();
    private static final int TOKEN_TIMEOUT_SECONDS = 20;

    /** A tapped notification's path, waiting for its instance's page to load. */
    private static String pendingTapUrl;

    @Override
    public void load() {
        deliverPendingTap();
        Context context = getContext();
        network.execute(() -> PushRelay.flushDeletes(context));
    }

    @Override
    protected void handleOnResume() {
        PushRelay.retryRefresh(getContext());
    }

    // --- From the page

    @PluginMethod
    public void reconcileReads(PluginCall call) {
        String origin = activeAccountKey(getContext());
        org.json.JSONArray reads = call.getArray("reads", new com.getcapacitor.JSArray());
        executor.execute(() -> {
            try { if (origin != null) PushNotifications.reconcileReads(getContext(), origin, reads); call.resolve(); }
            catch (IllegalStateException failure) { call.reject(failure.getMessage(), "storage", failure); }
        });
    }

    @PluginMethod
    public void openSettings(PluginCall call) {
        getActivity().runOnUiThread(() -> {
            Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getContext().getPackageName()));
            Intent settings = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getContext().getPackageName())
                : details;
            try {
                try {
                    getActivity().startActivity(settings);
                } catch (ActivityNotFoundException missingNotificationSettings) {
                    getActivity().startActivity(details);
                }
                call.resolve();
            } catch (RuntimeException error) {
                call.reject("Couldn't open notification settings.", error);
            }
        });
    }

    @PluginMethod
    public void register(PluginCall call) {
        String relay = call.getString("relayUrl");
        if (relay == null || !relay.startsWith("https://")) {
            call.reject("relayUrl must be an https URL");
            return;
        }
        boolean allowed = Build.VERSION.SDK_INT < 33
            ? NotificationManagerCompat.from(getContext()).areNotificationsEnabled()
            : getPermissionState("notifications") == PermissionState.GRANTED;
        if (!allowed) {
            // `prompt: false` is the page re-checking on load, which must
            // never put a permission dialog in front of the user.
            if (!call.getBoolean("prompt", true) || Build.VERSION.SDK_INT < 33) {
                call.reject("Notifications are turned off for Hasht.", "denied");
                return;
            }
            requestPermissionForAlias("notifications", call, "notificationsPermission");
            return;
        }
        registerWithRelay(call);
    }

    @PermissionCallback
    private void notificationsPermission(PluginCall call) {
        if (getPermissionState("notifications") != PermissionState.GRANTED) {
            call.reject("Notifications are turned off for Hasht.", "denied");
            return;
        }
        registerWithRelay(call);
    }

    private void registerWithRelay(PluginCall call) {
        JSONObject active = ServerConfigPlugin.activeServer(getContext());
        String backendOrigin = active == null ? null : ServerConfigPlugin.originKey(Uri.parse(active.optString("url")));
        String origin = activeAccountKey(getContext());
        if (origin == null) {
            call.reject("NativePush.register must be called from an instance's page");
            return;
        }
        if (FirebaseApp.getApps(getContext()).isEmpty()) {
            // A build without google-services.json; see README, "Push".
            call.reject("This build of Hasht can't receive notifications.", "unavailable");
            return;
        }
        String relay = call.getString("relayUrl");
        Context context = getContext();
        long generation = PushRelay.registrationGeneration(origin);
        network.execute(() -> {
            try {
                String previousToken = PushStore.token(context);
                String token = Tasks.await(FirebaseMessaging.getInstance().getToken(),
                    TOKEN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                PushStore.Registration reg = PushRelay.register(context, origin, relay, token, backendOrigin, previousToken, generation);
                JSObject result = new JSObject();
                result.put("endpoint", reg.endpoint);
                result.put("p256dh", PushStore.b64(reg.publicKey));
                result.put("auth", PushStore.b64(reg.auth));
                call.resolve(result);
            } catch (Exception e) {
                call.reject("Couldn't turn on notifications: " + e.getMessage(), "relay", e);
            }
        });
    }

    @PluginMethod
    public void unregister(PluginCall call) {
        String origin = activeAccountKey(getContext());
        try {
            if (origin != null) unregister(getContext(), origin);
            call.resolve();
        } catch (IllegalStateException failure) {
            call.reject(failure.getMessage(), "storage", failure);
        }
    }

    /** The page read the channel; withdraw what's still in the shade. */
    @PluginMethod
    public void clearChannel(PluginCall call) {
        String tag = call.getString("tag");
        if (tag == null) {
            call.reject("tag is required");
            return;
        }
        String origin = activeAccountKey(getContext());
        long through = call.getData().optLong("through", 0);
        executor.execute(() -> {
            try {
                if (origin != null) PushNotifications.clearChannel(getContext(), origin, tag, through);
                call.resolve();
            } catch (IllegalStateException failure) { call.reject(failure.getMessage(), "storage", failure); }
        });
    }

    @PluginMethod
    public void recoveryNeeded(PluginCall call) {
        String origin = activeAccountKey(getContext());
        recoveryAccountKey = origin;
        String backendOrigin = activeBackendOrigin(getContext());
        executor.execute(() -> {
            try {
                long generation = origin == null ? 0 : PushNotifications.recoveryGeneration(getContext(), origin);
                JSObject result = new JSObject();
                result.put("needed", generation != 0); result.put("generation", generation);
                result.put("origin", backendOrigin); call.resolve(result);
            } catch (IllegalStateException failure) { call.reject(failure.getMessage(), "storage", failure); }
        });
    }

    @PluginMethod
    public void completeRecovery(PluginCall call) {
        String expected = call.getString("origin");
        String origin = activeAccountKey(getContext());
        Long generation = call.getLong("generation");
        boolean matches = origin != null && origin.equals(recoveryAccountKey)
            && activeBackendOrigin(getContext()).equals(expected) && generation != null;
        executor.execute(() -> {
            try {
                if (matches) PushNotifications.completeRecovery(getContext(), origin, generation);
                call.resolve();
            } catch (IllegalStateException failure) { call.reject(failure.getMessage(), "storage", failure); }
        });
    }

    // --- From the shell

    private String recoveryAccountKey;

    /** Relay row, keys and delivered notifications for `origin`. Also sign-out. */
    static void unregister(Context context, String origin) {
        java.util.List<PushStore.Registration> gone;
        synchronized (PushNotifications.class) {
            gone = PushRelay.dropLocal(context, origin);
            PushNotifications.forget(context, origin);
        }
        network.execute(() -> PushRelay.deleteRegistrations(context, gone));
    }

    static String activeBackendOrigin(Context context) {
        JSONObject active = ServerConfigPlugin.activeServer(context);
        return active == null ? null : ServerConfigPlugin.originKey(Uri.parse(active.optString("url")));
    }

    static String activeAccountKey(Context context) {
        JSONObject active = ServerConfigPlugin.activeServer(context);
        return active == null ? null : ServerConfigPlugin.pushKey(active);
    }

    /**
     * Before the bridge is built: a tap on another instance's notification
     * switches to that instance, so the activity comes up on the right origin.
     */
    static void prepareLaunch(Activity activity) {
        Tap tap = readTap(activity, activity.getIntent());
        if (tap != null) tap.apply(activity);
    }

    @Override
    protected void handleOnNewIntent(Intent intent) {
        super.handleOnNewIntent(intent);
        Tap tap = readTap(getContext(), intent);
        if (tap != null && tap.entry != null) {
            // Nothing switches until the user agrees: the page still running
            // would otherwise act for the tapped entry while the prompt is up.
            CallGuard.confirmLeave(getActivity(), ServerConfigPlugin.serverName(getContext(), tap.entry), () -> {
                tap.apply(getContext());
                // The bridge is bound to the old origin; rebuild it on the new one.
                getActivity().recreate();
            });
        } else {
            if (tap != null) tap.apply(getContext());
            deliverPendingTap();
        }
    }

    private static final class Tap {
        /** The entry to switch to; null when the tap is for the active one. */
        final String entry;
        final String url;

        Tap(String entry, String url) {
            this.entry = entry;
            this.url = url;
        }

        void apply(Context context) {
            if (entry != null) ServerConfigPlugin.activate(context, entry);
            pendingTapUrl = url;
        }
    }

    /** Consumes a notification tap from the intent; null if there's none to act on. */
    private static Tap readTap(Context context, Intent intent) {
        Intent payload = ShortcutActivity.take(intent, PushNotifications.ACTION_TAP);
        if (payload == null) return null;
        String origin = payload.getStringExtra(PushNotifications.EXTRA_ORIGIN);
        String url = payload.getStringExtra(PushNotifications.EXTRA_URL);
        if (origin == null || url == null) return null;
        if (origin.equals(activeAccountKey(context))) return new Tap(null, url);
        String id = ServerConfigPlugin.serverIdForPushKey(context, origin);
        if (id == null) return null; // The server was removed since.
        return new Tap(id, url);
    }

    /** Retained, so it reaches the page once it has loaded and listens. */
    private void deliverPendingTap() {
        if (pendingTapUrl == null) return;
        JSObject data = new JSObject();
        data.put("url", pendingTapUrl);
        pendingTapUrl = null;
        notifyListeners("notificationTapped", data, true);
    }
}

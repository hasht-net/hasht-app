package net.hasht.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

/**
 * Keeps the process allowed to record while a call is up and the app is in
 * the background. The call's media lives in the WebView; without a
 * microphone-typed foreground service Android silences the mic shortly after
 * the activity leaves the screen, and the other side hears nothing.
 *
 * A screen share adds the mediaProjection type, which Android 14 requires to
 * be in place before the projection is even created.
 *
 * Holds no media itself — its only job is the foreground state and the
 * ongoing notification that makes the recording visible to the user.
 */
public class OngoingCallService extends Service {

    private static final String EXTRA_TITLE = "title";
    private static final String CHANNEL_ID = "ongoing_call";
    private static final int NOTIFICATION_ID = 1;

    // Main thread only, so plugins post here; `call` is also read elsewhere.
    // Starts always come from a visible activity, which is the only time
    // Android allows them; stops can come from the background, so they adjust
    // the running service directly instead of starting it again.
    private static volatile boolean call;
    private static boolean screen;
    private static String title;
    @Nullable private static OngoingCallService running;
    @Nullable private static Runnable onScreenForeground;

    /** Whether a call session is up. Readable from any thread. */
    public static boolean isCallActive() {
        return call;
    }

    static void startCall(Context context, @Nullable String callTitle) {
        boolean was = call;
        call = true;
        title = callTitle;
        try {
            ContextCompat.startForegroundService(context, new Intent(context, OngoingCallService.class));
        } catch (RuntimeException e) {
            call = was; // A refused start must not read as a live call.
            throw e;
        }
    }

    /** `ready` runs once the service holds the mediaProjection type, unless stopScreen cancels it first. */
    static void startScreen(Context context, Runnable ready) {
        screen = true;
        onScreenForeground = ready;
        ContextCompat.startForegroundService(context, new Intent(context, OngoingCallService.class));
    }

    static void stopCall(Context context) {
        call = false;
        changed(context);
    }

    static void stopScreen(Context context) {
        screen = false;
        onScreenForeground = null;
        changed(context);
    }

    private static void changed(Context context) {
        if (!call && !screen) {
            context.stopService(new Intent(context, OngoingCallService.class));
        } else if (running != null) {
            running.enterForeground();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = this;
    }

    @Override
    public void onDestroy() {
        if (running == this) running = null;
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!call && !screen) {
            // A stop overtook this start; it still has to enter the foreground
            // once, or Android treats the service as never having started.
            // With neither type held, newer versions may refuse that too.
            try {
                enterForeground();
            } catch (RuntimeException ignored) {
                // Stopping regardless.
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        enterForeground();
        Runnable ready = onScreenForeground;
        onScreenForeground = null;
        if (ready != null) ready.run();
        // A call can't be resumed by a restarted service with no WebView behind it.
        return START_NOT_STICKY;
    }

    private void enterForeground() {
        int type = 0;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 14 refuses the microphone type without the runtime grant.
            if (call && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            }
            if (screen) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && screen) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), type);
    }

    /** Swiping the app away ends the WebView, and with it the call. */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        call = false;
        screen = false;
        onScreenForeground = null;
        stopSelf();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            && manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.call_channel_name),
                NotificationManager.IMPORTANCE_LOW));
        }

        Intent open = new Intent(this, MainActivity.class)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER);
        PendingIntent tap = PendingIntent.getActivity(
            this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String heading = title != null && !title.isEmpty()
            ? title
            : getString(call ? R.string.call_notification_title : R.string.screen_notification_title);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_call)
            .setContentTitle(heading)
            .setContentText(getString(screen
                ? R.string.screen_notification_text
                : R.string.call_notification_text))
            .setContentIntent(tap)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build();
    }
}

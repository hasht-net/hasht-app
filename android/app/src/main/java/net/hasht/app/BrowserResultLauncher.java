package net.hasht.app;

import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;

import java.util.concurrent.atomic.AtomicReference;

final class BrowserResultLauncher {
    private BrowserResultLauncher() {}

    static ActivityResultLauncher<Intent> register(
        ComponentActivity activity, String key, ActivityResultCallback<ActivityResult> callback
    ) {
        Handler main = new Handler(Looper.getMainLooper());
        AtomicReference<ActivityResultLauncher<Intent>> launcher = new AtomicReference<>();
        launcher.set(activity.getActivityResultRegistry().register(key, new ActivityResultContracts.StartActivityForResult(), result -> {
            // After the registry consumes the result (including one delivered during register()).
            main.post(() -> {
                launcher.get().unregister();
                if (!activity.isDestroyed()) callback.onActivityResult(result);
            });
        }));
        return launcher.get();
    }
}

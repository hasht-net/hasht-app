package net.hasht.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;

/**
 * Launchers start shortcut intents with CLEAR_TASK, which would rebuild the
 * webview and drop a live call. This forwards into the running task instead,
 * where MainActivity (singleTask) gets it as a new intent. Immutable
 * notification PendingIntents also land here, not on exported MainActivity.
 */
public class ShortcutActivity extends Activity {
    private static final String EXTRA_TOKEN = "net.hasht.app.internal.token";
    private static final InternalActionTokens<Intent> actions = new InternalActionTokens<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent payload = getIntent();
        String action = payload.getAction();
        if (AppShortcutsPlugin.ACTION.equals(action) || PushNotifications.ACTION_TAP.equals(action)) {
            String token = actions.issue(action, payload, SystemClock.elapsedRealtime());
            startActivity(new Intent(this, MainActivity.class).setAction(action)
                .putExtra(EXTRA_TOKEN, token)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        }
        finish();
    }

    static Intent take(Intent forward, String action) {
        if (forward == null || !action.equals(forward.getAction())) return null;
        String token = forward.getStringExtra(EXTRA_TOKEN);
        if (token == null) return null;
        Intent payload = actions.consume(action, token, SystemClock.elapsedRealtime());
        if (payload != null) forward.removeExtra(EXTRA_TOKEN);
        return payload;
    }
}

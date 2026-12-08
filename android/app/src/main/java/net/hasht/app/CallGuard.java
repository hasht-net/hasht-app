package net.hasht.app;

import android.app.Activity;
import android.app.AlertDialog;

/**
 * Switching accounts recreates the activity, and the WebView holding the call
 * goes with it. A tap on a notification, shortcut or link shouldn't end a call
 * without the user saying so.
 */
final class CallGuard {
    private CallGuard() {}

    static void confirmLeave(Activity activity, String targetName, Runnable proceed) {
        confirmLeave(activity, targetName, proceed, null);
    }

    /** `cancel` undoes anything the caller already did toward the switch. */
    static void confirmLeave(Activity activity, String targetName, Runnable proceed, Runnable cancel) {
        activity.runOnUiThread(() -> {
            if (!OngoingCallService.isCallActive() || activity.isFinishing() || activity.isDestroyed()) {
                proceed.run();
                return;
            }
            String name = targetName == null || targetName.isEmpty() ? "another server" : targetName;
            final boolean[] decided = { false };
            new AlertDialog.Builder(activity)
                .setTitle(R.string.call_leave_title)
                .setMessage(activity.getString(R.string.call_leave_message, name))
                .setPositiveButton(R.string.call_leave_confirm, (dialog, which) -> {
                    decided[0] = true;
                    proceed.run();
                })
                .setNegativeButton(R.string.call_leave_cancel, null)
                .setOnDismissListener(dialog -> {
                    if (!decided[0] && cancel != null) cancel.run();
                })
                .show();
        });
    }
}

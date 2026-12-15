package com.luck.applock;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Single entry point for showing the shield.
 *
 * Two independent detectors can notice the same blocked app (UsageStats poller
 * and accessibility event). Without coordination both start BlockedActivity,
 * which causes a second transition and a visible re-focus seconds later.
 */
final class ShieldLauncher {

    private static final long LAUNCH_GRACE_MS = 15_000L;
    private static volatile long sPendingUntilMs;

    private ShieldLauncher() {}

    /** Called when BlockedActivity is actually on screen; releases the gate. */
    static void onShieldShown() {
        sPendingUntilMs = 0L;
    }

    /**
     * @return true when the shield is already showing or was started;
     *         false only when the activity start was rejected.
     */
    static boolean launch(Context context, String blockedPackage) {
        long now = System.currentTimeMillis();
        if (BlockedActivity.isVisible() || now < sPendingUntilMs) {
            return true;
        }
        sPendingUntilMs = now + LAUNCH_GRACE_MS;
        Log.i("LuckLock", "Shield launch pkg=" + blockedPackage);
        Intent intent = new Intent(context, BlockedActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra(BlockedActivity.EXTRA_BLOCKED_PACKAGE, blockedPackage);
        try {
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            // Background-activity-start restrictions can reject this. The
            // caller (monitor) offers a tap-to-open notification fallback.
            // Release the gate so the next detector can retry immediately.
            sPendingUntilMs = 0L;
            Log.w("LuckLock", "Shield launch rejected", e);
            return false;
        }
    }
}

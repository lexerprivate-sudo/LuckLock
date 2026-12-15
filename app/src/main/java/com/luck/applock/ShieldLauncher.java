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

    // Coalesce simultaneous detector calls only. BlockedActivity releases
    // the gate via onShieldShown() as soon as it is on screen, so a short
    // grace is enough — and important: if the system aborts the start
    // (e.g. requested mid-transition; startActivity does not throw), a long
    // grace would suppress every retry while the blocked app stays up.
    // Retries are safe because launch() uses NEW_TASK without CLEAR_TASK:
    // a retry delivers onNewIntent to the existing singleTask shield
    // instead of destroying the instance that is still starting.
    private static final long LAUNCH_GRACE_MS = 5_000L;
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
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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

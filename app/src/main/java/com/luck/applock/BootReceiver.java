package com.luck.applock;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * THE restart-survival piece.
 *
 * AlarmManager alarms do NOT survive a reboot, and a foreground service is
 * not auto-restarted after one. So on BOOT_COMPLETED (and MY_PACKAGE_REPLACED,
 * TIME_SET, TIMEZONE_CHANGED) we:
 *   1. read the persisted wall-clock deadline,
 *   2. if still in the future: re-arm the exact unlock alarm and restart
 *      the monitoring foreground service,
 *   3. if it passed while powered off: expire the lock (off-time counts).
 *
 * Mirrors bePresent's BootCompletedReceiver -> appStateRecovery reconcile.
 *
 * Note: if the user force-stops this app, Android will NOT deliver
 * BOOT_COMPLETED until the user launches the app again — no normal app
 * can override a force-stop.
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        // goAsync(): keep the broadcast alive briefly for the (fast) reconcile.
        final PendingResult pending = goAsync();
        final Context appContext = context.getApplicationContext();
        Thread thread = new Thread(() -> {
            try {
                reconcile(appContext);
            } finally {
                pending.finish();
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    static void reconcile(Context context) {
        long unlockAt = LockStore.unlockAt(context);
        if (unlockAt <= 0L) {
            return; // no lock was ever started
        }
        if (System.currentTimeMillis() >= unlockAt) {
            // Deadline passed while off / before boot completed: expire.
            LockStore.clear(context);
            AlarmScheduler.cancelUnlock(context);
            return;
        }
        // Still locked: alarms were cleared by the reboot — re-arm, and
        // restart monitoring (BOOT_COMPLETED receivers may start FGS;
        // failures are caught in MonitoringStarter and retried later).
        AlarmScheduler.scheduleUnlock(context, unlockAt);
        MonitoringStarter.start(context);
    }
}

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
        boolean unlocked = true;
        if (android.os.Build.VERSION.SDK_INT >= 24) {
            android.os.UserManager um =
                    (android.os.UserManager) context.getSystemService(Context.USER_SERVICE);
            unlocked = um == null || um.isUserUnlocked();
        }
        android.util.Log.i("LuckLock", "BootReceiver action=" + intent.getAction()
                + " userUnlocked=" + unlocked);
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
        android.util.Log.i("LuckLock", "BootReceiver reconcile unlockAt=" + unlockAt);
        if (unlockAt > 0L) {
            if (System.currentTimeMillis() >= unlockAt) {
                // Deadline passed while off / before boot completed: expire.
                LockStore.clear(context);
                AlarmScheduler.cancelUnlock(context);
                AlarmScheduler.cancelMonitorRetry(context);
                MonitoringStarter.cancelMonitorJob(context);
            } else {
                // Still locked: alarms were cleared by the reboot — re-arm them.
                // MonitoringStarter.ensureRunning starts the service now if Android
                // allows it AND arms an exact-alarm retry ~20s out. That retry is
                // essential: Android 12+ rejects foreground-service starts from
                // boot receivers, and Android 15 may defer BOOT_COMPLETED delivery
                // itself — the alarm-fired retry is exempt and resurrects the
                // service seconds after this receiver runs.
                try {
                    AlarmScheduler.scheduleUnlock(context, unlockAt);
                } catch (Exception e) {
                    android.util.Log.w("LuckLock", "Boot: unlock alarm re-arm failed", e);
                }
            }
        }
        // Kid Space is independent of the timed lock: it must come back after
        // reboot/update even when no lock deadline exists.
        if (LockStore.isLocked(context) || KidStore.isActive(context)) {
            MonitoringStarter.ensureRunning(context);
        }
    }
}

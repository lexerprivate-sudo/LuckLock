package com.luck.applock;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * Fired by:
 *  - the exact unlock alarm (ACTION_UNLOCK), and
 *  - SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED (user just granted
 *    exact alarms while a lock is active -> re-arm the unlock alarm).
 */
public class AlarmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        Context appContext = context.getApplicationContext();

        if (AlarmScheduler.ACTION_MONITOR_RETRY.equals(action)) {
            // Resurrection heartbeat while locked or in Kid Space: exact-alarm
            // receivers are exempt from background FGS-start restrictions, so
            // this start succeeds even where a boot receiver's was rejected.
            // Re-arm the heartbeat so the chain repeats until the mode ends.
            if (LockStore.isLocked(appContext) || KidStore.isActive(appContext)) {
                MonitoringStarter.start(appContext);
                AlarmScheduler.scheduleMonitorRetry(appContext,
                        AlarmScheduler.MONITOR_HEARTBEAT_MS);
                MonitoringStarter.ensureWatchdogScheduled(appContext);
            }
        } else if (AlarmScheduler.ACTION_UNLOCK.equals(action)) {
            long unlockAt = LockStore.unlockAt(appContext);
            if (unlockAt > 0L && System.currentTimeMillis() < unlockAt) {
                // Clock moved backwards / fired early: re-arm for real deadline.
                AlarmScheduler.scheduleUnlock(appContext, unlockAt);
            } else {
                // Deadline reached: release the lock. Kid Space is a separate
                // mode and keeps monitoring if it is still on.
                LockStore.clear(appContext);
                AlarmScheduler.cancelMonitorRetry(appContext);
                MonitoringStarter.cancelMonitorJob(appContext);
                if (KidStore.isActive(appContext)) {
                    MonitoringStarter.ensureRunning(appContext);
                } else {
                    MonitoringStarter.stop(appContext);
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED".equals(action)) {
            if (LockStore.isLocked(appContext) && AlarmScheduler.canScheduleExact(appContext)) {
                AlarmScheduler.scheduleUnlock(appContext, LockStore.unlockAt(appContext));
            }
        }
    }
}

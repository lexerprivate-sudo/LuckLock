package com.luck.applock;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * Exact unlock alarm via setAlarmClock (fires in Doze, system-protected).
 *
 * Rules that matter:
 *  - Guard with canScheduleExactAlarms() on API 31+.
 *  - Alarms are CLEARED on reboot — BootReceiver re-calls scheduleUnlock().
 *  - triggerAt is wall-clock epoch ms, matching LockStore.
 */
public final class AlarmScheduler {

    public static final String ACTION_UNLOCK = "com.luck.applock.ACTION_UNLOCK";
    private static final int REQUEST_UNLOCK = 1001;

    public static final String ACTION_MONITOR_RETRY = "com.luck.applock.ACTION_MONITOR_RETRY";
    private static final int REQUEST_MONITOR_RETRY = 1002;

    /** While locked, the monitor-retry alarm re-fires this often to
     *  resurrect MonitoringService if Android/the OEM killed it. */
    public static final long MONITOR_HEARTBEAT_MS = 15L * 60_000L;

    private AlarmScheduler() {}

    public static boolean canScheduleExact(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true;
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        return am != null && am.canScheduleExactAlarms();
    }

    private static PendingIntent unlockPendingIntent(Context context, boolean create) {
        Intent intent = new Intent(context, AlarmReceiver.class)
                .setAction(ACTION_UNLOCK);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        if (!create) {
            flags |= PendingIntent.FLAG_NO_CREATE;
        }
        return PendingIntent.getBroadcast(context, REQUEST_UNLOCK, intent, flags);
    }

    public static void scheduleUnlock(Context context, long triggerAtEpochMs) {
        if (!canScheduleExact(context)) return;
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = unlockPendingIntent(context, true);
        if (pi == null) return;
        try {
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(triggerAtEpochMs, null), pi);
        } catch (SecurityException e) {
            // Exact-alarm permission revoked between check and set. Caller/UI
            // surfaces this; the boot receiver + permission-state receiver retry.
        }
    }

    public static void cancelUnlock(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = unlockPendingIntent(context, false);
        if (pi != null) {
            am.cancel(pi);
            pi.cancel();
        }
    }

    private static PendingIntent monitorRetryPendingIntent(Context context, boolean create) {
        Intent intent = new Intent(context, AlarmReceiver.class)
                .setAction(ACTION_MONITOR_RETRY);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        if (!create) {
            flags |= PendingIntent.FLAG_NO_CREATE;
        }
        return PendingIntent.getBroadcast(context, REQUEST_MONITOR_RETRY, intent, flags);
    }

    /**
     * Exact alarm that resurrects MonitoringService while locked. A
     * receiver fired by an exact alarm may start a foreground service even
     * from background (Android 12+ exemption) — unlike a boot receiver,
     * whose start attempt is rejected after reboot. Falls back to an
     * inexact allow-while-idle alarm when exact alarms aren't permitted.
     */
    public static void scheduleMonitorRetry(Context context, long delayMs) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = monitorRetryPendingIntent(context, true);
        if (pi == null) return;
        long triggerAt = System.currentTimeMillis() + Math.max(delayMs, 1000L);
        try {
            if (canScheduleExact(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            }
        } catch (SecurityException e) {
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            } catch (Exception ignored) {
            }
        }
    }

    public static void cancelMonitorRetry(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = monitorRetryPendingIntent(context, false);
        if (pi != null) {
            am.cancel(pi);
            pi.cancel();
        }
    }
}

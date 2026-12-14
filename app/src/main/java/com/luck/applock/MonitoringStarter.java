package com.luck.applock;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/** Starts/stops MonitoringService, swallowing Android 12+ FGS-start rejections. */
public final class MonitoringStarter {

    private MonitoringStarter() {}

    public static void start(Context context) {
        Intent intent = new Intent(context, MonitoringService.class)
                .setAction(MonitoringService.ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (RuntimeException e) {
            // ForegroundServiceStartNotAllowedException etc. Not fatal: the
            // monitor-retry exact alarm armed by ensureRunning() fires from
            // an exempt context and retries the start.
            Log.w("LuckLock", "MonitoringService start deferred", e);
        }
    }

    public static void stop(Context context) {
        Intent intent = new Intent(context, MonitoringService.class)
                .setAction(MonitoringService.ACTION_STOP);
        try {
            context.stopService(intent);
        } catch (RuntimeException e) {
            Log.w("LuckLock", "MonitoringService stop failed", e);
        }
    }

    /**
     * If a lock is active, start monitoring AND arm a quick monitor-retry
     * exact alarm. Alarm-fired receivers are exempt from background
     * foreground-service start restrictions (Android 12+), unlike boot
     * receivers whose starts get rejected — so if the immediate start above
     * is refused (typical after reboot), the alarm resurrects the service
     * seconds later. The alarm then re-arms itself as a 15-minute heartbeat
     * while locked (see AlarmReceiver / MonitoringService), so the service
     * also comes back if the system or OEM kills it mid-lock.
     */
    public static void ensureRunning(Context context) {
        if (!LockStore.isLocked(context)) return;
        start(context);
        AlarmScheduler.scheduleMonitorRetry(context, 20_000L);
    }
}

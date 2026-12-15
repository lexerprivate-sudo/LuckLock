package com.luck.applock;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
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
        scheduleMonitorJob(context);
    }

    private static final int JOB_ID_MONITOR = 2001;

    /**
     * Persisted periodic job (~15 min, wide flex window) that resurrects
     * monitoring while locked. Persisted jobs survive reboot in the
     * system's JobStore and are rescheduled by the system after boot —
     * unlike BOOT_COMPLETED, whose delivery some Android versions defer
     * (Android 15 offload queue) and some OEM autostart managers block.
     * Scheduling with the same ID replaces, so repeated calls are safe.
     */
    public static void scheduleMonitorJob(Context context) {
        try {
            JobScheduler scheduler =
                    (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler == null) return;
            // 15 min interval (the platform minimum) with a full-width flex
            // window, so the first run can happen as soon as the system
            // allows — including right after boot, when a persisted job
            // restored from JobStore is already due.
            JobInfo job = new JobInfo.Builder(JOB_ID_MONITOR,
                    new ComponentName(context, MonitoringJobService.class))
                    .setPersisted(true)
                    .setPeriodic(900_000L, 900_000L)
                    .build();
            scheduler.schedule(job);
        } catch (Exception e) {
            Log.w("LuckLock", "Monitor job schedule failed", e);
        }
    }

    public static void cancelMonitorJob(Context context) {
        try {
            JobScheduler scheduler =
                    (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler != null) {
                scheduler.cancel(JOB_ID_MONITOR);
            }
        } catch (Exception e) {
            Log.w("LuckLock", "Monitor job cancel failed", e);
        }
    }
}

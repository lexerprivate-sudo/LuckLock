package com.luck.applock;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;

/** Starts/stops MonitoringService, swallowing Android 12+ FGS-start rejections. */
public final class MonitoringStarter {

    private MonitoringStarter() {}

    private static final int JOB_ID_MONITOR = 2001;
    private static final int JOB_ID_WATCHDOG = 2002;

    /**
     * First watchdog run shortly after a lock starts, so a reboot right after
     * locking still leaves a job that is due (or overdue) during boot.
     */
    static final long WATCHDOG_FIRST_DELAY_MS = 3_000L;

    /**
     * Self-rescheduling watchdog interval. Persisted one-off jobs live in
     * JobScheduler's JobStore across reboot. After boot the earliest due
     * watchdog starts our process and restarts monitoring, even when
     * LOCKED_BOOT_COMPLETED / BOOT_COMPLETED are deferred until the app's
     * first process start (Android 13+ behavior) or blocked by OEM autostart
     * managers.
     */
    static final long WATCHDOG_INTERVAL_MS = 30_000L;

    public static void start(Context context) {
        if (MonitoringService.isRunning()) return;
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
            // monitor-retry alarm and persisted watchdog job retry the start.
            Log.w("LuckLock", "MonitoringService start deferred", e);
        }
    }

    public static void stop(Context context) {
        // Every stop path is an unlock/expiry path. Centralise cleanup here so
        // no caller can leave the heartbeat alarm or job chain armed.
        AlarmScheduler.cancelMonitorRetry(context);
        cancelMonitorJob(context);
        Intent intent = new Intent(context, MonitoringService.class)
                .setAction(MonitoringService.ACTION_STOP);
        try {
            context.stopService(intent);
        } catch (RuntimeException e) {
            Log.w("LuckLock", "MonitoringService stop failed", e);
        }
    }

    /**
     * While a timed lock or Kid Space is active: start monitoring, arm the
     * quick exact-alarm retry, make sure the slow periodic backstop exists,
     * and arm the fast watchdog.
     *
     * Battery: when the monitor is already running, do not re-arm the 20 s
     * retry / 3 s watchdog on every call (HOME resumes, guard bounces).
     * The service's own start already armed the 15-minute heartbeat; just
     * make sure a watchdog job exists.
     */
    public static void ensureRunning(Context context) {
        if (!LockStore.isLocked(context) && !KidStore.isActive(context)) return;
        if (MonitoringService.isRunning()) {
            ensureWatchdogScheduled(context);
            return;
        }
        start(context);
        AlarmScheduler.scheduleMonitorRetry(context, 20_000L);
        ensureMonitorJobScheduled(context);
        scheduleWatchdog(context, WATCHDOG_FIRST_DELAY_MS);
    }

    /** True when the screen is on (device in interactive use). */
    public static boolean isInteractive(Context context) {
        PowerManager pm =
                (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        return pm == null || pm.isInteractive();
    }

    /**
     * Watchdog cadence: fast (30 s) only while the screen is on. With the
     * screen off there is nothing to enforce, so the chain sleeps for
     * 15 minutes instead of waking the CPU every 30 s all night. The next
     * interactive moment re-arms the fast path immediately: accessibility
     * rebinds/events and HOME resumes call ensureRunning().
     */
    public static long watchdogDelayMs(Context context) {
        return isInteractive(context) ? WATCHDOG_INTERVAL_MS : 15 * 60_000L;
    }

    /**
     * Persisted periodic job (~15 min) as a slow backstop. Scheduling with the
     * same ID replaces it, so check first: resetting its period on every alarm
     * or watchdog tick would postpone the backstop forever.
     */
    public static void ensureMonitorJobScheduled(Context context) {
        try {
            JobScheduler scheduler =
                    (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler == null) return;
            if (scheduler.getPendingJob(JOB_ID_MONITOR) != null) return;
            // 15 min interval (the platform minimum) with a full-width flex
            // window, so the first run can happen as soon as the system
            // allows — including right after boot.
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

    /**
     * One-shot persisted watchdog. Each run schedules the next one. This is
     * the path that survives boot when the boot broadcast is deferred: the
     * system itself starts the app to run the job, no broadcast delivery to
     * the app required.
     */
    public static void scheduleWatchdog(Context context, long delayMs) {
        try {
            JobScheduler scheduler =
                    (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler == null) return;
            JobInfo job = new JobInfo.Builder(JOB_ID_WATCHDOG,
                    new ComponentName(context, MonitoringJobService.class))
                    .setPersisted(true)
                    .setMinimumLatency(Math.max(0L, delayMs))
                    .build();
            scheduler.schedule(job);
        } catch (Exception e) {
            Log.w("LuckLock", "Watchdog job schedule failed", e);
        }
    }

    /** Keep the watchdog chain alive without shortening an existing delay. */
    public static void ensureWatchdogScheduled(Context context) {
        try {
            JobScheduler scheduler =
                    (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler == null) return;
            if (scheduler.getPendingJob(JOB_ID_WATCHDOG) == null) {
                scheduleWatchdog(context, WATCHDOG_INTERVAL_MS);
            }
        } catch (Exception e) {
            Log.w("LuckLock", "Watchdog check failed", e);
        }
    }

    public static void cancelMonitorJob(Context context) {
        try {
            JobScheduler scheduler =
                    (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler != null) {
                scheduler.cancel(JOB_ID_MONITOR);
                scheduler.cancel(JOB_ID_WATCHDOG);
            }
        } catch (Exception e) {
            Log.w("LuckLock", "Monitor job cancel failed", e);
        }
    }
}

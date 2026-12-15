package com.luck.applock;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.util.Log;

/**
 * Independent resurrection path that does NOT depend on BOOT_COMPLETED
 * delivery. Android 13+ defers LOCKED_BOOT_COMPLETED and BOOT_COMPLETED
 * until the app's first process start, and several OEM autostart managers
 * drop them entirely. A persisted JobScheduler job instead survives reboot
 * in the system's own store and is rescheduled by the system after boot —
 * no broadcast delivery to our app required.
 *
 * Two jobs use this service:
 *  - JOB_ID_MONITOR (2001): 15-minute periodic backstop.
 *  - JOB_ID_WATCHDOG (2002): one-shot job re-scheduled by each run —
 *    every 30 s while the screen is on, every 15 min with the screen off
 *    (battery: nothing to enforce while the device sleeps). The watchdog
 *    is the fast path: after a reboot the pending job is due immediately,
 *    so the system starts the app as soon as boot allows.
 *
 * Each run: if still locked or in Kid Space, start monitoring, arm the
 * exact-alarm retry as backup, keep the periodic backstop, and re-arm the
 * watchdog. If neither mode is active, cancel the whole chain.
 */
public class MonitoringJobService extends JobService {

    @Override
    public boolean onStartJob(JobParameters params) {
        try {
            android.util.Log.i("LuckLock", "MonitoringJobService run jobId=" + params.getJobId());
            if (!LockStore.isLocked(this) && !KidStore.isActive(this)) {
                MonitoringStarter.cancelMonitorJob(this);
                return false;
            }
            if (!MonitoringService.isRunning()) {
                MonitoringStarter.start(this);
                // Backup: if the FGS start above was rejected from this
                // background context, the exact-alarm retry (exempt)
                // resurrects the service ~20s later.
                AlarmScheduler.scheduleMonitorRetry(this, 20_000L);
            }
            MonitoringStarter.ensureMonitorJobScheduled(this);
            MonitoringStarter.scheduleWatchdog(this,
                    MonitoringStarter.watchdogDelayMs(this));
        } catch (Exception e) {
            Log.w("LuckLock", "Monitor job failed", e);
        }
        return false; // work is done synchronously; the next watchdog is armed above
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false; // don't force-reschedule; the armed chain covers it
    }
}

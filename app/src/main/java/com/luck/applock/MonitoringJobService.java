package com.luck.applock;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.util.Log;

/**
 * Independent reboot-resurrection path that does NOT depend on
 * BOOT_COMPLETED delivery. Some Android versions/OEMs defer or block
 * the boot broadcast for manifest receivers (Android 15 offloads it;
 * several OEM autostart managers drop it entirely), which starves the
 * BootReceiver -> alarm chain. A persisted JobScheduler job instead
 * survives reboot in the system's own store and is rescheduled by the
 * system after boot — no broadcast delivery to our app required.
 *
 * Scheduled (persisted, ~15 min periodic) by MonitoringStarter whenever
 * a lock is ensured. Each run: if still locked, start monitoring and
 * arm a quick exact-alarm retry as backup, then finish. The periodic
 * schedule re-arms itself in JobScheduler; this class never reschedules
 * manually (that would reset the period and busy-loop).
 */
public class MonitoringJobService extends JobService {

    @Override
    public boolean onStartJob(JobParameters params) {
        try {
            if (LockStore.isLocked(this)) {
                MonitoringStarter.start(this);
                // Backup: if the FGS start above was rejected from this
                // background context, the exact-alarm retry (exempt)
                // resurrects the service 20s later.
                AlarmScheduler.scheduleMonitorRetry(this, 20_000L);
            }
        } catch (Exception e) {
            Log.w("LuckLock", "Monitor job failed", e);
        }
        return false; // work is done synchronously; no reschedule needed
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false; // don't force-reschedule; periodic backup covers it
    }
}

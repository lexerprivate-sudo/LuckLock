package com.luck.applock;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.util.HashSet;
import java.util.Set;

/**
 * Foreground monitoring service — the "while locked" half of the pattern.
 *
 *  - START_STICKY: if the system kills it, Android recreates it (the lock
 *    state itself is safe in LockStore regardless).
 *  - specialUse foreground type (Android 14+): must match the manifest
 *    declaration + PROPERTY_SPECIAL_USE_FGS_SUBTYPE or startForeground throws.
 *  - Detection: polling UsageStatsManager.queryEvents() for resumed apps
 *    (what bePresent 1.1.24 does; it declares no AccessibilityService).
 */
public class MonitoringService extends Service {

    public static final String ACTION_START = "com.luck.applock.action.START_MONITORING";
    public static final String ACTION_STOP = "com.luck.applock.action.STOP_MONITORING";

    private static final String CHANNEL_ID = "monitoring";
    private static final int NOTIF_ID = 1001;
    private static final int NOTIF_FALLBACK_ID = 1002;
    private static final long POLL_MS = 700L;
    // UsageEvents.Event.ACTIVITY_RESUMED == 1 (== legacy MOVE_TO_FOREGROUND).
    // Literal used so this also links on API 26-28 runtimes.
    private static final int EVENT_RESUMED = 1;
    // ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE (0x40000000, API 34+) —
    // a compile-time constant, inlined by javac, so referencing it inside the
    // SDK>=34 branch below is safe on older runtimes.

    private volatile boolean running = false;
    private Thread pollThread;
    private final Object shieldLock = new Object();
    private String lastShieldPkg = null;
    private long lastShieldAtMs = 0L;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Must call startForeground promptly (within ~5s of startForegroundService).
        startForegroundWithNotification();

        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        // Keep the resurrection chain alive: if this service is killed while
        // locked (OEM battery killer, pressure), the heartbeat alarm
        // restarts it within MONITOR_HEARTBEAT_MS.
        AlarmScheduler.scheduleMonitorRetry(this, AlarmScheduler.MONITOR_HEARTBEAT_MS);
        if (!running) {
            running = true;
            pollThread = new Thread(this::pollLoop, "monitoring-poll");
            pollThread.setDaemon(true);
            pollThread.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        pollThread = null;
        super.onDestroy();
    }

    private void pollLoop() {
        UsageStatsManager usm =
                (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) {
            running = false;
            return;
        }
        Set<String> homePkgs = launcherPackages();
        boolean firstPass = true;
        while (running) {
            try {
                if (!LockStore.isLocked(this)) {
                    // Expired (alarm under Doze may lag): clean up + exit.
                    LockStore.clear(this);
                    AlarmScheduler.cancelUnlock(this);
                    AlarmScheduler.cancelMonitorRetry(this);
                    MonitoringStarter.cancelMonitorJob(this);
                    running = false;
                    stopSelf();
                    break;
                }

                Set<String> blocked = LockStore.blockedPackages(this);
                if (!blocked.isEmpty()) {
                    long now = System.currentTimeMillis();
                    // First pass after (re)start uses a wide window so a
                    // blocked app already open (e.g. opened right after a
                    // reboot, before monitoring came back) still shields.
                    long windowMs = firstPass ? 300_000L : 10_000L;
                    firstPass = false;
                    UsageEvents events = usm.queryEvents(now - windowMs, now);
                    UsageEvents.Event event = new UsageEvents.Event();
                    String foreground = null;
                    while (events.hasNextEvent()) {
                        events.getNextEvent(event);
                        if (event.getEventType() == EVENT_RESUMED) {
                            String pkg = event.getPackageName();
                            // System UI overlays (shade, keyguard) don't truly
                            // replace the app underneath; ignore them and keep
                            // the last real app as the foreground candidate.
                            if (pkg != null && !"com.android.systemui".equals(pkg)) {
                                foreground = pkg;
                            }
                        }
                    }
                    if (foreground != null
                            && blocked.contains(foreground)
                            && !homePkgs.contains(foreground)
                            && !getPackageName().equals(foreground)) {
                        launchShield(foreground);
                    }
                }
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                // Usage Access revoked mid-run etc. Keep polling; next pass retries.
                try {
                    Thread.sleep(POLL_MS);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
        running = false;
    }

    private void launchShield(String blockedPackage) {
        long now = System.currentTimeMillis();
        synchronized (shieldLock) {
            if (blockedPackage.equals(lastShieldPkg) && now - lastShieldAtMs < 5_000L) {
                return; // throttle duplicate resumed events
            }
            lastShieldPkg = blockedPackage;
            lastShieldAtMs = now;
        }
        Intent intent = new Intent(this, BlockedActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra(BlockedActivity.EXTRA_BLOCKED_PACKAGE, blockedPackage);
        try {
            startActivity(intent);
        } catch (Exception e) {
            // Android 10+ background-activity-start restrictions can reject
            // this. Fallback (like bePresent): tap-to-open-shield notification.
            notifyShieldFallback(blockedPackage);
        }
    }

    private void notifyShieldFallback(String blockedPackage) {
        Intent intent = new Intent(this, BlockedActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra(BlockedActivity.EXTRA_BLOCKED_PACKAGE, blockedPackage);
        PendingIntent pi = PendingIntent.getActivity(
                this, blockedPackage.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        ensureChannel();
        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("Shield launch needs user tap")
                .setContentText("Tap to open shield for " + blockedPackage)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_FALLBACK_ID, notification);
        }
    }

    private Set<String> launcherPackages() {
        Set<String> result = new HashSet<>();
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        for (ResolveInfo ri : getPackageManager().queryIntentActivities(home, 0)) {
            if (ri.activityInfo != null) {
                result.add(ri.activityInfo.packageName);
            }
        }
        return result;
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID, "Monitoring", NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(channel);
            }
        }
    }

    private void startForegroundWithNotification() {
        ensureChannel();
        long unlockAt = LockStore.unlockAt(this);
        String text = "Monitoring your app usage";
        if (unlockAt > 0L) {
            long remainingMs = unlockAt - System.currentTimeMillis();
            if (remainingMs > 0) {
                text = "Locked for " + LockStore.formatRemaining(remainingMs) + " more";
            }
        }
        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle("LuckLock is active")
                .setContentText(text)
                .setOngoing(true)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notification, 0);
            } else {
                startForeground(NOTIF_ID, notification);
            }
        } catch (Exception e) {
            // Some OEM/Android combos reject the typed overload or the
            // specialUse type: fall back to the plain 2-arg call.
            try {
                startForeground(NOTIF_ID, notification);
            } catch (Exception ignored) {
                stopSelf();
            }
        }
    }
}

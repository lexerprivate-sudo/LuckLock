package com.luck.applock;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

import java.util.HashSet;
import java.util.Set;

/**
 * Event-driven first line of defence.
 *
 * The system re-binds enabled accessibility services on boot/unlock — earlier
 * than JobScheduler's post-boot deferral and without waiting for a persisted
 * job. onServiceConnected() therefore resurrects the foreground monitor, and
 * each blocked window gets the shield immediately instead of waiting for the
 * next UsageStats poll.
 *
 * The UsageStats foreground service remains the backstop for devices where
 * accessibility is disabled or an app emits no window-state event.
 */
public class LuckAccessibilityService extends AccessibilityService {

    private Set<String> homePkgs = new HashSet<>();

    @Override
    public void onServiceConnected() {
        Log.i("LuckLock", "Accessibility connected while locked=" + LockStore.isLocked(this));
        homePkgs = launcherPackages();
        if (LockStore.isLocked(this)) {
            MonitoringStarter.ensureRunning(this);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null
                || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        CharSequence name = event.getPackageName();
        if (name == null) return;
        String pkg = name.toString();
        if (pkg.equals(getPackageName())
                || "com.android.systemui".equals(pkg)
                || homePkgs.contains(pkg)) {
            return;
        }
        if (!LockStore.isLocked(this)) return;
        if (!LockStore.blockedPackages(this).contains(pkg)) return;

        // Keep the poller alive as the fallback even when this service is
        // handling the current event. start() is a no-op while it is running.
        MonitoringStarter.start(this);

        android.util.Log.i("LuckLock", "Accessibility blocked pkg=" + pkg);
        ShieldLauncher.launch(this, pkg);
    }

    @Override
    public void onInterrupt() {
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
}

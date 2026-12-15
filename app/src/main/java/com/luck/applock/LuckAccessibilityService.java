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

    /**
     * Packages that can remove or neuter LuckLock itself (Settings app-info
     * incl. Uninstall/Force-stop/Clear-data, the package installer, and the
     * Play Store uninstall flow). While a timed lock or Kid Space is
     * active these are always treated as blocked, so the app cannot be
     * deleted or disabled from the phone mid-lock. (Truly undeletable
     * would require Device Owner provisioning, which a sideloaded app
     * cannot do silently; this closes every in-device removal path.)
     */
    private static final Set<String> GUARDED_PACKAGES = new HashSet<>(java.util.Arrays.asList(
            "com.android.settings",
            "com.google.android.settings",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.vending"
    ));

    public static java.util.Set<String> guardedPackages() {
        return GUARDED_PACKAGES;
    }

    private Set<String> homePkgs = new HashSet<>();

    @Override
    public void onServiceConnected() {
        Log.i("LuckLock", "Accessibility connected while locked="
                + LockStore.isLocked(this) + " kidSpace=" + KidStore.isActive(this));
        homePkgs = launcherPackages();
        if (LockStore.isLocked(this) || KidStore.isActive(this)) {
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

        // Kid Space owns Home while it is on: every window that is not on the
        // allowlist gets sent back, including other launchers and Settings.
        if (KidStore.isActive(this)) {
            enforceKidSpace(event, pkg);
            return;
        }

        if (pkg.equals(getPackageName())
                || "com.android.systemui".equals(pkg)) {
            return;
        }
        if (!LockStore.isLocked(this)) return;
        // Guarded packages (Settings/installers) shield even though
        // com.android.settings also owns FallbackHome and thus sits in
        // homePkgs — the home-package exclusion must not let Settings
        // through while locked (uninstall/disable path).
        boolean guarded = GUARDED_PACKAGES.contains(pkg);
        if (!guarded && homePkgs.contains(pkg)) return;
        if (!guarded && !LockStore.blockedPackages(this).contains(pkg)) return;

        // Keep the poller alive as the fallback even when this service is
        // handling the current event. start() is a no-op while it is running.
        MonitoringStarter.start(this);

        android.util.Log.i("LuckLock", "Accessibility blocked pkg=" + pkg);
        ShieldLauncher.launch(this, pkg);
    }

    private void enforceKidSpace(AccessibilityEvent event, String pkg) {
        if (pkg.equals(getPackageName())) return;
        // Shade, recents, quick settings and the power menu are not app
        // switches: collapse them without leaving the current screen.
        // GLOBAL_ACTION_HOME first (like pressing Home): it dismisses
        // recents/shade/QS at the system level, including OEM forks whose
        // recents/QS ignore injected BACK (observed on XOS in user video).
        // BACK attempt remains as fallback for AOSP-style surfaces.
        if (KidGuard.isSystemUiSurface(event)) {
            if (!performGlobalAction(GLOBAL_ACTION_HOME)) {
                performGlobalAction(GLOBAL_ACTION_BACK);
            }
            return;
        }
        if (KidGuard.isAllowed(this, pkg)) return;

        MonitoringStarter.ensureRunning(this);
        android.util.Log.i("LuckLock", "Kid Space bounce pkg=" + pkg);
        if (!KidGuard.showHome(this)) {
            performGlobalAction(GLOBAL_ACTION_HOME);
        }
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

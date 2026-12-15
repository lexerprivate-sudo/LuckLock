package com.luck.applock;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Rules for what may appear while Kid Space is active.
 *
 * Only the selected apps, LuckLock itself, system dialogs needed by those
 * apps, and the calling UI are allowed. Settings, launchers, the installer and
 * the permission controller are never selectable: each one would provide a
 * direct way out of the mode.
 */
public final class KidGuard {

    /** Packages that must keep working for calls, system dialogs and shares. */
    private static final Set<String> ALWAYS_ALLOWED = new HashSet<>(Arrays.asList(
            "android",
            "com.android.systemui",
            "com.android.incallui",
            "com.android.server.telecom",
            "com.android.phone",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.emergency",
            "com.google.android.emergency",
            "com.android.intentresolver",
            "com.android.documentsui",
            "com.google.android.documentsui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller"
    ));

    /** Packages that can escape or change the device, so never offer them. */
    private static final Set<String> NEVER_SELECTABLE = new HashSet<>(Arrays.asList(
            "com.android.settings",
            "com.google.android.settings",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.systemui",
            "com.android.vending",
            "com.android.shell",
            "com.android.managedprovisioning"
    ));

    private static final long LAUNCH_GRACE_MS = 3_000L;
    private static final long CACHE_TTL_MS = 60_000L;
    private static volatile long sPendingUntilMs;
    private static volatile Set<String> sLaunchers;
    private static volatile long sLaunchersAtMs;
    private static volatile Set<String> sInputMethods;
    private static volatile long sInputMethodsAtMs;

    private KidGuard() {}

    public static boolean isAllowed(Context context, String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        if (context.getPackageName().equals(pkg)) return true;
        if (ALWAYS_ALLOWED.contains(pkg)) return true;
        if (KidStore.apps(context).contains(pkg)) return true;
        return inputMethods(context).contains(pkg);
    }

    public static boolean isSelectable(Context context, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (context.getPackageName().equals(pkg)) return false;
        if (NEVER_SELECTABLE.contains(pkg)) return false;
        return !isLauncher(context, pkg);
    }

    public static boolean isLauncher(Context context, String pkg) {
        return pkg != null && launchers(context).contains(pkg);
    }

    /**
     * True when the event is the notification shade, quick settings, recents
     * or the global power menu. These are systemui surfaces, not real app
     * switches, so they get collapsed instead of triggering a Home bounce.
     * OEM systemui forks (e.g. XOS control center) use different class
     * names, so for systemui packages also match panel/qs/shade tokens.
     */
    public static boolean isSystemUiSurface(AccessibilityEvent event) {
        if (event == null || event.getClassName() == null) return false;
        String cls = event.getClassName().toString().toLowerCase(Locale.ROOT);
        if (cls.contains("notificationshade")
                || cls.contains("quicksettings")
                || cls.contains("recents")
                || cls.contains("overview")
                || cls.contains("globalactions")) {
            return true;
        }
        CharSequence pkgCs = event.getPackageName();
        String pkg = pkgCs == null ? "" : pkgCs.toString().toLowerCase(Locale.ROOT);
        if (pkg.contains("systemui")) {
            return cls.contains("panel")
                    || cls.contains("controlcenter")
                    || cls.contains("controlcentre")
                    || cls.contains("shade")
                    || cls.contains("qs");
        }
        return false;
    }

    /** Bring Kid Space back after a non-allowed app/surface appeared. */
    public static boolean showHome(Context context) {
        if (KidSpaceActivity.isVisible()) return true;
        long now = System.currentTimeMillis();
        if (now < sPendingUntilMs) return true;
        sPendingUntilMs = now + LAUNCH_GRACE_MS;
        Intent intent = new Intent(context, KidSpaceActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            sPendingUntilMs = 0L;
            Log.w("LuckLock", "Kid Space home launch rejected", e);
            return false;
        }
    }

    private static Set<String> launchers(Context context) {
        Set<String> cached = sLaunchers;
        long now = System.currentTimeMillis();
        if (cached != null && now - sLaunchersAtMs < CACHE_TTL_MS) return cached;
        synchronized (KidGuard.class) {
            cached = sLaunchers;
            now = System.currentTimeMillis();
            if (cached != null && now - sLaunchersAtMs < CACHE_TTL_MS) return cached;
            Set<String> result = new HashSet<>();
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            for (ResolveInfo ri : context.getPackageManager()
                    .queryIntentActivities(home, PackageManager.MATCH_ALL)) {
                if (ri.activityInfo != null) result.add(ri.activityInfo.packageName);
            }
            sLaunchers = result;
            sLaunchersAtMs = now;
            return result;
        }
    }

    private static Set<String> inputMethods(Context context) {
        Set<String> cached = sInputMethods;
        long now = System.currentTimeMillis();
        if (cached != null && now - sInputMethodsAtMs < CACHE_TTL_MS) return cached;
        synchronized (KidGuard.class) {
            cached = sInputMethods;
            now = System.currentTimeMillis();
            if (cached != null && now - sInputMethodsAtMs < CACHE_TTL_MS) return cached;
            Set<String> result = new HashSet<>();
            InputMethodManager imm =
                    (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                for (InputMethodInfo info : imm.getEnabledInputMethodList()) {
                    if (info.getPackageName() != null) result.add(info.getPackageName());
                }
            }
            sInputMethods = result;
            sInputMethodsAtMs = now;
            return result;
        }
    }
}

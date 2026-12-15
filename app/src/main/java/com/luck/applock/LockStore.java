package com.luck.applock;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Persists the lock deadline as WALL-CLOCK epoch millis — never as a
 * countdown or elapsedRealtime value (that resets on reboot).
 * All lock-critical writes use commit() (synchronous) so a reboot
 * immediately after starting a lock cannot lose the deadline.
 */
public final class LockStore {

    private static final String PREFS = "lock_state";
    private static final String KEY_UNLOCK_AT = "unlock_at_ms";
    private static final String KEY_STARTED_AT = "started_at_ms";
    private static final String KEY_BLOCKED = "blocked_packages";
    private static final String KEY_BEAST = "beast_mode";
    private static final String KEY_SELECTED = "selected_packages";

    private LockStore() {}

    /**
     * Lock state lives in DEVICE-PROTECTED storage so a direct-boot receiver
     * and the monitoring service can read it before the first unlock. On a
     * PIN/pattern-locked phone, credential-encrypted prefs are unavailable
     * until the user unlocks — which is exactly when the lock must already be
     * running.
     */
    private static SharedPreferences prefs(Context context) {
        Context storage = context.createDeviceProtectedStorageContext();
        migrateFromCredentialStorage(context, storage);
        return storage.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * One-time copy of a lock started by v1.0.5 or earlier (credential-encrypted
     * storage). Best-effort: while the device is locked, CE storage throws and
     * the copy happens on the next call after unlock.
     */
    private static void migrateFromCredentialStorage(Context context, Context deContext) {
        try {
            SharedPreferences de =
                    deContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (de.contains(KEY_UNLOCK_AT) || de.contains(KEY_SELECTED)) return;
            SharedPreferences ce =
                    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (!ce.contains(KEY_UNLOCK_AT) && !ce.contains(KEY_SELECTED)) return;

            SharedPreferences.Editor editor = de.edit();
            if (ce.contains(KEY_UNLOCK_AT)) {
                editor.putLong(KEY_UNLOCK_AT, ce.getLong(KEY_UNLOCK_AT, 0L));
            }
            if (ce.contains(KEY_STARTED_AT)) {
                editor.putLong(KEY_STARTED_AT, ce.getLong(KEY_STARTED_AT, 0L));
            }
            if (ce.contains(KEY_BEAST)) {
                editor.putBoolean(KEY_BEAST, ce.getBoolean(KEY_BEAST, false));
            }
            Set<String> blocked = ce.getStringSet(KEY_BLOCKED, null);
            if (blocked != null) {
                editor.putStringSet(KEY_BLOCKED, new HashSet<>(blocked));
            }
            Set<String> selected = ce.getStringSet(KEY_SELECTED, null);
            if (selected != null) {
                editor.putStringSet(KEY_SELECTED, new HashSet<>(selected));
            }
            editor.commit();
        } catch (Exception ignored) {
            // Direct boot: CE storage is not mounted yet.
        }
    }

    /** Starts a lock lasting [durationMs]. Returns the unlock deadline (epoch ms). */
    public static long startLock(Context context, long durationMs,
                                 Set<String> blockedPackages, boolean beastMode) {
        long now = System.currentTimeMillis();
        long unlockAt = now + durationMs;
        prefs(context).edit()
                .putLong(KEY_STARTED_AT, now)
                .putLong(KEY_UNLOCK_AT, unlockAt)
                .putStringSet(KEY_BLOCKED, new HashSet<>(blockedPackages))
                .putBoolean(KEY_BEAST, beastMode)
                .commit(); // synchronous on purpose: must survive an immediate reboot
        return unlockAt;
    }

    public static long unlockAt(Context context) {
        return prefs(context).getLong(KEY_UNLOCK_AT, 0L);
    }

    public static long startedAt(Context context) {
        return prefs(context).getLong(KEY_STARTED_AT, 0L);
    }

    public static Set<String> blockedPackages(Context context) {
        Set<String> set = prefs(context).getStringSet(KEY_BLOCKED, null);
        return set == null ? new HashSet<>() : new HashSet<>(set);
    }

    public static boolean isBeastMode(Context context) {
        return prefs(context).getBoolean(KEY_BEAST, false);
    }

    /** True while now < deadline. Wall-clock compare — reboot-safe. */
    public static boolean isLocked(Context context) {
        long unlockAt = unlockAt(context);
        return unlockAt > 0L && System.currentTimeMillis() < unlockAt;
    }

    public static void clear(Context context) {
        prefs(context).edit()
                .remove(KEY_UNLOCK_AT)
                .remove(KEY_STARTED_AT)
                .remove(KEY_BLOCKED)
                .remove(KEY_BEAST)
                .commit();
        // Also drop the pre-v1.0.6 copy, best-effort. CE storage is not
        // available before the first unlock.
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .remove(KEY_UNLOCK_AT)
                    .remove(KEY_STARTED_AT)
                    .remove(KEY_BLOCKED)
                    .remove(KEY_BEAST)
                    .commit();
        } catch (Exception ignored) {
        }
    }

    /** Picker selection (UI-only state, restored on next launch). */
    public static Set<String> selectedPackages(Context context) {
        Set<String> set = prefs(context).getStringSet(KEY_SELECTED, null);
        return set == null ? new HashSet<>() : new HashSet<>(set);
    }

    public static void saveSelection(Context context, Set<String> selected) {
        prefs(context).edit()
                .putStringSet(KEY_SELECTED, new HashSet<>(selected))
                .apply();
    }

    /** Format a remaining duration as h:mm:ss / m:ss. */
    public static String formatRemaining(long remainingMs) {
        if (remainingMs < 0) remainingMs = 0;
        long totalSeconds = remainingMs / 1000;
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        if (hours > 0) {
            return hours + ":" + String.format(Locale.ROOT, "%02d:%02d", minutes, seconds);
        }
        return minutes + ":" + String.format(Locale.ROOT, "%02d", seconds);
    }
}

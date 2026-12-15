package com.luck.applock;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;

/**
 * Kid Space state. Lives in DEVICE-PROTECTED storage for the same reason as
 * the lock: the accessibility service must be able to tell, before the first
 * unlock, that Kid Space is active.
 *
 * The parent PIN is stored as salted SHA-256, never in plain text. There is no
 * account or server: this file is the only authority for leaving Kid Space.
 */
public final class KidStore {

    private static final String PREFS = "kid_space";
    private static final String KEY_ACTIVE = "active";
    private static final String KEY_APPS = "apps";
    private static final String KEY_PIN_SALT = "pin_salt";
    private static final String KEY_PIN_HASH = "pin_hash";
    private static final String KEY_PIN_FAILS = "pin_fails";
    private static final String KEY_PIN_LOCK_UNTIL = "pin_lock_until";
    private static final String KEY_PREVIOUS_HOME = "previous_home";
    private static final String KEY_EVER_ACTIVE = "ever_active";
    private static final String KEY_PENDING_START_AT = "pending_start_at";

    private static final int MAX_PIN_FAILS = 5;
    private static final long PIN_LOCK_MS = 30_000L;

    private KidStore() {}

    private static SharedPreferences prefs(Context context) {
        return context.createDeviceProtectedStorageContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isActive(Context context) {
        return prefs(context).getBoolean(KEY_ACTIVE, false);
    }

    public static void setActive(Context context, boolean active) {
        prefs(context).edit().putBoolean(KEY_ACTIVE, active).commit();
    }

    /**
     * True once Kid Space has been activated at least once. Distinguishes the
     * HOME launch the system fires right after the role is granted (setup is
     * complete — activate) from a HOME press after the parent exited Kid
     * Space (inactive — hand the device back to the previous launcher).
     */
    public static boolean wasEverActive(Context context) {
        return prefs(context).getBoolean(KEY_EVER_ACTIVE, false);
    }

    public static void setEverActive(Context context, boolean value) {
        prefs(context).edit().putBoolean(KEY_EVER_ACTIVE, value).apply();
    }

    /**
     * When the parent last tapped Start and we entered the HOME-role flow.
     * Persisted (not just an activity field) because the grant makes the
     * system launch a NEW KidSpaceActivity instance for the HOME intent
     * while the setup instance waits for the result — the fresh instance
     * must know a start is in flight instead of forwarding to the
     * previous launcher. Cleared on activation/exit.
     */
    public static void markPendingStart(Context context) {
        prefs(context).edit()
                .putLong(KEY_PENDING_START_AT, System.currentTimeMillis())
                .commit();
    }

    public static void clearPendingStart(Context context) {
        prefs(context).edit().remove(KEY_PENDING_START_AT).apply();
    }

    public static boolean hasRecentPendingStart(Context context, long windowMs) {
        long at = prefs(context).getLong(KEY_PENDING_START_AT, 0L);
        return at > 0L && System.currentTimeMillis() - at < windowMs;
    }

    public static Set<String> apps(Context context) {
        Set<String> set = prefs(context).getStringSet(KEY_APPS, null);
        return set == null ? new HashSet<>() : new HashSet<>(set);
    }

    public static void setApps(Context context, Set<String> apps) {
        prefs(context).edit()
                .putStringSet(KEY_APPS, new HashSet<>(apps))
                .commit();
    }

    public static boolean hasPin(Context context) {
        SharedPreferences p = prefs(context);
        return p.contains(KEY_PIN_SALT) && p.contains(KEY_PIN_HASH);
    }

    public static void setPin(Context context, String pin) {
        try {
            byte[] salt = new byte[16];
            new SecureRandom().nextBytes(salt);
            String saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP);
            String hashB64 = Base64.encodeToString(hash(salt, pin), Base64.NO_WRAP);
            prefs(context).edit()
                    .putString(KEY_PIN_SALT, saltB64)
                    .putString(KEY_PIN_HASH, hashB64)
                    .remove(KEY_PIN_FAILS)
                    .remove(KEY_PIN_LOCK_UNTIL)
                    .commit();
        } catch (Exception ignored) {
        }
    }

    public static boolean checkPin(Context context, String pin) {
        if (pin == null || pin.length() != 4) return false;
        try {
            SharedPreferences p = prefs(context);
            String saltB64 = p.getString(KEY_PIN_SALT, null);
            String hashB64 = p.getString(KEY_PIN_HASH, null);
            if (saltB64 == null || hashB64 == null) return false;
            byte[] salt = Base64.decode(saltB64, Base64.NO_WRAP);
            byte[] expected = Base64.decode(hashB64, Base64.NO_WRAP);
            return MessageDigest.isEqual(expected, hash(salt, pin));
        } catch (Exception e) {
            return false;
        }
    }

    /** Milliseconds until another PIN attempt is allowed (0 = allowed now). */
    public static long pinLockRemaining(Context context) {
        long until = prefs(context).getLong(KEY_PIN_LOCK_UNTIL, 0L);
        return Math.max(0L, until - System.currentTimeMillis());
    }

    public static void recordPinFailure(Context context) {
        SharedPreferences p = prefs(context);
        int fails = p.getInt(KEY_PIN_FAILS, 0) + 1;
        SharedPreferences.Editor editor = p.edit();
        if (fails >= MAX_PIN_FAILS) {
            editor.putLong(KEY_PIN_LOCK_UNTIL, System.currentTimeMillis() + PIN_LOCK_MS);
            editor.putInt(KEY_PIN_FAILS, 0);
        } else {
            editor.putInt(KEY_PIN_FAILS, fails);
        }
        editor.commit();
    }

    public static void clearPinFailures(Context context) {
        prefs(context).edit()
                .remove(KEY_PIN_FAILS)
                .remove(KEY_PIN_LOCK_UNTIL)
                .commit();
    }

    /**
     * The launcher that was Home before LuckLock requested the role. Used to
     * leave Kid Space without stranding the phone on LuckLock's setup screen.
     */
    public static String previousHome(Context context) {
        String value = prefs(context).getString(KEY_PREVIOUS_HOME, null);
        return value == null ? "" : value;
    }

    public static void setPreviousHome(Context context, String packageName) {
        if (packageName == null || packageName.isEmpty()) return;
        prefs(context).edit().putString(KEY_PREVIOUS_HOME, packageName).apply();
    }

    private static byte[] hash(byte[] salt, String pin) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(salt);
        digest.update(pin.getBytes(StandardCharsets.UTF_8));
        return digest.digest();
    }
}

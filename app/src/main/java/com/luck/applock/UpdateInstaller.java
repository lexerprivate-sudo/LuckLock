package com.luck.applock;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;

/**
 * Installs a downloaded APK via PackageInstaller sessions (framework API —
 * no AndroidX FileProvider needed). Android still shows its confirmation
 * dialog and requires the user's tap: silently installing APKs is only
 * possible for Device/Profile Owner apps or via the Play Store.
 *
 * Prerequisites: the release APK must be signed with the SAME key as the
 * installed app, and the user must allow "Install via unknown apps" for
 * LuckLock (REQUEST_INSTALL_PACKAGES).
 */
public final class UpdateInstaller {

    static final String ACTION_INSTALL_RESULT = "com.luck.applock.INSTALL_RESULT";

    private UpdateInstaller() {}

    public static boolean canRequestInstalls(Context context) {
        return context.getPackageManager().canRequestPackageInstalls();
    }

    public static Intent unknownSourcesSettingsIntent(Context context) {
        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
        intent.setData(Uri.parse("package:" + context.getPackageName()));
        return intent;
    }

    /** Returns true if an install session was committed (confirmation UI follows). */
    public static boolean install(Context context, File apkFile) {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        int sessionId;
        try {
            sessionId = installer.createSession(params);
        } catch (Exception e) {
            return false;
        }
        boolean success = false;
        try (PackageInstaller.Session session = installer.openSession(sessionId)) {
            try (FileInputStream in = new FileInputStream(apkFile);
                 OutputStream out = session.openWrite("LuckLock-update.apk", 0, apkFile.length())) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
                session.fsync(out);
            }
            Intent callback = new Intent(context, UpdateInstallReceiver.class)
                    .setAction(ACTION_INSTALL_RESULT);
            PendingIntent pending = PendingIntent.getBroadcast(
                    context, 0, callback,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            session.commit(pending.getIntentSender());
            success = true;
        } catch (Exception e) {
            try {
                installer.abandonSession(sessionId);
            } catch (Exception ignored) {
            }
            return false;
        }
        return success;
    }

    // Build.VERSION reference kept for future API-gated tweaks; PackageInstaller
    // sessions exist since API 21, our minSdk is 26.
    @SuppressWarnings("unused")
    private static final int MIN_SDK_FOR_SESSIONS = Build.VERSION_CODES.LOLLIPOP;
}

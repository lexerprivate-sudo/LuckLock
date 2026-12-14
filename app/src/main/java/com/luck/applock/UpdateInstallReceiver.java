package com.luck.applock;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.widget.Toast;

/**
 * Receives PackageInstaller session results for in-app updates.
 * On STATUS_PENDING_USER_ACTION the system hands us the confirmation
 * activity via EXTRA_INTENT — launching it is the user's install tap.
 */
public class UpdateInstallReceiver extends BroadcastReceiver {

    @Override
    @SuppressWarnings("deprecation")
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        int status = intent.getIntExtra(
                PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        switch (status) {
            case PackageInstaller.STATUS_PENDING_USER_ACTION: {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(confirm);
                } else {
                    // Should never happen with the mutable callback in
                    // UpdateInstaller, but never fail silently.
                    Toast.makeText(context,
                            "Install prompt unavailable — try again",
                            Toast.LENGTH_LONG).show();
                }
                break;
            }
            case PackageInstaller.STATUS_SUCCESS:
                Toast.makeText(context,
                        "LuckLock updated — reopen the app", Toast.LENGTH_LONG).show();
                break;
            default:
                String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                Toast.makeText(context,
                        "Update failed: " + (message == null ? status : message),
                        Toast.LENGTH_LONG).show();
                break;
        }
    }
}

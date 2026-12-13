package com.luck.applock;

import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Starts/stops MonitoringService, swallowing Android 12+ FGS-start rejections. */
public final class MonitoringStarter {

    private MonitoringStarter() {}

    public static void start(Context context) {
        Intent intent = new Intent(context, MonitoringService.class)
                .setAction(MonitoringService.ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (RuntimeException e) {
            // ForegroundServiceStartNotAllowedException etc.
            // Defer: retried on next lifecycle entry (MainActivity open,
            // boot receiver, unlock alarm). Log in production code.
        }
    }

    public static void stop(Context context) {
        Intent intent = new Intent(context, MonitoringService.class)
                .setAction(MonitoringService.ACTION_STOP);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // Graceful: service calls startForeground() first, then stopSelf.
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (RuntimeException e) {
            context.stopService(intent);
        }
    }
}

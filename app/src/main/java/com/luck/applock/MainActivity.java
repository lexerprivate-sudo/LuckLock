package com.luck.applock;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.AppOpsManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * LuckLock main screen:
 *  - permission status + deep links to the special-access settings,
 *  - pick apps to block, pick a duration (preset or custom minutes),
 *  - optional strict mode (no give-up until the deadline),
 *  - start/stop the lock; status counts down from the persisted deadline.
 *
 * The actual lock enforcement lives in MonitoringService + LockStore +
 * AlarmScheduler + BootReceiver (reboot survival).
 */
public class MainActivity extends Activity {

    private static final int REQUEST_POST_NOTIFICATIONS = 42;
    private static final int[] PRESET_MINUTES = {15, 30, 45, 60, 90, 120, 240, 480};
    private static final String[] PRESET_LABELS = {
            "15 minutes", "30 minutes", "45 minutes", "1 hour",
            "90 minutes", "2 hours", "4 hours", "8 hours"
    };

    private final Set<String> selectedPkgs = new HashSet<>();
    private final List<CheckBox> appCheckBoxes = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());

    private TextView statusView;
    private TextView updateStatusView;
    private boolean updatePrompted = false;
    private TextView permUsageView;
    private TextView permExactView;
    private TextView permNotifView;
    private TextView permBatteryView;
    private LinearLayout appsContainer;
    private Spinner durationSpinner;
    private EditText customMinutesView;
    private CheckBox strictCheckBox;
    private Button startButton;
    private Button stopButton;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            handler.postDelayed(this, 1000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        loadAppsAsync();
        requestNotificationPermissionIfNeeded();
        checkForUpdates(false); // silent auto-check once per launch
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPermissions();
        refreshStatus();
        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(ticker);
        super.onPause();
    }

    // ------------------------------------------------------------------ UI

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView label(String text, int textSizeSp, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(textSizeSp);
        if (bold) tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
        return tv;
    }

    private Button permButton(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(listener);
        return b;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(20), dp(20), dp(20));
        scroll.addView(root);

        root.addView(label("LuckLock", 28, true));
        root.addView(label("Block apps for a duration you choose. "
                + "The lock survives restarts — set it and put the phone away.", 14, false));

        // Permissions -----------------------------------------------
        root.addView(spacer(16));
        root.addView(label("Permissions (all required for a reliable lock)", 16, true));

        permUsageView = label("", 14, false);
        root.addView(permUsageView);
        root.addView(permButton("Grant Usage Access",
                v -> startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))));

        permExactView = label("", 14, false);
        root.addView(permExactView);
        root.addView(permButton("Grant Exact Alarms", v -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Intent intent = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                        .setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } else {
                toast("Exact alarms are allowed by default on this Android version");
            }
        }));

        permNotifView = label("", 14, false);
        root.addView(permNotifView);
        root.addView(permButton("Allow Notifications", v -> requestNotificationPermissionIfNeeded()));

        permBatteryView = label("", 14, false);
        root.addView(permBatteryView);
        root.addView(permButton("Exempt from Battery Optimisation", v -> {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:" + getPackageName()));
            try {
                startActivity(intent);
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        }));

        // Status ------------------------------------------------------
        root.addView(spacer(16));
        statusView = label("", 16, true);
        root.addView(statusView);

        // Duration ----------------------------------------------------
        root.addView(spacer(16));
        root.addView(label("Lock duration", 16, true));
        durationSpinner = new Spinner(this);
        durationSpinner.setAdapter(new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_dropdown_item,
                new ArrayList<>(List.of(PRESET_LABELS))));
        durationSpinner.setSelection(1); // 30 minutes default
        root.addView(durationSpinner);

        customMinutesView = new EditText(this);
        customMinutesView.setHint("Custom minutes (optional — overrides preset)");
        customMinutesView.setInputType(InputType.TYPE_CLASS_NUMBER);
        root.addView(customMinutesView);

        strictCheckBox = new CheckBox(this);
        strictCheckBox.setText("Strict mode (cannot give up until time is up)");
        root.addView(strictCheckBox);

        startButton = new Button(this);
        startButton.setText("Start Lock");
        startButton.setOnClickListener(v -> startLock());
        root.addView(startButton);

        stopButton = new Button(this);
        stopButton.setText("Stop Lock (give up)");
        stopButton.setOnClickListener(v -> stopLock());
        root.addView(stopButton);

        // Updates -----------------------------------------------------
        root.addView(spacer(16));
        root.addView(label("Updates", 16, true));
        updateStatusView = label("Version " + UpdateChecker.currentVersionName(this)
                + " — updates are checked automatically on launch.", 13, false);
        root.addView(updateStatusView);
        Button updateButton = new Button(this);
        updateButton.setText("Check for updates");
        updateButton.setOnClickListener(v -> checkForUpdates(true));
        root.addView(updateButton);

        // App picker ----------------------------------------------------
        root.addView(spacer(16));
        root.addView(label("Apps to block", 16, true));
        root.addView(label("Tick the apps. Your selection is remembered.", 13, false));
        appsContainer = new LinearLayout(this);
        appsContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(appsContainer);
        TextView loading = label("Loading apps…", 14, false);
        loading.setId(View.generateViewId());
        appsContainer.addView(loading);

        setContentView(scroll);
    }

    private View spacer(int heightDp) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp)));
        return v;
    }

    private void loadAppsAsync() {
        Set<String> previouslySelected = LockStore.selectedPackages(this);
        if (LockStore.isLocked(this)) {
            previouslySelected = LockStore.blockedPackages(this);
        }
        final Set<String> initialChecked = new HashSet<>(previouslySelected);
        selectedPkgs.clear();
        selectedPkgs.addAll(initialChecked);

        new Thread(() -> {
            List<ResolveInfo> activities = getPackageManager().queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
            List<ResolveInfo> filtered = new ArrayList<>();
            for (ResolveInfo ri : activities) {
                if (ri.activityInfo != null
                        && !getPackageName().equals(ri.activityInfo.packageName)) {
                    filtered.add(ri);
                }
            }
            PackageManager pm = getPackageManager();
            Collections.sort(filtered, Comparator.comparing(
                    ri -> ri.loadLabel(pm).toString(), String.CASE_INSENSITIVE_ORDER));

            runOnUiThread(() -> populateApps(filtered, initialChecked));
        }, "load-apps").start();
    }

    private void populateApps(List<ResolveInfo> apps, Set<String> initialChecked) {
        appsContainer.removeAllViews();
        appCheckBoxes.clear();
        PackageManager pm = getPackageManager();
        for (ResolveInfo ri : apps) {
            String pkg = ri.activityInfo.packageName;
            String appLabel = ri.loadLabel(pm).toString();
            Drawable icon = ri.loadIcon(pm);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(4), 0, dp(4));

            ImageView iconView = new ImageView(this);
            iconView.setImageDrawable(icon);
            iconView.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
            row.addView(iconView);

            CheckBox checkBox = new CheckBox(this);
            checkBox.setText(appLabel);
            checkBox.setTextSize(16);
            checkBox.setChecked(initialChecked.contains(pkg));
            checkBox.setTag(pkg);
            checkBox.setOnCheckedChangeListener((button, isChecked) -> {
                String p = (String) button.getTag();
                if (isChecked) {
                    selectedPkgs.add(p);
                } else {
                    selectedPkgs.remove(p);
                }
                LockStore.saveSelection(this, selectedPkgs);
            });
            appCheckBoxes.add(checkBox);
            row.addView(checkBox);
            appsContainer.addView(row);
        }
        refreshStatus();
    }

    // ------------------------------------------------------------- actions

    private long chosenDurationMs() {
        String custom = customMinutesView.getText() == null
                ? "" : customMinutesView.getText().toString().trim();
        long minutes;
        if (!custom.isEmpty()) {
            try {
                minutes = Long.parseLong(custom);
            } catch (NumberFormatException e) {
                return -1;
            }
        } else {
            int idx = Math.max(0, durationSpinner.getSelectedItemPosition());
            minutes = PRESET_MINUTES[idx];
        }
        if (minutes <= 0) return -1;
        return minutes * 60_000L;
    }

    private void startLock() {
        if (LockStore.isLocked(this)) {
            toast("Already locked — stop the current lock first");
            return;
        }
        if (selectedPkgs.isEmpty()) {
            toast("Tick at least one app to block");
            return;
        }
        long durationMs = chosenDurationMs();
        if (durationMs <= 0) {
            toast("Enter a valid duration in minutes");
            return;
        }
        if (!hasUsageAccess()) {
            new AlertDialog.Builder(this)
                    .setTitle("Usage Access needed")
                    .setMessage("LuckLock uses Usage Access to see which app is in front. "
                            + "Grant it, then come back and tap Start Lock again.")
                    .setPositiveButton("Open Settings", (d, w) ->
                            startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)))
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        if (!AlarmScheduler.canScheduleExact(this)) {
            new AlertDialog.Builder(this)
                    .setTitle("Exact Alarms needed")
                    .setMessage("Android requires permission to schedule the exact "
                            + "unlock time. Grant it, then tap Start Lock again. "
                            + "Without it the lock could not end on time after a restart.")
                    .setPositiveButton("Open Settings", (d, w) -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            startActivity(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                                    .setData(Uri.parse("package:" + getPackageName())));
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestNotificationPermissionIfNeeded();
            toast("Allow notifications, then tap Start Lock again");
            return;
        }

        boolean beast = strictCheckBox.isChecked();
        long unlockAt = LockStore.startLock(this, durationMs,
                new HashSet<>(selectedPkgs), beast);
        AlarmScheduler.scheduleUnlock(this, unlockAt);
        MonitoringStarter.start(this);

        String when = DateFormat.getTimeInstance().format(new Date(unlockAt));
        toast("Locked until " + when + " (" + selectedPkgs.size() + " app(s))");
        refreshStatus();
    }

    private void stopLock() {
        if (!LockStore.isLocked(this)) {
            toast("No active lock");
            return;
        }
        if (LockStore.isBeastMode(this)) {
            toast("Strict mode is on — the lock cannot be stopped early");
            return;
        }
        LockStore.clear(this);
        AlarmScheduler.cancelUnlock(this);
        MonitoringStarter.stop(this);
        toast("Lock ended");
        refreshStatus();
    }

    // ----------------------------------------------------------- status/UI

    private void refreshStatus() {
        if (statusView == null) return;
        boolean locked = LockStore.isLocked(this);
        if (locked) {
            long remaining = LockStore.unlockAt(this) - System.currentTimeMillis();
            String when = DateFormat.getTimeInstance().format(new Date(LockStore.unlockAt(this)));
            boolean beast = LockStore.isBeastMode(this);
            statusView.setText("🔒 Locked for " + LockStore.formatRemaining(remaining)
                    + " more (until " + when + ")"
                    + (beast ? " — strict mode" : ""));
        } else {
            // A stored but expired deadline may linger if no receiver ran:
            // the service/alarm clean it, but reflect reality here.
            if (LockStore.unlockAt(this) > 0L) {
                LockStore.clear(this);
                AlarmScheduler.cancelUnlock(this);
            }
            statusView.setText("No active lock. Pick apps + duration, then Start Lock.");
        }
        startButton.setEnabled(!locked);
        stopButton.setEnabled(locked && !LockStore.isBeastMode(this));
        strictCheckBox.setEnabled(!locked);
        durationSpinner.setEnabled(!locked);
        customMinutesView.setEnabled(!locked);
        for (CheckBox cb : appCheckBoxes) {
            cb.setEnabled(!locked);
        }
    }

    private void refreshPermissions() {
        permUsageView.setText("Usage Access: " + (hasUsageAccess() ? "✓ granted" : "✗ NOT granted"));
        permExactView.setText("Exact Alarms: "
                + (AlarmScheduler.canScheduleExact(this) ? "✓ granted" : "✗ NOT granted"));
        if (Build.VERSION.SDK_INT >= 33) {
            boolean granted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED;
            permNotifView.setText("Notifications: " + (granted ? "✓ granted" : "✗ NOT granted"));
        } else {
            permNotifView.setText("Notifications: ✓ granted (Android < 13)");
        }
        permBatteryView.setText("Battery optimisation: "
                + (isIgnoringBatteryOptimizations() ? "✓ exempt" : "✗ NOT exempt (recommended)"));
    }

    private boolean hasUsageAccess() {
        AppOpsManager appOps = (AppOpsManager) getSystemService(APP_OPS_SERVICE);
        if (appOps == null) return false;
        int mode = appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), getPackageName());
        return mode == AppOpsManager.MODE_ALLOWED;
    }

    private boolean isIgnoringBatteryOptimizations() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_POST_NOTIFICATIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_POST_NOTIFICATIONS) {
            refreshPermissions();
        }
    }

    // ------------------------------------------------------------- updates

    /** @param manual true when tapped by the user (show result toasts/dialogs even if just prompted). */
    private void checkForUpdates(boolean manual) {
        if (updateStatusView != null) {
            updateStatusView.setText("Checking GitHub for updates…");
        }
        new Thread(() -> UpdateChecker.checkForUpdate(this, new UpdateChecker.Callback() {
            @Override
            public void onUpdateAvailable(UpdateChecker.UpdateInfo info) {
                runOnUiThread(() -> {
                    if (updateStatusView != null) {
                        updateStatusView.setText("Update available: " + info.tag
                                + " (you have " + UpdateChecker.currentVersionName(MainActivity.this) + ")");
                    }
                    if (!updatePrompted || manual) {
                        updatePrompted = true;
                        showUpdateDialog(info);
                    }
                });
            }

            @Override
            public void onUpToDate() {
                runOnUiThread(() -> {
                    if (updateStatusView != null) {
                        updateStatusView.setText("Version "
                                + UpdateChecker.currentVersionName(MainActivity.this)
                                + " — you're up to date.");
                    }
                    if (manual) toast("You're up to date");
                });
            }

            @Override
            public void onError(String message) {
                runOnUiThread(() -> {
                    if (updateStatusView != null) {
                        updateStatusView.setText("Update check failed (offline?). "
                                + "Tap \"Check for updates\" to retry.");
                    }
                    if (manual) toast("Update check failed: " + message);
                });
            }
        }), "check-update").start();
    }

    private void showUpdateDialog(UpdateChecker.UpdateInfo info) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this)
                .setTitle("LuckLock " + info.tag + " is available")
                .setMessage("A newer version was published on GitHub. "
                        + "Download and install it now? Your lock settings are kept.")
                .setPositiveButton("Download & install", (d, w) -> downloadAndInstall(info))
                .setNegativeButton("Later", null)
                .show();
    }

    private void downloadAndInstall(UpdateChecker.UpdateInfo info) {
        AlertDialog progress = new AlertDialog.Builder(this)
                .setTitle("Downloading update…")
                .setMessage(info.tag + " — this takes a few seconds.")
                .setCancelable(false)
                .show();
        new Thread(() -> {
            try {
                java.io.File apk = UpdateChecker.downloadApk(this, info);
                runOnUiThread(() -> {
                    progress.dismiss();
                    installDownloadedApk(apk);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    progress.dismiss();
                    toast("Download failed: " + e.getMessage());
                    if (updateStatusView != null) {
                        updateStatusView.setText("Update download failed. Tap \"Check for updates\" to retry.");
                    }
                });
            }
        }, "download-update").start();
    }

    private void installDownloadedApk(java.io.File apk) {
        if (!UpdateInstaller.canRequestInstalls(this)) {
            new AlertDialog.Builder(this)
                    .setTitle("Allow installs")
                    .setMessage("Android requires you to allow this app to install updates. "
                            + "Grant it, then tap Download & install again.")
                    .setPositiveButton("Open Settings", (d, w) ->
                            startActivity(UpdateInstaller.unknownSourcesSettingsIntent(this)))
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        boolean started = UpdateInstaller.install(this, apk);
        if (started) {
            toast("Confirm the install in the system dialog");
        } else {
            toast("Install failed — try the manual Check for updates flow again");
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}

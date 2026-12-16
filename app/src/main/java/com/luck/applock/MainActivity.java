package com.luck.applock;

import android.Manifest;
import android.app.Activity;
import android.app.AppOpsManager;
import android.app.Dialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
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
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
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
 * LuckLock home — deliberately minimal:
 *   status → apps → duration → strict → one primary button.
 * The app list lives in a dialog so the home screen never scrolls past the
 * controls. Permission rows are compact and vanish once everything is granted.
 * Enforcement stays in MonitoringService/LockStore/BootReceiver.
 */
public class MainActivity extends Activity {

    private static final int REQUEST_POST_NOTIFICATIONS = 42;

    private static final int BG = Color.parseColor("#F7F8FA");
    private static final int SURFACE = Color.WHITE;
    private static final int TEXT = Color.parseColor("#111827");
    private static final int TEXT_SECONDARY = Color.parseColor("#6B7280");
    private static final int ACCENT = Color.parseColor("#2563EB");
    private static final int DANGER = Color.parseColor("#DC2626");
    private static final int SUCCESS = Color.parseColor("#16A34A");
    private static final int WARNING = Color.parseColor("#D97706");
    private static final int DIVIDER = Color.parseColor("#E5E7EB");
    private static final int CHIP_BG = Color.parseColor("#F3F4F6");

    private static final int[] PRESET_MINUTES = {15, 30, 60, 120, 240};
    private static final String[] PRESET_LABELS = {"15m", "30m", "1h", "2h", "4h"};

    private final Set<String> selectedPkgs = new HashSet<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<ResolveInfo> allApps = new ArrayList<>();

    private LinearLayout permissionsCard;
    private final List<TextView> permDots = new ArrayList<>();
    private final List<Button> permButtons = new ArrayList<>();

    private TextView statusView;
    private TextView statusSubView;
    private TextView appsValue;
    private TextView appsChevron;
    private final List<TextView> durationChips = new ArrayList<>();
    private int selectedPreset = 1; // 30m
    private Integer customMinutes = null;
    private Switch strictSwitch;
    private Button startButton;
    private Button stopButton;
    private TextView updateStatusView;
    private boolean updatePrompted = false;
    private Dialog updateDialog;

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
        // Kid Space owns the device while active; the app icon and recents
        // must not turn it into a settings screen. The parent reaches the
        // setup flow only after the PIN exits Kid Space.
        if (KidStore.isActive(this)) {
            showKidSpace();
            return;
        }
        buildUi();
        if (LockStore.isLocked(this)) applyDurationFromActiveLock();
        loadAppsAsync();
        checkForUpdates(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (KidStore.isActive(this)) {
            showKidSpace();
            return;
        }
        // Self-heal: if a lock is active but monitoring died (reboot race,
        // OEM kill), opening the app revives it immediately — starts from
        // the foreground activity are always allowed.
        if (LockStore.isLocked(this)) {
            MonitoringStarter.ensureRunning(this);
        }
        refreshPermissions();
        refreshStatus();
        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    private void showKidSpace() {
        handler.removeCallbacks(ticker);
        startActivity(new Intent(this, KidSpaceActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        finish();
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

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private GradientDrawable roundedStroke(int fill, int stroke, int radiusDp) {
        GradientDrawable d = rounded(fill, radiusDp);
        d.setStroke(dp(1), stroke);
        return d;
    }

    private TextView text(String value, int sizeSp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(value);
        tv.setTextSize(sizeSp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private TextView sectionLabel(String value) {
        TextView tv = text(value.toUpperCase(), 11, TEXT_SECONDARY, true);
        try {
            tv.setLetterSpacing(0.12f);
        } catch (Exception ignored) {
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(24);
        lp.bottomMargin = dp(10);
        tv.setLayoutParams(lp);
        return tv;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(SURFACE, 16));
        card.setPadding(dp(16), dp(12), dp(16), dp(12));
        try {
            card.setElevation(dp(1));
        } catch (Exception ignored) {
        }
        return card;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(24), dp(20), dp(28));
        scroll.addView(root);

        // Header ------------------------------------------------------
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        ImageView iconBox = new ImageView(this);
        iconBox.setImageResource(android.R.drawable.ic_lock_lock);
        iconBox.setColorFilter(Color.WHITE);
        iconBox.setBackground(rounded(ACCENT, 12));
        iconBox.setPadding(dp(9), dp(9), dp(9), dp(9));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(42), dp(42));
        iconLp.rightMargin = dp(12);
        iconBox.setLayoutParams(iconLp);
        header.addView(iconBox);

        header.addView(text("LuckLock", 22, TEXT, true));
        root.addView(header);

        // Status --------------------------------------------------------
        LinearLayout statusCard = card();
        statusCard.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        scLp.topMargin = dp(20);
        statusCard.setLayoutParams(scLp);
        statusView = text("No active lock", 20, TEXT, true);
        statusSubView = text("", 13, TEXT_SECONDARY, false);
        statusSubView.setPadding(0, dp(4), 0, 0);
        statusSubView.setVisibility(View.GONE);
        statusCard.addView(statusView);
        statusCard.addView(statusSubView);
        root.addView(statusCard);

        // Permissions (hidden once all granted) -------------------------
        permissionsCard = card();
        LinearLayout.LayoutParams pcLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pcLp.topMargin = dp(12);
        permissionsCard.setLayoutParams(pcLp);
        TextView permTitle = text("Permissions", 14, TEXT, true);
        permissionsCard.addView(permTitle);
        addPermissionRow("Usage access", () ->
                startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)));
        addPermissionRow("Exact alarms", () -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                startActivity(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                        .setData(Uri.parse("package:" + getPackageName())));
            } else {
                toast("Allowed by default on this Android version");
            }
        });
        addPermissionRow("Display over apps", () ->
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                        .setData(Uri.parse("package:" + getPackageName()))));
        if (Build.VERSION.SDK_INT >= 33) {
            addPermissionRow("Notifications", this::requestNotificationPermissionIfNeeded);
        }
        addPermissionRow("Battery exemption", () -> {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:" + getPackageName()));
            try {
                startActivity(intent);
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        });
        addPermissionRow("Accessibility", () ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(permissionsCard);

        // Apps ----------------------------------------------------------
        root.addView(sectionLabel("Apps to block"));
        LinearLayout appsCard = card();
        appsCard.setPadding(dp(16), dp(14), dp(12), dp(14));
        appsCard.setOnClickListener(v -> {
            if (LockStore.isLocked(this)) {
                toast("Apps are locked");
            } else {
                showAppPicker();
            }
        });
        LinearLayout appsRow = new LinearLayout(this);
        appsRow.setOrientation(LinearLayout.HORIZONTAL);
        appsRow.setGravity(Gravity.CENTER_VERTICAL);
        appsValue = text("Choose apps", 15, TEXT, false);
        appsValue.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        appsRow.addView(appsValue);
        appsChevron = text("›", 24, TEXT_SECONDARY, false);
        appsChevron.setPadding(dp(8), 0, dp(4), 0);
        appsRow.addView(appsChevron);
        appsCard.addView(appsRow);
        root.addView(appsCard);

        // Duration ------------------------------------------------------
        root.addView(sectionLabel("Duration"));
        LinearLayout durationGrid = new LinearLayout(this);
        durationGrid.setOrientation(LinearLayout.VERTICAL);

        LinearLayout rowOne = new LinearLayout(this);
        rowOne.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout rowTwo = new LinearLayout(this);
        rowTwo.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowTwoLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowTwoLp.topMargin = dp(8);
        rowTwo.setLayoutParams(rowTwoLp);

        for (int i = 0; i < PRESET_LABELS.length; i++) {
            final int index = i;
            TextView chip = durationChip(PRESET_LABELS[i]);
            int position = i < 3 ? i : i - 3;
            setChipMargins(chip, position == 0, position == 2);
            chip.setOnClickListener(v -> {
                if (LockStore.isLocked(this)) return;
                customMinutes = null;
                selectedPreset = index;
                refreshChips();
            });
            durationChips.add(chip);
            (i < 3 ? rowOne : rowTwo).addView(chip);
        }

        TextView customChip = durationChip("Custom");
        setChipMargins(customChip, false, true);
        customChip.setOnClickListener(v -> {
            if (!LockStore.isLocked(this)) showCustomDurationDialog();
        });
        durationChips.add(customChip);
        rowTwo.addView(customChip);

        durationGrid.addView(rowOne);
        durationGrid.addView(rowTwo);
        root.addView(durationGrid);
        refreshChips();

        // Strict mode ---------------------------------------------------
        LinearLayout strictRow = new LinearLayout(this);
        strictRow.setOrientation(LinearLayout.HORIZONTAL);
        strictRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams strictLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        strictLp.topMargin = dp(22);
        strictRow.setLayoutParams(strictLp);
        LinearLayout strictTexts = new LinearLayout(this);
        strictTexts.setOrientation(LinearLayout.VERTICAL);
        strictTexts.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        strictTexts.addView(text("Strict mode", 15, TEXT, true));
        TextView strictHint = text("Can't end the lock early", 12, TEXT_SECONDARY, false);
        strictHint.setPadding(0, dp(2), 0, 0);
        strictTexts.addView(strictHint);
        strictRow.addView(strictTexts);
        strictSwitch = new Switch(this);
        strictRow.addView(strictSwitch);
        root.addView(strictRow);

        // Actions -------------------------------------------------------
        startButton = primaryButton("Start lock");
        startButton.setOnClickListener(v -> startLock());
        LinearLayout.LayoutParams startLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(54));
        startLp.topMargin = dp(22);
        startButton.setLayoutParams(startLp);
        root.addView(startButton);

        stopButton = new Button(this);
        stopButton.setText("End lock early");
        stopButton.setAllCaps(false);
        stopButton.setTextColor(DANGER);
        stopButton.setTextSize(15);
        stopButton.setBackground(roundedStroke(Color.WHITE, DIVIDER, 14));
        stopButton.setOnClickListener(v -> confirmEndLock());
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(50));
        stopLp.topMargin = dp(10);
        stopButton.setLayoutParams(stopLp);
        stopButton.setVisibility(View.GONE);
        root.addView(stopButton);

        // Kid Space ----------------------------------------------------
        root.addView(sectionLabel("Kid Space"));
        LinearLayout kidCard = card();
        kidCard.setPadding(dp(16), dp(14), dp(12), dp(14));
        kidCard.setOnClickListener(v -> startActivity(
                new Intent(this, KidSpaceActivity.class)
                        .putExtra(KidSpaceActivity.EXTRA_SETUP, true)));
        LinearLayout kidRow = new LinearLayout(this);
        kidRow.setOrientation(LinearLayout.HORIZONTAL);
        kidRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout kidTexts = new LinearLayout(this);
        kidTexts.setOrientation(LinearLayout.VERTICAL);
        kidTexts.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        kidTexts.addView(text("Kid Space", 15, TEXT, true));
        TextView kidHint = text("A simple home with chosen apps", 12, TEXT_SECONDARY, false);
        kidHint.setPadding(0, dp(2), 0, 0);
        kidTexts.addView(kidHint);
        kidRow.addView(kidTexts);
        TextView kidChevron = text("›", 24, TEXT_SECONDARY, false);
        kidChevron.setPadding(dp(8), 0, dp(4), 0);
        kidRow.addView(kidChevron);
        kidCard.addView(kidRow);
        root.addView(kidCard);

        // Footer --------------------------------------------------------
        updateStatusView = text("", 12, TEXT_SECONDARY, false);
        updateStatusView.setGravity(Gravity.CENTER);
        updateStatusView.setVisibility(View.GONE);
        LinearLayout.LayoutParams usLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        usLp.topMargin = dp(24);
        updateStatusView.setLayoutParams(usLp);
        root.addView(updateStatusView);

        // Absorbs leftover height so the footer sits at the bottom on tall
        // screens, while collapsing to zero when the content is scrollable.
        View footerSpacer = new View(this);
        footerSpacer.setLayoutParams(new LinearLayout.LayoutParams(
                0, 0, 1f));
        root.addView(footerSpacer);

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        footerLp.topMargin = dp(18);
        footer.setLayoutParams(footerLp);

        TextView versionView = text(
                "v" + UpdateChecker.currentVersionName(this), 12, TEXT_SECONDARY, false);
        footer.addView(versionView);
        TextView dot = text("  ·  ", 12, TEXT_SECONDARY, false);
        footer.addView(dot);
        TextView checkUpdates = text("Check for updates", 12, ACCENT, true);
        checkUpdates.setPadding(dp(6), dp(8), dp(6), dp(8));
        checkUpdates.setOnClickListener(v -> checkForUpdates(true));
        footer.addView(checkUpdates);
        root.addView(footer);

        setContentView(scroll);
    }

    private TextView durationChip(String label) {
        TextView chip = text(label, 14, TEXT, true);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(10), 0, dp(10), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, dp(44), 1f);
        chip.setLayoutParams(lp);
        return chip;
    }

    private void setChipMargins(TextView chip, boolean first, boolean last) {
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) chip.getLayoutParams();
        lp.leftMargin = first ? 0 : dp(4);
        lp.rightMargin = last ? 0 : dp(4);
        chip.setLayoutParams(lp);
    }

    private Button primaryButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.WHITE);
        b.setBackground(rounded(ACCENT, 14));
        return b;
    }

    private String customDurationLabel() {
        if (customMinutes == null) return "Custom";
        int m = customMinutes;
        if (m < 60) return m + "m";
        if (m % 60 == 0) return (m / 60) + "h";
        return m + "m";
    }

    private void refreshChips() {
        for (int i = 0; i < durationChips.size(); i++) {
            TextView chip = durationChips.get(i);
            boolean isCustom = i == durationChips.size() - 1;
            if (isCustom) chip.setText(customDurationLabel());
            boolean selected = isCustom ? customMinutes != null : (customMinutes == null && i == selectedPreset);
            chip.setBackground(selected
                    ? rounded(ACCENT, 12)
                    : roundedStroke(CHIP_BG, DIVIDER, 12));
            chip.setTextColor(selected ? Color.WHITE : TEXT);
        }
    }

    private void addPermissionRow(String label, Runnable onGrant) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(9), 0, dp(9));

        TextView dot = text("●", 10, WARNING, false);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dotLp.rightMargin = dp(10);
        dot.setLayoutParams(dotLp);
        row.addView(dot);
        permDots.add(dot);

        TextView name = text(label, 14, TEXT, false);
        name.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(name);

        Button grant = new Button(this);
        grant.setText("Grant");
        grant.setAllCaps(false);
        grant.setTextSize(13);
        grant.setTextColor(ACCENT);
        grant.setBackground(null);
        grant.setPadding(dp(8), dp(4), dp(2), dp(4));
        grant.setOnClickListener(v -> onGrant.run());
        permButtons.add(grant);
        row.addView(grant);

        permissionsCard.addView(row);
    }

    // ------------------------------------------------------------ app list

    private void loadAppsAsync() {
        Set<String> previouslySelected = LockStore.selectedPackages(this);
        if (LockStore.isLocked(this)) {
            previouslySelected = LockStore.blockedPackages(this);
        }
        final Set<String> initialChecked = new HashSet<>(previouslySelected);
        selectedPkgs.clear();
        selectedPkgs.addAll(initialChecked);
        updateAppsValue();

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
            // One row per package: queryIntentActivities can return several
            // launcher activities/aliases for the same app (e.g. Search +
            // VoiceSearch). Duplicate rows share one selection entry, so
            // tapping the second copy toggles the app back OFF while the
            // first row still shows checked — reads as a duplicate that
            // needs to be clicked again.
            java.util.Set<String> seenPkgs = new HashSet<>();
            List<ResolveInfo> deduped = new ArrayList<>();
            for (ResolveInfo ri : filtered) {
                if (seenPkgs.add(ri.activityInfo.packageName)) {
                    deduped.add(ri);
                }
            }
            runOnUiThread(() -> {
                allApps.clear();
                allApps.addAll(deduped);
                updateAppsValue();
            });
        }, "load-apps").start();
    }

    private void updateAppsValue() {
        if (appsValue == null) return;
        int n = selectedPkgs.size();
        if (n == 0) {
            appsValue.setText("Choose apps");
            appsValue.setTextColor(TEXT_SECONDARY);
        } else if (n == 1) {
            appsValue.setText("1 app selected");
            appsValue.setTextColor(TEXT);
        } else {
            appsValue.setText(n + " apps selected");
            appsValue.setTextColor(TEXT);
        }
    }

    private void showAppPicker() {
        if (allApps.isEmpty()) {
            toast("Still loading apps…");
            return;
        }
        final Set<String> temp = new HashSet<>(selectedPkgs);
        PackageManager pm = getPackageManager();

        LinearLayout panel = dialogPanel("Apps to block");

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(8), 0, dp(8), dp(4));

        for (ResolveInfo ri : allApps) {
            String pkg = ri.activityInfo.packageName;
            String label = ri.loadLabel(pm).toString();
            Drawable icon = ri.loadIcon(pm);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(8), dp(12), dp(8));
            row.setBackgroundResource(selectableItemBackground());
            row.setOnClickListener(v -> {
                boolean now = !temp.contains(pkg);
                if (now) temp.add(pkg); else temp.remove(pkg);
                for (int i = 0; i < row.getChildCount(); i++) {
                    View child = row.getChildAt(i);
                    if (child instanceof CheckBox) ((CheckBox) child).setChecked(now);
                }
            });

            ImageView iconView = new ImageView(this);
            iconView.setImageDrawable(icon);
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(34), dp(34));
            iconLp.rightMargin = dp(12);
            iconView.setLayoutParams(iconLp);
            row.addView(iconView);

            TextView name = text(label, 15, TEXT, false);
            name.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(name);

            CheckBox checkBox = new CheckBox(this);
            checkBox.setChecked(temp.contains(pkg));
            checkBox.setClickable(false);
            checkBox.setFocusable(false);
            row.addView(checkBox);

            list.addView(row);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(list);
        // 50dp rows → 400dp shows exactly eight rows, so the list never ends
        // with a half-clipped app name.
        int listHeight = Math.min(dp(400),
                (int) (getResources().getDisplayMetrics().heightPixels * 0.56f));
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, listHeight));
        panel.addView(scroll);
        panel.addView(dialogDivider());

        LinearLayout buttons = dialogButtons();
        TextView cancel = dialogTextButton("Cancel", TEXT_SECONDARY, false);
        TextView done = dialogTextButton("Done", ACCENT, true);
        buttons.addView(cancel);
        buttons.addView(done);
        panel.addView(buttons);

        Dialog dialog = new Dialog(this);
        showRoundedDialog(dialog, panel);
        cancel.setOnClickListener(v -> dialog.dismiss());
        done.setOnClickListener(v -> {
            selectedPkgs.clear();
            selectedPkgs.addAll(temp);
            LockStore.saveSelection(this, selectedPkgs);
            updateAppsValue();
            dialog.dismiss();
        });
    }

    // -------------------------------------------------------------- actions

    private long chosenDurationMs() {
        long minutes = customMinutes != null ? customMinutes : PRESET_MINUTES[selectedPreset];
        if (minutes <= 0) return -1;
        return minutes * 60_000L;
    }

    /** After process death/reinstall, show the duration of the running lock. */
    private void applyDurationFromActiveLock() {
        long started = LockStore.startedAt(this);
        long unlockAt = LockStore.unlockAt(this);
        if (started <= 0L || unlockAt <= started) return;
        int minutes = Math.max(1, Math.round((unlockAt - started) / 60_000f));
        for (int i = 0; i < PRESET_MINUTES.length; i++) {
            if (PRESET_MINUTES[i] == minutes) {
                customMinutes = null;
                selectedPreset = i;
                refreshChips();
                return;
            }
        }
        customMinutes = minutes;
        refreshChips();
    }

    private void showCustomDurationDialog() {
        LinearLayout panel = dialogPanel("Custom duration");

        EditText input = new EditText(this);
        input.setHint("Minutes");
        input.setTextSize(16);
        input.setTextColor(TEXT);
        input.setHintTextColor(TEXT_SECONDARY);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        input.setBackground(roundedStroke(CHIP_BG, DIVIDER, 12));
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        if (customMinutes != null) input.setText(String.valueOf(customMinutes));
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        inputLp.leftMargin = dp(24);
        inputLp.rightMargin = dp(24);
        inputLp.bottomMargin = dp(6);
        panel.addView(input, inputLp);

        panel.addView(dialogDivider());
        LinearLayout buttons = dialogButtons();
        TextView cancel = dialogTextButton("Cancel", TEXT_SECONDARY, false);
        TextView set = dialogTextButton("Set", ACCENT, true);
        buttons.addView(cancel);
        buttons.addView(set);
        panel.addView(buttons);

        Dialog dialog = new Dialog(this);
        showRoundedDialog(dialog, panel);
        cancel.setOnClickListener(v -> dialog.dismiss());
        set.setOnClickListener(v -> {
            String raw = input.getText().toString().trim();
            int minutes;
            try {
                minutes = Integer.parseInt(raw);
            } catch (NumberFormatException e) {
                toast("Enter minutes");
                return;
            }
            if (minutes < 1 || minutes > 1440) {
                toast("1 to 1440 minutes");
                return;
            }
            customMinutes = minutes;
            refreshChips();
            dialog.dismiss();
        });
        input.requestFocus();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                            | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
    }

    // ------------------------------------------------------------- dialogs

    private LinearLayout dialogPanel(String title) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(rounded(SURFACE, 20));
        panel.setPadding(0, dp(22), 0, 0);
        TextView titleView = text(title, 20, TEXT, true);
        titleView.setPadding(dp(24), 0, dp(24), dp(14));
        panel.addView(titleView);
        return panel;
    }

    private LinearLayout dialogButtons() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(4), dp(12), dp(6));
        return row;
    }

    private TextView dialogTextButton(String label, int color, boolean bold) {
        TextView button = text(label, 14, color, bold);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(16), dp(12), dp(16), dp(12));
        button.setBackgroundResource(selectableItemBackgroundBorderless());
        return button;
    }

    private View dialogDivider() {
        View divider = new View(this);
        divider.setBackgroundColor(DIVIDER);
        divider.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));
        return divider;
    }

    private Dialog showMessageDialog(String title, String message,
                                   String positiveLabel, int positiveColor,
                                   String negativeLabel, Runnable onPositive) {
        LinearLayout panel = dialogPanel(title);

        TextView body = text(message, 14, TEXT_SECONDARY, false);
        body.setLineSpacing(dp(3), 1f);
        body.setPadding(dp(24), 0, dp(24), dp(18));
        panel.addView(body);
        panel.addView(dialogDivider());

        LinearLayout buttons = dialogButtons();
        TextView negative = dialogTextButton(negativeLabel, TEXT_SECONDARY, false);
        TextView positive = dialogTextButton(positiveLabel, positiveColor, true);
        buttons.addView(negative);
        buttons.addView(positive);
        panel.addView(buttons);

        Dialog dialog = new Dialog(this);
        showRoundedDialog(dialog, panel);
        negative.setOnClickListener(v -> dialog.dismiss());
        positive.setOnClickListener(v -> {
            dialog.dismiss();
            onPositive.run();
        });
        return dialog;
    }

    private Dialog showProgressDialog(String title, String message) {
        LinearLayout panel = dialogPanel(title);

        TextView body = text(message, 14, TEXT_SECONDARY, false);
        body.setPadding(dp(24), 0, dp(24), dp(12));
        panel.addView(body);

        ProgressBar bar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        bar.getIndeterminateDrawable().setTint(ACCENT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(4));
        lp.leftMargin = dp(24);
        lp.rightMargin = dp(24);
        lp.bottomMargin = dp(24);
        panel.addView(bar, lp);

        Dialog dialog = new Dialog(this);
        showRoundedDialog(dialog, panel);
        dialog.setCancelable(false);
        return dialog;
    }

    private void showRoundedDialog(Dialog dialog, View panel) {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(panel);
        dialog.show();
        Window window = dialog.getWindow();
        if (window == null) return;
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setDimAmount(0.45f);
        int width = (int) (getResources().getDisplayMetrics().widthPixels * 0.92f);
        window.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
    }

    private int selectableItemBackground() {
        android.util.TypedValue value = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, value, true);
        return value.resourceId;
    }

    private int selectableItemBackgroundBorderless() {
        android.util.TypedValue value = new android.util.TypedValue();
        getTheme().resolveAttribute(
                android.R.attr.selectableItemBackgroundBorderless, value, true);
        return value.resourceId;
    }

    private void startLock() {
        if (LockStore.isLocked(this)) {
            toast("Already locked");
            return;
        }
        if (selectedPkgs.isEmpty()) {
            showAppPicker();
            return;
        }
        long durationMs = chosenDurationMs();
        if (durationMs <= 0) {
            toast("Choose a duration");
            return;
        }
        if (!hasUsageAccess()) {
            permissionDialog("Usage Access is required",
                    "LuckLock needs it to see which app is open.",
                    new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
            return;
        }
        if (!AlarmScheduler.canScheduleExact(this)) {
            permissionDialog("Exact Alarms are required",
                    "So the lock ends on time, even after a restart.",
                    exactAlarmIntent());
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            permissionDialog("Display over apps is required",
                    "So the shield can cover a blocked app.",
                    new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                            .setData(Uri.parse("package:" + getPackageName())));
            return;
        }
        PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        if (powerManager != null
                && !powerManager.isIgnoringBatteryOptimizations(getPackageName())) {
            permissionDialog("Battery exemption is required",
                    "So the lock can restart itself after a reboot.",
                    new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            .setData(Uri.parse("package:" + getPackageName())));
            return;
        }
        if (!isAccessibilityEnabled()) {
            permissionDialog("Accessibility is required",
                    "So the lock restarts immediately after a reboot.",
                    new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestNotificationPermissionIfNeeded();
            toast("Allow notifications, then tap Start lock again");
            return;
        }

        long unlockAt = LockStore.startLock(this, durationMs,
                new HashSet<>(selectedPkgs), strictSwitch.isChecked());
        AlarmScheduler.scheduleUnlock(this, unlockAt);
        MonitoringStarter.ensureRunning(this);
        toast("Locked until " + DateFormat.getTimeInstance(
                DateFormat.SHORT).format(new Date(unlockAt)));
        refreshStatus();
    }

    private Intent exactAlarmIntent() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                    .setData(Uri.parse("package:" + getPackageName()));
        }
        return new Intent(Settings.ACTION_SETTINGS);
    }

    private void permissionDialog(String title, String message, Intent settingsIntent) {
        showMessageDialog(title, message, "Open settings", ACCENT, "Cancel",
                () -> {
                    try {
                        startActivity(settingsIntent);
                    } catch (Exception e) {
                        startActivity(new Intent(Settings.ACTION_SETTINGS));
                    }
                });
    }

    private void confirmEndLock() {
        if (!LockStore.isLocked(this)) return;
        if (LockStore.isBeastMode(this)) {
            toast("Strict mode is on");
            return;
        }
        showMessageDialog("End lock early?",
                "Your blocked apps will be available again right away.",
                "End lock", DANGER, "Keep lock", this::stopLock);
    }

    private void stopLock() {
        if (!LockStore.isLocked(this)) return;
        if (LockStore.isBeastMode(this)) {
            toast("Strict mode is on");
            return;
        }
        LockStore.clear(this);
        AlarmScheduler.cancelUnlock(this);
        AlarmScheduler.cancelMonitorRetry(this);
        MonitoringStarter.cancelMonitorJob(this);
        MonitoringStarter.stop(this);
        refreshStatus();
    }

    // ----------------------------------------------------------- status/UI

    private void refreshStatus() {
        if (statusView == null) return;
        boolean locked = LockStore.isLocked(this);
        if (locked) {
            long remaining = LockStore.unlockAt(this) - System.currentTimeMillis();
            String when = DateFormat.getTimeInstance(
                    DateFormat.SHORT).format(new Date(LockStore.unlockAt(this)));
            statusView.setText(LockStore.formatRemaining(remaining) + " left");
            statusView.setTextColor(ACCENT);
            String sub = "until " + when;
            if (LockStore.isBeastMode(this)) sub += "  ·  Strict";
            statusSubView.setText(sub);
            statusSubView.setVisibility(View.VISIBLE);
        } else {
            if (LockStore.unlockAt(this) > 0L) {
                LockStore.clear(this);
                AlarmScheduler.cancelUnlock(this);
                AlarmScheduler.cancelMonitorRetry(this);
                MonitoringStarter.cancelMonitorJob(this);
            }
            statusView.setText("No active lock");
            statusView.setTextColor(TEXT);
            statusSubView.setVisibility(View.GONE);
        }
        startButton.setVisibility(locked ? View.GONE : View.VISIBLE);
        stopButton.setVisibility(locked && !LockStore.isBeastMode(this)
                ? View.VISIBLE : View.GONE);
        strictSwitch.setEnabled(!locked);
        strictSwitch.setAlpha(locked ? 0.5f : 1f);
        for (TextView chip : durationChips) {
            chip.setEnabled(!locked);
            chip.setAlpha(locked ? 0.6f : 1f);
        }
        appsChevron.setVisibility(locked ? View.GONE : View.VISIBLE);
        refreshChips();
    }

    private void refreshPermissions() {
        boolean[] granted = permissionStates();
        boolean allGranted = true;
        for (int i = 0; i < permDots.size(); i++) {
            boolean g = i < granted.length && granted[i];
            if (!g) allGranted = false;
            permDots.get(i).setTextColor(g ? SUCCESS : WARNING);
            permButtons.get(i).setVisibility(g ? View.GONE : View.VISIBLE);
        }
        if (permissionsCard != null) {
            permissionsCard.setVisibility(allGranted ? View.GONE : View.VISIBLE);
        }
    }

    /** Order: usage, exact, overlay, notifications (API 33+ only), battery. */
    private boolean[] permissionStates() {
        List<Boolean> states = new ArrayList<>();
        states.add(hasUsageAccess());
        states.add(AlarmScheduler.canScheduleExact(this));
        states.add(Settings.canDrawOverlays(this));
        if (Build.VERSION.SDK_INT >= 33) {
            states.add(checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED);
        }
        states.add(isIgnoringBatteryOptimizations());
        states.add(isAccessibilityEnabled());
        boolean[] out = new boolean[states.size()];
        for (int i = 0; i < states.size(); i++) out[i] = states.get(i);
        return out;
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

    /** True when the user has enabled LuckLock's accessibility service. */
    private boolean isAccessibilityEnabled() {
        String enabled = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null || enabled.isEmpty()) return false;
        String full = getPackageName() + "/" + LuckAccessibilityService.class.getName();
        String shortForm = getPackageName() + "/."
                + LuckAccessibilityService.class.getSimpleName();
        for (String part : enabled.split(":")) {
            if (part.equalsIgnoreCase(full) || part.equalsIgnoreCase(shortForm)) {
                return true;
            }
        }
        return false;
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

    private void checkForUpdates(boolean manual) {
        if (manual && updateStatusView != null) {
            updateStatusView.setText("Checking for updates…");
            updateStatusView.setVisibility(View.VISIBLE);
        }
        new Thread(() -> UpdateChecker.checkForUpdate(this, new UpdateChecker.Callback() {
            @Override
            public void onUpdateAvailable(UpdateChecker.UpdateInfo info) {
                runOnUiThread(() -> {
                    if (updateStatusView != null) {
                        updateStatusView.setText("Update available");
                        updateStatusView.setVisibility(View.VISIBLE);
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
                        updateStatusView.setText("");
                        updateStatusView.setVisibility(View.GONE);
                    }
                    if (manual) toast("You're up to date");
                });
            }

            @Override
            public void onError(String message) {
                runOnUiThread(() -> {
                    if (updateStatusView != null) {
                        updateStatusView.setText("");
                        updateStatusView.setVisibility(View.GONE);
                    }
                    if (manual) toast("Update check failed");
                });
            }
        }), "check-update").start();
    }

    private void showUpdateDialog(UpdateChecker.UpdateInfo info) {
        if (isFinishing() || isDestroyed()) return;
        // Auto-check on launch and a manual footer tap can race: never
        // stack a second update dialog over the first.
        if (updateDialog != null && updateDialog.isShowing()) return;
        updateDialog = showMessageDialog("Update available",
                "LuckLock " + info.tag + " is ready to install. "
                        + "Your settings and active lock are kept.",
                "Download & install", ACCENT, "Later",
                () -> downloadAndInstall(info));
        updateDialog.setOnDismissListener(d -> updateDialog = null);
    }

    private void downloadAndInstall(UpdateChecker.UpdateInfo info) {
        Dialog progress = showProgressDialog("Downloading update",
                "This takes a few seconds.");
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
                    toast("Download failed");
                    if (updateStatusView != null) {
                        updateStatusView.setText("");
                        updateStatusView.setVisibility(View.GONE);
                    }
                });
            }
        }, "download-update").start();
    }

    private void installDownloadedApk(java.io.File apk) {
        if (!UpdateInstaller.canRequestInstalls(this)) {
            showMessageDialog("Allow installs",
                    "Android needs your permission to install updates. "
                            + "Grant it, then check for updates again.",
                    "Open settings", ACCENT, "Cancel",
                    () -> startActivity(
                            UpdateInstaller.unknownSourcesSettingsIntent(this)));
            return;
        }
        toast(UpdateInstaller.install(this, apk)
                ? "Confirm the install"
                : "Install failed");
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}

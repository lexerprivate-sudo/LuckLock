package com.luck.applock;

import android.Manifest;
import android.app.Activity;
import android.app.AppOpsManager;
import android.app.Dialog;
import android.app.KeyguardManager;
import android.app.role.RoleManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.content.pm.ApplicationInfo;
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
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Kid Space: a restricted Home screen with only the parent-selected apps.
 *
 * It has two faces:
 *  - inactive: setup (apps + parent PIN), launched from LuckLock;
 *  - active: the actual Home screen, with a small Parent button that requires
 *    the PIN before leaving.
 *
 * The activity is also registered as a HOME activity. LuckLock only becomes
 * the default Home after the user grants the role from this screen, and the
 * previous launcher is remembered so leaving Kid Space is not a trap.
 */
public class KidSpaceActivity extends Activity {

    public static final String EXTRA_SETUP = "kid_space_setup";

    private static final int REQ_HOME_ROLE = 71;
    private static final int REQ_HOME_SETTINGS = 72;
    private static final int REQ_DEVICE_CREDENTIAL = 73;
    private static final int REQ_NOTIFICATIONS = 74;

    private static final int BG = Color.parseColor("#F7F8FA");
    private static final int SURFACE = Color.WHITE;
    private static final int TEXT = Color.parseColor("#111827");
    private static final int TEXT_SECONDARY = Color.parseColor("#6B7280");
    private static final int ACCENT = Color.parseColor("#2563EB");
    private static final int DANGER = Color.parseColor("#DC2626");
    private static final int DIVIDER = Color.parseColor("#E5E7EB");
    private static final int CHIP_BG = Color.parseColor("#F3F4F6");

    private static volatile boolean sVisible;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<String> kidPkgs = new HashSet<>();
    private final List<ResolveInfo> allApps = new ArrayList<>();

    private final Runnable clockTicker = new Runnable() {
        @Override
        public void run() {
            updateClock();
            handler.postDelayed(this, 30_000L);
        }
    };

    private TextView appsValue;
    private TextView pinValue;
    private TextView clockView;
    private TextView dateView;
    private Dialog pinDialog;
    // android.window.OnBackAnimationCallback (API 34+), held as Object so
    // this class loads on older runtimes; only touched behind SDK checks.
    private Object backCallback;
    private boolean active;
    private boolean barsVisibleForDialog;
    private boolean pendingStart;
    private int pendingStartRetries;
    private boolean builtAfterUnlock;
    private int builtOrientation;
    private int activeBuildGeneration;
    private boolean timeReceiverRegistered;
    private View activeScrim;
    private TextView activeEmpty;
    private List<View> activeCells = new ArrayList<>();

    // Minute-aligned clock + wallpaper-change refresh while the home face
    // is resumed (the 30s ticker remains as a safety net).
    private final BroadcastReceiver timeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!active) return;
            updateClock();
            if (intent != null
                    && Intent.ACTION_WALLPAPER_CHANGED.equals(intent.getAction())) {
                applyWallpaperContrast(activeScrim, activeEmpty, activeCells);
                showSystemBars(isLightWallpaper());
            }
        }
    };

    public static boolean isVisible() {
        return sVisible;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Real-launcher wallpaper layer: without FLAG_SHOW_WALLPAPER the
        // system draws black behind our transparent window (shipped
        // launchers set this in onCreate). Setup keeps its opaque layout.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
        getWindow().setFormat(android.graphics.PixelFormat.TRANSLUCENT);
        if (Build.VERSION.SDK_INT >= 30) {
            // Edge-to-edge like shipped launchers: content draws behind
            // the (always-visible, transparent) system bars; insets are
            // applied as padding on the home surface.
            getWindow().setDecorFitsSystemWindows(false);
        }
        registerBackCallback();
        active = KidStore.isActive(this);
        if (active) {
            buildActiveUi();
        } else if (launchedAsHome() && !getIntent().getBooleanExtra(EXTRA_SETUP, false)) {
            if (!handleInactiveHomeLaunch()) {
                buildSetupUi();
                loadAppsAsync();
            }
        } else {
            buildSetupUi();
            loadAppsAsync();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (KidStore.isActive(this)) {
            if (!active) {
                active = true;
                buildActiveUi();
            } else {
                maybeRebuildAfterUnlock();
            }
            return;
        }
        if (active) {
            active = false;
            buildSetupUi();
            loadAppsAsync();
            return;
        }
        if (launchedAsHome() && !intent.getBooleanExtra(EXTRA_SETUP, false)) {
            if (handleInactiveHomeLaunch()) return;
        }
        buildSetupUi();
        loadAppsAsync();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // Reflow the grid for the new orientation (handled via configChanges,
        // so no recreation). Orientation-only: keyboard/resize config changes
        // must not rebuild (would lose search text/focus mid-typing).
        if (active && newConfig.orientation != builtOrientation) {
            buildActiveUi();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean nowActive = KidStore.isActive(this);
        if (nowActive != active) {
            active = nowActive;
            if (active) buildActiveUi();
            else {
                buildSetupUi();
                loadAppsAsync();
            }
        }
        if (active) {
            maybeRebuildAfterUnlock();
            sVisible = true;
            registerTimeReceiver();
            MonitoringStarter.ensureRunning(this);
            updateClock();
            handler.removeCallbacks(clockTicker);
            handler.postDelayed(clockTicker, 30_000L);
            enterImmersive();
        } else {
            sVisible = false;
            exitImmersive();
            if (pendingStart && missingPermission() == null && isDefaultHome()) {
                pendingStart = false;
                activateKidSpace();
            }
        }
    }

    @Override
    protected void onPause() {
        sVisible = false;
        handler.removeCallbacks(clockTicker);
        unregisterTimeReceiver();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        sVisible = false;
        handler.removeCallbacks(clockTicker);
        unregisterBackCallback();
        if (pinDialog != null) {
            pinDialog.dismiss();
            pinDialog = null;
        }
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (active) {
            // Kid Space is Home: Back must not reveal the normal launcher.
            // Shipped launchers never finish() on Back in their normal
            // state (Launcher3 routes it to a state callback); with the
            // dedicated home task this is also the root activity.
            return;
        }
        super.onBackPressed();
    }

    /**
     * Predictive-back consumption (API 34+), mirroring Launcher3's
     * OnBackAnimationCallback: started/progressed/cancelled are no-ops so the
     * gesture never previews the task underneath, and invoked Back is
     * swallowed while Kid Space is active (finishes setup when inactive,
     * matching the legacy default). Harmless where predictive back is not
     * opted in — the legacy onBackPressed above remains the path there.
     */
    @SuppressWarnings("deprecation")
    private void registerBackCallback() {
        if (Build.VERSION.SDK_INT < 34 || backCallback != null) return;
        android.window.OnBackAnimationCallback callback =
                new android.window.OnBackAnimationCallback() {
                    @Override
                    public void onBackStarted(android.window.BackEvent event) {
                    }

                    @Override
                    public void onBackProgressed(android.window.BackEvent event) {
                    }

                    @Override
                    public void onBackCancelled() {
                    }

                    @Override
                    public void onBackInvoked() {
                        if (active) return;
                        finish();
                    }
                };
        try {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
            backCallback = callback;
        } catch (Exception ignored) {
        }
    }

    private void unregisterBackCallback() {
        if (Build.VERSION.SDK_INT < 34 || backCallback == null) return;
        try {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                    (android.window.OnBackInvokedCallback) backCallback);
        } catch (Exception ignored) {
        }
        backCallback = null;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && active) {
            maybeRebuildAfterUnlock();
            if (!barsVisibleForDialog) enterImmersive();
        }
    }

    // ------------------------------------------------------------- setup UI

    private void buildSetupUi() {
        active = false;
        activeBuildGeneration++;
        setContentView(R.layout.activity_kid_space);
        // The layout is intentionally simple; the views below are filled by
        // the code in onCreate/onResume. This method exists so the setup
        // screen can be rebuilt after leaving active mode.

        TextView back = findViewById(R.id.kidSetupBack);
        TextView appsLabel = findViewById(R.id.kidSetupAppsValue);
        TextView pinLabel = findViewById(R.id.kidSetupPinValue);
        LinearLayout appsRow = findViewById(R.id.kidSetupAppsRow);
        LinearLayout pinRow = findViewById(R.id.kidSetupPinRow);
        Button start = findViewById(R.id.kidSetupStart);
        TextView note = findViewById(R.id.kidSetupNote);

        appsValue = appsLabel;
        pinValue = pinLabel;

        back.setOnClickListener(v -> finish());
        appsRow.setOnClickListener(v -> showAppPicker());
        pinRow.setOnClickListener(v -> showSetPinDialog());
        start.setOnClickListener(v -> startKidSpace());

        kidPkgs.clear();
        kidPkgs.addAll(KidStore.apps(this));
        updateSetupValues();

        note.setText("Calls still ring. Emergency calling stays available from the lock screen.");
        exitImmersive();
    }

    private void updateSetupValues() {
        if (appsValue != null) {
            int n = kidPkgs.size();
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
        if (pinValue != null) {
            if (KidStore.hasPin(this)) {
                pinValue.setText("PIN set · Tap to change");
                pinValue.setTextColor(TEXT);
            } else {
                pinValue.setText("Set a 4-digit PIN");
                pinValue.setTextColor(TEXT_SECONDARY);
            }
        }
    }

    private void loadAppsAsync() {
        final Set<String> stored = KidStore.apps(this);
        kidPkgs.clear();
        kidPkgs.addAll(stored);
        updateSetupValues();

        new Thread(() -> {
            PackageManager pm = getPackageManager();
            List<ResolveInfo> activities = pm.queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
            List<ResolveInfo> filtered = new ArrayList<>();
            for (ResolveInfo ri : activities) {
                if (ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (KidGuard.isSelectable(this, pkg)) filtered.add(ri);
            }
            Collections.sort(filtered, Comparator.comparing(
                    ri -> ri.loadLabel(pm).toString(), String.CASE_INSENSITIVE_ORDER));
            // One row per package (see MainActivity): multiple launcher
            // activities/aliases for one app would toggle the same
            // selection entry from two rows and desync the checkboxes.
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
            });
        }, "kid-apps").start();
    }

    private void showAppPicker() {
        if (allApps.isEmpty()) {
            toast("Still loading apps…");
            loadAppsAsync();
            return;
        }
        final Set<String> temp = new HashSet<>(kidPkgs);
        PackageManager pm = getPackageManager();

        LinearLayout panel = dialogPanel("Apps in Kid Space");
        TextView hint = text("Settings, Play Store and launchers are hidden for safety.",
                12, TEXT_SECONDARY, false);
        hint.setPadding(dp(24), 0, dp(24), dp(10));
        panel.addView(hint);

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
                if (now) temp.add(pkg);
                else temp.remove(pkg);
                for (int i = 0; i < row.getChildCount(); i++) {
                    View child = row.getChildAt(i);
                    if (child instanceof CheckBox) ((CheckBox) child).setChecked(now);
                }
            });

            ImageView iconView = new ImageView(this);
            iconView.setImageDrawable(icon);
            LinearLayout.LayoutParams iconLp =
                    new LinearLayout.LayoutParams(dp(34), dp(34));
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
            kidPkgs.clear();
            kidPkgs.addAll(temp);
            KidStore.setApps(this, kidPkgs);
            updateSetupValues();
            dialog.dismiss();
        });
    }

    // ------------------------------------------------------------- start/exit

    private void startKidSpace() {
        if (active) return;
        if (LockStore.isLocked(this)) {
            toast("End the timed lock first");
            return;
        }
        if (kidPkgs.isEmpty()) {
            toast("Choose at least one app");
            showAppPicker();
            return;
        }
        if (!KidStore.hasPin(this)) {
            toast("Set a parent PIN first");
            showSetPinDialog();
            return;
        }
        String missing = missingPermission();
        if (missing != null) {
            pendingStart = true;
            showPermissionDialog(missing);
            return;
        }
        if (!isDefaultHome()) {
            // Arm the resume/result retry: the role result (or the HOME
            // launch the system fires on grant) can arrive before
            // isDefaultHome() sees the new holder — without this the first
            // Start tap appears to do nothing and a second tap is needed.
            // Persisted too: the grant launches a fresh HOME-task instance
            // (handleInactiveHomeLaunch reads it there).
            pendingStart = true;
            KidStore.markPendingStart(this);
            requestHomeRole();
            return;
        }
        activateKidSpace();
    }

    private void activateKidSpace() {
        if (!isDefaultHome()) {
            toast("Set LuckLock as Home first");
            return;
        }
        KidStore.clearPendingStart(this);
        KidStore.setEverActive(this, true);
        KidStore.setActive(this, true);
        active = true;
        pendingStart = false;
        MonitoringStarter.ensureRunning(this);
        buildActiveUi();
        toast("Kid Space is on");
    }

    private void exitKidSpace() {
        KidStore.clearPendingStart(this);
        KidStore.setActive(this, false);
        active = false;
        sVisible = false;
        exitImmersive();
        if (LockStore.isLocked(this)) MonitoringStarter.ensureRunning(this);
        else MonitoringStarter.stop(this);
        // NOTE: do not clear the HOME preference here. LuckLock remains the
        // role holder until the parent picks another Home app in Settings
        // (restore dialog); while inactive, handleInactiveHomeLaunch()
        // forwards HOME presses to the previous launcher. Clearing the
        // preferred activity instead makes HOME ambiguous and dumps the
        // user into the system resolver with no default.
        // Replace the active Home with the configuration screen underneath
        // the restore dialog, so dismissing the dialog never leaves a stale
        // "Kid Space is on" screen behind.
        buildSetupUi();
        loadAppsAsync();
        showRestoreHomeDialog();
    }

    private void showRestoreHomeDialog() {
        LinearLayout panel = dialogPanel("Kid Space off");
        TextView body = text(
                "Choose your usual Home app in Settings so Home doesn't return to LuckLock.",
                14, TEXT_SECONDARY, false);
        body.setLineSpacing(dp(3), 1f);
        body.setPadding(dp(24), 0, dp(24), dp(18));
        panel.addView(body);
        panel.addView(dialogDivider());

        LinearLayout buttons = dialogButtons();
        TextView later = dialogTextButton("Later", TEXT_SECONDARY, false);
        TextView settings = dialogTextButton("Open settings", ACCENT, true);
        buttons.addView(later);
        buttons.addView(settings);
        panel.addView(buttons);

        Dialog dialog = new Dialog(this);
        showRoundedDialog(dialog, panel);
        later.setOnClickListener(v -> {
            dialog.dismiss();
            launchPreviousHomeOrMain();
        });
        settings.setOnClickListener(v -> {
            dialog.dismiss();
            try {
                startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
            } catch (Exception e) {
                toast("Open Settings > Apps > Default apps");
            }
            finish();
        });
    }

    private void launchPreviousHomeOrMain() {
        String previous = KidStore.previousHome(this);
        if (!previous.isEmpty() && !getPackageName().equals(previous)) {
            Intent home = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .setPackage(previous)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                startActivity(home);
                finish();
                return;
            } catch (Exception ignored) {
            }
        }
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        finish();
    }

    // ------------------------------------------------------------- active UI

    private void buildActiveUi() {
        active = true;
        builtAfterUnlock = isUserUnlockedNow();
        builtOrientation = getResources().getConfiguration().orientation;
        setContentView(R.layout.activity_kid_space_active);

        ImageView parent = findViewById(R.id.kidParentButton);
        LinearLayout grid = findViewById(R.id.kidAppGrid);
        TextView empty = findViewById(R.id.kidEmpty);
        EditText search = findViewById(R.id.kidSearch);
        View scrim = findViewById(R.id.kidScrim);
        clockView = findViewById(R.id.kidClock);
        dateView = findViewById(R.id.kidDate);
        activeScrim = findViewById(R.id.kidScrim);
        activeEmpty = empty;

        parent.setOnClickListener(v -> showParentPinDialog());
        // Long-pressing empty wallpaper also opens the parent PIN prompt
        // (gear button remains the discoverable path).
        View homeRoot = findViewById(R.id.kidHomeRoot);
        if (homeRoot != null) {
            homeRoot.setOnLongClickListener(v -> {
                if (active) showParentPinDialog();
                return true;
            });
            // Edge-to-edge insets like shipped launchers: wallpaper bleeds
            // behind the transparent bars; content is padded by status/
            // cutout (top/sides) and nav/IME (bottom) insets.
            homeRoot.setOnApplyWindowInsetsListener((v, insets) -> {
                int top = 0;
                int bottom = 0;
                int left = 0;
                int right = 0;
                if (Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets sb = insets.getInsetsIgnoringVisibility(
                            android.view.WindowInsets.Type.statusBars()
                                    | android.view.WindowInsets.Type.displayCutout());
                    android.graphics.Insets nb = insets.getInsetsIgnoringVisibility(
                            android.view.WindowInsets.Type.navigationBars());
                    int ime = insets.getInsets(
                            android.view.WindowInsets.Type.ime()).bottom;
                    top = sb.top;
                    left = sb.left;
                    right = sb.right;
                    bottom = Math.max(nb.bottom, ime);
                } else {
                    // Pre-30: status_bar_height resource (IME handled by
                    // adjustResize on these versions).
                    try {
                        int resId = getResources().getIdentifier(
                                "status_bar_height", "dimen", "android");
                        if (resId > 0) {
                            top = getResources().getDimensionPixelSize(resId);
                        }
                    } catch (Exception ignored) {
                    }
                }
                v.setPadding(left, top, right, bottom);
                return insets;
            });
        }
        grid.removeAllViews();
        updateClock();
        // Arm clock updates here too: activation via the Start tap swaps
        // content in-place without an onResume, so onResume-only arming
        // left the home clock frozen until the next pause/resume.
        registerTimeReceiver();
        handler.removeCallbacks(clockTicker);
        handler.postDelayed(clockTicker, 30_000L);

        final int generation = ++activeBuildGeneration;
        activeCells = Collections.emptyList();
        enterImmersive();
        new Thread(() -> {
            List<KidApp> loadedApps = loadKidApps();
            handler.post(() -> {
                if (generation == activeBuildGeneration && active && !isFinishing()) {
                    populateActiveApps(grid, empty, search, scrim, loadedApps);
                }
            });
        }, "kid-apps-load").start();
    }

    private void populateActiveApps(LinearLayout grid, TextView empty,
                                    EditText search, View scrim,
                                    List<KidApp> apps) {
        if (apps.isEmpty()) {
            empty.setText("No apps chosen yet.\nOpen LuckLock and add apps to Kid Space.");
            empty.setVisibility(View.VISIBLE);
            grid.setVisibility(View.GONE);
            search.setVisibility(View.GONE);
            activeCells = Collections.emptyList();
            applyWallpaperContrast(scrim, empty, Collections.emptyList());
            enterImmersive();
            return;
        }
        empty.setVisibility(View.GONE);
        grid.setVisibility(View.VISIBLE);
        List<View> cells = addAppGrid(grid, apps);
        activeCells = cells;

        // Search pill (pinned at the bottom, Pixel-style) when there are
        // many allowed apps; filters grid cells live.
        if (apps.size() > 8) {
            search.setVisibility(View.VISIBLE);
            search.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                }

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {
                }

                @Override
                public void afterTextChanged(Editable s) {
                    String q = s == null ? ""
                            : s.toString().trim().toLowerCase(Locale.ROOT);
                    int visible = 0;
                    for (int i = 0; i < apps.size(); i++) {
                        boolean show = q.isEmpty() || apps.get(i).label
                                .toLowerCase(Locale.ROOT).contains(q);
                        cells.get(i).setVisibility(show ? View.VISIBLE : View.GONE);
                        if (show) visible++;
                    }
                    if (visible == 0) {
                        empty.setText("No apps match your search");
                        empty.setVisibility(View.VISIBLE);
                    } else {
                        empty.setVisibility(View.GONE);
                    }
                }
            });
        } else {
            search.setVisibility(View.GONE);
        }

        applyWallpaperContrast(scrim, empty, cells);
        enterImmersive();
    }

    /**
     * White-on-wallpaper text fails on bright wallpapers. When the system
     * wallpaper's dominant color is light (WallpaperColors, API 27+),
     * switch the home to dark ink on a light scrim — the same adaptive
     * idea shipped launchers use. Dark wallpapers keep the original
     * white-on-dark-scrim treatment untouched.
     */
    private boolean isLightWallpaper() {
        if (Build.VERSION.SDK_INT < 27) return false;
        try {
            android.app.WallpaperManager wm =
                    android.app.WallpaperManager.getInstance(this);
            android.app.WallpaperColors colors = wm.getWallpaperColors(
                    android.app.WallpaperManager.FLAG_SYSTEM);
            if (colors == null || colors.getPrimaryColor() == null) return false;
            double lum = luminance(colors.getPrimaryColor().toArgb());
            try {
                if (colors.getSecondaryColor() != null) {
                    lum = (lum + luminance(colors.getSecondaryColor().toArgb())) / 2.0;
                }
            } catch (Exception ignored) {
            }
            return lum > 0.62;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * directBootAware first build (before first unlock) can only see
     * device-encrypted apps — credential-encrypted apps' labels/icons
     * fail to load and are skipped. Rebuild once unlocked. Checked from
     * onResume, onNewIntent (HOME press) and window-focus regain
     * (keyguard dismiss does not pause/resume the home activity).
     */
    private void maybeRebuildAfterUnlock() {
        if (active && !builtAfterUnlock && isUserUnlockedNow()) {
            buildActiveUi();
        }
    }

    private void registerTimeReceiver() {
        if (timeReceiverRegistered) return;
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_TIME_TICK);
            filter.addAction(Intent.ACTION_TIME_CHANGED);
            filter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            filter.addAction(Intent.ACTION_WALLPAPER_CHANGED);
            registerReceiver(timeReceiver, filter);
            timeReceiverRegistered = true;
        } catch (Exception ignored) {
        }
    }

    private void unregisterTimeReceiver() {
        if (!timeReceiverRegistered) return;
        try {
            unregisterReceiver(timeReceiver);
        } catch (Exception ignored) {
        }
        timeReceiverRegistered = false;
    }

    private boolean isUserUnlockedNow() {
        android.os.UserManager um =
                (android.os.UserManager) getSystemService(android.content.Context.USER_SERVICE);
        return um == null || um.isUserUnlocked();
    }

    private static double luminance(int argb) {
        return (0.299 * Color.red(argb) + 0.587 * Color.green(argb)
                + 0.114 * Color.blue(argb)) / 255.0;
    }

    private void applyWallpaperContrast(View scrim, TextView empty,
                                        List<View> cells) {
        if (!isLightWallpaper()) return;
        int ink = Color.parseColor("#111827");
        if (scrim != null) {
            scrim.setBackgroundResource(R.drawable.bg_home_scrim_light);
        }
        TextView[] texts = {clockView, dateView, empty};
        for (TextView tv : texts) {
            if (tv != null) {
                tv.setTextColor(ink);
                tv.setShadowLayer(0f, 0f, 0f, 0);
            }
        }
        for (View cell : cells) {
            if (!(cell instanceof LinearLayout)) continue;
            LinearLayout cellLayout = (LinearLayout) cell;
            if (cellLayout.getChildCount() > 1) {
                View label = cellLayout.getChildAt(1);
                if (label instanceof TextView) {
                    ((TextView) label).setTextColor(ink);
                    ((TextView) label).setShadowLayer(0f, 0f, 0f, 0);
                }
            }
        }
    }

    private List<KidApp> loadKidApps() {
        PackageManager pm = getPackageManager();
        List<KidApp> apps = new ArrayList<>();
        for (String pkg : KidStore.apps(this)) {
            try {
                ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
                if (pm.getLaunchIntentForPackage(pkg) == null) continue;
                KidApp app = new KidApp();
                app.pkg = pkg;
                app.label = pm.getApplicationLabel(info).toString();
                app.icon = pm.getApplicationIcon(info);
                apps.add(app);
            } catch (Exception ignored) {
            }
        }
        Collections.sort(apps, Comparator.comparing(
                app -> app.label, String.CASE_INSENSITIVE_ORDER));
        return apps;
    }

    /**
     * Default-home icon grid (4 columns, Pixel-style): icon over label
     * directly on the wallpaper, no cards or section chrome. Returns the
     * cells in app order for search filtering/contrast application.
     */
    private List<View> addAppGrid(LinearLayout grid, List<KidApp> apps) {
        List<View> cells = new ArrayList<>();
        // 4 columns on phones (portrait), 6 on wide/landscape/foldable
        // surfaces so cells don't squash when rotated.
        int cols = getResources().getConfiguration().screenWidthDp >= 600 ? 6 : 4;
        LinearLayout row = null;
        for (int i = 0; i < apps.size(); i++) {
            if (i % cols == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setPadding(0, 0, 0, dp(6));
                grid.addView(row);
            }
            View cell = appCell(apps.get(i));
            cells.add(cell);
            row.addView(cell, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        return cells;
    }

    private View appCell(KidApp app) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(dp(6), dp(12), dp(6), dp(12));
        cell.setMinimumHeight(dp(96));
        cell.setBackgroundResource(selectableItemBackground());
        cell.setContentDescription(app.label);

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(app.icon);
        cell.addView(icon, new LinearLayout.LayoutParams(dp(52), dp(52)));

        TextView label = text(app.label, 12, Color.WHITE, false);
        label.setShadowLayer(6f, 0f, 2f, 0x99000000);
        label.setGravity(Gravity.CENTER);
        label.setMaxLines(1);
        label.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        labelLp.topMargin = dp(6);
        label.setLayoutParams(labelLp);
        cell.addView(label);

        cell.setOnClickListener(v -> launchKidApp(app.pkg));
        return cell;
    }

    private void launchKidApp(String pkg) {
        if (!active || !KidStore.isActive(this)) return;
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) {
            toast("App unavailable");
            return;
        }
        try {
            startActivity(launch);
        } catch (Exception e) {
            toast("Could not open app");
        }
    }

    // ------------------------------------------------------------- parent PIN

    private void showSetPinDialog() {
        final String[] firstPin = new String[1];
        showPinInputDialog("Set parent PIN",
                "Choose 4 digits. This is the only way out of Kid Space.", false,
                pin -> {
                    firstPin[0] = pin;
                    handler.post(() -> showPinInputDialog("Confirm parent PIN",
                            "Enter the same 4 digits again.", false,
                            pin2 -> {
                                if (!pin.equals(pin2)) return "PINs don't match";
                                KidStore.setPin(this, pin);
                                updateSetupValues();
                                toast("Parent PIN set");
                                return null;
                            }));
                    return null;
                });
    }

    private void showParentPinDialog() {
        showPinInputDialog("Parent PIN",
                "Enter your 4-digit PIN to leave Kid Space.", true,
                pin -> {
                    long wait = KidStore.pinLockRemaining(this);
                    if (wait > 0L) {
                        return "Too many attempts. Try again in "
                                + ((wait + 999L) / 1000L) + "s";
                    }
                    if (!KidStore.checkPin(this, pin)) {
                        KidStore.recordPinFailure(this);
                        long after = KidStore.pinLockRemaining(this);
                        if (after > 0L) {
                            return "Too many attempts. Try again in "
                                    + ((after + 999L) / 1000L) + "s";
                        }
                        return "Wrong PIN";
                    }
                    KidStore.clearPinFailures(this);
                    handler.post(this::exitKidSpace);
                    return null;
                });
    }

    private interface PinResult {
        /** null = accepted and dismiss; non-null = error shown in the dialog. */
        String onPin(String pin);
    }

    private void showPinInputDialog(String title, String message,
                                    boolean allowDeviceCredential, PinResult result) {
        if (active) {
            barsVisibleForDialog = true;
            exitImmersive();
        }

        LinearLayout panel = dialogPanel(title);

        TextView body = text(message, 14, TEXT_SECONDARY, false);
        body.setLineSpacing(dp(3), 1f);
        body.setPadding(dp(24), 0, dp(24), dp(14));
        panel.addView(body);

        EditText input = new EditText(this);
        input.setTextSize(24);
        input.setTextColor(TEXT);
        input.setGravity(Gravity.CENTER);
        input.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4)});
        try {
            input.setLetterSpacing(0.35f);
        } catch (Exception ignored) {
        }
        input.setBackground(roundedStroke(CHIP_BG, DIVIDER, 12));
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        inputLp.leftMargin = dp(24);
        inputLp.rightMargin = dp(24);
        panel.addView(input, inputLp);

        TextView error = text("", 12, DANGER, false);
        error.setPadding(dp(24), dp(8), dp(24), 0);
        error.setVisibility(View.GONE);
        panel.addView(error);

        if (allowDeviceCredential) {
            TextView forgot = text("Forgot PIN? Use screen lock", 12, ACCENT, true);
            forgot.setPadding(dp(24), dp(10), dp(24), dp(6));
            forgot.setOnClickListener(v -> {
                Dialog d = pinDialog;
                if (d != null) d.dismiss();
                showDeviceCredential();
            });
            panel.addView(forgot);
        }

        panel.addView(dialogDivider());
        LinearLayout buttons = dialogButtons();
        TextView cancel = dialogTextButton("Cancel", TEXT_SECONDARY, false);
        TextView next = dialogTextButton("Unlock", ACCENT, true);
        buttons.addView(cancel);
        buttons.addView(next);
        panel.addView(buttons);

        final Dialog dialog = new Dialog(this);
        showRoundedDialog(dialog, panel);
        dialog.setCanceledOnTouchOutside(false);
        pinDialog = dialog;
        dialog.setOnDismissListener(d -> {
            pinDialog = null;
            barsVisibleForDialog = false;
            if (active) enterImmersive();
        });

        cancel.setOnClickListener(v -> dialog.dismiss());
        next.setOnClickListener(v -> {
            String pin = input.getText().toString();
            if (!pin.matches("\\d{4}")) {
                error.setText("Enter 4 digits");
                error.setVisibility(View.VISIBLE);
                return;
            }
            String problem = result.onPin(pin);
            if (problem == null) {
                dialog.dismiss();
            } else {
                // Clear first: setText fires the watcher below, which would
                // hide the error if we showed it before clearing.
                input.setText("");
                error.setText(problem);
                error.setVisibility(View.VISIBLE);
                input.requestFocus();
            }
        });
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                error.setVisibility(View.GONE);
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (s != null && s.length() == 4) {
                    // Auto-submit at 4 digits (posted to avoid re-entering
                    // the click handler mid-text-change): one less tap to
                    // leave Kid Space or confirm a new PIN. Guarded by
                    // isShowing so a dialog dismissed in the same beat
                    // (Back) cannot fire a stale click. On a wrong PIN
                    // the handler clears the field and shows the error.
                    handler.post(() -> {
                        if (dialog.isShowing()) next.performClick();
                    });
                }
            }
        });
        input.requestFocus();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                            | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
    }

    private void showDeviceCredential() {
        KeyguardManager km =
                (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        if (km == null || !km.isDeviceSecure()) {
            toast("No screen lock set");
            return;
        }
        Intent intent = km.createConfirmDeviceCredentialIntent(
                "Leave Kid Space", "Confirm your screen lock");
        if (intent == null) {
            toast("Screen lock unavailable");
            return;
        }
        try {
            startActivityForResult(intent, REQ_DEVICE_CREDENTIAL);
        } catch (Exception e) {
            toast("Could not open screen lock");
        }
    }

    /** Re-check the HOME role a few times after grant (OEM lag varies). */
    private void retryPendingStart() {
        if (KidStore.isActive(this) || !pendingStart) return;
        if (isDefaultHome()) {
            pendingStartRetries = 0;
            activateKidSpace();
            return;
        }
        if (++pendingStartRetries < 6) {
            handler.postDelayed(this::retryPendingStart, 1000L);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_HOME_ROLE || requestCode == REQ_HOME_SETTINGS) {
            if (isDefaultHome()) {
                activateKidSpace();
            } else {
                // Role holder state can lag the result on some OEMs: keep
                // retrying for a few seconds (onResume also re-checks via
                // pendingStart, and the fresh HOME-task instance checks
                // the persisted pending start).
                pendingStart = true;
                KidStore.markPendingStart(this);
                handler.postDelayed(this::retryPendingStart, 800L);
            }
        } else if (requestCode == REQ_DEVICE_CREDENTIAL) {
            if (resultCode == RESULT_OK) {
                handler.post(this::exitKidSpace);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIFICATIONS) {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                    Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED) {
                if (pendingStart) startKidSpace();
            } else {
                toast("Notifications are required for the background monitor");
                pendingStart = false;
            }
        }
    }

    // ------------------------------------------------------------- home role

    private boolean launchedAsHome() {
        Intent intent = getIntent();
        return intent != null
                && Intent.ACTION_MAIN.equals(intent.getAction())
                && intent.getCategories() != null
                && intent.getCategories().contains(Intent.CATEGORY_HOME);
    }

    private boolean isDefaultHome() {
        // Role holder check first: after an exit + preferred-activity clear,
        // resolveActivity(MATCH_DEFAULT_ONLY) can return the system resolver
        // even though LuckLock still holds the HOME role.
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager roleManager =
                    (RoleManager) getSystemService(ROLE_SERVICE);
            if (roleManager != null
                    && roleManager.isRoleAvailable(RoleManager.ROLE_HOME)
                    && roleManager.isRoleHeld(RoleManager.ROLE_HOME)) {
                return true;
            }
        }
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo ri = getPackageManager()
                .resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
        if (ri == null || ri.activityInfo == null) return false;
        if (!getPackageName().equals(ri.activityInfo.packageName)) return false;
        String name = ri.activityInfo.name;
        return name != null && (KidSpaceActivity.class.getName().equals(name)
                || (getPackageName() + ".KidSpaceActivity").equals(name));
    }

    private void requestHomeRole() {
        rememberCurrentHome();
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager roleManager =
                    (RoleManager) getSystemService(ROLE_SERVICE);
            if (roleManager != null
                    && roleManager.isRoleAvailable(RoleManager.ROLE_HOME)) {
                try {
                    startActivityForResult(
                            roleManager.createRequestRoleIntent(RoleManager.ROLE_HOME),
                            REQ_HOME_ROLE);
                    return;
                } catch (Exception ignored) {
                }
            }
        }
        try {
            startActivityForResult(new Intent(Settings.ACTION_HOME_SETTINGS),
                    REQ_HOME_SETTINGS);
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    private void rememberCurrentHome() {
        String current = "";
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo ri = getPackageManager()
                .resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
        if (ri != null && ri.activityInfo != null) {
            current = ri.activityInfo.packageName;
        }
        if (!current.isEmpty()
                && !"android".equals(current)
                && !getPackageName().equals(current)) {
            KidStore.setPreviousHome(this, current);
        }
    }

    /**
     * HOME launch while Kid Space is inactive. After the parent has exited
     * Kid Space once, Home belongs to the previous launcher. Before the first
     * activation, the system fires this launch the moment the HOME role is
     * granted — if setup is complete, activate straight away instead of
     * bouncing to the old launcher (which would lose the pending start).
     */
    private boolean handleInactiveHomeLaunch() {
        boolean setupComplete = KidStore.hasPin(this)
                && !KidStore.apps(this).isEmpty()
                && isDefaultHome();
        if (!KidStore.wasEverActive(this)) {
            if (setupComplete) {
                activateKidSpace();
                return true;
            }
            return false;
        }
        // Previously activated+exited: HOME belongs to the previous
        // launcher — UNLESS the parent just tapped Start and is granting
        // the HOME role right now (persisted pending start). Without this,
        // the fresh HOME-task instance created by the grant forwards to
        // the stock launcher and the first Start tap appears to do
        // nothing (second tap then works).
        if (setupComplete && KidStore.hasRecentPendingStart(this, 120_000L)) {
            activateKidSpace();
            return true;
        }
        return forwardToPreviousHome();
    }

    private boolean forwardToPreviousHome() {
        String previous = KidStore.previousHome(this);
        if (previous.isEmpty() || getPackageName().equals(previous)) return false;
        Intent home = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .setPackage(previous)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(home);
            finish();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------- permissions

    private String missingPermission() {
        if (!isAccessibilityEnabled()) return "accessibility";
        if (!hasUsageAccess()) return "usage";
        if (!Settings.canDrawOverlays(this)) return "overlay";
        if (!isIgnoringBatteryOptimizations()) return "battery";
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return "notifications";
        return null;
    }

    private void showPermissionDialog(String key) {
        if ("notifications".equals(key)) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQ_NOTIFICATIONS);
            return;
        }
        String title;
        String message;
        Intent intent;
        if ("accessibility".equals(key)) {
            title = "Accessibility is required";
            message = "So Kid Space can keep the phone on the selected apps.";
            intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        } else if ("usage".equals(key)) {
            title = "Usage Access is required";
            message = "So Kid Space can detect a non-allowed app and return home.";
            intent = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
        } else if ("overlay".equals(key)) {
            title = "Display over apps is required";
            message = "So the guard can cover a non-allowed app.";
            intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                    .setData(Uri.parse("package:" + getPackageName()));
        } else {
            title = "Battery exemption is required";
            message = "So Kid Space survives a restart.";
            intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:" + getPackageName()));
        }
        final Intent target = intent;
        showMessageDialog(title, message, "Open settings", ACCENT, "Cancel", () -> {
            try {
                startActivity(target);
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            }
        });
    }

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

    // ------------------------------------------------------------- system bars

    // Like shipped launchers, the system bars stay VISIBLE and transparent
    // over the wallpaper (edge-to-edge); icon appearance flips with
    // wallpaper luminance. Hiding them (immersive) was the biggest
    // "fullscreen overlay app" tell vs. a real home screen.
    @SuppressWarnings("deprecation")
    private void enterImmersive() {
        if (!active || barsVisibleForDialog) return;
        showSystemBars(isLightWallpaper());
    }

    @SuppressWarnings("deprecation")
    private void exitImmersive() {
        // Setup face has an opaque light background -> dark icons. A PIN
        // dialog over the active home keeps wallpaper-matched icons.
        showSystemBars(active ? isLightWallpaper() : true);
    }

    @SuppressWarnings("deprecation")
    private void showSystemBars(boolean lightIcons) {
        Window window = getWindow();
        if (window == null) return;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.show(WindowInsets.Type.statusBars()
                        | WindowInsets.Type.navigationBars());
                int appearance = lightIcons
                        ? WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                        : 0;
                controller.setSystemBarsAppearance(appearance,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                return;
            }
        }
        int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (lightIcons) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        window.getDecorView().setSystemUiVisibility(flags);
    }

    // ------------------------------------------------------------- UI helpers

    private void updateClock() {
        if (clockView == null || dateView == null) return;
        Date now = new Date();
        clockView.setText(android.text.format.DateFormat
                .getTimeFormat(this).format(now));
        dateView.setText(android.text.format.DateFormat
                .getMediumDateFormat(this).format(now));
    }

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

    private void showMessageDialog(String title, String message,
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

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private static final class KidApp {
        String pkg;
        String label;
        Drawable icon;
    }
}

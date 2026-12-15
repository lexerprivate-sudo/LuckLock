package com.luck.applock;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import android.app.Activity;

import java.text.DateFormat;
import java.util.Date;

/**
 * Shield shown over a blocked app.
 *  - Back goes HOME (never into the blocked app underneath).
 *  - "Give up" ends the lock early — hidden in strict/beast mode.
 *  - Countdown is derived live from the persisted wall-clock deadline, so
 *    this screen is correct after reboot/process death with no extra state.
 */
public class BlockedActivity extends Activity {

    public static final String EXTRA_BLOCKED_PACKAGE = "blocked_package";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView countdownView;
    private TextView titleView;
    private boolean finished = false;
    private static volatile boolean sVisible = false;

    /** True while the shield is actually on screen (not just requested). */
    public static boolean isVisible() {
        return sVisible;
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (finished) return;
            long unlockAt = LockStore.unlockAt(BlockedActivity.this);
            long remaining = unlockAt - System.currentTimeMillis();
            if (unlockAt <= 0L || remaining <= 0L) {
                expireAndFinish();
                return;
            }
            countdownView.setText(LockStore.formatRemaining(remaining));
            handler.postDelayed(this, 500L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_blocked);

        TextView title = findViewById(R.id.blockedTitle);
        titleView = title;
        countdownView = findViewById(R.id.blockedCountdown);
        TextView untilView = findViewById(R.id.blockedUntil);
        long unlockAt = LockStore.unlockAt(this);
        if (unlockAt > 0L) {
            untilView.setText("until " + DateFormat.getTimeInstance(
                    DateFormat.SHORT).format(new Date(unlockAt)));
        }
        Button goHome = findViewById(R.id.blockedGoHome);
        Button giveUp = findViewById(R.id.blockedGiveUp);
        TextView beastNote = findViewById(R.id.blockedBeastNote);

        String pkg = getIntent() != null ? getIntent().getStringExtra(EXTRA_BLOCKED_PACKAGE) : null;
        if (pkg != null && !pkg.isEmpty()) {
            String label = pkg;
            try {
                label = getPackageManager().getApplicationLabel(
                        getPackageManager().getApplicationInfo(pkg, 0)).toString();
            } catch (PackageManager.NameNotFoundException ignored) {
            }
            title.setText(label + " is blocked");
        } else {
            title.setText("App blocked");
        }

        boolean beast = LockStore.isBeastMode(this);
        giveUp.setVisibility(beast ? View.GONE : View.VISIBLE);
        beastNote.setVisibility(beast ? View.VISIBLE : View.GONE);

        goHome.setOnClickListener(v -> goHome());
        giveUp.setOnClickListener(v -> {
            if (LockStore.isBeastMode(this)) return;
            LockStore.clear(this);
            AlarmScheduler.cancelUnlock(this);
            MonitoringStarter.stop(this);
            finish();
        });

    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // Retry launches (aborted first start, second detector) arrive here
        // on the existing instance: refresh the blocked-app label.
        if (titleView == null) return;
        String pkg = intent != null
                ? intent.getStringExtra(EXTRA_BLOCKED_PACKAGE) : null;
        if (pkg != null && !pkg.isEmpty()) {
            String label = pkg;
            try {
                label = getPackageManager().getApplicationLabel(
                        getPackageManager().getApplicationInfo(pkg, 0)).toString();
            } catch (PackageManager.NameNotFoundException ignored) {
            }
            titleView.setText(label + " is blocked");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        sVisible = true;
        ShieldLauncher.onShieldShown();
        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    @Override
    protected void onPause() {
        sVisible = false;
        handler.removeCallbacks(ticker);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        sVisible = false;
        ShieldLauncher.onShieldShown();
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        // Framework-only build (no AndroidX): the legacy override is the
        // hook. Predictive-back (OnBackInvokedCallback) is not enabled for
        // this app, so the legacy path remains in effect on targetSdk 35.
        goHome();
    }

    private void goHome() {
        Intent home = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(home);
        finish();
    }

    private void expireAndFinish() {
        finished = true;
        handler.removeCallbacks(ticker);
        LockStore.clear(this);
        AlarmScheduler.cancelUnlock(this);
        MonitoringStarter.stop(this);
        finish();
    }
}

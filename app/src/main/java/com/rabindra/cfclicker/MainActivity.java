package com.rabindra.cfclicker;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

public class MainActivity extends AppCompatActivity {

    private TextView tvServiceStatus;
    private TextView tvKeepAliveStatus;
    private TextView tvDiagLog;
    private TextView tvState;
    private TextView tvLastAction;
    private TextView tvTapCount;
    private Button btnEnable;
    private Button btnBattery;
    private Button btnOverlay;
    private Button btnAppSettings;
    private Button btnPause;
    private Button btnRearm;
    private Button btnReset;
    private Button btnStopAll;
    private SwitchCompat swFloating;
    private SwitchCompat swRootTap;

    private final Handler refreshHandler = new Handler(Looper.getMainLooper());
    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            refreshHandler.postDelayed(this, 600);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        CfClickerService.loadPrefs(this);

        tvServiceStatus   = findViewById(R.id.tv_service_status);
        tvKeepAliveStatus = findViewById(R.id.tv_keepalive_status);
        tvDiagLog         = findViewById(R.id.tv_diag_log);
        tvState           = findViewById(R.id.tv_state);
        tvLastAction      = findViewById(R.id.tv_last_action);
        tvTapCount        = findViewById(R.id.tv_tap_count);
        btnEnable         = findViewById(R.id.btn_enable);
        btnBattery        = findViewById(R.id.btn_battery);
        btnOverlay        = findViewById(R.id.btn_overlay);
        btnAppSettings    = findViewById(R.id.btn_app_settings);
        btnPause          = findViewById(R.id.btn_pause);
        btnRearm          = findViewById(R.id.btn_rearm);
        btnReset          = findViewById(R.id.btn_reset);
        btnStopAll        = findViewById(R.id.btn_stop_all);
        swFloating        = findViewById(R.id.sw_floating);
        swRootTap         = findViewById(R.id.sw_root_tap);

        swFloating.setChecked(CfClickerService.isShowFloatingBar());
        swRootTap.setChecked(CfClickerService.isUseRootHardwareTap());

        swFloating.setOnCheckedChangeListener((buttonView, isChecked) ->
                CfClickerService.setShowFloatingBar(this, isChecked));

        swRootTap.setOnCheckedChangeListener((buttonView, isChecked) ->
                CfClickerService.setUseRootHardwareTap(this, isChecked));

        btnEnable.setOnClickListener(v -> {
            KeepAliveService.startAndProtect(this);
            Toast.makeText(this, "Enable 'CF Auto Clicker' in Accessibility", Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Exception ignored) {}
        });

        btnBattery.setOnClickListener(v -> requestUnrestrictedBattery());
        btnOverlay.setOnClickListener(v -> requestOverlayPermission());
        btnAppSettings.setOnClickListener(v -> openAppDetailsSettings());

        btnPause.setOnClickListener(v -> {
            if (!KeepAliveService.isRunning()) {
                KeepAliveService.startAndProtect(this);
            }
            CfClickerService.setPaused(!CfClickerService.isPaused());
            refreshStatus();
        });

        btnRearm.setOnClickListener(v -> {
            if (!KeepAliveService.isRunning()) {
                KeepAliveService.startAndProtect(this);
            }
            CfClickerService.rearmNow();
            refreshStatus();
            Toast.makeText(this, "Re-armed — ready for next CF page", Toast.LENGTH_SHORT).show();
        });

        btnReset.setOnClickListener(v -> {
            CfClickerService.resetTapCount();
            refreshStatus();
        });

        btnStopAll.setOnClickListener(v -> {
            KeepAliveService.stopCompletely(this);
            refreshStatus();
            Toast.makeText(this, "Background Watchdog & KeepAlive stopped", Toast.LENGTH_SHORT).show();
        });

        KeepAliveService.startAndProtect(this);
        requestNotifPermIfNeeded();
    }

    private void requestNotifPermIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1001);
            }
        }
    }

    private void requestUnrestrictedBattery() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
                return;
            } catch (Exception ignored) {}
        }
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception ignored) {}
    }

    private void openAppDetailsSettings() {
        Toast.makeText(this, "Set Battery -> Unrestricted & enable Autostart", Toast.LENGTH_LONG).show();
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception ignored) {}
    }

    private void requestOverlayPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(intent);
                return;
            } catch (Exception ignored) {}
        }
        Toast.makeText(this, "Overlay permission ready", Toast.LENGTH_SHORT).show();
    }

    private boolean isBatteryUnrestricted() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!KeepAliveService.isManuallyStopped(this)) {
            if (!KeepAliveService.isRunning() || !KeepAliveService.isRootProtected()) {
                KeepAliveService.startAndProtect(this);
            }
        }
        KeepAliveService.refreshOverlay(this);
        refreshHandler.post(refreshRunnable);
    }

    @Override
    protected void onPause() {
        super.onPause();
        refreshHandler.removeCallbacks(refreshRunnable);
    }

    private void refreshStatus() {
        boolean connected = CfClickerService.isConnected();
        boolean paused = CfClickerService.isPaused();
        boolean kaRunning = KeepAliveService.isRunning();
        boolean rootOk = KeepAliveService.isRootProtected();
        boolean rootChecked = KeepAliveService.isRootChecked();

        if (connected) {
            tvServiceStatus.setText("● Service: ON");
            tvServiceStatus.setTextColor(0xFF00E676);
            btnEnable.setText("Service Active ✓");
            btnEnable.setBackgroundTintList(ColorStateList.valueOf(0xFF1B5E20));
            tvState.setText("State: " + CfClickerService.getStateLabel());
            tvState.setTextColor(paused ? 0xFFFFB300 : 0xFF80D8FF);
        } else {
            tvServiceStatus.setText("● Service: OFF");
            tvServiceStatus.setTextColor(0xFFFF5252);
            btnEnable.setText("Enable Accessibility Service");
            btnEnable.setBackgroundTintList(ColorStateList.valueOf(0xFF1565C0));
            tvState.setText("State: Accessibility OFF");
            tvState.setTextColor(0xFFFF8A80);
        }

        String wdPid = KeepAliveService.getWatchdogPid();
        String overlayMode = KeepAliveService.isAppOverlayActive() ? "AppOverlay ✓" : "A11yOverlay";
        if (KeepAliveService.isManuallyStopped(this)) {
            tvKeepAliveStatus.setText("KeepAlive: Stopped manually");
            tvKeepAliveStatus.setTextColor(0xFFFF8A80);
        } else if (kaRunning && rootOk) {
            String pidTxt = wdPid.isEmpty() ? "Active" : ("PID " + wdPid);
            tvKeepAliveStatus.setText("KeepAlive ON · Watchdog " + pidTxt + " ✓ · " + overlayMode);
            tvKeepAliveStatus.setTextColor(0xFF00E676);
        } else if (kaRunning && rootChecked) {
            tvKeepAliveStatus.setText("KeepAlive ON · No Root · " + overlayMode);
            tvKeepAliveStatus.setTextColor(0xFFFFB300);
        } else if (kaRunning) {
            tvKeepAliveStatus.setText("KeepAlive ON · Checking Root...");
            tvKeepAliveStatus.setTextColor(0xFFA5D6A7);
        } else {
            tvKeepAliveStatus.setText("KeepAlive: Starting...");
            tvKeepAliveStatus.setTextColor(0xFFFFB300);
        }

        String diag = KeepAliveService.getLastWatchdogDiag(this);
        tvDiagLog.setText(diag.isEmpty() ? "Watchdog log: none yet" : ("WD: " + diag));

        if (isBatteryUnrestricted()) {
            btnBattery.setText("Battery OK ✓");
            btnBattery.setBackgroundTintList(ColorStateList.valueOf(0xFF2E3B2E));
        } else {
            btnBattery.setText("Allow Battery (Tap)");
            btnBattery.setBackgroundTintList(ColorStateList.valueOf(0xFF6A1B9A));
        }

        if (KeepAliveService.canDrawAppOverlay(this)) {
            btnOverlay.setText("Overlay OK ✓");
            btnOverlay.setBackgroundTintList(ColorStateList.valueOf(0xFF2E3B2E));
        } else {
            btnOverlay.setText("Allow Overlay (Tap)");
            btnOverlay.setBackgroundTintList(ColorStateList.valueOf(0xFF00695C));
        }

        if (paused) {
            btnPause.setText("Resume (▶)");
            btnPause.setBackgroundTintList(ColorStateList.valueOf(0xFF1565C0));
        } else {
            btnPause.setText("Pause (⏸)");
            btnPause.setBackgroundTintList(ColorStateList.valueOf(0xFFE65100));
        }

        tvLastAction.setText(CfClickerService.getLastAction());
        tvTapCount.setText("Taps: " + CfClickerService.getTapCount());
    }
}

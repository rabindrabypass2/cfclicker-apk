package com.rabindra.cfclicker;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

import java.io.BufferedReader;
import java.io.InputStreamReader;

public class MainActivity extends AppCompatActivity {

    private TextView tvServiceStatus;
    private TextView tvState;
    private TextView tvLastAction;
    private TextView tvTapCount;
    private Button btnEnable;
    private Button btnPause;
    private Button btnRearm;
    private Button btnReset;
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

        tvServiceStatus = findViewById(R.id.tv_service_status);
        tvState         = findViewById(R.id.tv_state);
        tvLastAction    = findViewById(R.id.tv_last_action);
        tvTapCount      = findViewById(R.id.tv_tap_count);
        btnEnable       = findViewById(R.id.btn_enable);
        btnPause        = findViewById(R.id.btn_pause);
        btnRearm        = findViewById(R.id.btn_rearm);
        btnReset        = findViewById(R.id.btn_reset);
        swFloating      = findViewById(R.id.sw_floating);
        swRootTap       = findViewById(R.id.sw_root_tap);

        swFloating.setChecked(CfClickerService.isShowFloatingBar());
        swRootTap.setChecked(CfClickerService.isUseRootHardwareTap());

        swFloating.setOnCheckedChangeListener((buttonView, isChecked) ->
                CfClickerService.setShowFloatingBar(this, isChecked));

        swRootTap.setOnCheckedChangeListener((buttonView, isChecked) ->
                CfClickerService.setUseRootHardwareTap(this, isChecked));

        btnEnable.setOnClickListener(v -> {
            tryRootKeepAlive();
            Toast.makeText(this, "Enable 'CF Auto Clicker' in Accessibility", Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Exception ignored) {}
        });

        btnPause.setOnClickListener(v -> {
            CfClickerService.setPaused(!CfClickerService.isPaused());
            refreshStatus();
        });

        btnRearm.setOnClickListener(v -> {
            CfClickerService.rearmNow();
            refreshStatus();
            Toast.makeText(this, "Re-armed — ready for next CF page", Toast.LENGTH_SHORT).show();
        });

        btnReset.setOnClickListener(v -> {
            CfClickerService.resetTapCount();
            refreshStatus();
        });

        tryRootKeepAlive();
        requestNotifPermIfNeeded();
    }

    private void requestNotifPermIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1001);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        CfClickerService.ensureOverlayVisible();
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

    private void tryRootKeepAlive() {
        new Thread(() -> {
            try {
                String pkg = getPackageName();
                // Whitelist from Android Doze & MIUI/HyperOS background restriction
                Process pw = Runtime.getRuntime().exec(new String[]{"su", "-c",
                        "dumpsys deviceidle whitelist +" + pkg + ";" +
                        " cmd appops set " + pkg + " RUN_IN_BACKGROUND allow;" +
                        " cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND allow;" +
                        " cmd appops set " + pkg + " SYSTEM_ALERT_WINDOW allow"});
                pw.waitFor();

                if (CfClickerService.isConnected()) return;

                String comp = pkg + "/" + CfClickerService.class.getName();
                Process p1 = Runtime.getRuntime().exec(
                        new String[]{"su", "-c", "settings get secure enabled_accessibility_services"});
                BufferedReader br = new BufferedReader(new InputStreamReader(p1.getInputStream()));
                String cur = br.readLine();
                p1.waitFor();
                if (cur == null || cur.trim().equals("null")) cur = "";
                cur = cur.trim();
                if (!cur.contains(comp)) {
                    String next = cur.isEmpty() ? comp : (cur + ":" + comp);
                    Process p2 = Runtime.getRuntime().exec(new String[]{"su", "-c",
                            "settings put secure enabled_accessibility_services '" + next + "'" +
                            " && settings put secure accessibility_enabled 1"});
                    p2.waitFor();
                } else {
                    Process p3 = Runtime.getRuntime().exec(new String[]{"su", "-c",
                            "settings put secure accessibility_enabled 1"});
                    p3.waitFor();
                }
            } catch (Exception ignored) {}
        }, "RootKeepAlive").start();
    }
}

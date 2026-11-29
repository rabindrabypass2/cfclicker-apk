package com.rabindra.cfclicker;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

public class MainActivity extends AppCompatActivity {

    private TextView tvServiceStatus;
    private TextView tvLastAction;
    private TextView tvTapCount;
    private Button btnEnable;
    private Button btnReset;

    private final Handler refreshHandler = new Handler(Looper.getMainLooper());
    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            refreshHandler.postDelayed(this, 800);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvServiceStatus = findViewById(R.id.tv_service_status);
        tvLastAction    = findViewById(R.id.tv_last_action);
        tvTapCount      = findViewById(R.id.tv_tap_count);
        btnEnable       = findViewById(R.id.btn_enable);
        btnReset        = findViewById(R.id.btn_reset);

        btnEnable.setOnClickListener(v -> {
            // Try root-enable first
            tryRootEnable();
            // Also open settings as fallback
            Toast.makeText(this, "Enable 'CF Auto Clicker' in Accessibility", Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Exception ignored) {}
        });

        btnReset.setOnClickListener(v -> {
            CfClickerService.resetTapCount();
            refreshStatus();
        });

        // Auto-enable via root on startup
        tryRootEnable();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshHandler.post(refreshRunnable);
    }

    @Override
    protected void onPause() {
        super.onPause();
        refreshHandler.removeCallbacks(refreshRunnable);
    }

    private void refreshStatus() {
        boolean connected = CfClickerService.isConnected();
        if (connected) {
            tvServiceStatus.setText("● Service: ON");
            tvServiceStatus.setTextColor(0xFF00E676);
            btnEnable.setText("Service Active ✓");
            btnEnable.setBackgroundTintList(
                android.content.res.ColorStateList.valueOf(0xFF1B5E20));
        } else {
            tvServiceStatus.setText("● Service: OFF");
            tvServiceStatus.setTextColor(0xFFFF5252);
            btnEnable.setText("Enable Accessibility Service");
            btnEnable.setBackgroundTintList(
                android.content.res.ColorStateList.valueOf(0xFF1565C0));
        }
        tvLastAction.setText(CfClickerService.getLastAction());
        tvTapCount.setText("Taps: " + CfClickerService.getTapCount());
    }

    private void tryRootEnable() {
        new Thread(() -> {
            try {
                String comp = getPackageName() + "/" + CfClickerService.class.getName();
                Process p1 = Runtime.getRuntime().exec(
                    new String[]{"su", "-c", "settings get secure enabled_accessibility_services"});
                java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p1.getInputStream()));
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
                }
            } catch (Exception ignored) {}
        }).start();
    }
}

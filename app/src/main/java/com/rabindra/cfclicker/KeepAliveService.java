package com.rabindra.cfclicker;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * KeepAliveService — Real started Foreground Service (START_STICKY) + Root Watchdog Launcher.
 *
 * Ensures the app process survives MIUI/HyperOS/Android 12-15 background freezes and LMK
 * for multi-hour (5-6h+) continuous operation, and automatically rebinds CfClickerService
 * if the OS ever drops Accessibility binding.
 */
public class KeepAliveService extends Service {

    private static final String TAG = "KeepAliveService";
    private static final String CHANNEL_ID = "cf_keepalive_channel";
    private static final int NOTIF_ID = 102;
    private static final String PREFS = "cf_clicker_prefs";
    private static final String KEY_MANUAL_STOP = "manual_stop";

    private static final String FLAG_FILE = "/data/local/tmp/cf_keepalive_on";
    private static final String PID_FILE = "/data/local/tmp/cf_watchdog.pid";
    private static final String SCRIPT_FILE = "/data/local/tmp/cf_watchdog.sh";

    private static volatile KeepAliveService instance;
    private static volatile boolean rootProtected = false;
    private static volatile boolean rootChecked = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private PowerManager powerManager;
    private NotificationManager notifManager;
    private int disconnectedTicks = 0;
    private String lastNotifSummary = "";

    private final Runnable checkLoop = new Runnable() {
        @Override
        public void run() {
            if (instance != KeepAliveService.this) return;
            try {
                updateNotificationIfNeeded();
                boolean screenOn = powerManager == null
                        || Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT_WATCH
                        || powerManager.isInteractive();

                if (screenOn) {
                    if (CfClickerService.isConnected()) {
                        disconnectedTicks = 0;
                        if (CfClickerService.isShowFloatingBar()) {
                            CfClickerService.ensureOverlayVisible();
                        }
                    } else {
                        disconnectedTicks++;
                        if (disconnectedTicks >= 2 && !isManuallyStopped(KeepAliveService.this)) {
                            disconnectedTicks = 0;
                            forceRebindAccessibilityAsync(KeepAliveService.this);
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "checkLoop error", t);
            }
            handler.postDelayed(this, 5000L);
        }
    };

    public static boolean isRunning() { return instance != null; }
    public static boolean isRootProtected() { return rootProtected; }
    public static boolean isRootChecked() { return rootChecked; }

    public static boolean isManuallyStopped(Context ctx) {
        if (ctx == null) return false;
        return ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_MANUAL_STOP, false);
    }

    public static void setManuallyStopped(Context ctx, boolean stop) {
        if (ctx == null) return;
        ctx.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_MANUAL_STOP, stop).apply();
    }

    public static void startAndProtect(Context ctx) {
        if (ctx == null) return;
        setManuallyStopped(ctx, false);
        try {
            Intent i = new Intent(ctx, KeepAliveService.class);
            ContextCompat.startForegroundService(ctx, i);
        } catch (Throwable t) {
            try {
                ctx.startService(new Intent(ctx, KeepAliveService.class));
            } catch (Throwable ignored) {}
        }
        applyRootKeepAliveAsync(ctx.getApplicationContext(), true);
    }

    public static void stopCompletely(Context ctx) {
        if (ctx == null) return;
        setManuallyStopped(ctx, true);
        CfClickerService.setPaused(true);
        new Thread(() -> {
            try {
                Runtime.getRuntime().exec(new String[]{"su", "-c",
                        "rm -f " + FLAG_FILE + "; " +
                        "if [ -f " + PID_FILE + " ]; then kill $(cat " + PID_FILE + ") 2>/dev/null; rm -f " + PID_FILE + "; fi"});
            } catch (Throwable ignored) {}
        }, "StopWatchdog").start();
        try {
            ctx.stopService(new Intent(ctx, KeepAliveService.class));
        } catch (Throwable ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        notifManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        promoteToForeground();
        handler.removeCallbacks(checkLoop);
        handler.postDelayed(checkLoop, 4000L);
        applyRootKeepAliveAsync(getApplicationContext(), false);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        promoteToForeground();
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        // If user swipes app from Recents while keepalive is active, ensure watchdog stays armed
        if (!isManuallyStopped(this)) {
            applyRootKeepAliveAsync(getApplicationContext(), false);
        }
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(checkLoop);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void promoteToForeground() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notifManager != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID,
                        "CF Auto Clicker KeepAlive",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Keeps CF Auto Clicker active continuously");
                ch.setShowBadge(false);
                ch.setSound(null, null);
                notifManager.createNotificationChannel(ch);
            }
            Notification n = buildNotification("Monitoring · Taps: " + CfClickerService.getTapCount());
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            Log.w(TAG, "promoteToForeground error: " + t.getMessage());
        }
    }

    private Notification buildNotification(String text) {
        Intent launch = new Intent(this, MainActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getActivity(this, 0, launch, flags);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("CF Auto Clicker Active")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pi)
                .build();
    }

    private void updateNotificationIfNeeded() {
        if (notifManager == null) return;
        String conn = CfClickerService.isConnected() ? CfClickerService.getStateLabel() : "Reconnecting...";
        String summary = conn + " · Taps: " + CfClickerService.getTapCount();
        if (summary.equals(lastNotifSummary)) return;
        lastNotifSummary = summary;
        try {
            notifManager.notify(NOTIF_ID, buildNotification(summary));
        } catch (Throwable ignored) {}
    }

    // ───────────────────────── Root Protection & Self-Healing Daemon ─────────────────────────

    public static void applyRootKeepAliveAsync(final Context ctx, final boolean enableAccessibilityIfNeeded) {
        if (ctx == null || isManuallyStopped(ctx)) return;
        new Thread(() -> {
            try {
                final String pkg = ctx.getPackageName();
                final String comp = pkg + "/" + CfClickerService.class.getName();
                final int myPid = Process.myPid();

                // Check root first cleanly
                Process pId = Runtime.getRuntime().exec(new String[]{"su", "-c", "id"});
                BufferedReader idBr = new BufferedReader(new InputStreamReader(pId.getInputStream()));
                String idOut = idBr.readLine();
                int idRc = pId.waitFor();
                boolean hasRoot = (idRc == 0 && idOut != null && idOut.contains("uid=0"));
                rootChecked = true;
                rootProtected = hasRoot;
                if (!hasRoot) return;

                StringBuilder cmd = new StringBuilder();
                cmd.append("dumpsys deviceidle whitelist +").append(pkg).append(" >/dev/null 2>&1; ");
                cmd.append("am set-standby-bucket ").append(pkg).append(" active >/dev/null 2>&1; ");
                cmd.append("cmd appops set ").append(pkg).append(" RUN_IN_BACKGROUND allow >/dev/null 2>&1; ");
                cmd.append("cmd appops set ").append(pkg).append(" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; ");
                cmd.append("cmd appops set ").append(pkg).append(" SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1; ");
                cmd.append("cmd appops set ").append(pkg).append(" WAKE_LOCK allow >/dev/null 2>&1; ");
                cmd.append("cmd appops set ").append(pkg).append(" 10008 allow >/dev/null 2>&1; ");
                cmd.append("cmd appops set ").append(pkg).append(" 10021 allow >/dev/null 2>&1; ");
                cmd.append("echo -900 > /proc/").append(myPid).append("/oom_score_adj 2>/dev/null; ");

                if (enableAccessibilityIfNeeded && !CfClickerService.isConnected()) {
                    cmd.append("CUR=$(settings get secure enabled_accessibility_services); ");
                    cmd.append("case \"$CUR\" in ");
                    cmd.append("*").append(comp).append("*) ;; ");
                    cmd.append("\"\"|\"null\") settings put secure enabled_accessibility_services '").append(comp).append("' ;; ");
                    cmd.append("*) settings put secure enabled_accessibility_services \"${CUR}:").append(comp).append("\" ;; ");
                    cmd.append("esac; ");
                    cmd.append("settings put secure accessibility_enabled 1; ");
                }

                // Launch lightweight single-instance root watchdog daemon for 5-6h+ persistence
                String watchdogBody =
                        "#!/system/bin/sh\n" +
                        "echo $$ > " + PID_FILE + "\n" +
                        "PKG='" + pkg + "'\n" +
                        "COMP='" + comp + "'\n" +
                        "SVC='" + pkg + "/" + KeepAliveService.class.getName() + "'\n" +
                        "ensure_a11y() {\n" +
                        "  CUR=$(settings get secure enabled_accessibility_services)\n" +
                        "  case \"$CUR\" in\n" +
                        "    *\"$COMP\"*) ;;\n" +
                        "    \"\"|\"null\") settings put secure enabled_accessibility_services \"$COMP\" ;;\n" +
                        "    *) settings put secure enabled_accessibility_services \"${CUR}:$COMP\" ;;\n" +
                        "  esac\n" +
                        "  settings put secure accessibility_enabled 1\n" +
                        "}\n" +
                        "while [ -f " + FLAG_FILE + " ]; do\n" +
                        "  sleep 6\n" +
                        "  [ -f " + FLAG_FILE + " ] || break\n" +
                        "  P=$(pidof \"$PKG\" 2>/dev/null)\n" +
                        "  if [ -z \"$P\" ]; then\n" +
                        "    ensure_a11y\n" +
                        "    am start-foreground-service -n \"$SVC\" >/dev/null 2>&1 || am startservice -n \"$SVC\" >/dev/null 2>&1\n" +
                        "  else\n" +
                        "    for x in $P; do echo -900 > /proc/$x/oom_score_adj 2>/dev/null; done\n" +
                        "    dumpsys activity services \"$PKG\" 2>/dev/null | grep -q KeepAliveService || am start-foreground-service -n \"$SVC\" >/dev/null 2>&1\n" +
                        "    ensure_a11y\n" +
                        "  fi\n" +
                        "done\n" +
                        "rm -f " + PID_FILE + "\n";

                cmd.append("touch ").append(FLAG_FILE).append("; ");
                cmd.append("ALIVE=0; if [ -f ").append(PID_FILE).append(" ]; then WP=$(cat ").append(PID_FILE).append("); ");
                cmd.append("if [ -n \"$WP\" ] && kill -0 \"$WP\" 2>/dev/null; then ALIVE=1; fi; fi; ");
                cmd.append("if [ \"$ALIVE\" = \"0\" ]; then ");
                cmd.append("cat <<'EOF_CFW' > ").append(SCRIPT_FILE).append("\n").append(watchdogBody).append("EOF_CFW\n");
                cmd.append("chmod 755 ").append(SCRIPT_FILE).append("; ");
                cmd.append("setsid sh ").append(SCRIPT_FILE).append(" </dev/null >/dev/null 2>&1 & ");
                cmd.append("fi");

                Process pExec = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd.toString()});
                pExec.waitFor();
            } catch (Throwable t) {
                rootChecked = true;
                Log.w(TAG, "applyRootKeepAlive failed: " + t.getMessage());
            }
        }, "RootWatchdogSetup").start();
    }

    /** Force-rebinds AccessibilityService cleanly via root if Android dropped its binder. */
    private static void forceRebindAccessibilityAsync(final Context ctx) {
        if (!rootProtected && rootChecked) return;
        new Thread(() -> {
            try {
                String comp = ctx.getPackageName() + "/" + CfClickerService.class.getName();
                Process p1 = Runtime.getRuntime().exec(
                        new String[]{"su", "-c", "settings get secure enabled_accessibility_services"});
                BufferedReader br = new BufferedReader(new InputStreamReader(p1.getInputStream()));
                String cur = br.readLine();
                p1.waitFor();
                if (cur == null || cur.trim().equals("null")) cur = "";
                cur = cur.trim();

                if (cur.contains(comp)) {
                    // Toggle comp out briefly so AccessibilityManagerService re-binds the service
                    String without = cur.replace(":" + comp, "").replace(comp + ":", "").replace(comp, "").trim();
                    String restore = without.isEmpty() ? comp : (without + ":" + comp);
                    String toggleCmd = "settings put secure enabled_accessibility_services '" + without + "'; " +
                            "sleep 0.4; " +
                            "settings put secure enabled_accessibility_services '" + restore + "'; " +
                            "settings put secure accessibility_enabled 1";
                    Process p2 = Runtime.getRuntime().exec(new String[]{"su", "-c", toggleCmd});
                    p2.waitFor();
                } else {
                    String next = cur.isEmpty() ? comp : (cur + ":" + comp);
                    Process p2 = Runtime.getRuntime().exec(new String[]{"su", "-c",
                            "settings put secure enabled_accessibility_services '" + next + "' && settings put secure accessibility_enabled 1"});
                    p2.waitFor();
                }
            } catch (Throwable ignored) {}
        }, "RebindA11y").start();
    }
}

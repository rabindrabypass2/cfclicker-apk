package com.rabindra.cfclicker;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * KeepAliveService v1.5
 *
 * 1. True started Foreground Service (START_STICKY, specialUse) keeping app priority elevated.
 * 2. Primary host of FloatingPillManager (TYPE_APPLICATION_OVERLAY), so the pill NEVER
 *    disappears if AccessibilityService rebinds or switches windows.
 * 3. Writes an epoch-second heartbeat file (`files/hb`) when Accessibility is alive;
 *    a detached single-instance root daemon (`cf_watchdog.sh`) checks both `pidof` and `hb`
 *    freshness every 6s and automatically revives/rebinds both services if frozen or killed.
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
    private static final String WD_VER = "2.0";

    public static final String ACTION_TOGGLE_PAUSE = "com.rabindra.cfclicker.ACTION_TOGGLE_PAUSE";
    public static final String ACTION_SHOW_PILL = "com.rabindra.cfclicker.ACTION_SHOW_PILL";

    private static volatile KeepAliveService instance;
    private static volatile boolean rootProtected = false;
    private static volatile boolean rootChecked = false;
    private static volatile String watchdogPid = "";
    private static final AtomicBoolean setupInProgress = new AtomicBoolean(false);
    private static final AtomicBoolean rebindInProgress = new AtomicBoolean(false);

    private static final FloatingPillManager appPill = new FloatingPillManager();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private PowerManager powerManager;
    private NotificationManager notifManager;
    private int disconnectedTicks = 0;
    private int rootRetryTicks = 0;
    private String lastNotifSummary = "";

    private final Runnable checkLoop = new Runnable() {
        @Override
        public void run() {
            if (instance != KeepAliveService.this) return;
            try {
                boolean screenOn = powerManager == null
                        || Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT_WATCH
                        || powerManager.isInteractive();

                updateNotificationIfNeeded();

                if (CfClickerService.isConnected() || !screenOn) {
                    writeHeartbeat(KeepAliveService.this);
                }

                if (!rootProtected && !isManuallyStopped(KeepAliveService.this)) {
                    rootRetryTicks++;
                    if (rootRetryTicks >= 5) {
                        rootRetryTicks = 0;
                        applyRootKeepAliveAsync(getApplicationContext(), !CfClickerService.isConnected());
                    }
                } else {
                    rootRetryTicks = 0;
                }

                if (screenOn) {
                    refreshOverlayInternal(KeepAliveService.this);
                    if (CfClickerService.isConnected()) {
                        disconnectedTicks = 0;
                    } else {
                        disconnectedTicks++;
                        if (disconnectedTicks >= 1 && !isManuallyStopped(KeepAliveService.this)) {
                            disconnectedTicks = 0;
                            forceRebindAccessibilityAsync(KeepAliveService.this);
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "checkLoop error", t);
            }
            handler.postDelayed(this, 2500L);
        }
    };

    public static boolean isRunning() { return instance != null; }
    public static boolean isRootProtected() { return rootProtected; }
    public static boolean isRootChecked() { return rootChecked; }
    public static String getWatchdogPid() { return watchdogPid; }
    public static boolean isAppOverlayActive() { return appPill.isHostedAsAppOverlay(); }

    public static String getLastWatchdogDiag(Context ctx) {
        if (ctx == null) return "";
        try {
            File f = new File(ctx.getFilesDir(), "wd_log");
            if (!f.exists()) return "";
            try (BufferedReader br = new BufferedReader(new java.io.FileReader(f))) {
                String last = "", line;
                while ((line = br.readLine()) != null) {
                    if (!line.trim().isEmpty()) last = line.trim();
                }
                return last;
            }
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static boolean canDrawAppOverlay(Context ctx) {
        if (ctx == null) return false;
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx);
    }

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
        appPill.remove();
        CfClickerService.removeBackupPill();
        new Thread(() -> {
            runSuScript("rm -f " + FLAG_FILE + "\n" +
                    "if [ -f " + PID_FILE + " ]; then kill $(cat " + PID_FILE + ") 2>/dev/null; rm -f " + PID_FILE + "; fi\n");
            watchdogPid = "";
        }, "StopWatchdog").start();
        try {
            ctx.stopService(new Intent(ctx, KeepAliveService.class));
        } catch (Throwable ignored) {}
    }

    public static void refreshOverlay(Context ctx) {
        KeepAliveService svc = instance;
        if (svc != null) {
            svc.handler.post(() -> svc.refreshOverlayInternal(svc));
        } else if (ctx != null && !CfClickerService.isShowFloatingBar()) {
            appPill.remove();
        }
    }

    public static void notifyPillStateChanged() {
        if (appPill.isAttached()) {
            appPill.updateState();
        }
    }

    private void refreshOverlayInternal(Context ctx) {
        if (!CfClickerService.isShowFloatingBar()) {
            appPill.remove();
            CfClickerService.removeBackupPill();
            return;
        }
        if (canDrawAppOverlay(ctx)) {
            appPill.ensureAttached(ctx, true);
            if (appPill.isAttached()) {
                CfClickerService.removeBackupPill();
            } else {
                // If Xiaomi blocked app overlay despite permission, keep A11y backup pill alive
                CfClickerService.ensureBackupPill();
            }
        } else {
            appPill.remove();
            CfClickerService.ensureBackupPill();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        notifManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        promoteToForeground();
        writeHeartbeat(this);
        refreshOverlayInternal(this);
        handler.removeCallbacks(checkLoop);
        handler.postDelayed(checkLoop, 3000L);
        applyRootKeepAliveAsync(getApplicationContext(), false);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        promoteToForeground();
        if (intent != null && intent.getAction() != null) {
            String act = intent.getAction();
            if (ACTION_TOGGLE_PAUSE.equals(act)) {
                CfClickerService.setPaused(!CfClickerService.isPaused());
                updateNotificationIfNeeded();
            } else if (ACTION_SHOW_PILL.equals(act)) {
                CfClickerService.setShowFloatingBar(this, true);
                if (canDrawAppOverlay(this)) {
                    appPill.resetPositionAndShow(this, true);
                    CfClickerService.removeBackupPill();
                } else {
                    appPill.remove();
                    CfClickerService.resetBackupPillPosition();
                }
            }
        }
        refreshOverlayInternal(this);
        if (!rootProtected && !isManuallyStopped(this)) {
            applyRootKeepAliveAsync(getApplicationContext(), !CfClickerService.isConnected());
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        if (!isManuallyStopped(this)) {
            applyRootKeepAliveAsync(getApplicationContext(), false);
        }
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(checkLoop);
        appPill.remove();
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

        Intent pauseInt = new Intent(this, KeepAliveService.class).setAction(ACTION_TOGGLE_PAUSE);
        PendingIntent pausePi = PendingIntent.getService(this, 101, pauseInt, flags);

        Intent showInt = new Intent(this, KeepAliveService.class).setAction(ACTION_SHOW_PILL);
        PendingIntent showPi = PendingIntent.getService(this, 102, showInt, flags);

        String pauseTxt = CfClickerService.isPaused() ? "Resume" : "Pause";

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("CF Auto Clicker Active")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(pi)
                .addAction(0, pauseTxt, pausePi)
                .addAction(0, "Show Pill", showPi)
                .build();
    }

    private void updateNotificationIfNeeded() {
        if (notifManager == null) return;
        String conn = CfClickerService.isConnected() ? CfClickerService.getStateLabel() : "Reconnecting...";
        String summary = conn + " · Taps: " + CfClickerService.getTapCount() + " · " + CfClickerService.isPaused();
        if (summary.equals(lastNotifSummary)) return;
        lastNotifSummary = summary;
        String visSummary = conn + " · Taps: " + CfClickerService.getTapCount();
        try {
            notifManager.notify(NOTIF_ID, buildNotification(visSummary));
        } catch (Throwable ignored) {}
    }

    private static void writeHeartbeat(Context ctx) {
        try {
            File f = new File(ctx.getFilesDir(), "hb");
            try (FileOutputStream fos = new FileOutputStream(f, false)) {
                String ts = String.valueOf(System.currentTimeMillis() / 1000L);
                fos.write(ts.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    // ───────────────────────── Root Protection & Self-Healing Daemon ─────────────────────────

    public static void applyRootKeepAliveAsync(final Context ctx, final boolean enableAccessibilityIfNeeded) {
        if (ctx == null || isManuallyStopped(ctx)) return;
        if (!setupInProgress.compareAndSet(false, true)) return;

        new Thread(() -> {
            try {
                final String pkg = ctx.getPackageName();
                final String comp = pkg + "/" + CfClickerService.class.getName();
                final String shortComp = pkg + "/." + CfClickerService.class.getSimpleName();
                final String svcComp = pkg + "/" + KeepAliveService.class.getName();
                final String hbPath = new File(ctx.getFilesDir(), "hb").getAbsolutePath();
                final String wdLogPath = new File(ctx.getFilesDir(), "wd_log").getAbsolutePath();
                final int myPid = android.os.Process.myPid();

                String idOut = runSuScript("id\n");
                boolean hasRoot = idOut != null && idOut.contains("uid=0");
                rootChecked = true;
                rootProtected = hasRoot;
                if (!hasRoot) return;

                String watchdogScript =
                        "#!/system/bin/sh\n" +
                        "# WD_VER=" + WD_VER + "\n" +
                        "trap '' HUP\n" +
                        "echo $$ > " + PID_FILE + "\n" +
                        "PKG='" + pkg + "'\n" +
                        "COMP='" + comp + "'\n" +
                        "SCOMP='" + shortComp + "'\n" +
                        "SVC='" + svcComp + "'\n" +
                        "HB_FILE='" + hbPath + "'\n" +
                        "WD_LOG='" + wdLogPath + "'\n" +
                        "REVIVES=0\n" +
                        "log_wd() {\n" +
                        "  TS=$(date '+%H:%M:%S' 2>/dev/null || echo 'ok')\n" +
                        "  echo \"[$TS] $1\" >> \"$WD_LOG\" 2>/dev/null\n" +
                        "  tail -n 20 \"$WD_LOG\" > \"${WD_LOG}.tmp\" 2>/dev/null && mv \"${WD_LOG}.tmp\" \"$WD_LOG\" 2>/dev/null\n" +
                        "  chmod 644 \"$WD_LOG\" 2>/dev/null\n" +
                        "}\n" +
                        "# Escape app cgroup so Android Process.killProcessGroup() / cgroup.kill cannot kill watchdog\n" +
                        "CG_OUT='none'\n" +
                        "if [ -w /sys/fs/cgroup/cgroup.procs ]; then\n" +
                        "  echo $$ > /sys/fs/cgroup/cgroup.procs 2>/dev/null && CG_OUT='root_cg'\n" +
                        "fi\n" +
                        "for cg in /dev/cpuctl/cgroup.procs /dev/cpuset/cgroup.procs /dev/blkio/cgroup.procs /dev/memcg/cgroup.procs /sys/fs/cgroup/*/cgroup.procs; do\n" +
                        "  [ -w \"$cg\" ] || continue\n" +
                        "  case \"$cg\" in *uid_*) continue ;; esac\n" +
                        "  echo $$ > \"$cg\" 2>/dev/null && [ \"$CG_OUT\" = \"none\" ] && CG_OUT=\"$cg\"\n" +
                        "done\n" +
                        "log_wd \"Started v" + WD_VER + " PID=$$ cg=$CG_OUT\"\n" +
                        "strip_comp() {\n" +
                        "  printf '%s' \"$1\" | sed \"s|:$COMP||g; s|$COMP:||g; s|$COMP||g; s|:$SCOMP||g; s|$SCOMP:||g; s|$SCOMP||g\"\n" +
                        "}\n" +
                        "apply_ops() {\n" +
                        "  cmd deviceidle whitelist +\"$PKG\" >/dev/null 2>&1\n" +
                        "  am set-standby-bucket \"$PKG\" active >/dev/null 2>&1\n" +
                        "  am set-inactive \"$PKG\" false >/dev/null 2>&1\n" +
                        "  cmd appops set \"$PKG\" ACCESS_RESTRICTED_SETTINGS allow >/dev/null 2>&1\n" +
                        "  cmd appops set \"$PKG\" RUN_IN_BACKGROUND allow >/dev/null 2>&1\n" +
                        "  cmd appops set \"$PKG\" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1\n" +
                        "  cmd appops set \"$PKG\" SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1\n" +
                        "  cmd appops set \"$PKG\" WAKE_LOCK allow >/dev/null 2>&1\n" +
                        "  cmd appops set \"$PKG\" START_FOREGROUND allow >/dev/null 2>&1\n" +
                        "  cmd appops set \"$PKG\" 10008 allow >/dev/null 2>&1\n" +
                        "  cmd appops set \"$PKG\" 10021 allow >/dev/null 2>&1\n" +
                        "}\n" +
                        "start_svc() {\n" +
                        "  am start-foreground-service --user 0 -n \"$SVC\" >/dev/null 2>&1 || am startservice --user 0 -n \"$SVC\" >/dev/null 2>&1 || am start-foreground-service -n \"$SVC\" >/dev/null 2>&1\n" +
                        "}\n" +
                        "rebind_a11y() {\n" +
                        "  CUR=$(settings get secure enabled_accessibility_services)\n" +
                        "  CLEAN=$(strip_comp \"$CUR\")\n" +
                        "  if [ -n \"$CLEAN\" ] && [ \"$CLEAN\" != \"null\" ]; then\n" +
                        "    settings put secure enabled_accessibility_services \"$CLEAN\"\n" +
                        "  else\n" +
                        "    settings put secure enabled_accessibility_services ''\n" +
                        "  fi\n" +
                        "  sleep 0.35\n" +
                        "  CUR2=$(settings get secure enabled_accessibility_services)\n" +
                        "  CLEAN2=$(strip_comp \"$CUR2\")\n" +
                        "  if [ -n \"$CLEAN2\" ] && [ \"$CLEAN2\" != \"null\" ]; then\n" +
                        "    settings put secure enabled_accessibility_services \"${CLEAN2}:$COMP\"\n" +
                        "  else\n" +
                        "    settings put secure enabled_accessibility_services \"$COMP\"\n" +
                        "  fi\n" +
                        "  settings put secure accessibility_enabled 1\n" +
                        "}\n" +
                        "ensure_a11y_listed() {\n" +
                        "  CUR=$(settings get secure enabled_accessibility_services)\n" +
                        "  case \"$CUR\" in\n" +
                        "    *\"$COMP\"*|*\"$SCOMP\"*) ;;\n" +
                        "    \"\"|\"null\") settings put secure enabled_accessibility_services \"$COMP\" ;;\n" +
                        "    *) settings put secure enabled_accessibility_services \"${CUR}:$COMP\" ;;\n" +
                        "  esac\n" +
                        "  settings put secure accessibility_enabled 1\n" +
                        "}\n" +
                        "while [ -f " + FLAG_FILE + " ]; do\n" +
                        "  sleep 4\n" +
                        "  [ -f " + FLAG_FILE + " ] || break\n" +
                        "  P=$(pidof \"$PKG\" 2>/dev/null)\n" +
                        "  if [ -z \"$P\" ]; then\n" +
                        "    REVIVES=$((REVIVES + 1))\n" +
                        "    apply_ops\n" +
                        "    start_svc\n" +
                        "    sleep 0.7\n" +
                        "    rebind_a11y\n" +
                        "    log_wd \"Revived killed proc #$REVIVES\"\n" +
                        "  else\n" +
                        "    for x in $P; do echo -900 > /proc/$x/oom_score_adj 2>/dev/null; done\n" +
                        "    ensure_a11y_listed\n" +
                        "    NOW=$(date +%s 2>/dev/null || echo 0)\n" +
                        "    HB=$(cat \"$HB_FILE\" 2>/dev/null || echo 0)\n" +
                        "    if [ \"$NOW\" -gt 0 ] 2>/dev/null && [ \"$HB\" -gt 0 ] 2>/dev/null; then\n" +
                        "      DIFF=$((NOW - HB))\n" +
                        "      if [ \"$DIFF\" -gt 10 ]; then\n" +
                        "        if dumpsys power 2>/dev/null | grep -qiE 'mWakefulness=Awake|Wakefulness:[[:space:]]*Awake'; then\n" +
                        "          REVIVES=$((REVIVES + 1))\n" +
                        "          apply_ops\n" +
                        "          start_svc\n" +
                        "          sleep 0.5\n" +
                        "          rebind_a11y\n" +
                        "          echo \"$NOW\" > \"$HB_FILE\" 2>/dev/null\n" +
                        "          log_wd \"Rebound stale (${DIFF}s) #$REVIVES\"\n" +
                        "        fi\n" +
                        "      fi\n" +
                        "    fi\n" +
                        "  fi\n" +
                        "done\n" +
                        "rm -f " + PID_FILE + "\n";

                StringBuilder cmd = new StringBuilder();
                cmd.append("cmd deviceidle whitelist +").append(pkg).append(" >/dev/null 2>&1\n");
                cmd.append("dumpsys deviceidle whitelist +").append(pkg).append(" >/dev/null 2>&1\n");
                cmd.append("am set-standby-bucket ").append(pkg).append(" active >/dev/null 2>&1\n");
                cmd.append("am set-inactive ").append(pkg).append(" false >/dev/null 2>&1\n");
                cmd.append("cmd appops set ").append(pkg).append(" ACCESS_RESTRICTED_SETTINGS allow >/dev/null 2>&1\n");
                cmd.append("cmd appops set ").append(pkg).append(" RUN_IN_BACKGROUND allow >/dev/null 2>&1\n");
                cmd.append("cmd appops set ").append(pkg).append(" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1\n");
                cmd.append("cmd appops set ").append(pkg).append(" SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1\n");
                cmd.append("cmd appops set ").append(pkg).append(" WAKE_LOCK allow >/dev/null 2>&1\n");
                cmd.append("cmd appops set ").append(pkg).append(" START_FOREGROUND allow >/dev/null 2>&1\n");
                cmd.append("cmd appops set ").append(pkg).append(" 10008 allow >/dev/null 2>&1\n");
                cmd.append("cmd appops set ").append(pkg).append(" 10021 allow >/dev/null 2>&1\n");
                cmd.append("echo -900 > /proc/").append(myPid).append("/oom_score_adj 2>/dev/null\n");

                if (enableAccessibilityIfNeeded && !CfClickerService.isConnected()) {
                    cmd.append("CUR=$(settings get secure enabled_accessibility_services)\n");
                    cmd.append("case \"$CUR\" in\n");
                    cmd.append("  *").append(comp).append("*|*").append(shortComp).append("*) ;;\n");
                    cmd.append("  \"\"|\"null\") settings put secure enabled_accessibility_services '").append(comp).append("' ;;\n");
                    cmd.append("  *) settings put secure enabled_accessibility_services \"${CUR}:").append(comp).append("\" ;;\n");
                    cmd.append("esac\n");
                    cmd.append("settings put secure accessibility_enabled 1\n");
                }

                cmd.append("touch ").append(FLAG_FILE).append("\n");
                cmd.append("ALIVE=0\n");
                cmd.append("if [ -f ").append(PID_FILE).append(" ]; then\n");
                cmd.append("  WP=$(cat ").append(PID_FILE).append(" 2>/dev/null)\n");
                cmd.append("  if [ -n \"$WP\" ] && kill -0 \"$WP\" 2>/dev/null; then\n");
                cmd.append("    if grep -q '# WD_VER=").append(WD_VER).append("' ").append(SCRIPT_FILE).append(" 2>/dev/null; then\n");
                cmd.append("      ALIVE=1\n");
                cmd.append("    else\n");
                cmd.append("      kill \"$WP\" 2>/dev/null; rm -f ").append(PID_FILE).append("\n");
                cmd.append("    fi\n");
                cmd.append("  fi\n");
                cmd.append("fi\n");
                cmd.append("if [ \"$ALIVE\" = \"0\" ]; then\n");
                cmd.append("  cat <<'EOF_CFW' > ").append(SCRIPT_FILE).append("\n");
                cmd.append(watchdogScript);
                cmd.append("EOF_CFW\n");
                cmd.append("  chmod 755 ").append(SCRIPT_FILE).append("\n");
                cmd.append("  if command -v setsid >/dev/null 2>&1; then\n");
                cmd.append("    setsid /system/bin/sh ").append(SCRIPT_FILE).append(" </dev/null >/dev/null 2>&1 &\n");
                cmd.append("  elif command -v nohup >/dev/null 2>&1; then\n");
                cmd.append("    nohup /system/bin/sh ").append(SCRIPT_FILE).append(" </dev/null >/dev/null 2>&1 &\n");
                cmd.append("  else\n");
                cmd.append("    /system/bin/sh ").append(SCRIPT_FILE).append(" </dev/null >/dev/null 2>&1 &\n");
                cmd.append("  fi\n");
                cmd.append("  sleep 0.3\n");
                cmd.append("fi\n");
                cmd.append("echo \"WDPID=$(cat ").append(PID_FILE).append(" 2>/dev/null)\"\n");

                String out = runSuScript(cmd.toString());
                if (out != null) {
                    for (String line : out.split("\n")) {
                        if (line.startsWith("WDPID=")) {
                            watchdogPid = line.substring(6).trim();
                        }
                    }
                }
                refreshOverlay(ctx);
            } catch (Throwable t) {
                rootChecked = true;
                Log.w(TAG, "applyRootKeepAlive failed: " + t.getMessage());
            } finally {
                setupInProgress.set(false);
            }
        }, "RootWatchdogSetup").start();
    }

    /** Force-rebinds AccessibilityService cleanly via root if Android dropped its binder. */
    public static void forceRebindAccessibilityAsync(final Context ctx) {
        if (ctx == null || (!rootProtected && rootChecked)) return;
        if (!rebindInProgress.compareAndSet(false, true)) return;

        new Thread(() -> {
            try {
                String comp = ctx.getPackageName() + "/" + CfClickerService.class.getName();
                String shortComp = ctx.getPackageName() + "/." + CfClickerService.class.getSimpleName();
                String script =
                        "CUR=$(settings get secure enabled_accessibility_services)\n" +
                        "CLEAN=$(printf '%s' \"$CUR\" | sed 's|:" + comp + "||g; s|" + comp + ":||g; s|" + comp + "||g; s|:" + shortComp + "||g; s|" + shortComp + ":||g; s|" + shortComp + "||g')\n" +
                        "if [ -n \"$CLEAN\" ] && [ \"$CLEAN\" != \"null\" ]; then\n" +
                        "  settings put secure enabled_accessibility_services \"$CLEAN\"\n" +
                        "else\n" +
                        "  settings put secure enabled_accessibility_services ''\n" +
                        "fi\n" +
                        "sleep 0.35\n" +
                        "CUR2=$(settings get secure enabled_accessibility_services)\n" +
                        "CLEAN2=$(printf '%s' \"$CUR2\" | sed 's|:" + comp + "||g; s|" + comp + ":||g; s|" + comp + "||g; s|:" + shortComp + "||g; s|" + shortComp + ":||g; s|" + shortComp + "||g')\n" +
                        "if [ -n \"$CLEAN2\" ] && [ \"$CLEAN2\" != \"null\" ]; then\n" +
                        "  settings put secure enabled_accessibility_services \"${CLEAN2}:" + comp + "\"\n" +
                        "else\n" +
                        "  settings put secure enabled_accessibility_services '" + comp + "'\n" +
                        "fi\n" +
                        "settings put secure accessibility_enabled 1\n";
                runSuScript(script);
            } catch (Throwable ignored) {
            } finally {
                rebindInProgress.set(false);
            }
        }, "RebindA11y").start();
    }

    private static String runSuScript(String script) {
        Process p = null;
        try {
            p = new ProcessBuilder("su").redirectErrorStream(true).start();
            try (DataOutputStream os = new DataOutputStream(p.getOutputStream())) {
                os.writeBytes(script);
                if (!script.endsWith("\n")) os.writeBytes("\n");
                os.writeBytes("exit\n");
                os.flush();
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }
}

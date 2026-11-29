package com.rabindra.cfclicker;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayDeque;
import java.util.Random;

/**
 * CfClickerService — Standalone Cloudflare Turnstile Auto-Clicker
 *
 * Monitors all apps for the CF Turnstile widget ("Verify you are human").
 * When detected, fires ONE tap on the checkbox center, then waits for page change.
 * Next CF page load → detects again → taps again.
 *
 * Detection strategy (priority order):
 *  1. Accessibility tree walk: CheckBox node inside a node containing "verify you are human"
 *  2. Node with text "Verify you are human" → find sibling/parent CheckBox
 *  3. Node with contentDescription containing "turnstile" or "cloudflare"
 *  4. Any CheckBox in a window that also contains "verify you are human" text anywhere
 *
 * Tap method (priority):
 *  1. Root: kernel evdev sendevent (HardwareTouch — real physical tap)
 *  2. AccessibilityService.dispatchGesture() (Play Store auto-clicker method)
 *  3. node.performAction(ACTION_CLICK)
 */
public class CfClickerService extends AccessibilityService {

    private static final String TAG = "CfClickerService";
    private static final Random RANDOM = new Random();

    // Singleton reference for MainActivity status polling
    private static volatile CfClickerService instance;
    private static volatile int tapCount = 0;
    private static volatile String lastActionText = "Waiting for CF Turnstile...";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WindowManager windowManager;

    // State machine: prevent double-tapping the same page
    private volatile boolean waitingForPageChange = false;
    private volatile long lastTapTime = 0;
    private static final long TAP_COOLDOWN_MS = 4000; // min 4s between taps

    // HardwareTouch (root) — optional, same as Lite app
    private HardwareTap hwTap;
    private volatile boolean hwReady = false;

    // ───────────────────────── Lifecycle ─────────────────────────

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        hwTap = new HardwareTap(this);
        // Try to discover hardware touch device in background
        new Thread(() -> { hwReady = hwTap.discoverIfNeeded(); }).start();
        setLastAction("Service connected. Monitoring...");
        Log.d(TAG, "CfClickerService connected");
    }

    @Override
    public void onInterrupt() {}

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    // ───────────────────────── Public API ─────────────────────────

    public static CfClickerService getInstance() { return instance; }
    public static boolean isConnected() { return instance != null; }
    public static int getTapCount() { return tapCount; }
    public static String getLastAction() { return lastActionText; }
    public static void resetTapCount() { tapCount = 0; }

    // ───────────────────────── Event Handler ─────────────────────────

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        int type = event.getEventType();

        // Page changed → reset "waiting" flag so next CF detection works
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (waitingForPageChange) {
                waitingForPageChange = false;
                Log.d(TAG, "Page changed — ready to detect CF again");
            }
        }

        // On any window/content change, scan for CF Turnstile
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            scanForCfTurnstile();
        }
    }

    // ───────────────────────── Detection ─────────────────────────

    private void scanForCfTurnstile() {
        if (waitingForPageChange) return;
        long now = System.currentTimeMillis();
        if (now - lastTapTime < TAP_COOLDOWN_MS) return;

        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return;

            // Phase 1: Look for "Verify you are human" text anywhere in the tree
            boolean hasCfText = containsCfText(root);
            if (!hasCfText) {
                root.recycle();
                return;
            }

            // Phase 2: Find the checkbox or tappable area
            AccessibilityNodeInfo target = findTurnstileTarget(root);
            if (target != null) {
                scheduleTap(target, root);
            } else {
                // Fallback: tap at positional estimate inside the CF widget
                tapAtPositionalFallback(root);
                root.recycle();
            }
        } catch (Exception e) {
            Log.e(TAG, "scanForCfTurnstile error", e);
        }
    }

    /** True if the tree contains "Verify you are human" or CF-related text. */
    private boolean containsCfText(AccessibilityNodeInfo node) {
        if (node == null) return false;
        // BFS
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(node);
        while (!queue.isEmpty()) {
            AccessibilityNodeInfo n = queue.poll();
            if (n == null) continue;
            CharSequence txt = n.getText();
            CharSequence desc = n.getContentDescription();
            String textLower = txt != null ? txt.toString().toLowerCase() : "";
            String descLower = desc != null ? desc.toString().toLowerCase() : "";
            if (textLower.contains("verify you are human")
                    || textLower.contains("not a robot")
                    || descLower.contains("cloudflare")
                    || descLower.contains("turnstile")
                    || textLower.contains("security verification")) {
                // Recycle children in queue
                for (AccessibilityNodeInfo q : queue) { if (q != null) q.recycle(); }
                return true;
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo child = n.getChild(i);
                if (child != null) queue.add(child);
            }
            if (n != node) n.recycle();
        }
        return false;
    }

    /** Find the best node to tap: CheckBox inside the CF widget area. */
    private AccessibilityNodeInfo findTurnstileTarget(AccessibilityNodeInfo root) {
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);

        // Strategy A: Find a CheckBox node
        AccessibilityNodeInfo bestCheckbox = null;
        while (!queue.isEmpty()) {
            AccessibilityNodeInfo n = queue.poll();
            if (n == null) continue;
            String cls = n.getClassName() != null ? n.getClassName().toString() : "";
            if (cls.contains("CheckBox") || cls.contains("ToggleButton")) {
                // Prefer clickable nodes
                if (n.isClickable() || n.isEnabled()) {
                    if (bestCheckbox == null) bestCheckbox = n;
                    else { n.recycle(); }
                    continue;
                }
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo child = n.getChild(i);
                if (child != null) queue.add(child);
            }
            if (n != root && n != bestCheckbox) n.recycle();
        }

        return bestCheckbox;
    }

    // ───────────────────────── Tap Scheduling ─────────────────────────

    private void scheduleTap(final AccessibilityNodeInfo target, final AccessibilityNodeInfo root) {
        // Get bounds before recycling
        Rect bounds = new Rect();
        target.getBoundsInScreen(bounds);
        target.recycle();
        root.recycle();

        if (bounds.isEmpty() || bounds.width() < 4 || bounds.height() < 4) {
            Log.w(TAG, "Target bounds too small: " + bounds);
            return;
        }

        // Tap center of the node
        final int tapX = bounds.centerX();
        final int tapY = bounds.centerY();

        // Small random delay (500–900ms) to feel human
        int delay = 500 + RANDOM.nextInt(400);
        mainHandler.postDelayed(() -> performTap(tapX, tapY), delay);
    }

    private void tapAtPositionalFallback(AccessibilityNodeInfo root) {
        // The CF widget is typically at ~40-45% of screen height, left side
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int screenW = dm.widthPixels;
        int screenH = dm.heightPixels;
        // Checkbox is at roughly left=5% vw, center-y=42% vh of the widget box
        // The widget box itself starts around 55% of the page, so total ~58% vh
        int tapX = Math.round(screenW * 0.08f); // checkbox left side
        int tapY = Math.round(screenH * 0.57f); // approximate from screenshot

        root.recycle();
        int delay = 600 + RANDOM.nextInt(500);
        mainHandler.postDelayed(() -> performTap(tapX, tapY), delay);
    }

    private void performTap(int screenX, int screenY) {
        if (waitingForPageChange) return;
        long now = System.currentTimeMillis();
        if (now - lastTapTime < TAP_COOLDOWN_MS) return;

        Log.d(TAG, "Tapping at (" + screenX + ", " + screenY + ")");
        showRing(screenX, screenY);

        // Try HardwareTouch (root) first
        if (hwReady) {
            new Thread(() -> {
                boolean ok = hwTap.tap(screenX, screenY);
                if (ok) {
                    lastTapTime = System.currentTimeMillis();
                    waitingForPageChange = true;
                    tapCount++;
                    setLastAction("HwTap @ (" + screenX + "," + screenY + ")  #" + tapCount);
                } else {
                    // Fallback to dispatchGesture
                    mainHandler.post(() -> dispatchTap(screenX, screenY));
                }
            }).start();
        } else {
            dispatchTap(screenX, screenY);
        }
    }

    private void dispatchTap(int screenX, int screenY) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        Path path = new Path();
        path.moveTo(screenX, screenY);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, 50);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(stroke).build();
        boolean dispatched = dispatchGesture(gesture, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription g) {
                lastTapTime = System.currentTimeMillis();
                waitingForPageChange = true;
                tapCount++;
                setLastAction("A11yTap @ (" + screenX + "," + screenY + ")  #" + tapCount);
            }
            @Override
            public void onCancelled(GestureDescription g) {
                Log.w(TAG, "Gesture cancelled");
            }
        }, mainHandler);
        if (!dispatched) Log.w(TAG, "dispatchGesture returned false");
    }

    // ───────────────────────── Visual Indicator ─────────────────────────

    /** Green ring flash at tap position (non-touchable overlay). */
    private void showRing(final int screenX, final int screenY) {
        mainHandler.post(() -> {
            if (windowManager == null) return;
            try {
                float density = getResources().getDisplayMetrics().density;
                final int size = Math.round(44 * density);
                View ring = new View(this) {
                    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
                    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
                    { fill.setColor(Color.argb(80, 0, 230, 118)); fill.setStyle(Paint.Style.FILL);
                      stroke.setColor(Color.rgb(0, 230, 118)); stroke.setStyle(Paint.Style.STROKE);
                      stroke.setStrokeWidth(3f * density); }
                    @Override protected void onDraw(Canvas c) {
                        float r = getWidth() * 0.44f;
                        c.drawCircle(getWidth()/2f, getHeight()/2f, r, fill);
                        c.drawCircle(getWidth()/2f, getHeight()/2f, r, stroke);
                    }
                };
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        size, size,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT);
                lp.gravity = Gravity.TOP | Gravity.START;
                lp.x = screenX - size / 2;
                lp.y = screenY - size / 2;
                windowManager.addView(ring, lp);
                mainHandler.postDelayed(() -> {
                    try { windowManager.removeView(ring); } catch (Exception ignored) {}
                }, 500);
            } catch (Exception ignored) {}
        });
    }

    // ───────────────────────── Helpers ─────────────────────────

    private void setLastAction(final String msg) {
        lastActionText = msg;
        Log.d(TAG, msg);
    }

    // ───────────────────────── HardwareTap (inline, root-based) ─────────────────────────

    static class HardwareTap {
        private String eventPath = null;
        private int minX, maxX, minY, maxY, maxMaj, maxPres;
        private boolean hasSlot, hasTrack, hasBtn, discovered;
        private final Random rnd = new Random();

        boolean discoverIfNeeded() {
            if (discovered) return eventPath != null;
            discovered = true;
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "getevent -lp"});
                BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String line; String cur = null;
                int cx=0,nx=0,cy=0,ny=0,cm=0,cp=0; boolean cs=false,ct=false,cb=false;
                java.util.regex.Pattern pat = java.util.regex.Pattern.compile("min\\s+(-?\\d+),\\s*max\\s+(\\d+)");
                while ((line = br.readLine()) != null) {
                    String t = line.trim();
                    if (t.startsWith("add device")) {
                        if (cur != null && nx >= 400 && ny >= 400) { save(cur,cx,nx,cy,ny,cm,cp,cs,ct,cb); break; }
                        int idx = t.indexOf("/dev/input/");
                        cur = idx != -1 ? t.substring(idx).trim() : null;
                        cx=0;nx=0;cy=0;ny=0;cm=0;cp=0;cs=false;ct=false;cb=false;
                    } else if (cur != null) {
                        if (t.contains("BTN_TOUCH")) cb=true;
                        if (t.contains("ABS_MT_SLOT")) cs=true;
                        if (t.contains("ABS_MT_TRACKING_ID")) ct=true;
                        java.util.regex.Matcher m = pat.matcher(t);
                        if (t.contains("ABS_MT_POSITION_X") && m.find()) { cx=Integer.parseInt(m.group(1)); nx=Integer.parseInt(m.group(2)); }
                        else if (t.contains("ABS_MT_POSITION_Y") && m.find()) { cy=Integer.parseInt(m.group(1)); ny=Integer.parseInt(m.group(2)); }
                        else if (t.contains("ABS_MT_TOUCH_MAJOR") && m.find()) cm=Integer.parseInt(m.group(2));
                        else if (t.contains("ABS_MT_PRESSURE") && m.find()) cp=Integer.parseInt(m.group(2));
                    }
                }
                if (eventPath == null && cur != null && nx >= 400 && ny >= 400) save(cur,cx,nx,cy,ny,cm,cp,cs,ct,cb);
                p.waitFor();
            } catch (Exception ignored) {}
            return eventPath != null;
        }

        private void save(String dev,int mnx,int mxx,int mny,int mxy,int mm,int mp,boolean s,boolean t,boolean b) {
            eventPath=dev; minX=mnx; maxX=mxx; minY=mny; maxY=mxy; maxMaj=mm; maxPres=mp; hasSlot=s; hasTrack=t; hasBtn=b;
        }

        android.content.Context ctx;

        HardwareTap(android.content.Context c) { this.ctx = c; }
        HardwareTap() { this.ctx = null; }

        boolean tap(int sx, int sy) {
            if (eventPath == null) return false;
            try {
                android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                android.view.WindowManager wm = ctx != null
                    ? (android.view.WindowManager) ctx.getSystemService(android.content.Context.WINDOW_SERVICE)
                    : null;
                if (wm != null) wm.getDefaultDisplay().getRealMetrics(dm);
                int dw = dm.widthPixels, dh = dm.heightPixels;
                if (dw <= 0 || dh <= 0) return false;
                float jx = (rnd.nextFloat()-0.5f)*4, jy = (rnd.nextFloat()-0.5f)*4;
                float fx = Math.max(0,Math.min(dw-1,sx+jx)), fy = Math.max(0,Math.min(dh-1,sy+jy));
                int rx = minX + Math.round((fx/dw)*(maxX-minX+1));
                int ry = minY + Math.round((fy/dh)*(maxY-minY+1));
                int tid = 1 + rnd.nextInt(5000);
                int maj = maxMaj>0 ? Math.max(4,Math.min(maxMaj,12+rnd.nextInt(8))) : 0;
                int pres = maxPres>0 ? Math.max(10,Math.min(maxPres,Math.round(maxPres*(0.22f+rnd.nextFloat()*0.14f)))) : 0;
                StringBuilder sb = new StringBuilder();
                if (hasSlot) sb.append("sendevent ").append(eventPath).append(" 3 47 0\n");
                if (hasTrack) sb.append("sendevent ").append(eventPath).append(" 3 57 ").append(tid).append("\n");
                sb.append("sendevent ").append(eventPath).append(" 3 53 ").append(rx).append("\n");
                sb.append("sendevent ").append(eventPath).append(" 3 54 ").append(ry).append("\n");
                if (maj>0) sb.append("sendevent ").append(eventPath).append(" 3 48 ").append(maj).append("\n");
                if (pres>0) sb.append("sendevent ").append(eventPath).append(" 3 58 ").append(pres).append("\n");
                if (hasBtn) sb.append("sendevent ").append(eventPath).append(" 1 330 1\n");
                sb.append("sendevent ").append(eventPath).append(" 0 0 0\n");
                sb.append("sleep 0.05\n");
                if (hasSlot) sb.append("sendevent ").append(eventPath).append(" 3 47 0\n");
                if (hasTrack) sb.append("sendevent ").append(eventPath).append(" 3 57 -1\n");
                if (hasBtn) sb.append("sendevent ").append(eventPath).append(" 1 330 0\n");
                sb.append("sendevent ").append(eventPath).append(" 0 0 0\n");
                Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", sb.toString()});
                p.waitFor();
                return true;
            } catch (Exception e) { return false; }
        }
    }
}

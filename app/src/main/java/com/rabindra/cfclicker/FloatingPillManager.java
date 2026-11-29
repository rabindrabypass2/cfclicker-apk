package com.rabindra.cfclicker;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * FloatingPillManager — Shared PlayStore-style draggable floating control pill.
 *
 * Primarily hosted inside KeepAliveService (TYPE_APPLICATION_OVERLAY) so it survives
 * any AccessibilityService rebind or window transition; falls back cleanly to
 * CfClickerService (TYPE_ACCESSIBILITY_OVERLAY) if SYSTEM_ALERT_WINDOW is unavailable.
 */
public class FloatingPillManager {

    private static final String TAG = "FloatingPill";
    private static final String PREFS = "cf_clicker_prefs";
    private static final String KEY_PILL_X = "pill_x";
    private static final String KEY_PILL_Y = "pill_y";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WindowManager windowManager;
    private LinearLayout floatingView;
    private View dotStatus;
    private TextView tvPillState;
    private TextView btnPillToggle;
    private String lastUiKey = "";
    private boolean hostedAsAppOverlay = false;

    public synchronized boolean isAttached() {
        if (floatingView == null) return false;
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT || floatingView.isAttachedToWindow();
    }

    public boolean isHostedAsAppOverlay() {
        return hostedAsAppOverlay && isAttached();
    }

    public void ensureAttached(final Context ctx, final boolean useAppOverlay) {
        if (ctx == null || !CfClickerService.isShowFloatingBar()) return;
        mainHandler.post(() -> {
            if (!CfClickerService.isShowFloatingBar()) {
                removeInternal();
                return;
            }
            if (floatingView != null) {
                boolean attached = Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT
                        || floatingView.isAttachedToWindow();
                if (attached && hostedAsAppOverlay == useAppOverlay) {
                    updateStateInternal();
                    return;
                }
                removeInternal();
            }
            createInternal(ctx, useAppOverlay);
        });
    }

    public void updateState() {
        mainHandler.post(this::updateStateInternal);
    }

    public void remove() {
        mainHandler.post(this::removeInternal);
    }

    private int dp(Context ctx, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }

    private void createInternal(final Context ctx, final boolean useAppOverlay) {
        windowManager = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        if (windowManager == null) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return;

        try {
            LinearLayout pill = new LinearLayout(ctx);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6));

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.argb(235, 22, 26, 34));
            bg.setCornerRadius(dp(ctx, 20));
            bg.setStroke(dp(ctx, 1), Color.argb(130, 120, 140, 180));
            pill.setBackground(bg);

            View dot = new View(ctx);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(ctx, 9), dp(ctx, 9));
            dotLp.setMargins(0, 0, dp(ctx, 6), 0);
            dot.setLayoutParams(dotLp);
            pill.addView(dot);
            this.dotStatus = dot;

            TextView label = new TextView(ctx);
            label.setText("CF ON");
            label.setTextColor(Color.WHITE);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            label.setPadding(0, 0, dp(ctx, 8), 0);
            pill.addView(label);
            this.tvPillState = label;

            TextView btnToggle = new TextView(ctx);
            btnToggle.setText("⏸");
            btnToggle.setTextColor(Color.WHITE);
            btnToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            btnToggle.setPadding(dp(ctx, 6), dp(ctx, 2), dp(ctx, 6), dp(ctx, 2));
            btnToggle.setOnClickListener(v -> CfClickerService.setPaused(!CfClickerService.isPaused()));
            pill.addView(btnToggle);
            this.btnPillToggle = btnToggle;

            TextView btnRearm = new TextView(ctx);
            btnRearm.setText("↻");
            btnRearm.setTextColor(Color.parseColor("#80D8FF"));
            btnRearm.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            btnRearm.setPadding(dp(ctx, 6), dp(ctx, 2), dp(ctx, 2), dp(ctx, 2));
            btnRearm.setOnClickListener(v -> {
                if (CfClickerService.isConnected()) {
                    CfClickerService.rearmNow();
                } else {
                    KeepAliveService.forceRebindAccessibilityAsync(ctx);
                }
            });
            pill.addView(btnRearm);

            DisplayMetrics dm = new DisplayMetrics();
            windowManager.getDefaultDisplay().getRealMetrics(dm);
            final int sw = dm.widthPixels > 0 ? dm.widthPixels : ctx.getResources().getDisplayMetrics().widthPixels;
            final int sh = dm.heightPixels > 0 ? dm.heightPixels : ctx.getResources().getDisplayMetrics().heightPixels;

            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            int defX = Math.max(dp(ctx, 8), sw - dp(ctx, 160));
            int defY = dp(ctx, 115);
            int savedX = sp.getInt(KEY_PILL_X, defX);
            int savedY = sp.getInt(KEY_PILL_Y, defY);

            int overlayType;
            if (useAppOverlay) {
                overlayType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;
            } else {
                overlayType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
            }

            final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    overlayType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = Math.max(dp(ctx, 4), Math.min(sw - dp(ctx, 125), savedX));
            lp.y = Math.max(dp(ctx, 28), Math.min(sh - dp(ctx, 60), savedY));

            final int minX = dp(ctx, 4);
            final int maxX = Math.max(minX, sw - dp(ctx, 120));
            final int minY = dp(ctx, 28);
            final int maxY = Math.max(minY, sh - dp(ctx, 55));

            View.OnTouchListener dragListener = new View.OnTouchListener() {
                int initX, initY;
                float touchX, touchY;
                @Override
                public boolean onTouch(View v, MotionEvent event) {
                    switch (event.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                            initX = lp.x;
                            initY = lp.y;
                            touchX = event.getRawX();
                            touchY = event.getRawY();
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            int nx = initX + Math.round(event.getRawX() - touchX);
                            int ny = initY + Math.round(event.getRawY() - touchY);
                            lp.x = Math.max(minX, Math.min(maxX, nx));
                            lp.y = Math.max(minY, Math.min(maxY, ny));
                            try { windowManager.updateViewLayout(pill, lp); } catch (Exception ignored) {}
                            return true;
                        case MotionEvent.ACTION_UP:
                            sp.edit().putInt(KEY_PILL_X, lp.x).putInt(KEY_PILL_Y, lp.y).apply();
                            return true;
                        default:
                            return false;
                    }
                }
            };
            pill.setOnTouchListener(dragListener);
            label.setOnTouchListener(dragListener);
            dot.setOnTouchListener(dragListener);

            windowManager.addView(pill, lp);
            this.floatingView = pill;
            this.hostedAsAppOverlay = useAppOverlay;
            this.lastUiKey = "";
            updateStateInternal();
        } catch (Throwable t) {
            Log.w(TAG, "createInternal failed (useAppOverlay=" + useAppOverlay + "): " + t.getMessage());
            floatingView = null;
            hostedAsAppOverlay = false;
        }
    }

    private void removeInternal() {
        if (floatingView != null && windowManager != null) {
            try { windowManager.removeView(floatingView); } catch (Exception ignored) {}
        }
        floatingView = null;
        dotStatus = null;
        tvPillState = null;
        btnPillToggle = null;
        lastUiKey = "";
        hostedAsAppOverlay = false;
    }

    private void updateStateInternal() {
        if (floatingView == null || dotStatus == null || tvPillState == null || btnPillToggle == null) return;
        boolean connected = CfClickerService.isConnected();
        boolean paused = CfClickerService.isPaused();
        String mode = CfClickerService.getPillModeKey();
        int count = CfClickerService.getTapCount();
        String uiKey = connected + ":" + paused + ":" + mode + ":" + count;
        if (uiKey.equals(lastUiKey)) return;
        lastUiKey = uiKey;

        int dotColor;
        String text;
        if (!connected) {
            dotColor = Color.parseColor("#FF5252");
            text = "REBIND";
            btnPillToggle.setText(paused ? "▶" : "⏸");
        } else if (paused) {
            dotColor = Color.parseColor("#9E9E9E");
            text = "PAUSED";
            btnPillToggle.setText("▶");
        } else if ("WAIT".equals(mode)) {
            dotColor = Color.parseColor("#FF7043");
            text = "4G WAIT";
            btnPillToggle.setText("⏸");
        } else if ("TAP".equals(mode)) {
            dotColor = Color.parseColor("#00E5FF");
            text = "TAP...";
            btnPillToggle.setText("⏸");
        } else if ("TAPPED".equals(mode)) {
            dotColor = Color.parseColor("#FFB300");
            text = "DONE #" + count;
            btnPillToggle.setText("⏸");
        } else {
            dotColor = Color.parseColor("#00E676");
            text = "CF ON";
            btnPillToggle.setText("⏸");
        }

        GradientDrawable dBg = new GradientDrawable();
        dBg.setShape(GradientDrawable.OVAL);
        dBg.setColor(dotColor);
        dotStatus.setBackground(dBg);
        tvPillState.setText(text);
    }
}

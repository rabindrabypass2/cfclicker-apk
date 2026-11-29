package com.rabindra.cfclicker;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * FloatingPillManager v2.0 — PlayStore-grade persistent floating control pill.
 *
 * Uses Android 11+ (API 30+) WindowContext bound to TYPE_APPLICATION_OVERLAY,
 * shortEdges display-cutout support, and OnAttachStateChangeListener self-heal
 * so Vivo OriginOS 6 / Android 14-16 cannot drop or clip the floating bar.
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
    private Context lastAttachCtx;
    private boolean lastUseAppOverlay = true;
    private volatile boolean expectedRemoval = false;
    private String lastUiKey = "";
    private boolean hostedAsAppOverlay = false;

    public synchronized boolean isAttached() {
        if (floatingView == null) return false;
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT || floatingView.isAttachedToWindow();
    }

    public boolean isHostedAsAppOverlay() {
        return hostedAsAppOverlay && isAttached();
    }

    private void runOnMainSyncIfPossible(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    public void ensureAttached(final Context ctx, final boolean useAppOverlay) {
        if (ctx == null || !CfClickerService.isShowFloatingBar()) return;
        runOnMainSyncIfPossible(() -> {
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

    public void resetPositionAndShow(final Context ctx, final boolean useAppOverlay) {
        if (ctx == null) return;
        runOnMainSyncIfPossible(() -> {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().remove(KEY_PILL_X).remove(KEY_PILL_Y).apply();
            removeInternal();
            createInternal(ctx, useAppOverlay);
        });
    }

    public void updateState() {
        runOnMainSyncIfPossible(this::updateStateInternal);
    }

    public void remove() {
        runOnMainSyncIfPossible(this::removeInternal);
    }

    private int dp(Context ctx, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }

    private Context resolveOverlayContext(Context base, int overlayType) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && overlayType == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY) {
            try {
                DisplayManager dm = (DisplayManager) base.getSystemService(Context.DISPLAY_SERVICE);
                Display disp = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
                Context dispCtx = disp != null ? base.createDisplayContext(disp) : base;
                return dispCtx.createWindowContext(overlayType, null);
            } catch (Throwable t) {
                Log.w(TAG, "createWindowContext fallback: " + t.getMessage());
            }
        }
        return base;
    }

    private int[] readScreenBounds(Context uiCtx, WindowManager wm) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            try {
                Rect b = wm.getCurrentWindowMetrics().getBounds();
                if (b.width() > 0 && b.height() > 0) {
                    return new int[]{b.width(), b.height()};
                }
            } catch (Throwable ignored) {}
        }
        DisplayMetrics dm = new DisplayMetrics();
        if (wm != null) {
            try {
                wm.getDefaultDisplay().getRealMetrics(dm);
            } catch (Throwable ignored) {}
        }
        int sw = dm.widthPixels > 0 ? dm.widthPixels : uiCtx.getResources().getDisplayMetrics().widthPixels;
        int sh = dm.heightPixels > 0 ? dm.heightPixels : uiCtx.getResources().getDisplayMetrics().heightPixels;
        return new int[]{sw, sh};
    }

    private void createInternal(final Context ctx, final boolean useAppOverlay) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return;

        int overlayType;
        if (useAppOverlay) {
            overlayType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
        } else {
            overlayType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
        }

        final Context uiCtx = resolveOverlayContext(ctx, overlayType);
        windowManager = (WindowManager) uiCtx.getSystemService(Context.WINDOW_SERVICE);
        if (windowManager == null) {
            windowManager = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        }
        if (windowManager == null) return;

        this.lastAttachCtx = ctx;
        this.lastUseAppOverlay = useAppOverlay;
        this.expectedRemoval = false;

        try {
            LinearLayout pill = new LinearLayout(uiCtx);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setPadding(dp(uiCtx, 10), dp(uiCtx, 6), dp(uiCtx, 10), dp(uiCtx, 6));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                pill.setElevation(dp(uiCtx, 8));
            }

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.argb(240, 20, 24, 32));
            bg.setCornerRadius(dp(uiCtx, 22));
            bg.setStroke(dp(uiCtx, 1), Color.argb(150, 120, 150, 200));
            pill.setBackground(bg);

            View dot = new View(uiCtx);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(uiCtx, 9), dp(uiCtx, 9));
            dotLp.setMargins(0, 0, dp(uiCtx, 6), 0);
            dot.setLayoutParams(dotLp);
            pill.addView(dot);
            this.dotStatus = dot;

            TextView label = new TextView(uiCtx);
            label.setText("CF ON");
            label.setTextColor(Color.WHITE);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            label.setPadding(0, 0, dp(uiCtx, 8), 0);
            pill.addView(label);
            this.tvPillState = label;

            TextView btnToggle = new TextView(uiCtx);
            btnToggle.setText("⏸");
            btnToggle.setTextColor(Color.WHITE);
            btnToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            btnToggle.setPadding(dp(uiCtx, 6), dp(uiCtx, 2), dp(uiCtx, 6), dp(uiCtx, 2));
            btnToggle.setOnClickListener(v -> CfClickerService.setPaused(!CfClickerService.isPaused()));
            pill.addView(btnToggle);
            this.btnPillToggle = btnToggle;

            TextView btnRearm = new TextView(uiCtx);
            btnRearm.setText("↻");
            btnRearm.setTextColor(Color.parseColor("#80D8FF"));
            btnRearm.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            btnRearm.setPadding(dp(uiCtx, 6), dp(uiCtx, 2), dp(uiCtx, 2), dp(uiCtx, 2));
            btnRearm.setOnClickListener(v -> {
                if (CfClickerService.isConnected()) {
                    CfClickerService.rearmNow();
                } else {
                    KeepAliveService.forceRebindAccessibilityAsync(ctx);
                }
            });
            pill.addView(btnRearm);

            int[] dims = readScreenBounds(uiCtx, windowManager);
            final int sw = dims[0];
            final int sh = dims[1];

            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            int defX = Math.max(dp(uiCtx, 8), sw - dp(uiCtx, 165));
            int defY = dp(uiCtx, 115);
            int savedX = sp.getInt(KEY_PILL_X, defX);
            int savedY = sp.getInt(KEY_PILL_Y, defY);

            final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    overlayType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                lp.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }

            final int minX = dp(uiCtx, 4);
            final int maxX = Math.max(minX, sw - dp(uiCtx, 125));
            final int minY = dp(uiCtx, 28);
            final int maxY = Math.max(minY, sh - dp(uiCtx, 60));
            lp.x = Math.max(minX, Math.min(maxX, savedX));
            lp.y = Math.max(minY, Math.min(maxY, savedY));

            final int touchSlop = ViewConfiguration.get(uiCtx).getScaledTouchSlop();
            View.OnTouchListener dragListener = new View.OnTouchListener() {
                int initX, initY;
                float touchX, touchY;
                boolean moved;

                @Override
                public boolean onTouch(View v, MotionEvent event) {
                    switch (event.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                            initX = lp.x;
                            initY = lp.y;
                            touchX = event.getRawX();
                            touchY = event.getRawY();
                            moved = false;
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            float dx = event.getRawX() - touchX;
                            float dy = event.getRawY() - touchY;
                            if (!moved && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                                moved = true;
                            }
                            if (moved) {
                                lp.x = Math.max(minX, Math.min(maxX, initX + Math.round(dx)));
                                lp.y = Math.max(minY, Math.min(maxY, initY + Math.round(dy)));
                                try { windowManager.updateViewLayout(pill, lp); } catch (Exception ignored) {}
                            }
                            return true;
                        case MotionEvent.ACTION_UP:
                            if (moved) {
                                sp.edit().putInt(KEY_PILL_X, lp.x).putInt(KEY_PILL_Y, lp.y).apply();
                            }
                            return true;
                        default:
                            return false;
                    }
                }
            };
            pill.setOnTouchListener(dragListener);
            label.setOnTouchListener(dragListener);
            dot.setOnTouchListener(dragListener);

            pill.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {}

                @Override
                public void onViewDetachedFromWindow(View v) {
                    if (floatingView == v && !expectedRemoval) {
                        Log.w(TAG, "Pill unexpectedly detached by OS; scheduling reattach");
                        floatingView = null;
                        hostedAsAppOverlay = false;
                        lastUiKey = "";
                        mainHandler.postDelayed(() -> {
                            if (!expectedRemoval && CfClickerService.isShowFloatingBar() && lastAttachCtx != null) {
                                KeepAliveService.refreshOverlay(lastAttachCtx);
                            }
                        }, 80L);
                    }
                }
            });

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
        expectedRemoval = true;
        if (floatingView != null && windowManager != null) {
            try { windowManager.removeViewImmediate(floatingView); } catch (Exception ignored) {
                try { windowManager.removeView(floatingView); } catch (Exception ignored2) {}
            }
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

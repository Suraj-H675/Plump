package dev.plump.emulator;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

/** P2-only single-screen native emulator host; library/visual polish belongs to later gates. */
public final class MainActivity extends Activity {
    private final CartridgeImport documentImport = new CartridgeImport(new Handler(Looper.getMainLooper())::post);
    private Button openButton;
    private static final int PICK_ROM = 42;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final EmulatorSessionOwner sessionOwner = EmulatorSessionOwner.process();
    private EmulatorSessionOwner.HostToken hostToken;
    private TextView status;
    private Button pauseButton;
    private SurfaceView screenView;
    private ControlsView controls;
    private Thread coreThread;
    private Thread audioThread;
    private GameSaveStore saveStore;
    private GameSaveStore activeSaveStore;
    private CheckpointStore checkpointStore;
    private HistoricalBranchStore branchStore;
    private ActiveTimelineStore timelineStore;
    private SessionReceiptStore sessionReceipts;
    private HistoricalBranchStore.Branch activeBranch;
    private CheckpointStore.Identity activeIdentity;
    private SessionReceiptStore.Console displayedCartridge = SessionReceiptStore.Console.GBA;

    private static SessionReceiptStore.Console cartridgeFor(int nativeFormat) {
        switch (nativeFormat) {
            case 1: return SessionReceiptStore.Console.GBA;
            case 2: return SessionReceiptStore.Console.GB;
            case 3: return SessionReceiptStore.Console.GBC;
            default: return null;
        }
    }
    private byte[] activeRom;
    private String gameId;
    private volatile long framesRun;
    private long lastVideoDiagnosticsMs;
    private boolean nativeReady;
    private boolean coreInitialized;
    private boolean gameLoaded;
    private boolean nativeGameLoaded;
    private boolean userPaused;
    private boolean activityResumed;
    private volatile boolean activityDestroyed;
    private EmulatorSessionOwner.HostToken closeReceiptRetry;
    private boolean closeReceiptWorker, attachOnResume;
    private volatile long runToken;

    private static int nativeFormatFor(SessionReceiptStore.Console cartridge) {
        switch (cartridge) {
            case GBA: return 1;
            case GB: return 2;
            case GBC: return 3;
            default: throw new IllegalArgumentException("Not an mGBA cartridge");
        }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (!ProductionSaveRoots.ready(this)) return;
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(15, 17, 20));
        root.setFitsSystemWindows(true);
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setTextSize(13);
        status.setText("Select a Game Boy, Game Boy Color, or Game Boy Advance ROM");
        status.setPadding(dp(8), dp(10), dp(4), dp(10));
        bar.addView(status, new LinearLayout.LayoutParams(0, dp(62), 1f));
        openButton = new Button(this);
        openButton.setText(R.string.cartridge_open);
        openButton.setOnClickListener(v -> openRom());
        bar.addView(openButton, new LinearLayout.LayoutParams(dp(80), dp(56)));
        Button ds = new Button(this);
        ds.setText("DS");
        ds.setOnClickListener(v -> startActivity(new Intent(this, DsActivity.class)));
        bar.addView(ds, new LinearLayout.LayoutParams(dp(52), dp(56)));
        pauseButton = new Button(this);
        pauseButton.setText("Pause");
        pauseButton.setOnClickListener(v -> togglePause());
        bar.addView(pauseButton, new LinearLayout.LayoutParams(dp(85), dp(56)));
        root.addView(bar, new LinearLayout.LayoutParams(-1, -2));

        SurfaceView screen = new SurfaceView(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = View.MeasureSpec.getSize(widthSpec);
                boolean gba = displayedCartridge == SessionReceiptStore.Console.GBA;
                setMeasuredDimension(width, width * (gba ? 160 : 144) / (gba ? 240 : 160));
            }
        };
        screenView = screen;
        // SurfaceView's native surface is composited BEHIND the Activity window.
        // A black View background paints over the transparent window hole and
        // hides genuine frames even when ANativeWindow_unlockAndPost succeeds.
        // Keep this View free of a background; the parent already supplies the
        // initial dark color before the first emulated frame arrives.
        root.addView(screen, new LinearLayout.LayoutParams(-1, -2));
        controls = new ControlsView(this,
                () -> running.get() && sessionOwner.isCurrentRun(hostToken, runToken), this::sendButtons);
        root.addView(controls, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(root);

        screen.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                if (hostToken != null && sessionOwner.isCurrentHost(hostToken) && nativeReady)
                    NativeCore.setSurface(holder.getSurface());
            }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                if (hostToken != null && sessionOwner.isCurrentHost(hostToken) && nativeReady)
                    NativeCore.setSurface(holder.getSurface());
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                if (hostToken != null && sessionOwner.isCurrentHost(hostToken) && nativeReady)
                    NativeCore.setSurface(null);
            }
        });
        initializeHost();
    }

    private void initializeHost() {
        final File privateFiles;
        try {
            privateFiles = ProductionSaveRoots.open(this);
            saveStore = new GameSaveStore(new File(privateFiles, "native-saves"), directory -> {
                FileDescriptor fd = null;
                try {
                    fd = Os.open(directory.getAbsolutePath(), OsConstants.O_RDONLY, 0);
                    Os.fsync(fd);
                } catch (android.system.ErrnoException exception) {
                    throw new IOException("Save directory sync failed", exception);
                } finally {
                    if (fd != null) {
                        try { Os.close(fd); } catch (android.system.ErrnoException ignored) { }
                    }
                }
            });
            checkpointStore = new CheckpointStore(new File(privateFiles, "checkpoints").toPath(), directory -> {
                FileDescriptor fd = null;
                try {
                    fd = Os.open(directory.toAbsolutePath().toString(), OsConstants.O_RDONLY, 0);
                    Os.fsync(fd);
                } catch (android.system.ErrnoException exception) {
                    throw new IOException("Checkpoint directory sync failed", exception);
                } finally {
                    if (fd != null) try { Os.close(fd); } catch (android.system.ErrnoException ignored) { }
                }
            }, path -> new android.os.StatFs(path.toString()).getAvailableBytes(),
                    point -> { });
            branchStore = new HistoricalBranchStore(new File(privateFiles, "historical-branches").toPath(),
                    directory -> syncPath(directory),
                    path -> new android.os.StatFs(path.toString()).getAvailableBytes(),
                    directory -> syncSaveDirectory(directory), point -> { });
            timelineStore = new ActiveTimelineStore(new File(privateFiles, "active-timelines").toPath(),
                    directory -> syncPath(directory));
        } catch (IOException exception) {
            message("Native-save storage unavailable: " + exception.getMessage());
            return;
        }
        try {
            sessionReceipts = new SessionReceiptStore(new File(privateFiles, "session-receipts").toPath(),
                    SessionReceiptStore.NO_FAULTS, null, "production".equals(BuildConfig.FLAVOR) ? privateFiles.toPath() : null);
            hostToken = sessionOwner.attach(EmulatorSessionOwner.Console.GBA, new EmulatorSessionOwner.Host() {
                @Override public boolean initializeCore() {
                    if (NativeCore.LOAD_ERROR != null) {
                        message("Native core missing: " + NativeCore.LOAD_ERROR);
                        return false;
                    }
                    String error = NativeCore.initialize();
                    if (error != null) { message("Cannot initialize mGBA: " + error); return false; }
                    nativeReady = coreInitialized = true;
                    return true;
                }
                @Override public boolean stopAndSave() { return stopLoopsAndSave(false).permitsRetirement(); }
                @Override public EmulatorSessionOwner.StopResult stopAndSaveResult(boolean explicitRetry) {
                    return stopLoopsAndSave(explicitRetry);
                }
                @Override public boolean startLoops(long token) { return startOwnedLoops(token); }
                @Override public CheckpointStore checkpointStore() { return checkpointStore; }
                @Override public HistoricalBranchStore historicalBranchStore() { return branchStore; }
                @Override public ActiveTimelineStore activeTimelineStore() { return timelineStore; }
                @Override public GameSaveStore canonicalGameSaveStore() { return saveStore; }
                @Override public EmulatorSessionOwner.RestoreDisposition restoreHistoricalBranch(
                        HistoricalBranchStore.Branch branch) { return restoreBranch(branch); }
                @Override public CheckpointStore.Identity checkpointIdentity() {
                    if (gameId == null) return null;
                    return activeIdentity;
                }
                @Override public CheckpointStore.Capture captureCheckpoint() {
                    int capabilities = NativeCore.serializerCapabilities();
                    int apiVersion = NativeCore.serializerApiVersion();
                    if (capabilities != PinnedCheckpointIdentity.REQUIRED_CAPABILITIES || apiVersion != 1)
                        return CheckpointStore.Capture.unsupported(apiVersion,
                                "Pinned mGBA serializer capability is unsupported");
                    byte[][] captured;
                    try { captured = NativeCore.captureCheckpoint(); }
                    catch (OutOfMemoryError exhausted) {
                        return CheckpointStore.Capture.unsupported(apiVersion,
                                "Not enough memory for a bounded mGBA checkpoint capture");
                    }
                    if (captured == null || captured.length != 2 || captured[0] == null || captured[1] == null)
                        return CheckpointStore.Capture.unsupported(apiVersion,
                                "Pinned mGBA state or native SRAM capture failed validation");
                    return CheckpointStore.Capture.supported(apiVersion, captured[0], captured[1]);
                }
                @Override public void checkpointFailed(String detail) {
                    android.util.Log.w("Plump", "GBA automatic checkpoint unavailable: " + detail);
                }
                @Override public void unloadGame() {
                    if (nativeGameLoaded) NativeCore.unloadGame();
                    nativeGameLoaded = gameLoaded = false;
                    gameId = null;
                    activeRom = null;
                    activeBranch = null;
                    activeIdentity = null;
                    activeSaveStore = saveStore;
                    framesRun = 0;
                }
                @Override public void shutdownCore() {
                    if (coreInitialized) NativeCore.shutdown();
                    coreInitialized = nativeReady = false;
                }
            }, sessionReceipts);
        } catch (IllegalStateException unavailable) {
            if ("production".equals(BuildConfig.FLAVOR)) {
                closeReceiptRetry = sessionOwner.pendingGameBoyCloseReceipt();
                if (closeReceiptRetry != null) {
                    openButton.setText(R.string.pause_retry);
                    message("The previous Game Boy session stopped but its close is unverified. Tap Retry.");
                    return;
                }
            }
            message("GBA session still needs recovery; this Activity cannot reattach safely");
            return;
        }
        if (!sessionOwner.initialize(hostToken)) {
            message("GBA core initialization failed or a previous host is unresolved");
            return;
        }
        if (screenView.getHolder().getSurface().isValid())
            NativeCore.setSurface(screenView.getHolder().getSurface());
        message("Select a Game Boy-family ROM. After Activity or process recreation, native SRAM is the fallback; exact-frame resume is unavailable.");
    }

    private int dp(int pixels) { return (int) (pixels * getResources().getDisplayMetrics().density + .5f); }
    private void message(String detail) { status.setText(detail); }
    private void postError(String detail, long callbackRun) {
        runOnUiThread(() -> {
            if (sessionOwner.takeAudioFailureNotice(hostToken, callbackRun))
                message(detail);
        });
    }

    private void sendButtons(int mask) {
        if (nativeReady && hostToken != null && sessionOwner.isCurrentHost(hostToken) &&
                (mask == 0 || sessionOwner.isCurrentRun(hostToken, runToken)))
            NativeCore.setButtons(mask);
    }

    private void retryPreviousClose() {
        if (!activityResumed || activityDestroyed || isFinishing() || closeReceiptWorker) return;
        final EmulatorSessionOwner.HostToken ticket = closeReceiptRetry;
        if (ticket == null) return;
        closeReceiptWorker = true;
        try {
            new Thread(() -> {
                boolean closed = false;
                try {
                    if (!activityDestroyed) closed = sessionOwner.retryGameBoyCloseReceipt(ticket);
                } catch (RuntimeException unavailable) {
                    // Keep the old owner fenced if private storage could not be checked.
                }
                final boolean verified = closed;
                runOnUiThread(() -> finishCloseReceiptRetry(ticket, verified));
            }, "Plump-GB-close-receipt").start();
        } catch (RuntimeException | OutOfMemoryError unavailable) {
            closeReceiptWorker = false;
            message("Could not start the close check. Tap Retry.");
        }
    }

    private void finishCloseReceiptRetry(EmulatorSessionOwner.HostToken ticket, boolean closed) {
        if (activityDestroyed || isFinishing() || closeReceiptRetry != ticket) return;
        closeReceiptWorker = false;
        if (!closed) {
            message("Could not verify the previous Game Boy close. Tap Retry or reopen Plump.");
            return;
        }
        closeReceiptRetry = null;
        attachOnResume = true;
        attachAfterClosedReceipt();
    }

    private void attachAfterClosedReceipt() {
        if (!attachOnResume || !activityResumed || activityDestroyed || isFinishing()) return;
        attachOnResume = false;
        openButton.setText(R.string.cartridge_open);
        initializeHost();
    }

    private void openRom() {
        if (closeReceiptRetry != null) {
            retryPreviousClose();
            return;
        }
        if (documentImport.cancel()) {
            openButton.setText(R.string.cartridge_open);
            message(getString(R.string.cartridge_canceled));
            return;
        }
        if (!nativeReady) { message("Core or save storage not available"); return; }
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType("*/*");
        picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(picker, PICK_ROM);
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            message("No document picker available");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_ROM || result != RESULT_OK || data == null || data.getData() == null) return;
        if (!nativeReady) return;
        if ("production".equals(BuildConfig.FLAVOR)) {
            if (isFinishing() || !sessionOwner.isCurrentHost(hostToken)) return;
            var resolver = getApplicationContext().getContentResolver();
            var uri = data.getData();
            var start = documentImport.start(RuntimeRomReader.Cartridge.GAME_BOY,
                    () -> resolver.openInputStream(uri), (bytes, warning) -> {
                        openButton.setText(R.string.cartridge_open);
                        if (!nativeReady || isFinishing() || !sessionOwner.isCurrentHost(hostToken)) return;
                        if (warning != null) message(warning);
                        else openCartridge(bytes);
                    });
            if (start == CartridgeImport.Started.YES) {
                openButton.setText(R.string.cartridge_cancel);
                message(getString(R.string.cartridge_checking));
            } else if (start == CartridgeImport.Started.BUSY)
                message(getString(R.string.cartridge_reader_busy));
            return;
        }
        byte[] rom;
        try {
            rom = RuntimeRomReader.readSelected(RuntimeRomReader.Cartridge.GAME_BOY,
                    () -> getContentResolver().openInputStream(data.getData()));
        } catch (IOException exception) {
            message(exception.getMessage());
            return;
        }
        openCartridge(rom);
    }

    private void openCartridge(byte[] rom) {
        final int nativeFormat;
        try {
            nativeFormat = NativeCore.classifyRom(rom);
        } catch (OutOfMemoryError exhausted) {
            // JNI may need a separate copy before the current game can be replaced.
            message(gameLoaded
                    ? "Not enough memory to check this cartridge. Current game kept; save and reopen Plump to try again."
                    : "Not enough memory to check this cartridge. Reopen Plump and try again.");
            return;
        }
        SessionReceiptStore.Console cartridge = cartridgeFor(nativeFormat);
        if (cartridge == null || (!"production".equals(BuildConfig.FLAVOR)
                && cartridge != SessionReceiptStore.Console.GBA)) {
            message("Unsupported or ambiguous cartridge. The current game was kept.");
            return;
        }
        String identity = contentSha256(rom);
        final GameSaveStore.Recovery[] recovery = new GameSaveStore.Recovery[1];
        final ActiveTimelineStore.Resolution[] timeline = new ActiveTimelineStore.Resolution[1];
        final CheckpointStore.Identity[] pinnedIdentity = new CheckpointStore.Identity[1];
        EmulatorSessionOwner.OpenResult opened = sessionOwner.open(hostToken, cartridge, identity,
                new EmulatorSessionOwner.GameLoader() {
                    @Override public String replacementBlocker() {
                        if (activeIdentity == null || !activeIdentity.romSha256.equals(gameId))
                            return "Current Game Boy core identity is unavailable; current game kept";
                        try {
                            CheckpointStore.Identity incoming = PinnedCheckpointIdentity.mgba(
                                    MainActivity.this, cartridge, identity, activeIdentity.libretroApi);
                            return timelineStore.mgbaReplacementBlocker(incoming, saveStore, branchStore,
                                    checkpointStore, sessionReceipts);
                        } catch (IOException unavailable) {
                            return "Installed Game Boy core identity is unavailable; current game kept";
                        }
                    }
                    @Override public String loadAndRestore() {
                        try {
                            pinnedIdentity[0] = PinnedCheckpointIdentity.mgba(MainActivity.this, cartridge, identity,
                                    NativeCore.serializerApiVersion());
                        } catch (IOException failure) {
                            return "Pinned Game Boy core identity is unavailable; saved histories were preserved";
                        }
                        timeline[0] = timelineStore.resolveCold(true, pinnedIdentity[0], saveStore, branchStore,
                                checkpointStore, sessionReceipts);
                        if (!timeline[0].mayLoad()) {
                            if (timeline[0].classification == ActiveTimelineStore.Classification.CORE_BUILD_REVIEW_REQUIRED)
                                return timeline[0].detail;
                            return "Timeline recovery requires an explicit internal choice: " + timeline[0].detail;
                        }
                        activeIdentity = pinnedIdentity[0];
                        activeBranch = timeline[0].branch;
                        activeSaveStore = activeBranch == null ? saveStore : activeBranch.saves;
                        String error = NativeCore.loadClassifiedGame(rom, nativeFormat);
                        if (error != null) return "ROM rejected: " + error;
                        nativeGameLoaded = true;
                        recovery[0] = new GameSaveStore.Recovery(timeline[0].nativeSave,
                                timeline[0].detail, timeline[0].nativeGeneration,
                                timeline[0].nativeSave == null ? GameSaveStore.Status.UNKNOWN : GameSaveStore.Status.AVAILABLE);
                        if (timeline[0].nativeSave != null) {
                            String restoreError = NativeCore.restoreSaveRam(timeline[0].nativeSave);
                            if (restoreError != null)
                                return "Native save preserved; restore rejected: " + restoreError;
                            byte[] readback = NativeCore.snapshotSaveRam();
                            if (readback == null || !(cartridge == SessionReceiptStore.Console.GBA
                                    ? SaveRamSizeValidator.supportsRestore(timeline[0].nativeSave.length, readback.length)
                                    : timeline[0].nativeSave.length == readback.length) ||
                                    !MessageDigest.isEqual(timeline[0].nativeSave,
                                            Arrays.copyOf(readback, timeline[0].nativeSave.length)))
                                return "Native save preserved; SRAM restore readback mismatch.";
                            android.util.Log.i("Plump", "Native SRAM restore readback VERIFIED: generation="
                                    + timeline[0].nativeGeneration + " bytes=" + timeline[0].nativeSave.length);
                        }
                        // The production reader hands off a private array; JNI only reads it.
                        activeRom = "production".equals(BuildConfig.FLAVOR) ? rom : rom.clone();
                        gameId = identity;
                        framesRun = 0;
                        gameLoaded = true;
                        userPaused = false;
                        return null;
                    }

                    @Override public void discardFailedLoad() {
                        if (nativeGameLoaded) NativeCore.unloadGame();
                        nativeGameLoaded = gameLoaded = false;
                        gameId = null;
                        activeRom = null;
                        activeBranch = null;
                        activeIdentity = null;
                        activeSaveStore = saveStore;
                        framesRun = 0;
                    }

                    @Override public String selectedBranchId() {
                        return timeline[0] == null || timeline[0].branch == null ? null : timeline[0].branch.id;
                    }
                });
        boolean retryOpen = "production".equals(BuildConfig.FLAVOR) && opened.awaitingPauseReceipt;
        if (opened.opened || retryOpen) {
            displayedCartridge = cartridge;
            controls.setShoulderButtons(cartridge == SessionReceiptStore.Console.GBA);
            screenView.requestLayout();
        }
        if (!opened.opened) {
            if (retryOpen) {
                userPaused = true;
                pauseButton.setText(R.string.pause_retry);
                message("Game loaded, but its pause record could not be verified. Tap Retry before playing.");
            } else message("ROM was not opened: " + opened.error);
            return;
        }
        pauseButton.setText("Pause");
        GameSaveStore.Recovery recovered = recovery[0];
        String ready = recovered == null || recovered.warning == null
                ? (recovered == null || recovered.bytes == null ? cartridge.name() + " ready — game loaded"
                        : cartridge.name() + " ready — cartridge save restored and verified")
                : recovered.warning;
        if (timeline[0].classification == ActiveTimelineStore.Classification.BRANCH_NATIVE_ONLY)
            ready = "Historical branch native save restored and verified — exact machine resume unavailable";
        else if (timeline[0].potentialExactStateAvailable())
            ready = "Historical branch native save restored; a matching state exists but was not auto-loaded";
        if (opened.previousReceipt.corrupt)
            ready += " — prior session receipt is corrupt; native SRAM only, no frame resume";
        else if (opened.previousReceipt.state == SessionReceiptStore.State.RUNNING)
            ready += " — last receipt says RUNNING; native SRAM only, no frame resume";
        else
            ready += " — reselect ROM after Activity or process recreation; exact-frame resume unavailable";
        message(ready);
        if (activityResumed && !sessionOwner.resume(hostToken))
            message(cartridge.name() + " loaded, but run start is blocked by an unresolved session transition");
    }

    private static String contentSha256(byte[] rom) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(rom);
            StringBuilder out = new StringBuilder(64);
            for (byte value : hash) out.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
            return out.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private void togglePause() {
        if (!gameLoaded) { message("Choose a Game Boy-family ROM first"); return; }
        if (!userPaused || sessionOwner.needsPauseRetry(hostToken)) {
            userPaused = true;
            var details = sessionOwner.pauseFromButton(hostToken);
            boolean paused=details.saved();
            pauseButton.setText(!paused && sessionOwner.needsPauseRetry(hostToken) ?
                    R.string.pause_retry : R.string.pause_resume);
            if (paused) message("Paused — cartridge save and session receipt flushed");
            else {
                var warning=sessionOwner.takePauseWarning(details);
                if (warning==EmulatorSessionOwner.StopWarning.SAVE_READ_UNAVAILABLE)
                    message("Save not written. Plump could not verify the existing save.");
                else if (warning==EmulatorSessionOwner.StopWarning.SAVE_PUBLICATION_UNCERTAIN)
                    message("Save completion could not be verified. The game is held for recovery.");
                else message("Pause is unresolved — save or receipt failed; switching and resume are blocked");
            }
        } else {
            if (!activityResumed) return;
            userPaused = false;
            if (sessionOwner.resume(hostToken)) {
                pauseButton.setText("Pause");
            } else {
                userPaused = true;
                if (sessionOwner.needsPauseRetry(hostToken))
                    pauseButton.setText(R.string.pause_retry);
                message("Resume blocked until the previous stop, save and receipt are resolved");
            }
        }
    }

    private boolean startOwnedLoops(long token) {
        if (!nativeReady || !gameLoaded || userPaused || !activityResumed) return false;
        if ((coreThread != null && coreThread.isAlive()) || (audioThread != null && audioThread.isAlive()))
            return false;
        if (!running.compareAndSet(false, true)) return false;
        runToken = token;
        try {
        coreThread = new Thread(() -> {
            long period = (long) (1_000_000_000.0 / NativeCore.frameRate());
            long next = System.nanoTime();
            long lastSave = SystemClock.elapsedRealtime();
            while (running.get() && sessionOwner.isCurrentRun(hostToken, token)) {
                NativeCore.runFrame();
                framesRun++;
                long now = SystemClock.elapsedRealtime();
                if (now - lastVideoDiagnosticsMs >= 3000) {
                    lastVideoDiagnosticsMs = now;
                    String diagnostics = NativeCore.videoDiagnostics();
                    String consoleLabel = displayedCartridge.name();
                    android.util.Log.i("Plump", consoleLabel + " video " + diagnostics);
                    // Keep the production status available for cartridge guidance.
                    if (!"production".equals(BuildConfig.FLAVOR)) runOnUiThread(() -> {
                        if (sessionOwner.isCurrentRun(hostToken, token)) message(consoleLabel + " " + diagnostics);
                    });
                }
                if (now - lastSave >= 30000) {
                    flushNativeSave(false, token, false);
                    lastSave = now;
                }
                next += period;
                long nanos = next - System.nanoTime();
                if (nanos > 0) LockSupport.parkNanos(nanos);
                else if (nanos < -3 * period) next = System.nanoTime();
            }
        }, "Plump-emulation");
        coreThread.start();
        audioThread = new Thread(() -> pumpAudio(token), "Plump-audio");
        audioThread.start();
        return true;
        } catch (RuntimeException | OutOfMemoryError failure) {
            // Starting the second worker may fail after the first is running.
            running.set(false);
            GameplayThreads.joinCore(coreThread);
            GameplayThreads.joinAudio(audioThread);
            return false;
        }
    }

    private void pumpAudio(long token) {
        AudioTrack track = null;
        try {
            int rate = NativeCore.audioRate();
            int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) throw new IllegalStateException("Unsupported 32 kHz audio route");
            track = new AudioTrack(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
                    new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build(),
                    Math.max(min, 16384), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
            if (track.getState() != AudioTrack.STATE_INITIALIZED)
                throw new IllegalStateException("AudioTrack did not initialize");
            track.play();
            short[] chunk = new short[2048];
            while (running.get() && sessionOwner.isCurrentRun(hostToken, token)) {
                int samples = NativeCore.drainAudio(chunk);
                if (samples > 0) {
                    // WRITE_NON_BLOCKING prevents the UI pause/background path
                    // from waiting indefinitely for an audio device to drain.
                    // Partial writes must not silently discard the remaining PCM.
                    int offset = 0;
                    while (running.get() && sessionOwner.isCurrentRun(hostToken, token) && offset < samples) {
                        int written = track.write(chunk, offset, samples - offset,
                                AudioTrack.WRITE_NON_BLOCKING);
                        if (written < 0) throw new IllegalStateException("AudioTrack write error " + written);
                        if (written == 0) SystemClock.sleep(3);
                        else offset += written;
                    }
                } else {
                    SystemClock.sleep(5);
                }
            }
        } catch (Exception exception) {
            running.set(false);
            if (sessionOwner.noteAudioFailure(hostToken, token))
                postError("Audio output unavailable: " + exception.getMessage(), token);
        } finally {
            if (track != null) {
                try {
                    track.pause();
                    track.flush();
                } catch (IllegalStateException ignored) {
                } finally {
                    // Still release when Android rejects pause on an uninitialized track.
                    try { track.release(); } catch (IllegalStateException ignored) { }
                }
            }
        }
    }

    private EmulatorSessionOwner.StopResult stopLoopsAndSave(boolean explicitRetry) {
        running.set(false);
        if (controls != null && nativeReady) controls.releaseAll();
        if (nativeReady) NativeCore.setButtons(0);
        boolean coreStopped = GameplayThreads.joinCore(coreThread);
        boolean audioStopped = GameplayThreads.joinAudio(audioThread);
        if (!coreStopped || !audioStopped) {
            message("Core or audio still stopping — no save was attempted");
            return EmulatorSessionOwner.StopResult.legacy(false);
        }
        coreThread = audioThread = null;
        if (coreInitialized) NativeCore.discardAudio();
        return flushNativeSave(true, 0, explicitRetry);
    }

    private EmulatorSessionOwner.StopResult flushNativeSave(boolean reportFailure, long callbackRun, boolean explicitRetry) {
        GameSaveStore destination = activeSaveStore == null ? saveStore : activeSaveStore;
        if (!gameLoaded || framesRun == 0 || destination == null || gameId == null) return EmulatorSessionOwner.StopResult.legacy(true);
        try {
            if (activeIdentity == null || !gameId.equals(activeIdentity.romSha256) || timelineStore == null)
                throw new IOException("Active timeline identity is unavailable; native write blocked");
            String branchId = activeBranch == null ? null : activeBranch.id;
            timelineStore.checkSaveAdmission(activeIdentity,destination,explicitRetry);
            byte[] data;
            try {
                data = NativeCore.snapshotSaveRam();
            } catch (OutOfMemoryError exhausted) {
                // The JNI byte-array allocation failed before any journal or selector write.
                throw new IOException("Insufficient memory for a complete cartridge SRAM snapshot");
            }
            if (data == null) {
                if (timelineStore.needsManualSaveReadRetry(activeIdentity,destination))
                    throw new ActiveTimelineStore.SaveReadRefused();
                if (branchId == null && NativeCore.hasNoBattery()) {
                    GameSaveStore.Recovery verified = timelineStore.verifiedCanonical(activeIdentity, destination);
                    if (verified.generation == 0 && verified.bytes == null) return EmulatorSessionOwner.StopResult.legacy(true);
                }
                throw new IOException("Native cartridge save is unavailable");
            }
            timelineStore.flushNativeIfChanged(activeIdentity, branchId, destination, data, explicitRetry);
            return EmulatorSessionOwner.StopResult.legacy(true);
        } catch (IOException exception) {
            boolean manualReadRetry=exception instanceof ActiveTimelineStore.SaveReadRefused;
            boolean uncertain=exception instanceof ActiveTimelineStore.SavePublicationUnresolved;
            var owner=hostToken;
            boolean admitted = callbackRun != 0 && sessionOwner.noteSaveFailure(owner, callbackRun, manualReadRetry);
            if (reportFailure) message(manualReadRetry || uncertain ? exception.getMessage() :
                    "Native save NOT written: " + exception.getMessage());
            else if (admitted) runOnUiThread(() -> {
                if (sessionOwner.takeSaveFailureNotice(owner, callbackRun)) {
                    if (manualReadRetry && hostToken==owner && pauseButton!=null)
                        pauseButton.setText(R.string.pause_retry);
                    message("Periodic native save failed: " + exception.getMessage());
                }
            });
            if (uncertain) return EmulatorSessionOwner.StopResult.SAVE_PUBLICATION_UNCERTAIN;
            if (manualReadRetry) return EmulatorSessionOwner.StopResult.SAVE_READ_UNAVAILABLE;
            return EmulatorSessionOwner.StopResult.legacy(false);
        }
    }

    private EmulatorSessionOwner.RestoreDisposition restoreBranch(HistoricalBranchStore.Branch branch) {
        byte[] rom = activeRom;
        if (branch == null || rom == null || gameId == null || activeIdentity == null
                || !activeIdentity.sameAs(branch.identity) || !gameId.equals(branch.identity.romSha256))
            return EmulatorSessionOwner.RestoreDisposition.FAILED;
        activeBranch = branch;
        activeSaveStore = branch.saves; // Select the branch before the core can unserialize or flush.
        try {
            retireCoreWithoutSave();
            String error = NativeCore.initialize();
            if (error != null) throw new IllegalStateException(error);
            coreInitialized = nativeReady = true;
            if (screenView != null && screenView.getHolder().getSurface().isValid())
                NativeCore.setSurface(screenView.getHolder().getSurface());
            error = NativeCore.loadClassifiedGame(rom, nativeFormatFor(
                    SessionReceiptStore.Console.forStorage(branch.identity.console)));
            if (error != null) throw new IllegalStateException(error);
            nativeGameLoaded = true;
            // Only GBA uses this provisional SRAM/serialized-state layout.
            // The priming frame runs on the branch, never with a canonical writer.
            if ("gba".equals(branch.identity.console)) {
                NativeCore.setButtons(0);
                NativeCore.runFrame();
                NativeCore.discardAudio();
            }
            error = NativeCore.restoreCheckpoint(branch.machineState(), branch.nativeSave());
            if (error != null) throw new IllegalStateException(error);
            gameLoaded = true;
            framesRun = 0;
            userPaused = true;
            return EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED;
        } catch (RuntimeException restoreFailure) {
            android.util.Log.e("Plump", "Historical GBA restore failed; retiring the core and preserving both timelines",
                    restoreFailure);
        }
        try { retireCoreWithoutSave(); } catch (RuntimeException ignored) { }
        return EmulatorSessionOwner.RestoreDisposition.FAILED;
    }

    private void retireCoreWithoutSave() {
        if (coreInitialized) NativeCore.shutdown();
        coreInitialized = nativeReady = nativeGameLoaded = gameLoaded = false;
        framesRun = 0;
    }

    private void syncPath(java.nio.file.Path path) throws IOException {
        FileDescriptor fd = null;
        try {
            fd = Os.open(path.toAbsolutePath().toString(), OsConstants.O_RDONLY, 0);
            Os.fsync(fd);
        } catch (android.system.ErrnoException failure) {
            throw new IOException("Private branch directory sync failed", failure);
        } finally {
            if (fd != null) try { Os.close(fd); } catch (android.system.ErrnoException ignored) { }
        }
    }

    private void syncSaveDirectory(File directory) throws IOException { syncPath(directory.toPath()); }

    @Override protected void onResume() {
        super.onResume();
        activityResumed = true;
        attachAfterClosedReceipt();
        if (gameLoaded && userPaused)
            pauseButton.setText(sessionOwner.needsPauseRetry(hostToken) ? R.string.pause_retry : R.string.pause_resume);
        if (gameLoaded && !userPaused && !sessionOwner.resume(hostToken))
            message("GBA resume blocked; previous stop, save or receipt is unresolved");
        documentImport.resume();
    }

    @Override protected void onPause() {
        activityResumed = false;
        if (documentImport.pause()) {
            openButton.setText(R.string.cartridge_open);
            message(getString(R.string.cartridge_backgrounded));
        }
        if (hostToken != null && !sessionOwner.pause(hostToken))
            message("GBA background pause unresolved; core switch and resume are blocked");
        super.onPause();
    }

    @Override protected void onDestroy() {
        activityDestroyed = true;
        documentImport.close();
        if (hostToken != null && !sessionOwner.closeHost(hostToken))
            android.util.Log.e("Plump", "GBA host close unresolved; retaining core ownership to prevent unsafe reuse");
        super.onDestroy();
    }
}

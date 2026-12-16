package dev.plump.emulator;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/** P3 technical slice: two real DS screens; isolated from the accepted GBA host. */
public final class DsActivity extends Activity {
    private static final int REQUEST_ROM = 63;
    private static final int REQUEST_SAF_EXPORT = 64;
    private static final int REQUEST_SAF_IMPORT = 65;
    private final AtomicBoolean running = new AtomicBoolean();
    private final DsPeriodicSave periodicSave = new DsPeriodicSave();
    private final AtomicInteger audioUnderruns = new AtomicInteger();
    private final EmulatorSessionOwner sessionOwner = EmulatorSessionOwner.process();
    private static final RuntimeHostHandoff<Void> ORDINARY_HANDOFF = new RuntimeHostHandoff<>();
    private DsHostRetirement ordinaryHost;
    private EmulatorSessionOwner.HostToken hostToken;
    private Thread emulatorThread, audioThread;
    private DsControlsView left, right;
    private TouchPanel bottom;
    private SurfaceView topDisplay;
    private LinearLayout screenRow, extraControls, portraitRoot;
    private Button pauseButton, expandButton;
    private final CartridgeImport documentImport = new CartridgeImport(new Handler(Looper.getMainLooper())::post);
    private TextView status;
    private GameSaveStore saveStore;
    private SessionReceiptStore sessionReceipts;
    private GameSaveStore activeSaveStore;
    private CheckpointStore checkpointStore;
    private HistoricalBranchStore branchStore;
    private ActiveTimelineStore timelineStore;
    private HistoricalBranchStore.Branch activeBranch;
    private CheckpointStore.Identity activeIdentity;
    private byte[] activeRom;
    private E4MAdmission activeRuntime;
    private volatile boolean runtimePrompt;
    private boolean runtimePicker;
    private volatile android.os.CancellationSignal runtimeRead;
    private volatile RuntimeImportGate runtimeGate;
    private RuntimeImportMemory runtimeMemory;
    private Button runtimeOpenButton;
    // Only an in-process handoff of immutable imported bytes, not a machine
    // snapshot or durable selector. The old host must close successfully first.
    private static final class RuntimeResume {
        final byte[] rom;
        final E4MAdmission admission;
        final boolean paused;
        final String checkpointId;
        RuntimeResume(byte[] rom,E4MAdmission admission,boolean paused) {
            this(rom,admission,paused,null);
        }
        RuntimeResume(byte[] rom,E4MAdmission admission,boolean paused,String checkpointId) {
            this.rom=rom;this.admission=admission;this.paused=paused;this.checkpointId=checkpointId;
        }
    }
    private static final RuntimeHostHandoff<RuntimeResume> RUNTIME_HANDOFF=new RuntimeHostHandoff<>();
    private final RuntimeHostHandoff.Client<RuntimeResume> runtimeClient=new RuntimeHostHandoff.Client<>() {
        public void granted(RuntimeResume snapshot) {
            if(e4Destroyed) {RUNTIME_HANDOFF.retired(this,true,snapshot);return;}
            runtimeOpenButton.setEnabled(true);
            runtimeOpenButton.setText("Open");
            initializeHost();
            E4JourneyEvidence.record(DsActivity.this,"E4O_HANDOFF_ATTACHED ready="+coreReady+" restore="+(snapshot!=null));
            if(coreReady && snapshot!=null) {
                runtimeRestore=snapshot;
                message("Reopening verified progress after safe Activity retirement");
                startRuntimeOpen(snapshot.rom,snapshot.admission,snapshot.admission.sd());
            } else if(coreReady) {
                drainRuntimeSelection();
                if(pendingRuntimeUri==null && runtimeRead==null)offerColdResume();
            }
        }
        public void waiting() {
            runtimeOpenButton.setText("Retry");
            message("Waiting for previous DS session to retire safely");
            E4JourneyEvidence.record(DsActivity.this,"E4O_HANDOFF_WAIT");
        }
        public void blocked() {
            runtimeOpenButton.setText("Retry");
            message("Previous close unconfirmed. Retry; if still blocked, use Android App info > Force stop, reopen and select ROM. Unsaved changes may be lost.");
            E4JourneyEvidence.record(DsActivity.this,"E4O_HANDOFF_BLOCKED");
        }
        public void retryRetirement(){maybeRetireRuntimeHost();}
    };
    private RuntimeResume runtimeRestore, retiringSnapshot, runtimeRecoveryOffer;
    private boolean runtimeRetiring, runtimeKeepProgress;
    private Uri pendingRuntimeUri, selectedRuntimeUri;
    private String expectedResumeSha, selectedSourceSha;
    private boolean recoveryChoicePending, coldResumeOffered;
    private volatile boolean nativeProgressChanged;
    private final AtomicBoolean automaticQueued=new AtomicBoolean();
    private volatile long automaticIntervalMs=120_000;
    private volatile int automaticHistoryLimit=8;
    private volatile boolean testHoldCheckpointPublication;
    private volatile int testPublicationDelayMs;
    private volatile boolean testCancelPublication;
    private volatile CheckpointStore.Record lastAutoRecord;
    private final Object automaticLifecycleGate=new Object();
    private volatile long lastCompletedFrameNanos;
    private final java.util.concurrent.atomic.AtomicLong inputEventNanos=new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean periodicStoppedForBackground;
    private final FrameCheckpointMailbox frameCheckpointMailbox=new FrameCheckpointMailbox();
    private volatile boolean baselineAutomatic, failNextCapture, holdNextCapture;
    private volatile boolean testRollingRetention;
    private boolean queuedRuntimeOpen,queuedRuntimeClose;
    private volatile boolean runtimeResumePending;
    private volatile long lastAudioStopNanos;
    private volatile long nextCaptureGapFrame;
    private final DsInputGate captureInputGate = new DsInputGate();
    private boolean captureInputWindow;
    private int capturePresses,liveButtonMask;



    // Debug-only trigger for real Activity.recreate() journeys, never used by production.
    private volatile boolean testRecreateOnAdmission;
    private File systemDirectory, canonicalCoreDirectory;
    private String gameId;
    private long frames, lastStats;
    private boolean coreReady, loaded, nativeGameLoaded, enlarged;
    private volatile boolean userPaused, foreground;
    // E4A is a separate APK/UID. These fields are dead in the ordinary Plump package.
    private E4SdBridge e4Bridge;
    private E4SdBridge.Prepared e4Active;
    private enum E4CAction { OPEN, FORK_CANONICAL, EXPORT, RESTORE }
    private volatile E4CAction e4CAction = E4CAction.OPEN;
    private volatile String e4CRequestedBranch = "canonical";
    private volatile String e4CRequestedBackup;
    private volatile String e4DPendingBackupId;
    private volatile String e4DPendingBackupRom;
    private volatile String e4DImportRom;
    private volatile boolean e4Switching;
    private volatile boolean e4Destroyed;
    private String e4LastOutcome;
    private volatile E4JourneyStatus e4Status = new E4JourneyStatus(E4JourneyStatus.State.NO_GAME,
            null, 0, 0, null);
    private final AtomicLong e4MessageRevision = new AtomicLong();
    private boolean e4DenyBetaOnce;
    private volatile boolean e4ERejectNextClose;
    private volatile long runToken;
    private int measuredContentWidth, measuredContentHeight;

    private int dp(float value) { return (int) (getResources().getDisplayMetrics().density * value + .5f); }
    private void message(String message) {
        if (e4Destroyed && !BuildConfig.E4_SLICE) return;
        long revision = BuildConfig.E4_SLICE ? e4MessageRevision.incrementAndGet() : 0;
        if (BuildConfig.E4_SLICE && Looper.myLooper() != Looper.getMainLooper())
            runOnUiThread(() -> {
                if (!e4Destroyed && status != null && revision == e4MessageRevision.get())
                    status.setText(message);
            });
        else status.setText(message);
    }
    private void e4Update(E4JourneyStatus next) {
        e4Status = next;
        android.util.Log.i(BuildConfig.E4B_JOURNEY ? "PlumpE4B" : "PlumpE4A",
                "SAVE_STATE=" + next.state + " game=" + next.game +
                " seq=" + next.sequence + " counter=" + next.counter);
        E4JourneyEvidence.record(this, "STATUS state=" + next.state +
                " game=" + next.game + " seq=" + next.sequence + " counter=" + next.counter);
        message(next.display());
    }
    private void error(String message, long callbackRun) {
        runOnUiThread(() -> {
            if (!e4Destroyed && sessionOwner.takeAudioFailureNotice(hostToken, callbackRun))
                message(message);
        });
    }

    private final class TouchPanel extends SurfaceView {
        private int pointerId = -1;
        TouchPanel() {
            super(DsActivity.this);
            setContentDescription("Nintendo DS lower touchscreen, tap or drag directly");
            // SurfaceView must not have an opaque background (P2 device rendering defect).
        }

        @Override protected void onMeasure(int w, int h) {
            int width = MeasureSpec.getSize(w);
            setMeasuredDimension(width, width * 192 / 256);
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (pointerId >= 0) release();
        }

        @Override public void onWindowFocusChanged(boolean focused) {
            super.onWindowFocusChanged(focused);
            if (!focused && pointerId >= 0) release();
        }

        void release() {
            pointerId = -1;
            sendTouch(false, 0, 0);
            if (BuildConfig.E4B_JOURNEY) android.util.Log.i("PlumpE4B", "E4B_TOUCH_UP");
            E4JourneyEvidence.record(DsActivity.this, "TOUCH_UP");
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_CANCEL) { release(); return true; }
            if (action == MotionEvent.ACTION_DOWN) {
                if (pointerId >= 0) release();
                if (!hasWindowFocus() || !acceptsGameplayInput()) return true;
                pointerId = event.getPointerId(event.getActionIndex());
            }
            if (pointerId < 0) return true;
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
                if (pointerId == event.getPointerId(event.getActionIndex())) {
                    release();
                    performClick();
                    return true;
                }
            }
            int index = event.findPointerIndex(pointerId);
            if (index < 0) { release(); return true; }
            float x = event.getX(index), y = event.getY(index);
            boolean inside = DsTouchMapper.inside(x, y, getWidth(), getHeight());
            if (sendTouch(inside, DsTouchMapper.x(x, getWidth()), DsTouchMapper.y(y, getHeight()))) {
                if (BuildConfig.E4B_JOURNEY && action == MotionEvent.ACTION_DOWN)
                    android.util.Log.i("PlumpE4B", "E4B_TOUCH_DOWN inside=" + inside +
                            " dsX=" + DsTouchMapper.x(x, getWidth()) +
                            " dsY=" + DsTouchMapper.y(y, getHeight()));
                if (action == MotionEvent.ACTION_DOWN)
                    E4JourneyEvidence.record(DsActivity.this, "TOUCH_DOWN inside=" + inside +
                            " dsX=" + DsTouchMapper.x(x, getWidth()) +
                            " dsY=" + DsTouchMapper.y(y, getHeight()));
            }
            return true;
        }
        @Override public boolean performClick() { super.performClick(); return true; }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (!ProductionSaveRoots.ready(this)) return;
        if(BuildConfig.DEBUG && BuildConfig.E4M_RUNTIME) {
            baselineAutomatic=getIntent().getBooleanExtra("dev.plump.emulator.E4R_BASELINE",false);
            testRollingRetention=getIntent().getBooleanExtra("dev.plump.emulator.E4S_ROLL",false);
            automaticIntervalMs=Math.max(5_000,Math.min(600_000,getIntent().getLongExtra("dev.plump.emulator.E4Q_INTERVAL_MS",120_000)));
            automaticHistoryLimit=Math.max(1,Math.min(16,getIntent().getIntExtra("dev.plump.emulator.E4Q_HISTORY_LIMIT",8)));
        }
        if(BuildConfig.E4M_RUNTIME && state!=null)runtimePicker=state.getBoolean("runtime-picker",false);
        if (BuildConfig.E4_SLICE && !E4SdBridge.allowlistedRuntime(getPackageName())) {
            finish(); // A debug build may not reuse this entry point in any other package.
            return;
        }
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);

        LinearLayout root = new LinearLayout(this);
        portraitRoot = root;
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(16, 19, 23));
        root.setFitsSystemWindows(true);
        root.setMotionEventSplittingEnabled(true);
        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setTextSize(12);
        status.setText("DS — reselect a ROM after restart; native cartridge save is the fallback, no frame resume");
        status.setPadding(dp(8), 0, dp(4), 0);
        if (!BuildConfig.E4B_JOURNEY)
            toolbar.addView(status, new LinearLayout.LayoutParams(0, dp(56), 1));
        Button open = new Button(this);
        open.setText(BuildConfig.E4_SLICE && !BuildConfig.E4M_RUNTIME ? "Games" : "Open");
        open.setOnClickListener(v -> {
            if (ordinaryHost != null && !ordinaryHost.owns()) {
                ordinaryHost.retry();
                return;
            }
            if(BuildConfig.E4M_RUNTIME) {
                if(!RUNTIME_HANDOFF.owns(runtimeClient)) {
                    RUNTIME_HANDOFF.retry(runtimeClient);
                    return;
                }
                if(runtimeRead!=null)cancelRuntimeRead();
                else if(automaticQueued.get() && e4Switching) {
                    queuedRuntimeOpen=true;message("Game selection queued until checkpoint resolves");
                } else if(!e4Switching && !runtimePrompt && !runtimePicker)openRom();
            }
            else if (BuildConfig.E4L_GENERAL) {
                E4LFixtureCatalog.Entry[] entries=E4LFixtureCatalog.entries();
                String[] titles=new String[entries.length];
                for(int i=0;i<entries.length;i++) titles[i]=entries[i].title;
                new android.app.AlertDialog.Builder(this).setTitle("Licensed DS compatibility workloads")
                        .setItems(titles,(dialog,index)->openE4Fixture(entries[index].label)).show();
            } else if (BuildConfig.E4_SLICE) {
                new android.app.AlertDialog.Builder(this).setTitle("Licensed CC0 DS games")
                        .setItems(BuildConfig.E4H_PROVISIONING ?
                                        new String[]{"DLDI Alpha", "DLDI Beta", "History & backups",
                                                "Import portable backup · Alpha",
                                                "Import portable backup · Beta", "CC0 Input (no writes)"} :
                                BuildConfig.E4D_PORTABLE ?
                                        new String[]{"DLDI Alpha", "DLDI Beta", "History & backups",
                                                "Import portable backup · Alpha",
                                                "Import portable backup · Beta"} :
                                        BuildConfig.E4C_HISTORY ?
                                                new String[]{"DLDI Alpha", "DLDI Beta", "History & backups"} :
                                                new String[]{"DLDI Alpha", "DLDI Beta"},
                                (dialog, index) -> {
                                    if (BuildConfig.E4H_PROVISIONING && index == 5)
                                        openE4Fixture("input", E4CAction.OPEN, "canonical", null);
                                    else if (BuildConfig.E4D_PORTABLE && index >= 3)
                                        chooseE4DImport(index == 3 ?
                                                E3DiagnosticFatRecord.ROM_SHA256 :
                                                E3DiagnosticFatRecord.BETA_ROM_SHA256);
                                    else if (BuildConfig.E4C_HISTORY && index == 2) openE4CHistoryMenu();
                                    else openE4Fixture(index == 0 ? "alpha" : "beta",
                                            E4CAction.OPEN, "canonical", null);
                                })
                        .show();
            } else openRom();
        });
        runtimeOpenButton=open;
        toolbar.addView(open, new LinearLayout.LayoutParams(dp(78), dp(56)));
        pauseButton = new Button(this);
        pauseButton.setText("Pause");
        pauseButton.setOnClickListener(v -> togglePause());
        toolbar.addView(pauseButton, new LinearLayout.LayoutParams(dp(79), dp(56)));
        if (BuildConfig.E4_SLICE) {
            Button saveSd = new Button(this);
            saveSd.setText(BuildConfig.E4M_RUNTIME ? "Reopen" : BuildConfig.E4B_JOURNEY ? "Save" : "Save SD & restart");
            saveSd.setTextSize(10);
            saveSd.setOnClickListener(v -> {
                if (gameId == null || !loaded) { message("No DS game loaded to save"); return; }
                if(BuildConfig.E4M_RUNTIME) {
                    if(activeRuntime!=null && activeRom!=null) startRuntimeOpen(activeRom,activeRuntime);
                    return;
                }
                if(BuildConfig.E4L_GENERAL) {
                    E4LFixtureCatalog.Entry entry=E4LFixtureCatalog.bySha(gameId);
                    if(entry!=null) openE4Fixture(entry.label);
                    return;
                }
                openE4Fixture(E4HProvisioning.INPUT_SHA.equals(gameId) ? "input" :
                        E3DiagnosticFatRecord.ROM_SHA256.equals(gameId) ? "alpha" : "beta");
            });
            toolbar.addView(saveSd, new LinearLayout.LayoutParams(
                    dp(BuildConfig.E4B_JOURNEY ? 78 : 115), dp(56)));
            if (BuildConfig.E4B_JOURNEY) {
                Button close = new Button(this);
                close.setText("Close");
                close.setTextSize(10);
                close.setOnClickListener(v -> closeE4Game());
                toolbar.addView(close, new LinearLayout.LayoutParams(dp(72), dp(56)));
            }
            // E4E disposable-only deliberately invalidates a COPY of the native
            // receipt after close. The native image and previous HEAD are never
            // altered. Useful for a safe device rejected-close acceptance proof.
            if (BuildConfig.E4E_CLEAN_FINALIZE && !BuildConfig.E4M_RUNTIME) {
                Button reject = new Button(this);
                reject.setText("Reject close");
                reject.setTextSize(9);
                reject.setOnClickListener(v -> {
                    if (!loaded || e4Active == null || e4Switching) {
                        message("Load a disposable CC0 DS session before arming close rejection");
                        return;
                    }
                    e4ERejectNextClose = true;
                    message("Next native close will reject a simulated bad receipt; " +
                            "previous verified save stays authoritative");
                    E4JourneyEvidence.record(this, "SIMULATED_REJECT_NEXT_CLOSE_ARMED");
                });
                toolbar.addView(reject, new LinearLayout.LayoutParams(dp(100), dp(56)));
            }
        }
        if(BuildConfig.E4M_RUNTIME) {
            Button states=new Button(this);
            states.setText("States");
            states.setTextSize(10);
            states.setOnClickListener(v->checkpointMenu());
            toolbar.addView(states,new LinearLayout.LayoutParams(0,dp(56),1));
        }
        root.addView(toolbar);
        if (BuildConfig.E4B_JOURNEY) {
            status.setMaxLines(3);
            root.addView(status, new LinearLayout.LayoutParams(-1, dp(64)));
            e4DenyBetaOnce = getIntent() != null && getIntent().getBooleanExtra(
                    "dev.plump.emulator.E4B_DENY_BETA_ONCE", false);
        }

        SurfaceView top = new SurfaceView(this) {
            @Override protected void onMeasure(int w, int h) {
                int width = MeasureSpec.getSize(w);
                setMeasuredDimension(width, width * 192 / 256);
            }
        };
        topDisplay = top;
        top.setContentDescription("Nintendo DS upper 256 by 192 display");
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));
        top.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                if (hostToken != null && sessionOwner.isCurrentHost(hostToken) && coreReady)
                    NativeDs.topSurface(holder.getSurface());
            }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
                if (hostToken != null && sessionOwner.isCurrentHost(hostToken) && coreReady)
                    NativeDs.topSurface(holder.getSurface());
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                if (hostToken != null && sessionOwner.isCurrentHost(hostToken) && coreReady)
                    NativeDs.topSurface(null);
            }
        });

        expandButton = new Button(this);
        expandButton.setText("Enlarge lower screen");
        expandButton.setOnClickListener(v -> changeLowerSize());
        root.addView(expandButton, new LinearLayout.LayoutParams(-1, dp(43)));

        screenRow = new LinearLayout(this);
        screenRow.setOrientation(LinearLayout.HORIZONTAL);
        screenRow.setMotionEventSplittingEnabled(true);
        screenRow.setGravity(Gravity.CENTER_HORIZONTAL);
        bottom = new TouchPanel();
        left = new DsControlsView(this, true, this::acceptsGameplayInput, this::sendButtons);
        right = new DsControlsView(this, false, this::acceptsGameplayInput, this::sendButtons);
        screenRow.addView(left);
        screenRow.addView(bottom);
        screenRow.addView(right);
        root.addView(screenRow);
        extraControls = new LinearLayout(this);
        extraControls.setOrientation(LinearLayout.HORIZONTAL);
        extraControls.setMotionEventSplittingEnabled(true);
        extraControls.setVisibility(View.GONE);
        root.addView(extraControls);
        setContentView(root);

        root.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            int width = r - l, height = b - t;
            if (width > 0 && height > 0 &&
                    (width != measuredContentWidth || height != measuredContentHeight)) {
                updateLowerLayout(width, height);
            }
        });
        root.post(() -> updateLowerLayout(root.getWidth(), root.getHeight()));
        bottom.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                if (hostToken != null && sessionOwner.isCurrentHost(hostToken) && coreReady)
                    NativeDs.bottomSurface(holder.getSurface());
            }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
                if (hostToken != null && sessionOwner.isCurrentHost(hostToken) && coreReady)
                    NativeDs.bottomSurface(holder.getSurface());
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                bottom.release();
                if (hostToken != null && sessionOwner.isCurrentHost(hostToken) && coreReady)
                    NativeDs.bottomSurface(null);
            }
        });

        if(BuildConfig.E4M_RUNTIME)RUNTIME_HANDOFF.request(runtimeClient);
        else if ("production".equals(BuildConfig.FLAVOR)) {
            ordinaryHost = new DsHostRetirement(ORDINARY_HANDOFF, sessionOwner, periodicSave, this::runOnUiThread,
                    () -> {
                        runtimeOpenButton.setText(R.string.cartridge_open);
                        initializeHost();
                    },
                    () -> message("Waiting for the previous DS game to finish saving."),
                    () -> message("Previous save or close unresolved. Open retries without discarding progress."));
            ordinaryHost.request();
        } else initializeHost();
    }

    private void initializeHost() {
        if(e4Destroyed)return;
        if (NativeDs.LOAD_ERROR != null) {
            message("DS core library unavailable: " + NativeDs.LOAD_ERROR);
            return;
        }
        try {
            File privateFiles = ProductionSaveRoots.open(this);
            if (BuildConfig.E4_SLICE) e4Bridge = new E4SdBridge(this);
            File sys = new File(privateFiles, "nds-system");
            File coreSaves = new File(privateFiles, "nds-core-data");
            systemDirectory = sys;
            canonicalCoreDirectory = coreSaves;
            if ("production".equals(BuildConfig.FLAVOR)) {
                NativeStorePaths.prepare(privateFiles.toPath(),sys.toPath());
                NativeStorePaths.prepare(privateFiles.toPath(),coreSaves.toPath());
            } else if ((!sys.isDirectory() && !sys.mkdirs()) ||
                (!coreSaves.isDirectory() && !coreSaves.mkdirs()))
                throw new IOException("Cannot create private core directories");
            saveStore = new GameSaveStore(new File(privateFiles, "nds-native-saves"), directory -> {
                FileDescriptor fd = null;
                try {
                    fd = Os.open(directory.getAbsolutePath(), android.system.OsConstants.O_RDONLY, 0);
                    Os.fsync(fd);
                } catch (android.system.ErrnoException failure) {
                    throw new IOException("Directory durability sync failed", failure);
                } finally {
                    // Os.open's FileDescriptor is closed using the same API that opened it.
                    if (fd != null) try { Os.close(fd); } catch (android.system.ErrnoException ignored) { }
                }
            });
            checkpointStore = new CheckpointStore(new File(privateFiles, "checkpoints").toPath(), directory -> {
                FileDescriptor fd = null;
                try {
                    fd = Os.open(directory.toAbsolutePath().toString(), OsConstants.O_RDONLY, 0);
                    Os.fsync(fd);
                } catch (android.system.ErrnoException failure) {
                    throw new IOException("Checkpoint directory sync failed", failure);
                } finally {
                    if (fd != null) try { Os.close(fd); } catch (android.system.ErrnoException ignored) { }
                }
            }, path -> new android.os.StatFs(path.toString()).getAvailableBytes(), point -> {
                if(BuildConfig.DEBUG && BuildConfig.E4M_RUNTIME && point==CheckpointStore.FaultPoint.BEFORE_RENAME) {
                    if(testPublicationDelayMs>0) {
                        int delay=testPublicationDelayMs;testPublicationDelayMs=0;
                        E4JourneyEvidence.record(DsActivity.this,"E4R_PUBLICATION_HOLD_READY ms="+delay);
                        SystemClock.sleep(delay);
                    }
                    if(testCancelPublication) {
                        testCancelPublication=false;
                        E4JourneyEvidence.record(DsActivity.this,"E4R_PUBLICATION_CANCELED");
                        throw new IOException("Disposable publication canceled before rename");
                    }
                }
                if(BuildConfig.DEBUG && BuildConfig.E4M_RUNTIME && testHoldCheckpointPublication &&
                        point==CheckpointStore.FaultPoint.BEFORE_RENAME) {
                    testHoldCheckpointPublication=false;
                    E4JourneyEvidence.record(DsActivity.this,"E4Q_CUT_READY BEFORE_RENAME");
                    SystemClock.sleep(15000);
                    throw new IOException("Disposable publication barrier expired");
                }
            });
            branchStore = new HistoricalBranchStore(new File(privateFiles, "historical-branches").toPath(),
                    directory -> syncPath(directory),
                    path -> new android.os.StatFs(path.toString()).getAvailableBytes(),
                    directory -> syncSaveDirectory(directory), point -> { });
            timelineStore = new ActiveTimelineStore(new File(privateFiles, "active-timelines").toPath(),
                    directory -> syncPath(directory));
            sessionReceipts = new SessionReceiptStore(new File(privateFiles, "session-receipts").toPath(),
                    SessionReceiptStore.NO_FAULTS, e4Bridge == null ? null : e4Bridge.ownership(),
                    "production".equals(BuildConfig.FLAVOR) ? privateFiles.toPath() : null);
            hostToken = sessionOwner.attach(EmulatorSessionOwner.Console.DS, new EmulatorSessionOwner.Host() {
                @Override public boolean initializeCore() {
                    if (NativeDs.LOAD_ERROR != null) {
                        message("DS core library unavailable: " + NativeDs.LOAD_ERROR);
                        return false;
                    }
                    String route=ordinaryNativeRoute(sys,coreSaves);
                    if(route!=null) { message(route); return false; }
                    String issue = NativeDs.initialize(sys.getAbsolutePath(), coreSaves.getAbsolutePath());
                    if (issue != null) { message("Cannot initialize melonDS: " + issue); return false; }
                    coreReady = true;
                    return true;
                }
                @Override public boolean stopAndSave() { return DsActivity.this.stopAndSave(); }
                @Override public EmulatorSessionOwner.StopResult stopAndSaveResult(boolean explicitRetry) {
                    return DsActivity.this.stopAndSaveResult(explicitRetry);
                }
                @Override public EmulatorSessionOwner.StopResult finalizeStorageBeforeUnload() {
                    if (!BuildConfig.E4_SLICE) return EmulatorSessionOwner.StopResult.legacy(true);
                    if (BuildConfig.E4L_GENERAL && e4Active==null) {
                        if(BuildConfig.E4M_RUNTIME && activeRuntime!=null && !activeRuntime.sd() &&
                                nativeGameLoaded && coreReady && activeRuntime.sha.equals(gameId))
                            return EmulatorSessionOwner.StopResult.legacy(true);
                        E4LFixtureCatalog.Entry entry=E4LFixtureCatalog.bySha(gameId);
                        if(!BuildConfig.E4M_RUNTIME && entry!=null && !entry.sd() && nativeGameLoaded && coreReady)
                            return EmulatorSessionOwner.StopResult.legacy(true);
                    }
                    E4SdBridge.Prepared active = e4Active;
                    if (active != null)
                        e4Update(new E4JourneyStatus(E4JourneyStatus.State.SAVING,
                                e4GameLabel(active.romSha, active.branchId), active.previous.sequence,
                                active.oldCounter, null));
                    try {
                        VirtualSdGenerationStore.Outcome result = BuildConfig.E4L_GENERAL && active!=null ?
                                active.ownership.run(VirtualSdGenerationStore.NO_CANCELLATION,
                                        DsActivity.this::commitE4BeforeUnload) : commitE4BeforeUnload();
                        return new EmulatorSessionOwner.StopResult(
                                result, true, true);
                    } catch (StorageOwnership.Busy busy) {
                        // The existing native receipt and branch owner survive.
                        // Retry only if no publication attempt has begun.
                        boolean retry=active!=null && (BuildConfig.E4L_GENERAL || active.canRetryPublication());
                        e4Update(new E4JourneyStatus(E4JourneyStatus.State.RECOVERY_REQUIRED,
                                active==null?"DS":e4GameLabel(active.romSha,active.branchId),
                                active==null?0:active.previous.sequence,active==null?0:active.oldCounter,
                                retry?"Storage busy; retry Save & close. Latest changes are not yet saved.":
                                        "Storage ownership unresolved; save not confirmed."));
                        E4JourneyEvidence.record(DsActivity.this,(BuildConfig.E4L_GENERAL?"E4L_CLOSE_DEFERRED":"E4K_PUBLICATION_DEFERRED")+" retry="+retry);
                        return new EmulatorSessionOwner.StopResult(
                                VirtualSdGenerationStore.Outcome.RECOVERY_REQUIRED,false,!retry);
                    } catch (IOException failure) {
                        VirtualSdGenerationStore.Outcome outcome = failure.getMessage() != null &&
                                failure.getMessage().startsWith("NOT_COMMITTED") ?
                                VirtualSdGenerationStore.Outcome.NOT_COMMITTED :
                                VirtualSdGenerationStore.Outcome.RECOVERY_REQUIRED;
                        boolean resolved = !(failure instanceof E4CommitFailure) ||
                                ((E4CommitFailure)failure).cleanupResolved;
                        if (failure instanceof E4CommitFailure)
                            outcome = ((E4CommitFailure)failure).outcome;
                        e4Update(E4JourneyStatus.fromOutcome(active == null ? "DS" :
                                e4GameLabel(active.romSha, active.branchId), active == null ? 0 : active.previous.sequence,
                                active == null ? 0 : active.oldCounter,
                                outcome, resolved, failure.getMessage()));
                        android.util.Log.e("PlumpE4B", "E4B_FINALIZE_BLOCKED outcome=" +
                                outcome + " cleanup=" + resolved + " detail=" + failure.getMessage());
                        return new EmulatorSessionOwner.StopResult(outcome, false, true);
                    }
                }
                @Override public boolean startLoops(long token) { return startOwnedLoops(token); }
                @Override public CheckpointStore checkpointStore() { return BuildConfig.E4K_COORDINATED && !supportsCoherentCheckpoint() ? null : checkpointStore; }
                @Override public HistoricalBranchStore historicalBranchStore() { return BuildConfig.E4K_COORDINATED && !supportsCoherentCheckpoint() ? null : branchStore; }
                @Override public ActiveTimelineStore activeTimelineStore() { return BuildConfig.E4K_COORDINATED && !supportsCoherentCheckpoint() ? null : timelineStore; }
                @Override public GameSaveStore canonicalGameSaveStore() { return BuildConfig.E4K_COORDINATED && !supportsCoherentCheckpoint() ? null : saveStore; }
                @Override public boolean coherentCheckpointHost() { return BuildConfig.E4M_RUNTIME; }
                @Override public boolean coherentCheckpointAvailable() { return supportsCoherentCheckpoint(); }
                @Override public StorageOwnership checkpointOwnership() { return e4Bridge==null?null:e4Bridge.ownership(); }
                @Override public long checkpointFrame() { return frames; }
                @Override public boolean coherentAutoEnabled() { return BuildConfig.E4M_RUNTIME; }
                @Override public boolean frameBoundaryAutomatic(){return BuildConfig.E4M_RUNTIME&&!baselineAutomatic;}
                @Override public EmulatorSessionOwner.FrameCapture captureAtFrameBoundary(long run) throws IOException {
                    if(!running.get())throw new IOException("Gameplay already stopped");
                    return frameCheckpointMailbox.request(run,running::get);
                }
                @Override public void checkpointProfile(String stage,long micros) {
                    if(BuildConfig.E4M_RUNTIME)
                        E4JourneyEvidence.record(DsActivity.this,"E4R_STAGE mode="+(baselineAutomatic?"baseline":"boundary")+" stage="+stage+" us="+micros);
                }
                @Override public int coherentAutoLimit() { return automaticHistoryLimit; }
                private E4SArchiveRetention retention()throws IOException {
                    return new E4SArchiveRetention(DsActivity.this,e4Bridge.ownership(),checkpointStore,
                            timelineStore,saveStore,DsActivity.this::syncPath);
                }
                private String retainedBoundary(CheckpointStore.Identity identity){
                    var r=lastAutoRecord;
                    return r!=null&&r.identity.sameAs(identity)?r.id:null;
                }
                @Override public boolean rollingRetentionEnabled(){
                    return BuildConfig.DEBUG&&BuildConfig.E4M_RUNTIME&&testRollingRetention&&!baselineAutomatic;
                }
                @Override public boolean admitRollingReplacement(CheckpointStore.Identity identity,int cap)throws IOException{
                    if(!BuildConfig.DEBUG||!BuildConfig.E4M_RUNTIME||!testRollingRetention||baselineAutomatic)return false;
                    return retention().admit(identity,cap,retainedBoundary(identity));
                }
                @Override public void retireAfterRollingReplacement(CheckpointStore.Record record,int cap)throws IOException{
                    retention().retire(record,cap,retainedBoundary(record.identity));
                }
                @Override public void retentionDeferred(String reason){
                    E4JourneyEvidence.record(DsActivity.this,"E4S_RETIRE_DEFERRED "+reason);
                }

                @Override public boolean checkpointNativeProgressChanged(){return nativeProgressChanged;}
                @Override public boolean resumeAutomatic(java.util.function.BooleanSupplier resume) {
                    synchronized(automaticLifecycleGate) {
                        return foreground&&!userPaused&&!e4Destroyed&&!periodicStoppedForBackground&&resume.getAsBoolean();
                    }
                }
                @Override public void automaticBoundaryCaptured(String reason,long frame,long ms) {
                    E4JourneyEvidence.record(DsActivity.this,"E4Q_CAPTURE_BOUNDARY reason="+reason+" frame="+frame+" ms="+ms);
                }
                @Override public void automaticPublicationFinished(String reason,long frame,long ms,boolean committed) {
                    E4JourneyEvidence.record(DsActivity.this,"E4Q_PUBLICATION reason="+reason+" frame="+frame+" ms="+ms+" committed="+committed);
                }
                @Override public void automaticCheckpointResult(String reason,CheckpointStore.Record record,String failure,long ms) {
                    if(record==null) {
                        E4JourneyEvidence.record(DsActivity.this,"E4Q_AUTO_DEFERRED reason="+reason+" ms="+ms+" detail="+failure);
                        message("Automatic checkpoint deferred; prior progress preserved: "+failure);
                        return;
                    }
                    lastAutoRecord=record;
                    nativeProgressChanged=false;
                    long allocated=0;
                    try {
                        File slot=new File(new File(privateFiles,"checkpoints"),"slot-"+record.id);
                        for(String name:new String[]{"machine.bin","native.bin","manifest.pcm"})
                            allocated+=Os.stat(new File(slot,name).getAbsolutePath()).st_blocks*512L;
                    } catch(android.system.ErrnoException e){allocated=-1;}
                    E4JourneyEvidence.record(DsActivity.this,"E4Q_AUTO_COMMITTED reason="+reason+" rom="+record.identity.romSha256+
                            " id="+record.id+" generation="+record.nativeGeneration+" frame="+record.captureFrame+
                            " allocated="+allocated+" ms="+ms);
                    E4JourneyEvidence.record(DsActivity.this,"E4R_PAIR id="+record.id+" native="+record.nativeSha256+" machine="+record.machineSha256);
                }
                @Override public boolean reopenCoherentTimeline(HistoricalBranchStore.Branch branch,byte[] nativeSave,byte[] machineState) {
                    return DsActivity.this.reopenCoherentTimeline(branch,nativeSave,machineState);
                }
                @Override public void discardCoherentCore() { retireCoreWithoutSave(); }
                @Override public EmulatorSessionOwner.RestoreDisposition restoreHistoricalBranch(
                        HistoricalBranchStore.Branch branch) { return restoreBranch(branch); }
                @Override public CheckpointStore.Identity checkpointIdentity() {
                    if (BuildConfig.E4_SLICE) return activeIdentity;
                    if (gameId == null) return null;
                    try {
                        return PinnedCheckpointIdentity.ds(DsActivity.this, gameId,
                                NativeDs.serializerApiVersion());
                    } catch (IOException failure) { throw new IllegalStateException(failure); }
                }
                @Override public CheckpointStore.Capture captureCheckpoint() {
                    return captureRuntimeCheckpoint();
                }
                @Override public void checkpointFailed(String detail) {
                    android.util.Log.w("Plump", "DS automatic checkpoint unavailable: " + detail);
                }
                @Override public void unloadGame() {
                    if (BuildConfig.E4_SLICE && e4Active != null)
                        throw new IllegalStateException("E4 DLDI disk was not finalized; native unload prohibited");
                    if (nativeGameLoaded) NativeDs.unload();
                    nativeGameLoaded = loaded = false;
                    gameId = null;
                    activeRom = null;
                    activeBranch = null;
                    activeIdentity = null;
                    activeSaveStore = saveStore;
                    frames = 0;
                }
                @Override public void shutdownCore() {
                    if (coreReady) NativeDs.shutdown();
                    coreReady = false;
                }
            }, sessionReceipts);
            if (!sessionOwner.initialize(hostToken)) {
                message("DS core initialization failed or a previous host is unresolved");
                return;
            }
            if (topDisplay.getHolder().getSurface().isValid()) NativeDs.topSurface(topDisplay.getHolder().getSurface());
            if (bottom.getHolder().getSurface().isValid()) NativeDs.bottomSurface(bottom.getHolder().getSurface());
            message("Select a DS ROM. After Activity or process recreation, native cartridge save is the fallback; exact-frame resume is unavailable.");
            if(BuildConfig.E4M_RUNTIME) {
                message("Open a local DS ROM. Paused cartridge sessions support explicit States; SD machine states unsupported.");
                return;
            }
            if (BuildConfig.E4_SLICE) {
                message("CC0 DS — isolated storage. Gameplay changes remain unsaved until Save completes.");
                if (BuildConfig.E4D_PORTABLE &&
                        E4SdBridge.E4D_RECOVER_PACKAGE.equals(getPackageName())) {
                    // A fresh recovery UID must NOT auto-create a canonical
                    // native SD before the user picks a portable backup.
                    message("Fresh recovery installation: Games → Import portable backup. " +
                            "No canonical native save has been created.");
                    return;
                }
                // A fresh *disposable-package* launch may select either pinned
                // CC0 ROM without first allocating an unrelated game's image.
                // This is never consulted by the production Plump package.
                String requested = getIntent() == null ? null :
                        getIntent().getStringExtra("dev.plump.emulator.E4_FIXTURE");
                String selected = BuildConfig.E4L_GENERAL ?
                        (E4LFixtureCatalog.byLabel(requested)==null ? "input" : requested) :
                        "beta".equals(requested) ? "beta" :
                        BuildConfig.E4H_PROVISIONING && !"alpha".equals(requested) ? "input" : "alpha";
                portraitRoot.post(() -> e4PromptColdRecovery(selected));
            }
        } catch (IllegalStateException unavailable) {
            message("DS session still needs recovery; this Activity cannot reattach safely");
        } catch (IOException failure) {
            message("DS private storage unavailable: " + failure.getMessage());
        }
    }

    private void updateLowerLayout(int width, int height) {
        if (width <= 0 || height <= 0) return;
        measuredContentWidth = width;
        measuredContentHeight = height;
        DsPortraitSizing.Panels panels = DsPortraitSizing.calculate(
                width, height, dp(BuildConfig.E4B_JOURNEY ? 120 : 56),
                dp(43), dp(130), enlarged);
        bottom.release();
        left.releaseAll();
        right.releaseAll();
        LinearLayout.LayoutParams topParams = new LinearLayout.LayoutParams(
                panels.topWidth, panels.topHeight());
        topParams.gravity = Gravity.CENTER_HORIZONTAL;
        topDisplay.setLayoutParams(topParams);
        if (enlarged) {
            if (left.getParent() == screenRow) screenRow.removeView(left);
            if (right.getParent() == screenRow) screenRow.removeView(right);
            if (left.getParent() != extraControls) {
                extraControls.addView(left, new LinearLayout.LayoutParams(0, panels.controlsHeight, 1f));
                extraControls.addView(right, new LinearLayout.LayoutParams(0, panels.controlsHeight, 1f));
            }
            extraControls.setVisibility(View.VISIBLE);
            left.setLayoutParams(new LinearLayout.LayoutParams(0, panels.controlsHeight, 1f));
            right.setLayoutParams(new LinearLayout.LayoutParams(0, panels.controlsHeight, 1f));
            bottom.setLayoutParams(new LinearLayout.LayoutParams(
                    panels.lowerWidth, panels.lowerHeight()));
        } else {
            if (left.getParent() == extraControls) extraControls.removeView(left);
            if (right.getParent() == extraControls) extraControls.removeView(right);
            if (left.getParent() != screenRow) {
                screenRow.addView(left, 0);
                screenRow.addView(right);
            }
            extraControls.setVisibility(View.GONE);
            int sideWidth = (width - panels.lowerWidth) / 2;
            left.setLayoutParams(new LinearLayout.LayoutParams(sideWidth, panels.lowerHeight()));
            bottom.setLayoutParams(new LinearLayout.LayoutParams(
                    panels.lowerWidth, panels.lowerHeight()));
            right.setLayoutParams(new LinearLayout.LayoutParams(
                    width - panels.lowerWidth - sideWidth, panels.lowerHeight()));
        }
        sendButtons();
    }

    private void changeLowerSize() {
        enlarged = !enlarged;
        expandButton.setText(enlarged ? "Restore lower screen" : "Enlarge lower screen");
        if (portraitRoot != null) updateLowerLayout(portraitRoot.getWidth(), portraitRoot.getHeight());
    }

    private boolean acceptsGameplayInput() {
        return captureInputGate.ready() && running.get() && sessionOwner.isCurrentRun(hostToken, runToken);
    }

    private boolean sendTouch(boolean inside, int x, int y) {
        if (!coreReady || hostToken == null || !sessionOwner.isCurrentHost(hostToken) ||
                (inside && !sessionOwner.isCurrentRun(hostToken, runToken))) return false;
        synchronized (captureInputGate) {
            if (!captureInputGate.ready() || (inside && !running.get())) return false;
            NativeDs.touch(inside, x, y);
            return true;
        }
    }

    private void sendButtons() {
        if (coreReady && hostToken != null && sessionOwner.isCurrentHost(hostToken) && left != null && right != null) {
            int mask = left.mask() | right.mask();
            if (mask == 0 || sessionOwner.isCurrentRun(hostToken, runToken)) {
                synchronized (captureInputGate) {
                    if (!captureInputGate.ready() || (mask != 0 && !running.get())) return;
                    if (BuildConfig.E4M_RUNTIME) {
                        if (captureInputWindow) capturePresses |= mask & ~liveButtonMask;
                        liveButtonMask = mask;
                    }
                    NativeDs.buttons(mask);
                }
                if(BuildConfig.E4M_RUNTIME && mask!=0)inputEventNanos.set(System.nanoTime());
                if (BuildConfig.E4B_JOURNEY)
                    android.util.Log.i("PlumpE4B", "E4B_BUTTON_MASK mask=" + mask);
                E4JourneyEvidence.record(this, "BUTTON_MASK=" + mask);
            }
        }
    }

    private void openRom() {
        if (documentImport.cancel()) {
            runtimeOpenButton.setText(R.string.cartridge_open);
            message(getString(R.string.cartridge_canceled));
            return;
        }
        if (!coreReady) { message("DS core is not initialized"); return; }
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType("*/*");
        picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        if(BuildConfig.E4M_RUNTIME)runtimePicker=true;
        try {
            startActivityForResult(picker, REQUEST_ROM);
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            runtimePicker = false;
            message("No document picker available");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (BuildConfig.E4D_PORTABLE &&
                (request == REQUEST_SAF_EXPORT || request == REQUEST_SAF_IMPORT)) {
            Uri selected = result == RESULT_OK && data != null ? data.getData() : null;
            if (BuildConfig.E4E_CLEAN_FINALIZE)
                E4JourneyEvidence.record(this, "SAF_PICKER_RETURN type=" +
                        (request == REQUEST_SAF_EXPORT ? "export" : "import") +
                        " selected=" + (selected != null) +
                        " gameLoaded=" + loaded + " switching=" + e4Switching);
            if (selected == null) {
                if (request == REQUEST_SAF_EXPORT) {
                    e4DPendingBackupId = null;
                    e4DPendingBackupRom = null;
                } else e4DImportRom = null;
                message("Portable document selection canceled; no backup or restore was claimed");
                return;
            }
            if (request == REQUEST_SAF_EXPORT) {
                String id = e4DPendingBackupId;
                String rom = e4DPendingBackupRom;
                e4DPendingBackupId = e4DPendingBackupRom = null;
                if (id != null && rom != null) runE4DExport(rom, id, selected);
            } else {
                String rom = e4DImportRom;
                e4DImportRom = null;
                if (rom != null) runE4DImport(rom, selected);
            }
            return;
        }
        if(BuildConfig.E4M_RUNTIME && request==REQUEST_ROM) {
            if(e4Destroyed)return;
            runtimePicker=false;
            if(result!=RESULT_OK || data==null || data.getData()==null) {
                E4JourneyEvidence.record(this,"E4N_PICKER_CANCEL");
                resumeAfterRuntimeImport("Import canceled");
            } else {
                pendingRuntimeUri=data.getData();
                expectedResumeSha=null;
                try {getContentResolver().takePersistableUriPermission(pendingRuntimeUri,Intent.FLAG_GRANT_READ_URI_PERMISSION);}
                catch(SecurityException denied){E4JourneyEvidence.record(this,"E4Q_PERSISTABLE_GRANT_UNAVAILABLE");}

                drainRuntimeSelection();
            }
            return;
        }
        if (request != REQUEST_ROM || result != RESULT_OK || data == null || data.getData() == null || !coreReady) return;
        if ("production".equals(BuildConfig.FLAVOR)) {
            if (isFinishing() || !sessionOwner.isCurrentHost(hostToken)) return;
            var resolver = getApplicationContext().getContentResolver();
            Uri uri = data.getData();
            var start = documentImport.start(RuntimeRomReader.Cartridge.DS,
                    () -> resolver.openInputStream(uri), (bytes, warning) -> {
                        runtimeOpenButton.setText(R.string.cartridge_open);
                        if (!coreReady || isFinishing() || !sessionOwner.isCurrentHost(hostToken)) return;
                        if (warning != null) message(warning);
                        else openRomBytes(bytes);
                    });
            if (start == CartridgeImport.Started.YES) {
                runtimeOpenButton.setText(R.string.cartridge_cancel);
                message(getString(R.string.cartridge_checking));
            } else if (start == CartridgeImport.Started.BUSY)
                message(getString(R.string.cartridge_reader_busy));
            return;
        }
        byte[] bytes;
        try {
            bytes = RuntimeRomReader.readSelected(RuntimeRomReader.Cartridge.DS,
                    () -> getContentResolver().openInputStream(data.getData()));
        } catch (IOException failure) {
            message(failure.getMessage());
            return;
        }
        openRomBytes(bytes);
    }

    private void drainRuntimeSelection() {
        if(pendingRuntimeUri==null || !coreReady || e4Switching || runtimePrompt ||
                e4Destroyed || runtimeRead!=null || !RUNTIME_HANDOFF.owns(runtimeClient))return;
        Uri uri=pendingRuntimeUri;pendingRuntimeUri=null;
        selectedRuntimeUri=uri;selectedSourceSha=null;
        inspectRuntimeDocument(uri);
    }

    private void inspectRuntimeDocument(Uri uri) {
        if(e4Switching || runtimePrompt || e4Destroyed || !RUNTIME_HANDOFF.owns(runtimeClient))return;
        if(loaded && !sessionOwner.pause(hostToken,"switch")) {
            message("Current game could not pause safely");return;
        }
        e4Switching=true;
        android.os.CancellationSignal signal=new android.os.CancellationSignal();
        runtimeRead=signal;
        RuntimeImportGate gate=new RuntimeImportGate();
        runtimeGate=gate;
        runtimeOpenButton.setText("Cancel");
        runtimeMemory=new RuntimeImportMemory(this);
        message("Checking imported DS ROM…");
        new Thread(()->{
            try {
                long t=android.os.SystemClock.elapsedRealtime();
                byte[] bytes;
                try(android.content.res.AssetFileDescriptor fd=getContentResolver().openAssetFileDescriptor(uri,"r",signal)) {
                    if(fd==null)throw new IOException("No document descriptor");
                    try(InputStream stream=fd.createInputStream()) {
                        bytes=RuntimeRomReader.read(stream,fd.getLength(),gate::isCanceled);
                    }
                }
                gate.beginInspection();
                runtimeMemory.stage("inspect");
                E4JourneyEvidence.record(this,"E4O_INSPECTION_BEGIN");
                if(BuildConfig.DEBUG && testRecreateOnAdmission) {
                    testRecreateOnAdmission=false;
                    // Exercise a real recreation while the admission gate owns
                    // the native phase. Bounded barrier only in disposable test.
                    runOnUiThread(()->{if(!e4Destroyed)recreate();});
                    long until=SystemClock.elapsedRealtime()+2000;
                    while(!e4Destroyed && SystemClock.elapsedRealtime()<until)
                        SystemClock.sleep(5);
                }
                long readMs=android.os.SystemClock.elapsedRealtime()-t;
                t=android.os.SystemClock.elapsedRealtime();
                E4MAdmission admission=E4MAdmission.inspect(bytes);
                if(expectedResumeSha!=null && !expectedResumeSha.equals(admission.sha))
                    throw new IOException("Remembered ROM content changed; reselect the original ROM");
                expectedResumeSha=null;
                selectedSourceSha=admission.sha;
                if(gate.isCanceled())throw new IOException("ROM import canceled");
                runtimeMemory.stage("choice");
                E4JourneyEvidence.record(this,"E4M_ADMITTED sha="+admission.sha+" bytes="+bytes.length+
                        " mode="+admission.mode+" sram="+admission.sram+" readMs="+readMs+
                        " inspectMs="+(android.os.SystemClock.elapsedRealtime()-t));
                runOnUiThread(()->{
                    runtimeRead=null;
                    runtimeGate=null;
                    runtimeOpenButton.setText("Open");
                    e4Switching=false;
                    if(gate.isCanceled() && !e4Destroyed) {
                        finishRuntimeMemory();resumeAfterRuntimeImport("Import canceled");return;
                    }
                    if(e4Destroyed) {
                        finishRuntimeMemory();
                        maybeRetireRuntimeHost();
                        return;
                    }
                    if(admission.mode==E4MAdmission.DLDI) {
                        runtimePrompt=true;
                        new android.app.AlertDialog.Builder(this).setTitle("Choose homebrew storage")
                                .setMessage("This ROM contains DLDI support. Only enable virtual SD when the homebrew explicitly needs FAT storage. No SD is the safe default. Switching storage after save history exists is not supported.")
                                .setPositiveButton("No SD",(d,w)->{runtimePrompt=false;confirmRuntimeOpen(bytes,admission,false);})
                                .setNegativeButton("Enable virtual SD",(d,w)->{runtimePrompt=false;confirmRuntimeOpen(bytes,admission,true);})
                                .setNeutralButton("Cancel",(d,w)->cancelRuntimePrompt())
                                .setOnCancelListener(d->cancelRuntimePrompt()).show();
                    } else confirmRuntimeOpen(bytes,admission,false);
                });
            }catch(IOException | RuntimeException | LinkageError | OutOfMemoryError failure) {
                E4JourneyEvidence.record(this,"E4M_REJECTED admission "+failure.getClass().getSimpleName());
                runOnUiThread(()->{
                    runtimeRead=null;
                    runtimeGate=null;
                    runtimeOpenButton.setText("Open");
                    e4Switching=false;
                    finishRuntimeMemory();
                    if(e4Destroyed) {
                        maybeRetireRuntimeHost();
                    } else resumeAfterRuntimeImport(gate.isCanceled()?"Import canceled":"ROM refused: "+failure.getMessage());
                });
            }
        },"Plump-ROM-admission").start();
    }

    private void cancelRuntimeRead() {
        android.os.CancellationSignal signal=runtimeRead;
        if(signal==null)return;
        RuntimeImportGate gate=runtimeGate;
        boolean detached=gate!=null && gate.cancel();
        new Thread(signal::cancel,"Plump-document-cancel").start();
        if(detached) {
            // The gate precludes any late transition into the native adapter.
            // Allow the old game to resume even if a provider ignores cancellation.
            e4Switching=false;
            runtimeOpenButton.setText("Cancel");
            finishRuntimeMemory();
            E4JourneyEvidence.record(this,"E4N_READ_CANCELED detached=true");
            if(!e4Destroyed)resumeAfterRuntimeImport("Import canceled — old game retained; waiting for provider cleanup");
        } else message("Cancel requested — waiting for native admission to finish");
    }
    private void finishRuntimeMemory() {
        if(runtimeMemory!=null){runtimeMemory.finish();runtimeMemory=null;}
    }
    private void resumeAfterRuntimeImport(String outcome) {
        if(e4Destroyed)return;
        if(loaded && foreground && !userPaused && !e4Switching && !runtimePicker && !runtimePrompt && RUNTIME_HANDOFF.owns(runtimeClient)) {
            boolean resumed=sessionOwner.resume(hostToken);
            E4JourneyEvidence.record(this,"E4N_IMPORT_RESUME success="+resumed);
            if(!resumed)outcome+=" — resume blocked; close or reopen verified progress";
        }
        message(outcome);
    }
    private void cancelRuntimePrompt() {
        runtimePrompt=false;
        finishRuntimeMemory();
        E4JourneyEvidence.record(this,"E4N_ROUTE_CANCEL");
        resumeAfterRuntimeImport("Storage selection canceled");
    }

    private void offerColdResume() {
        if(!BuildConfig.E4M_RUNTIME || coldResumeOffered || loaded || e4Destroyed || runtimePicker)return;
        coldResumeOffered=true;
        var prefs=getSharedPreferences("e4q-resume-reference",MODE_PRIVATE);
        String uri=prefs.getString("uri",null),sha=prefs.getString("sha",null);
        if(uri==null || sha==null || !sha.matches("[0-9a-f]{64}"))return;
        Uri source=Uri.parse(uri);
        if(!"content".equals(source.getScheme()))return;
        runtimePrompt=true;
        new android.app.AlertDialog.Builder(this).setTitle("Resume last game or Library?")
                .setMessage("Resume checks the original ROM and verified native history before offering checkpoints. Library opens the local file picker.")
                .setPositiveButton("Resume",(d,w)->{
                    runtimePrompt=false;expectedResumeSha=sha;pendingRuntimeUri=source;drainRuntimeSelection();
                })
                .setNegativeButton("Library",(d,w)->{runtimePrompt=false;openRom();})
                .setOnCancelListener(d->runtimePrompt=false).show();
    }

    private void rememberResumeReference() {
        if(!supportsCoherentCheckpoint() || selectedRuntimeUri==null || !gameId.equals(selectedSourceSha))return;
        boolean granted=getContentResolver().getPersistedUriPermissions().stream()
                .anyMatch(p->p.isReadPermission() && selectedRuntimeUri.equals(p.getUri()));
        if(granted) {
            boolean saved=getSharedPreferences("e4q-resume-reference",MODE_PRIVATE).edit()
                    .putString("uri",selectedRuntimeUri.toString()).putString("sha",gameId).commit();
            E4JourneyEvidence.record(this,"E4Q_RESUME_REFERENCE saved="+saved+" rom="+gameId);
        }
    }

    private void confirmRuntimeOpen(byte[] bytes,E4MAdmission admission,boolean sd) {
        if(e4Destroyed || !RUNTIME_HANDOFF.owns(runtimeClient))return;
        // Same active ROM switches through the existing controlled close,
        // not the crash recovery dialog.
        SessionReceiptStore.ReadResult prior=sessionOwner.readReceipt(EmulatorSessionOwner.Console.DS,admission.sha);
        if(admission.mode==E4MAdmission.CARTRIDGE && !sd && !admission.sha.equals(gameId) &&
                (prior.receipt!=null || prior.corrupt)) {
            recoveryChoicePending=true;
            E4JourneyEvidence.record(this,"E4Q_RECOVERY_REQUEST rom="+admission.sha+" previous="+prior.state+" corrupt="+prior.corrupt);
            startRuntimeOpen(bytes,admission,false);
        } else if(!admission.sha.equals(gameId) && (prior.corrupt || prior.state==SessionReceiptStore.State.RUNNING ||
                prior.state==SessionReceiptStore.State.PAUSED)) {
            runtimePrompt=true;
            new android.app.AlertDialog.Builder(this).setTitle("Recover DS progress?")
                    .setMessage("Previous closure was not confirmed. Only the last verified saved progress can be opened.")
                    .setPositiveButton("Open verified save",(d,w)->{runtimePrompt=false;startRuntimeOpen(bytes,admission,sd);})
                    .setNegativeButton("Cancel",(d,w)->cancelRuntimePrompt())
                    .setOnCancelListener(d->cancelRuntimePrompt()).show();
        } else startRuntimeOpen(bytes,admission,sd);
    }

    private void startRuntimeOpen(byte[] bytes,E4MAdmission admission) {
        startRuntimeOpen(bytes,admission,admission.sd());
    }

    private void startRuntimeOpen(byte[] bytes,E4MAdmission admission,boolean sd) {
        startRuntimeOpen(bytes,admission,sd,false);
    }

    private void startRuntimeOpen(byte[] bytes,E4MAdmission admission,boolean sd,boolean recoverCanonical) {
        if(e4Switching || e4Destroyed || runtimePrompt || (runtimePicker && runtimeRestore==null) ||
                runtimeRead!=null || !RUNTIME_HANDOFF.owns(runtimeClient) || !coreReady)return;
        if(loaded && !sessionOwner.pause(hostToken,"switch")) {message("Current game could not pause safely");return;}
        e4Switching=true;
        runtimeRecoveryOffer=null;
        e4CAction=E4CAction.OPEN;
        e4CRequestedBranch="canonical";
        new Thread(()->{
            try {
                if(runtimeMemory!=null)runtimeMemory.stage("proof");
                admission.requireRom(bytes);
                long t=android.os.SystemClock.elapsedRealtime();
                E4MAdmission selected=sd?(admission.sd()?admission:admission.withSd(bytes)):admission;
                if(selected.sd()!=sd)throw new IOException("Storage choice mismatch");
                // Verify opposite-route evidence before old session retirement
                // and again inside the actual storage ownership interval.
                e4Bridge.ownership().run(VirtualSdGenerationStore.NO_CANCELLATION,()->{
                    E4MAdmission.requireRoute(getFilesDir().getCanonicalFile().toPath(),selected.sha,sd);
                    return null;
                });
                E4JourneyEvidence.record(this,"E4M_ROUTE sha="+selected.sha+" sd="+sd+" proofMs="+
                        (android.os.SystemClock.elapsedRealtime()-t)+(sd?" padded="+selected.padded+
                                " injected="+selected.proof.injectedSha:""));
                if(runtimeMemory!=null)runtimeMemory.stage("core-load");
                if(!e4Destroyed) {
                    openRomBytes(bytes,selected,recoverCanonical);
                    if(loaded && selected.sha.equals(gameId)) {
                        lastAutoRecord=null;nativeProgressChanged=false;
                        if(runtimeRestore!=null && runtimeRestore.checkpointId!=null && activeBranch==null) {
                            var result=sessionOwner.restoreCoherentCheckpoint(hostToken,runtimeRestore.checkpointId,
                                    EmulatorSessionOwner.CoherentAction.EXACT_CANONICAL,checkpointControl());
                            E4JourneyEvidence.record(this,"E4Q_HANDOFF_EXACT result="+result.disposition+
                                    " checkpoint="+runtimeRestore.checkpointId);
                        }
                        rememberResumeReference();
                    }
                }
            }catch(IOException | RuntimeException | LinkageError | OutOfMemoryError failure){
                E4JourneyEvidence.record(this,"E4M_REJECTED route");
                message("ROM storage refused: "+failure.getMessage());
            }finally{
                runOnUiThread(()->{
                    e4Switching=false;
                    finishRuntimeMemory();
                    RuntimeResume restore=runtimeRestore;runtimeRestore=null;
                    if(restore!=null && loaded) {
                        userPaused=restore.paused;
                        pauseButton.setText(userPaused?"Resume":"Pause");
                        E4JourneyEvidence.record(this,"E4O_HANDOFF_RESTORED sha="+gameId+" paused="+userPaused);
                        message(restore.checkpointId==null?"Verified native progress reopened — no matching retirement checkpoint":"Retirement checkpoint checked; restore result recorded");
                    } else if(restore!=null && !e4Destroyed)
                        message("Could not reopen verified progress. Select the original ROM again; saves retained.");
                    boolean choose=recoveryChoicePending;
                    recoveryChoicePending=false;
                    if(e4Destroyed)maybeRetireRuntimeHost();
                    else if(runtimeRecoveryOffer!=null && !loaded)offerCanonicalRecovery();
                    else if(choose && loaded && admission.sha.equals(gameId) && supportsCoherentCheckpoint()) {
                        rememberResumeReference();
                        userPaused=true;pauseButton.setText("Resume");
                        offerRecoveryCandidates();
                    } else if(pendingRuntimeUri!=null)drainRuntimeSelection();
                    else if(loaded && foreground && !userPaused && !runtimePicker && !runtimePrompt) {
                        boolean resumed=sessionOwner.resume(hostToken);
                        E4JourneyEvidence.record(this,"E4N_IMPORT_RESUME success="+resumed);
                        if(!resumed)message("Resume blocked; close or reopen verified progress");
                    }
                });
            }
        },"Plump-runtime-storage").start();
    }

    private void openE4Fixture(String label) {
        String selectedRom = e4FixtureSha(label);
        String currentBranch = BuildConfig.E4C_HISTORY && e4Active != null &&
                selectedRom.equals(e4Active.romSha) ? e4Active.branchId : "canonical";
        openE4Fixture(label, E4CAction.OPEN, currentBranch, null);
    }

    private void openE4Fixture(String label, E4CAction action, String branch, String backupId) {
        if (!BuildConfig.E4_SLICE || e4Bridge == null || e4Switching || e4Destroyed) return;
        if (BuildConfig.E4L_GENERAL) {
            if(E4LFixtureCatalog.byLabel(label)==null || action!=E4CAction.OPEN || !"canonical".equals(branch)) return;
        } else if (!"alpha".equals(label) && !"beta".equals(label) &&
                !(BuildConfig.E4H_PROVISIONING && "input".equals(label))) return;
        if ("input".equals(label) && (action != E4CAction.OPEN || !"canonical".equals(branch))) return;
        if (!BuildConfig.E4C_HISTORY && action != E4CAction.OPEN) return;
        // Pause on the UI thread *before* performing any worker-side allocation
        // or opening a new session. Backgrounding while switching is safe.
        if (loaded && !sessionOwner.pause(hostToken,"exit")) {
            e4Update(new E4JourneyStatus(E4JourneyStatus.State.RECOVERY_REQUIRED,
                    e4GameName(gameId), 0, 0, "Game did not pause safely; switching blocked"));
            return;
        }
        e4Switching = true;
        e4CAction = action;
        e4CRequestedBranch = branch;
        e4CRequestedBackup = backupId;
        message("Checking the current game's save before opening " + label + "…");
        new Thread(() -> {
            try {
                byte[] bytes = readE4Asset(label);
                openRomBytes(bytes);
            } catch (IOException failure) {
                e4Update(new E4JourneyStatus(E4JourneyStatus.State.NOT_COMMITTED,
                        label, 0, 0, "New game could not open; previous saved data is preserved"));
            } finally {
                e4Switching = false;
                if (e4Destroyed && hostToken != null) {
                    if (!sessionOwner.closeHost(hostToken))
                        android.util.Log.e("PlumpE4A", "E4A owner close unresolved after Activity destruction");
                }
            }
        }, "Plump-E4-storage-worker").start();
    }

    /** Small, test-package-only entry point; the real DS controls/screens stay unchanged. */
    private void openE4CHistoryMenu() {
        if (!BuildConfig.E4C_HISTORY || e4Destroyed || e4Switching || e4Active == null ||
                !loaded || gameId == null) {
            message("Open a licensed DS game before managing its native SD history");
            return;
        }
        String rom = gameId;
        if (BuildConfig.E4H_PROVISIONING && E4HProvisioning.INPUT_SHA.equals(rom)) {
            message("The no-write provisioning fixture has no player-save history to manage.");
            return;
        }
        String label = E3DiagnosticFatRecord.ROM_SHA256.equals(rom) ? "alpha" : "beta";
        String branch = e4Active.branchId;
        new android.app.AlertDialog.Builder(this).setTitle("Local DS save history — " + e4GameName(rom))
                .setItems(BuildConfig.E4D_PORTABLE ? new String[]{
                        "Fork from verified canonical save",
                        "Export native SD backup to local SAF file",
                        "Restore an app-private backup into a NEW branch",
                        "Open an existing saved branch",
                        "Return to canonical save",
                        "Check incompatible other-game restore",
                        "Inspect retention (no deletion)"
                } : new String[]{
                        "Fork from verified canonical save",
                        "Back up this native SD generation",
                        "Restore a backup into a NEW branch",
                        "Open an existing saved branch",
                        "Return to canonical save",
                        "Check incompatible other-game restore",
                        "Inspect retention (no deletion)"
                }, (dialog, selected) -> {
                    if (selected == 0) openE4Fixture(label, E4CAction.FORK_CANONICAL, "canonical", null);
                    else if (selected == 1) openE4Fixture(label, E4CAction.EXPORT, branch, null);
                    else if (selected == 2) chooseE4CBackup(rom, label, false);
                    else if (selected == 3) chooseE4CBranch(rom, label);
                    else if (selected == 4) openE4Fixture(label, E4CAction.OPEN, "canonical", null);
                    else if (selected == 5) chooseE4CBackup(rom, label, true);
                    else if (selected == 6) {
                        new Thread(() -> {
                            try {
                                VirtualSdRetentionPlanner.Plan plan = e4Bridge.retentionDryRun(rom);
                                E4JourneyEvidence.record(this, "RETENTION_DRY_RUN branches=" +
                                        plan.branches + " generations=" + plan.generations +
                                        " dependencies=" + plan.parents + " unknown=" +
                                        plan.unresolvedDependencies + " busy=" + plan.busy +
                                        " deletions=" + plan.deletions);
                                message("Retention inspection: " + plan.generations +
                                        " protected generations. Automatic deletion disabled.");
                            } catch (IOException failure) {
                                message("Retention inspection unavailable; no history deleted");
                            }
                        }, "Plump-E4C-retention-inspection").start();
                    }
                }).show();
    }

    private void launchE4DExportPicker(String rom, String backupId) {
        if (!BuildConfig.E4D_PORTABLE || e4Destroyed ||
                e4DPendingBackupId != null) return;
        e4DPendingBackupId = backupId;
        e4DPendingBackupRom = rom;
        Intent picker = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType("application/zip");
        picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION |
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        picker.putExtra(Intent.EXTRA_TITLE, "Plump-E4D-" +
                e4GameName(rom) + "-" + backupId + ".zip");
        startActivityForResult(picker, REQUEST_SAF_EXPORT);
    }

    private void chooseE4DImport(String rom) {
        if (!BuildConfig.E4D_PORTABLE || e4Destroyed || e4Switching ||
                loaded || e4Active != null) {
            message("Close the current game before importing a separate native-SD history");
            return;
        }
        e4DImportRom = rom;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType("application/zip");
        picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(picker, REQUEST_SAF_IMPORT);
    }

    private void runE4DExport(String rom, String backupId, Uri selected) {
        if (e4Switching || e4Bridge == null || e4Destroyed) return;
        e4Switching = true;
        message("Streaming native SD to selected document and verifying provider readback…");
        new Thread(() -> {
            try {
                VirtualSdPortableBackup.Export exported =
                        e4Bridge.exportToSelectedDocument(rom, backupId, selected);
                if (exported.status == VirtualSdPortableBackup.Readback.VERIFIED_AFTER_CLEAN_WRITE)
                    message("Local SAF backup verified by reopening provider; power-loss durability is unproven");
                else
                    message("SAF document reads back correctly, but provider write reported an error; " +
                            "do not treat this as a confirmed durable backup");
            } catch (IOException | RuntimeException failure) {
                E4JourneyEvidence.record(this, "SAF_EXPORT_NOT_VERIFIED reason=" +
                        failure.getClass().getSimpleName());
                message("SAF backup is NOT verified. No success claimed; inspect the selected document");
            } finally {
                e4Switching = false;
            }
        }, "Plump-E4D-SAF-export").start();
    }

    private void runE4DImport(String rom, Uri selected) {
        if (e4Switching || e4Bridge == null || e4Destroyed || loaded || e4Active != null) {
            message("Import blocked by an active game or storage operation");
            return;
        }
        e4Switching = true;
        message("Validating selected portable document into isolated private staging…");
        new Thread(() -> {
            String branch = null;
            try {
                branch = e4Bridge.importSelectedDocumentAsNewBranch(rom, selected);
            } catch (IOException | RuntimeException failure) {
                E4JourneyEvidence.record(this, "SAF_IMPORT_REJECTED game=" + e4GameName(rom) +
                        " reason=" + failure.getClass().getSimpleName());
                message("Import rejected or incomplete. Canonical and existing branches were not replaced");
            } finally {
                e4Switching = false;
            }
            if (branch != null) {
                String provenBranch = branch;
                runOnUiThread(() -> {
                    if (!e4Destroyed && !loaded && e4Bridge != null) {
                        message("Portable backup verified; opening separate recovered native-SD branch…");
                        openE4Fixture(E3DiagnosticFatRecord.ROM_SHA256.equals(rom) ? "alpha" : "beta",
                                E4CAction.OPEN, provenBranch, null);
                    }
                });
            }
        }, "Plump-E4D-SAF-import").start();
    }

    private void chooseE4CBackup(String rom, String label, boolean incompatibleCheck) {
        new Thread(() -> {
            try {
                java.util.List<String> backups = e4Bridge.backupIds(rom);
                runOnUiThread(() -> {
                    if (e4Destroyed || !rom.equals(gameId)) return;
                    if (backups.isEmpty()) {
                        message("No fully verified local DS backups exist yet");
                        return;
                    }
                    String[] choices = backups.toArray(new String[0]);
                    new android.app.AlertDialog.Builder(this)
                            .setTitle(incompatibleCheck ? "Test wrong-game backup rejection" :
                                    "Restore to an independent branch")
                            .setItems(choices, (dialog, index) -> {
                                if (!incompatibleCheck) {
                                    new android.app.AlertDialog.Builder(this)
                                            .setTitle("Preserve canonical progress")
                                            .setMessage("Restore the selected verified native SD image into a NEW " +
                                                    "branch. Canonical and the original branch remain unchanged.")
                                            .setNegativeButton("Cancel", null)
                                            .setPositiveButton("Restore separately",
                                                    (confirmed, button) -> openE4Fixture(label,
                                                            E4CAction.RESTORE, "canonical", choices[index]))
                                            .show();
                                } else {
                                    new Thread(() -> {
                                        try {
                                            if (e4Bridge.rejectOtherRomBackup(rom, choices[index]))
                                                message("Wrong-game backup correctly rejected; no storage changed");
                                        } catch (IOException failure) {
                                            message("Incompatible backup check failed closed");
                                        }
                                    }, "Plump-E4C-incompatibility-test").start();
                                }
                            }).show();
                });
            } catch (IOException failure) {
                message("Backup verification failed; no restore attempted");
            }
        }, "Plump-E4C-backup-list").start();
    }

    private void chooseE4CBranch(String rom, String label) {
        new Thread(() -> {
            try {
                java.util.List<String> branches = e4Bridge.branchIds(rom);
                runOnUiThread(() -> {
                    if (e4Destroyed || !rom.equals(gameId)) return;
                    if (branches.isEmpty()) { message("No saved native-SD branches yet"); return; }
                    new android.app.AlertDialog.Builder(this).setTitle("Open separate DS branch")
                            .setItems(branches.toArray(new String[0]), (dialog, index) ->
                                    openE4Fixture(label, E4CAction.OPEN, branches.get(index), null))
                            .show();
                });
            } catch (IOException failure) {
                message("Branch list could not be verified; existing history preserved");
            }
        }, "Plump-E4C-branch-list").start();
    }

    private void closeE4Game() {
        if(BuildConfig.E4M_RUNTIME && automaticQueued.get() && e4Switching) {
            queuedRuntimeClose=true;stopForLifecycle();return;
        }
        if (!BuildConfig.E4B_JOURNEY || e4Destroyed || e4Switching || runtimePrompt || runtimeRead!=null || hostToken == null) return;
        boolean asyncCartridge=BuildConfig.E4M_RUNTIME && supportsCoherentCheckpoint();
        if (loaded && !asyncCartridge && !sessionOwner.pause(hostToken)) {
            e4Update(new E4JourneyStatus(E4JourneyStatus.State.RECOVERY_REQUIRED,
                    e4GameName(gameId), 0, 0, "Cannot close until running frames stop"));
            return;
        }
        e4Switching = true;
        if(asyncCartridge)stopForLifecycle();
        new Thread(() -> {
            boolean closed = (!asyncCartridge || sessionOwner.pause(hostToken,"exit")) && sessionOwner.closeHost(hostToken);
            if (closed) {
                android.util.Log.i("PlumpE4B", "E4B_SAVE_AND_CLOSE_SUCCESS");
                E4JourneyEvidence.record(this, "SAVE_AND_CLOSE success=true");
                hostToken = null;
                runOnUiThread(() -> { if (!e4Destroyed) finish(); });
            } else {
                android.util.Log.e("PlumpE4B", "E4B_CLOSE_BLOCKED; native or storage owner unresolved");
                E4JourneyEvidence.record(this, "SAVE_AND_CLOSE success=false");
                if (e4Active==null || (!BuildConfig.E4L_GENERAL && !e4Active.canRetryPublication()))
                    e4Update(new E4JourneyStatus(E4JourneyStatus.State.RECOVERY_REQUIRED,
                            e4GameName(gameId), 0, 0, "Save or close did not complete. No game switch allowed"));
            }
            if(BuildConfig.E4M_RUNTIME)runOnUiThread(()->{
                e4Switching=false;
                if(e4Destroyed)maybeRetireRuntimeHost();
            });
            else e4Switching = false;
        }, "Plump-E4B-close-worker").start();
    }

    private static String e4GameName(String romSha) {
        if(BuildConfig.E4M_RUNTIME)return romSha==null?"DS":"DS "+romSha.substring(0,8);
        if(BuildConfig.E4L_GENERAL) {
            E4LFixtureCatalog.Entry entry=E4LFixtureCatalog.bySha(romSha);
            return entry==null?"DS":entry.label;
        }
        if (BuildConfig.E4H_PROVISIONING && E4HProvisioning.INPUT_SHA.equals(romSha)) return "Input";
        if (E3DiagnosticFatRecord.ROM_SHA256.equals(romSha)) return "Alpha";
        if (E3DiagnosticFatRecord.BETA_ROM_SHA256.equals(romSha)) return "Beta";
        return "DS";
    }

    private static String e4GameLabel(String romSha, String branchId) {
        String name = e4GameName(romSha);
        if ("canonical".equals(branchId)) return name + " · canonical";
        return name + " · branch " + (branchId == null || branchId.length() < 8 ?
                "unknown" : branchId.substring(0, 8));
    }

    private void e4PromptColdRecovery(String label) {
        if (e4Destroyed) return;
        if (!BuildConfig.E4B_JOURNEY || (BuildConfig.E4L_GENERAL &&
                E4LFixtureCatalog.byLabel(label)!=null && !E4LFixtureCatalog.byLabel(label).sd())) {
            openE4Fixture(label); return;
        }
        String romSha = e4FixtureSha(label);
        SessionReceiptStore.ReadResult previous = sessionOwner.readReceipt(
                EmulatorSessionOwner.Console.DS, romSha);
        if (!previous.corrupt && previous.state != SessionReceiptStore.State.RUNNING &&
                previous.state != SessionReceiptStore.State.PAUSED) {
            openE4Fixture(label);
            return;
        }
        e4Update(new E4JourneyStatus(E4JourneyStatus.State.RECOVERY_REQUIRED,
                e4GameName(romSha), 0, 0,
                "Prior gameplay ended without a confirmed SD close; choose last verified save"));
        new android.app.AlertDialog.Builder(this).setTitle("Recover DS progress?")
                .setMessage("The previous session ended without confirming its latest changes. " +
                        "You can open the last verified saved generation. Any newer unsaved " +
                        "changes will not be restored. Existing history is preserved.")
                .setPositiveButton("Open verified save", (dialog, choice) -> {
                    android.util.Log.i("PlumpE4B", "E4B_COLD_RECOVERY_CHOICE game=" + e4GameName(romSha));
                    E4JourneyEvidence.record(this, "RECOVERY_CHOICE verified-only game=" + e4GameName(romSha));
                    openE4Fixture(label);
                })
                .setNegativeButton("Not now", (dialog, choice) ->
                        message("Recovery deferred. No virtual SD image has been opened."))
                .setCancelable(false).show();
    }

    private byte[] readE4Asset(String label) throws IOException {
        String asset = BuildConfig.E4L_GENERAL ? E4LFixtureCatalog.byLabel(label).asset() :
                "input".equals(label) && BuildConfig.E4H_PROVISIONING ? "e4h-input.nds" :
                "alpha".equals(label) ? "e4-dldi-alpha.nds" : "e4-dldi-beta.nds";
        String expected = e4FixtureSha(label);
        try (InputStream input = getAssets().open(asset)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            for (int n; (n = input.read(chunk)) != -1;) {
                if (out.size() > 512 * 1024 - n)
                    throw new IOException("E4A fixture exceeds the pinned CC0 size limit");
                out.write(chunk, 0, n);
            }
            byte[] rom = out.toByteArray();
            if (!expected.equals(identity(rom))) throw new IOException("CC0 fixture ROM SHA-256 mismatch");
            return rom;
        }
    }

    private static String e4FixtureSha(String label) {
        if(BuildConfig.E4L_GENERAL) {
            E4LFixtureCatalog.Entry entry=E4LFixtureCatalog.byLabel(label);
            return entry==null?null:entry.sha;
        }
        if (BuildConfig.E4H_PROVISIONING && "input".equals(label)) return E4HProvisioning.INPUT_SHA;
        return "beta".equals(label) ? E3DiagnosticFatRecord.BETA_ROM_SHA256 :
                E3DiagnosticFatRecord.ROM_SHA256;
    }

    private void openRomBytes(byte[] bytes) { openRomBytes(bytes,null); }
    private void openRomBytes(byte[] bytes,E4MAdmission runtime) { openRomBytes(bytes,runtime,false); }
    private void openRomBytes(byte[] bytes,E4MAdmission runtime,boolean recoverCanonical) {
        DsCartridgeFamily family = DsCartridgeFamily.inspect(bytes);
        if (!family.permitsDsRoute()) {
            message(family.refusal());
            return;
        }
        String identity = identity(bytes);
        if(BuildConfig.E4M_RUNTIME && (runtime==null || !identity.equals(runtime.sha))) {
            message("Runtime ROM admission missing or mismatched");return;
        }
        final E4LFixtureCatalog.Entry general=BuildConfig.E4L_GENERAL && !BuildConfig.E4M_RUNTIME?E4LFixtureCatalog.bySha(identity):null;
        if(BuildConfig.E4L_GENERAL && !BuildConfig.E4M_RUNTIME && (general==null || E4LNativeStorage.inspect(bytes)!=general.mode)) {
            message("E4L rejected unknown licensed ROM or storage mode");
            return;
        }
        final boolean sd=BuildConfig.E4_SLICE && (BuildConfig.E4M_RUNTIME ? runtime.sd() : (!BuildConfig.E4L_GENERAL || general.sd()));
        if (BuildConfig.E4_SLICE && !BuildConfig.E4L_GENERAL &&
                !E3DiagnosticFatRecord.ROM_SHA256.equals(identity) &&
                !E3DiagnosticFatRecord.BETA_ROM_SHA256.equals(identity) &&
                !(BuildConfig.E4H_PROVISIONING && E4HProvisioning.INPUT_SHA.equals(identity))) {
            message("E4A rejected a game outside the pinned CC0 identities");
            return;
        }
        final GameSaveStore.Recovery[] recovery = new GameSaveStore.Recovery[1];
        final ActiveTimelineStore.Resolution[] timeline = new ActiveTimelineStore.Resolution[1];
        final CheckpointStore.Identity[] pinnedIdentity = new CheckpointStore.Identity[1];
        EmulatorSessionOwner.OpenResult opened = sessionOwner.open(hostToken, identity,
                new EmulatorSessionOwner.GameLoader() {
                    @Override public String replacementBlocker() {
                        // Experimental disk/recovery routes have their own admission contracts.
                        if (BuildConfig.E4_SLICE) return null;
                        if (activeIdentity == null || !activeIdentity.romSha256.equals(gameId))
                            return "Current DS core identity is unavailable; current game kept";
                        try {
                            // Use the API actually observed on the running core, not a guessed version.
                            CheckpointStore.Identity incoming = PinnedCheckpointIdentity.ds(
                                    DsActivity.this, identity, activeIdentity.libretroApi);
                            return timelineStore.dsReplacementBlocker(incoming, saveStore, branchStore,
                                    checkpointStore, sessionReceipts);
                        } catch (IOException unavailable) {
                            return "Installed DS core identity is unavailable; current game kept";
                        }
                    }
                    @Override public String loadAndRestore() {
                        if (sd) return loadE4Game(bytes, identity,runtime);
                        if (BuildConfig.E4L_GENERAL) {
                            try {
                                return e4Bridge.ownership().run(VirtualSdGenerationStore.NO_CANCELLATION,()->{
                                    if(BuildConfig.E4M_RUNTIME)
                                        E4MAdmission.requireRoute(getFilesDir().getCanonicalFile().toPath(),identity,false);
                                    e4Bridge.ownership().require(8L*1024*1024);return loadPlain();
                                });
                            } catch(IOException e) { return "E4L no-SD load refused: "+e.getMessage(); }
                        }
                        return loadPlain();
                    }
                    private String loadPlain() {
                        try {
                            pinnedIdentity[0] = BuildConfig.E4L_GENERAL ?
                                    new CheckpointStore.Identity("ds",identity,"melonds-libretro-ds",
                                        PinnedCheckpointIdentity.MELONDS_CORE_REVISION,PinnedCheckpointIdentity.MELONDS_FRONTEND_REVISION,
                                        PinnedCheckpointIdentity.verifyInstalledBinary(new File(getApplicationInfo().nativeLibraryDir,
                                            "libmelondsds_libretro.so"),BuildConfig.E4_CORE_SHA256,"melonds-libretro-ds"),
                                        android.os.Build.SUPPORTED_ABIS[0],NativeDs.serializerApiVersion()) :
                                    PinnedCheckpointIdentity.ds(DsActivity.this, identity,NativeDs.serializerApiVersion());
                        } catch (IOException failure) {
                            return "Pinned DS identity is unavailable; saved histories were preserved";
                        }
                        timeline[0] = recoverCanonical
                                ? timelineStore.resolveExisting(pinnedIdentity[0], saveStore, branchStore)
                                : timelineStore.resolveCold(true, pinnedIdentity[0], saveStore, branchStore,
                                        checkpointStore, sessionReceipts);
                        if (!timeline[0].mayLoad()) {
                            if (timeline[0].classification == ActiveTimelineStore.Classification.CORE_BUILD_REVIEW_REQUIRED)
                                return timeline[0].detail;
                            if(BuildConfig.E4M_RUNTIME && runtime.mode==E4MAdmission.CARTRIDGE && !recoverCanonical)
                                runtimeRecoveryOffer=new RuntimeResume(bytes,runtime,true);
                            if(!BuildConfig.E4M_RUNTIME || runtime.mode!=E4MAdmission.CARTRIDGE || !recoverCanonical)
                                return "Timeline recovery requires an explicit choice: " + timeline[0].detail;
                        }
                        boolean explicitRecovery=BuildConfig.E4M_RUNTIME && recoverCanonical && !timeline[0].mayLoad();
                        GameSaveStore.Recovery recoveryTarget = null;
                        if (explicitRecovery) {
                            try { recoveryTarget = timelineStore.inspectCanonicalRecovery(pinnedIdentity[0], saveStore); }
                            catch (IOException refused) { return "Canonical recovery refused: " + refused.getMessage(); }
                        }
                        if(BuildConfig.E4L_GENERAL && timeline[0].branch!=null &&
                                (!BuildConfig.E4M_RUNTIME || runtime.mode!=E4MAdmission.CARTRIDGE))
                            return "Non-cartridge historical timelines unsupported";
                        activeIdentity = pinnedIdentity[0];
                        activeBranch = explicitRecovery?null:timeline[0].branch;
                        activeSaveStore = activeBranch == null ? saveStore : activeBranch.saves;
                        String initError = initializeForTimeline(activeBranch);
                        if (initError != null) return "DS core could not open selected timeline storage: " + initError;
                        String issue = NativeDs.load(bytes);
                        if (issue != null) return "DS ROM rejected: " + issue;
                        nativeGameLoaded = true;
                        if(BuildConfig.E4L_GENERAL && NativeDs.saveSize()!=(BuildConfig.E4M_RUNTIME?runtime.sram:general.sramBytes))
                            return "Native cartridge region differs from verified route";
                        if(explicitRecovery) {
                            GameSaveStore.Recovery latest=recoveryTarget;
                            if(latest.status!=GameSaveStore.Status.AVAILABLE || latest.warning!=null ||
                                    saveStore.hasUnsafePaths(identity) || latest.bytes==null ||
                                    NativeDs.restore(latest.bytes)!=null || !Arrays.equals(latest.bytes,NativeDs.snapshot()))
                                return "Verified canonical native recovery unavailable";
                            try {
                                if(!timelineStore.recoverCanonical(pinnedIdentity[0],saveStore).committed)
                                    return "Canonical recovery publication unresolved";
                            } catch(IOException failure) {return "Canonical recovery publication refused";}
                            timeline[0]=timelineStore.resolveExisting(pinnedIdentity[0],saveStore,branchStore);
                            if(!timeline[0].mayLoad() || timeline[0].branch!=null)
                                return "Canonical recovery readback unresolved";
                            E4JourneyEvidence.record(DsActivity.this,"E4P_EXPLICIT_COLD_CANONICAL_RECOVERY generation="+timeline[0].nativeGeneration);
                        }
                        recovery[0] = new GameSaveStore.Recovery(timeline[0].nativeSave,
                                timeline[0].detail, timeline[0].nativeGeneration,
                                timeline[0].nativeSave == null ? GameSaveStore.Status.UNKNOWN : GameSaveStore.Status.AVAILABLE);
                        if (timeline[0].nativeSave != null) {
                            String restoreError = NativeDs.restore(timeline[0].nativeSave);
                            byte[] checked = restoreError == null ? NativeDs.snapshot() : null;
                            if (restoreError != null || checked == null || !Arrays.equals(timeline[0].nativeSave, checked))
                                return "DS save preserved; core restore validation failed";
                            android.util.Log.i("PlumpDS", "DS cartridge save restored and byte-verified: generation=" +
                                    timeline[0].nativeGeneration);
                        }
                        if(BuildConfig.E4L_GENERAL)
                            E4JourneyEvidence.record(DsActivity.this,"E4L_PLAIN_ACTIVE rom="+identity+" sramBytes="+NativeDs.saveSize()+
                                    " restored="+(timeline[0].nativeSave!=null)+" generation="+timeline[0].nativeGeneration+
                                    (BuildConfig.E4M_RUNTIME?" branch="+(activeBranch==null?"canonical":activeBranch.id):""));
                        loaded = true;
                        // The production reader hands off a private array; JNI only reads it.
                        activeRom = "production".equals(BuildConfig.FLAVOR) || BuildConfig.E4M_RUNTIME ? bytes : bytes.clone();
                        activeRuntime=runtime;
                        gameId = identity;
                        frames = 0;
                        userPaused = explicitRecovery;
                        return null;
                    }

                    @Override public void discardFailedLoad() {
                        if (BuildConfig.E4_SLICE && e4Active != null) {
                            try {
                                if (coreReady) retireCoreWithoutSave();
                                e4Active.abortUnloaded();
                                e4Active = null;
                            } catch (IOException failure) {
                                throw new IllegalStateException("E4A failed-load quarantine unresolved", failure);
                            }
                        }
                        if (nativeGameLoaded) NativeDs.unload();
                        nativeGameLoaded = loaded = false;
                        gameId = null;
                        activeRom = null;
                        activeRuntime=null;
                        activeBranch = null;
                        activeIdentity = null;
                        activeSaveStore = saveStore;
                        frames = 0;
                    }

                    @Override public String selectedBranchId() {
                        if (BuildConfig.E4C_HISTORY && e4Active != null &&
                                !"canonical".equals(e4Active.branchId))
                            return e4Active.branchId;
                        return timeline[0] == null || timeline[0].branch == null ? null : timeline[0].branch.id;
                    }
                });
        if (!opened.opened) {
            if ("production".equals(BuildConfig.FLAVOR) && opened.awaitingPauseReceipt) {
                userPaused = true;
                pauseButton.setText(R.string.pause_retry);
                message("Game loaded, but its pause record could not be verified. Tap Retry before playing.");
                return;
            }
            if(BuildConfig.E4L_GENERAL)
                E4JourneyEvidence.record(this,"E4L_OPEN_REJECTED "+(opened.error==null?"unknown":opened.error));
            if (BuildConfig.E4_SLICE) {
                // Do not erase a concrete terminal failure disposition reported
                // by finalizeStorageBeforeUnload with a generic load error.
                if (e4Status.state != E4JourneyStatus.State.RECOVERY_REQUIRED &&
                        e4Status.state != E4JourneyStatus.State.CLEANUP_UNRESOLVED) {
                    E4JourneyStatus.State state = opened.error != null &&
                            (opened.error.contains("unresolved") || opened.error.contains("pending") ||
                             opened.error.contains("reconciliation") ||
                             opened.error.contains("authority")) ?
                            E4JourneyStatus.State.RECOVERY_REQUIRED :
                            E4JourneyStatus.State.NOT_COMMITTED;
                    e4Update(new E4JourneyStatus(state, e4GameName(identity), 0, 0,
                            opened.error != null && opened.error.startsWith("NOT_COMMITTED") ?
                            "New game was refused before its storage allocation" :
                            "A game could not open; last committed progress is still protected"));
                }
            } else message("DS ROM/session open failed: " + opened.error);
            return;
        }
        if (BuildConfig.E4_SLICE) runOnUiThread(() -> {
            if (!e4Destroyed) pauseButton.setText(userPaused?"Resume":"Pause");
        });
        else pauseButton.setText("Pause");
        if (sd) {
            E4SdBridge.Prepared active = e4Active;
            if (active != null) {
                String game = e4GameName(active.romSha);
                e4Update(new E4JourneyStatus(active.previous.sequence > 1 || active.oldCounter > 0 ?
                        E4JourneyStatus.State.COLD_RECOVERED : E4JourneyStatus.State.UNSAVED,
                        BuildConfig.E4C_HISTORY ? e4GameLabel(active.romSha, active.branchId) : game,
                        active.previous.sequence, active.oldCounter, null));
                if (BuildConfig.E4B_JOURNEY)
                    android.util.Log.i("PlumpE4B", "E4B_COLD_READBACK game=" + game +
                            " seq=" + active.previous.sequence + " counter=" + active.oldCounter +
                            " sha256=" + active.previous.imageSha256);
            }
            if (!BuildConfig.E4M_RUNTIME && foreground && !sessionOwner.resume(hostToken))
                e4Update(new E4JourneyStatus(E4JourneyStatus.State.RECOVERY_REQUIRED,
                        e4GameName(identity), 0, 0, "Run could not resume after storage check"));
            if (BuildConfig.E4D_PORTABLE && e4DPendingBackupId != null) {
                String backupId = e4DPendingBackupId;
                String backupRom = e4DPendingBackupRom;
                // The source private backup is fully verified before SAF
                // selection; the provider file is never called durable yet.
                runOnUiThread(() -> {
                    if (!e4Destroyed) {
                        e4DPendingBackupId = null;
                        launchE4DExportPicker(backupRom, backupId);
                    }
                });
            }
            return;
        }
        GameSaveStore.Recovery prior = recovery[0];
        String ready = prior.warning != null ? prior.warning :
                (NativeDs.saveSize() == 0 ? "DS loaded — no cartridge save region; virtual SD is disabled" :
                        NativeDs.saveSize() > 1024 * 1024 ?
                        "DS loaded — unsupported cartridge-save size; do not rely on saving" :
                        "DS loaded — native cartridge save active");
        if (timeline[0].classification == ActiveTimelineStore.Classification.BRANCH_NATIVE_ONLY)
            ready = "DS historical branch native save restored and verified — exact machine resume unavailable";
        else if (timeline[0].potentialExactStateAvailable())
            ready = "DS branch native save restored; a matching state exists but was not auto-loaded";
        if (opened.previousReceipt.corrupt)
            ready += " — prior session receipt is corrupt; no frame resume";
        else if (opened.previousReceipt.state == SessionReceiptStore.State.RUNNING)
            ready += " — last receipt says RUNNING; no frame resume";
        message(ready);
        if (!BuildConfig.E4M_RUNTIME && foreground && !sessionOwner.resume(hostToken))
            message("DS loaded, but run start is blocked by an unresolved session transition");
    }

    private String loadE4Game(byte[] bytes, String romSha,E4MAdmission runtime) {
        if (!BuildConfig.E4_SLICE || e4Bridge == null || !e4Switching ||
                !E4SdBridge.allowlistedRuntime(getPackageName()))
            return "E4 package gate failed";
        try {
            if (BuildConfig.E4B_JOURNEY && e4DenyBetaOnce &&
                    E3DiagnosticFatRecord.BETA_ROM_SHA256.equals(romSha)) {
                e4DenyBetaOnce = false;
                android.util.Log.w("PlumpE4B", "E4B_BETA_ALLOCATION_REFUSED_ONCE: no new image created");
                E4JourneyEvidence.record(this, "BETA_ALLOCATION_REFUSED_ONCE no-new-image");
                return "NOT_COMMITTED: bounded simulated Beta capacity denial; last verified game preserved";
            }
            if (BuildConfig.E4C_HISTORY) {
                String branch = e4CRequestedBranch;
                if (e4CAction == E4CAction.FORK_CANONICAL)
                    branch = e4Bridge.forkCanonical(romSha);
                else if (e4CAction == E4CAction.RESTORE)
                    branch = e4Bridge.restoreAsNewBranch(romSha, e4CRequestedBackup);
                else if (e4CAction == E4CAction.EXPORT) {
                    VirtualSdBackupStore.Snapshot backup = e4Bridge.export(romSha, branch);
                    android.util.Log.i("PlumpE4C", "E4C_VERIFIED_BACKUP " + backup.id);
                    if (BuildConfig.E4D_PORTABLE) {
                        e4DPendingBackupId = backup.id;
                        e4DPendingBackupRom = romSha;
                    }
                }
                e4Active = BuildConfig.E4H_PROVISIONING ?
                        e4Bridge.prepare(romSha, branch, bytes, this::provisionE4hNative,
                                new VirtualSdGenerationStore.TransactionControl() {
                                    @Override public void checkCancellation() throws IOException {
                                        if (e4Destroyed || Thread.currentThread().isInterrupted())
                                            throw new IOException("E4H provisioning canceled before HEAD publication");
                                    }
                                    @Override public boolean authorizePublication(String id) {
                                        return !e4Destroyed && !Thread.currentThread().isInterrupted();
                                    }
                                    @Override public void publicationResolved(String id,
                                            VirtualSdGenerationStore.Outcome outcome) { }
                                },runtime) : e4Bridge.prepare(romSha, branch);
            } else e4Active = e4Bridge.prepare(romSha);
            // Reuse the normal two-screen renderer/audio/touch host, but only
            // mount the new immutable-store working image in the E3F core.
            retireCoreWithoutSave();
            String issue = NativeDs.initializeE3(systemDirectory.getAbsolutePath(),
                    e4Active.working.saveDirectory.toString());
            if (issue != null) return "E4A core initialization refused: " + issue;
            coreReady = true;
            reattachSurfaces();
            long nativeLoadStartNs = BuildConfig.E4G_INJECTION_CANDIDATE ?
                    android.os.SystemClock.elapsedRealtimeNanos() : 0;
            issue = NativeDs.load(bytes);
            if (BuildConfig.E4G_INJECTION_CANDIDATE) {
                long loadMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                        android.os.SystemClock.elapsedRealtimeNanos() - nativeLoadStartNs);
                // This times Java→JNI native load including any ROM comparison;
                // it is NOT an isolated C++ comparison measurement or cold
                // frame latency. Device measurement remains required.
                android.util.Log.i("PlumpE4G", "E4G_NATIVE_LOAD_ELAPSED_MS=" + loadMs +
                        " romBytes=" + bytes.length + " priorSeq=" +
                        e4Active.previous.sequence + " issue=" + (issue != null));
                E4JourneyEvidence.record(this, "E4G_NATIVE_LOAD_ELAPSED_MS=" + loadMs +
                        " romBytes=" + bytes.length + " priorSeq=" +
                        e4Active.previous.sequence + " issue=" + (issue != null));
            }
            if (issue != null) return "E4A pinned homebrew refused: " + issue;
            nativeGameLoaded = true;
            if(BuildConfig.E4M_RUNTIME && NativeDs.saveSize()!=0)
                return "Combined cartridge and SD authority unsupported";
            activeRuntime=runtime;
            activeIdentity = new CheckpointStore.Identity("ds", romSha, "melondsds-libretro",
                    "16f127dbb587a73371827ce79689c5d237c4b59b",
                    "f394adbacb5722ee97c1b37c8064da9a25818310",
                    BuildConfig.E4_CORE_SHA256, android.os.Build.SUPPORTED_ABIS[0], 1);
            activeBranch = null;
            activeSaveStore = saveStore;
            activeRom = BuildConfig.E4M_RUNTIME ? bytes : bytes.clone();
            gameId = romSha;
            loaded = true;
            frames = 0;
            userPaused = false;
            android.util.Log.i("PlumpE4A", "E4A_REAL_CORE_LOADED rom=" +
                    e4GameName(romSha) +
                    " priorSeq=" + e4Active.previous.sequence + " priorCounter=" + e4Active.oldCounter);
            return null;
        } catch (IOException | RuntimeException failure) {
            return "E4A working image unavailable: " + failure.getMessage();
        }
    }

    private long[] provisionE4hNative(java.nio.file.Path stage, byte[] bytes) throws IOException {
        // Called only within the exclusive session-owner load transition.
        // No surface is attached and no frame loop is started on this core.
        retireCoreWithoutSave();
        String issue = NativeDs.initializeE3(systemDirectory.getAbsolutePath(), stage.toString());
        if (issue != null) throw new IOException("E4H detached core initialization failed");
        coreReady = true;
        try {
            return NativeDs.provisionE4h(bytes);
        } finally {
            retireCoreWithoutSave();
        }
    }

    private VirtualSdGenerationStore.Outcome commitE4BeforeUnload() throws IOException {
        E4SdBridge.Prepared active = e4Active;
        if (active == null || !nativeGameLoaded || !coreReady)
            throw new IOException("RECOVERY_REQUIRED: native DS image has no owned core session");
        // EmulatorSessionOwner has already quiesced both real frame/audio loops;
        // NativeDs.closeE3Dldi holds the JNI core mutex and returns native close evidence.
        long[] fields=active.captureNativeClose(()->{
            long[] raw = NativeDs.closeE3Dldi();
            if (raw == null || raw.length != 22)
                throw new IOException("RECOVERY_REQUIRED: native DLDI close did not return its receipt");
            if (BuildConfig.E4E_CLEAN_FINALIZE)
                E4JourneyEvidence.record(this, "NATIVE_CLOSE_RECEIPT state=" + raw[1] +
                        " fatResult=" + raw[4] + " writeCalls=" + raw[11] +
                        " sectorsWritten=" + raw[7] + " writeErrors=" + raw[9] +
                        " dirty=" + raw[16] + " flushAttempted=" + raw[17] +
                        " flushSucceeded=" + raw[18] + " closeAttempted=" +
                        raw[19] + " closeSucceeded=" + raw[20] +
                        " returned=" + raw[21]);
            if (BuildConfig.E4E_CLEAN_FINALIZE && e4ERejectNextClose) {
                e4ERejectNextClose = false;
                raw = raw.clone();
                // Simulated failure in the Java receipt only; no image mutation.
                raw[9]++;
                E4JourneyEvidence.record(this, "SIMULATED_CLOSE_RECEIPT_REJECTED writeFailures=1");
            }
            return raw.clone();
        });
        E4SdBridge.Prepared.Finalized result = active.finishAfterNativeClose();
        if ((result.outcome != VirtualSdGenerationStore.Outcome.COMMITTED &&
                result.outcome != VirtualSdGenerationStore.Outcome.UNCHANGED) ||
                !result.cleanupResolved || result.generation == null)
            throw new E4CommitFailure(result.outcome, result.cleanupResolved,
                    "Native close and durable generation publication were not both confirmed",
                    result.failure);
        if(active.generalProof!=null) {
            e4LastOutcome=result.outcome.name()+" "+e4GameName(active.romSha)+" seq="+result.generation.sequence;
            E4JourneyEvidence.record(this,"E4L_"+result.outcome.name()+" rom="+active.romSha+
                    " seq="+result.generation.sequence+" writes="+fields[11]+" sectors="+fields[7]+
                    " sha256="+result.generation.imageSha256);
            e4Update(new E4JourneyStatus(result.outcome==VirtualSdGenerationStore.Outcome.COMMITTED?
                    E4JourneyStatus.State.COMMITTED:E4JourneyStatus.State.UNCHANGED,
                    e4GameLabel(active.romSha,active.branchId),result.generation.sequence,-1,null));
            e4Active=null;
            return result.outcome;
        }
        if (result.outcome == VirtualSdGenerationStore.Outcome.UNCHANGED) {
            e4LastOutcome = "UNCHANGED " +
                    e4GameName(active.romSha) +
                    " seq=" + result.generation.sequence + " counter=" + active.oldCounter;
            E4JourneyEvidence.record(this, "UNCHANGED_VERIFIED game=" +
                    e4GameName(active.romSha) + " branch=" + active.branchId +
                    " seq=" + result.generation.sequence + " counter=" + active.oldCounter +
                    " sha256=" + result.generation.imageSha256 +
                    " nativeWriteCalls=" + fields[11] + " nativeSectorsWritten=" + fields[7] +
                    " injectedRomTimeNormalized=" + result.normalizedInjectedRomTimestamp);
            e4Update(new E4JourneyStatus(E4JourneyStatus.State.UNCHANGED,
                    e4GameLabel(active.romSha, active.branchId),
                    result.generation.sequence, active.oldCounter, null));
            e4Active = null;
            return VirtualSdGenerationStore.Outcome.UNCHANGED;
        }
        e4LastOutcome = "COMMITTED " +
                (active.romId == E3DiagnosticFatRecord.ROM_ID ? "ALPHA" : "BETA") +
                " seq=" + result.generation.sequence + " counter=" + (active.oldCounter + 1);
        android.util.Log.i("PlumpE4A", "E4A_COMMITTED " + e4LastOutcome +
                " nativeDldiWrites=" + fields[11] + " nativeSectorsWritten=" + fields[7] +
                " sha256=" + result.generation.imageSha256);
        if (BuildConfig.E4B_JOURNEY)
            android.util.Log.i("PlumpE4B", "E4B_COMMITTED " + e4LastOutcome +
                    " nativeDldiWrites=" + fields[11] + " sha256=" + result.generation.imageSha256);
        E4JourneyEvidence.record(this, "COMMITTED game=" + e4GameName(active.romSha) +
                " branch=" + active.branchId +
                " seq=" + result.generation.sequence + " counter=" + (active.oldCounter + 1) +
                " dldiWrites=" + fields[11] + " sectorsWritten=" + fields[7] +
                " imageSha256=" + result.generation.imageSha256);
        e4Update(new E4JourneyStatus(E4JourneyStatus.State.COMMITTED,
                BuildConfig.E4C_HISTORY ? e4GameLabel(active.romSha, active.branchId) :
                        e4GameName(active.romSha), result.generation.sequence,
                active.oldCounter + 1, null));
        e4Active = null;
        return VirtualSdGenerationStore.Outcome.COMMITTED;
    }

    private static final class E4CommitFailure extends IOException {
        final VirtualSdGenerationStore.Outcome outcome;
        final boolean cleanupResolved;
        E4CommitFailure(VirtualSdGenerationStore.Outcome outcome, boolean cleanupResolved,
                        String message, Throwable cause) {
            super(message, cause);
            this.outcome = outcome;
            this.cleanupResolved = cleanupResolved;
        }
    }

    private static String identity(byte[] bytes) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder out = new StringBuilder(64);
            for (byte b : hash) out.append(String.format(Locale.ROOT, "%02x", b & 255));
            return out.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private CheckpointStore.Capture captureRuntimeCheckpoint() {
        if(BuildConfig.E4_SLICE && !supportsCoherentCheckpoint())
            return CheckpointStore.Capture.unsupported(1,"Unsupported cartridge checkpoint route");
        int capabilities=NativeDs.serializerCapabilities(),apiVersion=NativeDs.serializerApiVersion();
        if(capabilities!=PinnedCheckpointIdentity.REQUIRED_CAPABILITIES || apiVersion!=1)
            return CheckpointStore.Capture.unsupported(apiVersion,"Pinned serializer unavailable");
        if(BuildConfig.DEBUG && BuildConfig.E4M_RUNTIME && failNextCapture) {
            failNextCapture=false;
            E4JourneyEvidence.record(this,"E4R_CAPTURE_FAULT");
            return CheckpointStore.Capture.unsupported(1,"Disposable capture failure");
        }
        byte[][] captured;
        long[] profile=BuildConfig.E4M_RUNTIME?new long[10]:null;
        long begin=System.nanoTime();
        try { captured=BuildConfig.E4M_RUNTIME?NativeDs.captureProfiled(profile,!baselineAutomatic):NativeDs.captureCheckpoint(); }
        catch(OutOfMemoryError exhausted){return CheckpointStore.Capture.unsupported(apiVersion,"Bounded capture allocation failed");}
        if(captured==null||captured.length!=2||captured[0]==null||captured[1]==null)
            return CheckpointStore.Capture.unsupported(apiVersion,"Native capture failed");
        if(BuildConfig.E4M_RUNTIME) {
            E4JourneyEvidence.record(this,"E4R_NATIVE mode="+(baselineAutomatic?"baseline":"boundary")+" frame="+frames+
                    " totalUs="+((System.nanoTime()-begin)/1000)+" lock="+profile[0]+" size="+profile[1]+
                    " alloc="+profile[2]+" extract="+profile[3]+" serialize="+profile[4]+" recheck="+profile[5]+
                    " jniAlloc="+profile[6]+" jniCopy="+profile[7]+" jniOther="+profile[8]+" bytes="+profile[9]);
        }
        return CheckpointStore.Capture.supported(apiVersion,captured[0],captured[1]);
    }

    // Executed only by the frame thread after retro_run returns. No storage
    // or ownership transition is performed here. The owner awaits this result.
    private void serviceFrameCheckpoint(long token) {
        if(!BuildConfig.E4M_RUNTIME)return;
        var request=frameCheckpointMailbox.take(token);
        if(request==null)return;
        if(!running.get() || !sessionOwner.isCurrentRun(hostToken,token)) {
            request.complete(null,new IOException("Frame capture canceled by lifecycle"));
            return;
        }
        long start=System.nanoTime();
        nextCaptureGapFrame=frames+1;
        synchronized(captureInputGate){captureInputWindow=true;}
        try {
            if(BuildConfig.DEBUG && holdNextCapture) {
                holdNextCapture=false;
                E4JourneyEvidence.record(this,"E4R_CAPTURE_HOLD_READY frame="+frames);
                SystemClock.sleep(1200);
            }
            var capture=captureRuntimeCheckpoint();
            request.complete(new EmulatorSessionOwner.FrameCapture(token,frames,capture),null);
        }catch(RuntimeException | OutOfMemoryError e) {
            request.complete(null,new IOException("Frame capture failed",e));
        } finally {
            synchronized(captureInputGate){captureInputWindow=false;}
            E4JourneyEvidence.record(this,"E4R_BOUNDARY frame="+frames+" us="+((System.nanoTime()-start)/1000));
        }
    }

    private void stopForLifecycle() {
        synchronized(automaticLifecycleGate) {
            periodicStoppedForBackground=true;
            running.set(false);
            frameCheckpointMailbox.cancelPending();
            synchronized(captureInputGate){capturePresses=0;captureInputWindow=false;}
        }
    }

    /** UI owns the desired lifecycle state; workers own native/storage transitions. */
    private void queueLifecyclePause(String reason) {
        if(e4Switching || hostToken==null)return;
        e4Switching=true;
        stopForLifecycle();
        final EmulatorSessionOwner.HostToken host=hostToken;
        long start=System.nanoTime();
        new Thread(()->{
            boolean ok=sessionOwner.pause(host,reason);
            runOnUiThread(()->{
                periodicStoppedForBackground=false;
                e4Switching=false;
                E4JourneyEvidence.record(this,"E4R_LIFECYCLE_PAUSE reason="+reason+" ok="+ok+" ms="+((System.nanoTime()-start)/1000000));
                finishRuntimeTransition(ok);
            });
        },"Plump-runtime-pause").start();
    }

    private void finishRuntimeTransition(boolean ok) {
        if(e4Destroyed){maybeRetireRuntimeHost();return;}
        if(!ok) {
            running.set(false);userPaused=true;pauseButton.setText("Resume");
            queuedRuntimeOpen=queuedRuntimeClose=false;
            message("Transition unresolved; verified progress preserved");
            return;
        }
        if(queuedRuntimeClose){queuedRuntimeClose=false;closeE4Game();return;}
        if(queuedRuntimeOpen && foreground && !runtimePicker && !runtimePrompt) {
            queuedRuntimeOpen=false;openRom();return;
        }
        if(pendingRuntimeUri!=null){drainRuntimeSelection();return;}
        if(loaded && foreground && !userPaused && !runtimePicker && !runtimePrompt &&
                !sessionOwner.isCurrentRun(hostToken,runToken))resumeRuntimeAsync();
    }

    private void resumeRuntimeAsync() {
        if(e4Switching || hostToken==null || e4Destroyed || !foreground || userPaused)return;
        e4Switching=true;
        runtimeResumePending=true;
        final EmulatorSessionOwner.HostToken host=hostToken;
        new Thread(()->{
            boolean ok=foreground&&!userPaused&&!e4Destroyed&&sessionOwner.resume(host);
            runOnUiThread(()->{
                runtimeResumePending=false;
                e4Switching=false;
                if(periodicStoppedForBackground || !foreground || userPaused || e4Destroyed) {
                    periodicStoppedForBackground=false;
                    queueLifecyclePause("background");
                } else {
                    if(ok)pauseButton.setText("Pause");
                    E4JourneyEvidence.record(this,"E4R_LIFECYCLE_RESUME ok="+ok);
                    finishRuntimeTransition(ok);
                }
            });
        },"Plump-runtime-resume").start();
    }

    private void togglePause() {
        if(BuildConfig.E4M_RUNTIME && loaded && supportsCoherentCheckpoint() && !runtimePrompt && !runtimePicker) {
            if(e4Switching && !automaticQueued.get() && !periodicStoppedForBackground)return;
            userPaused=!userPaused;
            pauseButton.setText(userPaused?"Resume":"Pause");
            if(userPaused) {
                stopForLifecycle();
                if(!e4Switching)queueLifecyclePause("pause");
            } else if(!e4Switching)resumeRuntimeAsync();
            E4JourneyEvidence.record(this,"E4R_USER_PAUSE desired="+userPaused+" pending="+e4Switching);
            return;
        }
        if (BuildConfig.E4_SLICE && (e4Switching || runtimePrompt)) {
            message("E4A cannot change pause state during a storage transition");
            return;
        }
        if (!loaded) { message("Choose an NDS test ROM first"); return; }
        boolean ordinary = "production".equals(BuildConfig.FLAVOR);
        if (!userPaused || (ordinary && sessionOwner.needsPauseRetry(hostToken))) {
            userPaused = true;
            long pauseStart=SystemClock.elapsedRealtimeNanos();
            final EmulatorSessionOwner.HostToken pauseHost = hostToken;
            EmulatorSessionOwner.PauseDetails details = ordinary ? sessionOwner.pauseFromButton(pauseHost) : null;
            boolean saved = details != null ? details.saved() : sessionOwner.pause(pauseHost);
            pauseButton.setText(ordinary && !saved && sessionOwner.needsPauseRetry(pauseHost) ?
                    R.string.pause_retry : R.string.pause_resume);
            if(BuildConfig.E4M_RUNTIME) E4JourneyEvidence.record(this,"E4P_PAUSE success="+saved+" frames="+frames+" ms="+((SystemClock.elapsedRealtimeNanos()-pauseStart)/1000000));
            if (BuildConfig.E4_SLICE && (!BuildConfig.E4L_GENERAL || e4Active!=null))
                e4Update(new E4JourneyStatus(saved ? E4JourneyStatus.State.PAUSED_UNSAVED :
                        E4JourneyStatus.State.RECOVERY_REQUIRED, e4GameName(gameId), 0, 0,
                        saved ? null : "Pause did not complete safely"));
            else if (saved) message("DS paused — native save and session receipt flushed where available");
            else if (ordinary) reportPauseFailure(pauseHost, details,
                    "DS pause unresolved — save or receipt failed; switching and resume are blocked");
            else message("DS pause unresolved — save or receipt failed; switching and resume are blocked");
        } else {
            if (!foreground) return;
            userPaused = false;
            if (sessionOwner.resume(hostToken)) {
                pauseButton.setText("Pause");
                if (BuildConfig.E4_SLICE && (!BuildConfig.E4L_GENERAL || e4Active!=null)) e4Update(new E4JourneyStatus(
                        E4JourneyStatus.State.UNSAVED, e4GameName(gameId), 0, 0, null));
            }
            else {
                userPaused = true;
                if (ordinary && sessionOwner.needsPauseRetry(hostToken))
                    pauseButton.setText(R.string.pause_retry);
                message("DS resume blocked until stop, save and receipt are resolved");
            }
        }
    }

    private void reportPauseFailure(EmulatorSessionOwner.HostToken pauseHost,
                                    EmulatorSessionOwner.PauseDetails details, String fallback) {
        if (e4Destroyed || hostToken != pauseHost || !sessionOwner.isCurrentHost(pauseHost)) return;
        if (details == null || !details.hasStopWarning()) {
            message(fallback);
            return;
        }
        EmulatorSessionOwner.StopWarning warning = sessionOwner.takePauseWarning(details);
        if (warning == null) return;
        switch (warning) {
            case AUTOSAVE_UNRESOLVED -> message("DS autosave is unresolved. Switching games and resume are blocked.");
            case SAVE_MEMORY_UNAVAILABLE -> message("Not enough memory to verify the DS save. The game is still held.");
            case SAVE_READ_UNAVAILABLE -> message("Save not written. Plump could not verify the existing save.");
            case SAVE_PUBLICATION_UNCERTAIN -> message("Save completion could not be verified. The game is held for recovery.");
        }
    }

    private boolean startOwnedLoops(long token) {
        synchronized(automaticLifecycleGate) {
            if (!loaded || !coreReady || !foreground || userPaused || e4Destroyed) return false;
            if ((emulatorThread != null && emulatorThread.isAlive()) || (audioThread != null && audioThread.isAlive()))
                return false;
            if (!running.compareAndSet(false, true)) return false;
            runToken = token;
        }
        lastStats = SystemClock.elapsedRealtime();
        final long resumeStart=SystemClock.elapsedRealtimeNanos();
        audioUnderruns.set(0);
        try {
        emulatorThread = new Thread(() -> {
            long period = (long) (1_000_000_000.0 / NativeDs.rate());
            long deadline = System.nanoTime();
            long previousSave = SystemClock.elapsedRealtime();
            long previousAuto = previousSave;
            boolean firstFrame=true;
            DsFrameTiming timings = new DsFrameTiming();
            DsFrameTiming completionGaps = new DsFrameTiming();
            long previousCompletion=0;
            while (running.get() && sessionOwner.isCurrentRun(hostToken, token)) {
                long start = System.nanoTime();
                int latched=0;
                if(BuildConfig.E4M_RUNTIME) {
                    synchronized(captureInputGate){latched=capturePresses;capturePresses=0;}
                }
                if(latched!=0)NativeDs.frameLatched(latched);else NativeDs.frame();
                long completed=System.nanoTime();
                if(latched!=0)E4JourneyEvidence.record(this,"E4R_INPUT_LATCH consumed="+latched+" frame="+(frames+1));
                long inputTime=inputEventNanos.get();
                if(inputTime>0 && inputTime<=start && inputEventNanos.compareAndSet(inputTime,0))
                    E4JourneyEvidence.record(this,"E4Q_INPUT_NEXT_FRAME ms="+((completed-inputTime)/1000000)+" duringAuto="+automaticQueued.get());
                if(BuildConfig.E4M_RUNTIME && nextCaptureGapFrame>0 && frames+1==nextCaptureGapFrame) {
                    E4JourneyEvidence.record(this,"E4R_FRAME_GAP mode=boundary us="+((completed-lastCompletedFrameNanos)/1000));
                    nextCaptureGapFrame=0;
                }
                if(firstFrame) {
                    firstFrame=false;
                    if(BuildConfig.E4M_RUNTIME && automaticQueued.get() && lastCompletedFrameNanos>0)
                        E4JourneyEvidence.record(this,"E4R_FRAME_GAP mode=baseline us="+((completed-lastCompletedFrameNanos)/1000));
                    if(BuildConfig.E4M_RUNTIME) E4JourneyEvidence.record(this,"E4P_FIRST_FRAME ms="+((SystemClock.elapsedRealtimeNanos()-resumeStart)/1000000));
                }
                if(BuildConfig.E4M_RUNTIME&&testRollingRetention&&previousCompletion>0)
                    completionGaps.record(completed-previousCompletion);
                previousCompletion=completed;
                lastCompletedFrameNanos=completed;
                long frameNs = completed - start;
                timings.record(frameNs);
                ++frames;
                serviceFrameCheckpoint(token);
                if (BuildConfig.E4B_JOURNEY && frames == 180)
                    E4JourneyEvidence.record(this, "REAL_DS_FRAMES " + NativeDs.stats());
                long now = SystemClock.elapsedRealtime();
                if (now - lastStats > 3000) {
                    long intervalMs = now - lastStats;
                    lastStats = now;
                    String metrics = NativeDs.stats() +
                            " measuredFps=" + String.format(Locale.ROOT, "%.2f",
                                timings.count() * 1000.0 / intervalMs) +
                            " targetFps=" + String.format(Locale.ROOT, "%.2f", NativeDs.rate()) +
                            " avgCore=" + timings.averageMillis() +
                            "ms peakCore=" + timings.peakMillis() +
                            "ms p95Core=" + timings.percentileMillis(95) +
                            "ms p99Core=" + timings.percentileMillis(99) +
                            "ms audioUnderruns=" + audioUnderruns.get();
                    android.util.Log.i("PlumpDS", metrics);
                    if (!BuildConfig.E4_SLICE && !"production".equals(BuildConfig.FLAVOR)) runOnUiThread(() -> {
                        if (sessionOwner.isCurrentRun(hostToken, token)) message("DS " + metrics);
                    });
                    timings.reset();
                    if(BuildConfig.E4M_RUNTIME&&testRollingRetention){
                        E4JourneyEvidence.record(this,"E4S_FRAME_WINDOW n="+completionGaps.count()+" p95Ms="+completionGaps.percentileMillis(95)+
                                " maxMs="+completionGaps.peakMillis()+" autoPending="+automaticQueued.get());
                        completionGaps.reset();
                    }
                }
                if (now - previousSave >= 30_000 && !automaticQueued.get()) {
                    long flushStart=System.nanoTime();
                    boolean submitted = true;
                    if ("production".equals(BuildConfig.FLAVOR) && activeBranch == null &&
                            activeSaveStore == saveStore) {
                        final EmulatorSessionOwner.HostToken saveHost = hostToken;
                        final var saveIdentity = activeIdentity;
                        final var saveJournal = saveStore;
                        final var saveTimeline = timelineStore;
                        submitted = periodicSave.capture(saveIdentity, gameId, saveJournal, saveTimeline, () -> {
                            boolean manualReadRetry=saveTimeline!=null && saveTimeline.needsManualSaveReadRetry(saveIdentity,saveJournal);
                            if (sessionOwner.noteSaveFailure(saveHost, token, manualReadRetry))
                                runOnUiThread(() -> {
                                    if (!e4Destroyed && periodicSave.needsAttention() &&
                                            sessionOwner.takeSaveFailureNotice(saveHost, token)) {
                                        if (manualReadRetry && hostToken==saveHost && pauseButton!=null)
                                            pauseButton.setText(R.string.pause_retry);
                                        message(periodicSave.publicationUncertain() ?
                                                "Save completion unknown. Switching games is blocked." : manualReadRetry ?
                                                "Autosave was not written. Tap Retry after storage is available." :
                                                "Autosave was not verified. Pause to retry with current progress.");
                                    }
                                });
                        });
                    } else save(false, token);
                    if(BuildConfig.E4M_RUNTIME&&testRollingRetention)
                        E4JourneyEvidence.record(this,"E4S_NATIVE_FLUSH us="+((System.nanoTime()-flushStart)/1000));
                    if (submitted) previousSave = now;
                    if(BuildConfig.E4M_RUNTIME && nativeProgressChanged && supportsCoherentCheckpoint() && activeBranch==null) {
                        previousAuto=now;
                        queueAutomatic(token,"native-progress");
                    }
                }
                if(BuildConfig.E4M_RUNTIME && supportsCoherentCheckpoint() && activeBranch==null &&
                        now-previousAuto>=automaticIntervalMs) {
                    previousAuto=now;
                    queueAutomatic(token,"periodic");
                }
                deadline += period;
                long wait = deadline - System.nanoTime();
                if (wait > 0) LockSupport.parkNanos(wait);
                else if (wait < -3 * period) deadline = System.nanoTime();
            }
        }, "Plump-DS-core");
        emulatorThread.start();
        audioThread = new Thread(() -> pumpAudio(token), "Plump-DS-audio");
        audioThread.start();
        return true;
        } catch (RuntimeException | OutOfMemoryError failure) {
            // Starting the second worker may fail after the first is running.
            running.set(false);
            GameplayThreads.joinCore(emulatorThread);
            GameplayThreads.joinAudio(audioThread);
            return false;
        }
    }

    private void queueAutomatic(long token,String reason) {
        if(!automaticQueued.compareAndSet(false,true))return;
        runOnUiThread(()->{
            if(e4Destroyed || e4Switching || runtimePrompt || runtimePicker || !foreground || userPaused ||
                    !sessionOwner.isCurrentRun(hostToken,token) || !supportsCoherentCheckpoint() || activeBranch!=null) {
                automaticQueued.set(false);return;
            }
            e4Switching=true;
            final EmulatorSessionOwner.HostToken host=hostToken;
            final long began=SystemClock.elapsedRealtime();
            periodicStoppedForBackground=false;
            RuntimeImportMemory sampler=new RuntimeImportMemory(this);
            sampler.stage("auto-"+reason);
            new Thread(()->{
                boolean paused=false;
                try {paused=sessionOwner.periodicCoherentCheckpoint(host,token,reason);}
                finally {
                    sampler.finish();
                    boolean safe=paused;
                    runOnUiThread(()->{
                        // A background event during resumed publication stops the
                        // loops immediately. Reconcile the receipt only after
                        // publication relinquishes the owner and storage leases.
                        boolean reconcile=periodicStoppedForBackground || !foreground || userPaused || e4Destroyed;
                        periodicStoppedForBackground=false;
                        e4Switching=false;automaticQueued.set(false);
                        E4JourneyEvidence.record(this,"E4R_AUTO_DONE mode="+(baselineAutomatic?"baseline":"boundary")+
                                " reason="+reason+" ok="+safe+" ms="+(SystemClock.elapsedRealtime()-began)+" reconcile="+reconcile);
                        if(reconcile && safe && sessionOwner.isCurrentHost(host)) {
                            queueLifecyclePause(userPaused?"pause":"background");
                        } else finishRuntimeTransition(safe);
                    });
                }
            },"Plump-auto-checkpoint").start();
        });
    }

    private void pumpAudio(long token) {
        AudioTrack output = null;
        final long opening=System.nanoTime();
        long submitted=0,nonzero=0,totalValues=0,window=opening,lastPcm=0,emptySince=0,depletedSince=0;
        long maxSourceGap=0,maxDepleted=0;
        int lastUnderruns=0;
        try {
            int rate = NativeDs.audioRate();
            int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) throw new IllegalStateException("Unsupported DS audio format");
            output = new AudioTrack(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
                    new AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build(),
                    Math.max(min, 16384), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
            if (output.getState() != AudioTrack.STATE_INITIALIZED) throw new IllegalStateException("AudioTrack unavailable");
            output.play();
            if(BuildConfig.E4M_RUNTIME)E4JourneyEvidence.record(this,"E4R_AUDIO_START openUs="+((System.nanoTime()-opening)/1000)+
                    " sinceStopUs="+(lastAudioStopNanos==0?0:(System.nanoTime()-lastAudioStopNanos)/1000)+
                    " bufferFrames="+output.getBufferSizeInFrames()+" rate="+rate);
            if (BuildConfig.E4B_JOURNEY)
                android.util.Log.i("PlumpE4B", "E4B_AUDIO_TRACK_STARTED rate=" + rate +
                        " channel=stereo format=PCM16");
            E4JourneyEvidence.record(this, "AUDIO_TRACK_STARTED rate=" + rate + " stereoPCM16");
            short[] samples = new short[2048];
            boolean e4BLoggedAudioSamples = false;
            long lastUnderrunSample = SystemClock.elapsedRealtime();
            while (running.get() && sessionOwner.isCurrentRun(hostToken, token)) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastUnderrunSample >= 1000) {
                    audioUnderruns.set(output.getUnderrunCount());
                    lastUnderrunSample = now;
                }
                int size = NativeDs.drain(samples);
                if(BuildConfig.E4M_RUNTIME) {
                    long at=System.nanoTime();
                    long head=Integer.toUnsignedLong(output.getPlaybackHeadPosition());
                    long queued=Math.max(0,submitted-head);
                    if(size==0) {
                        if(emptySince==0)emptySince=at;
                        if(queued<=2 && submitted>0 && depletedSince==0)depletedSince=at;
                    } else {
                        if(lastPcm!=0) {
                            long gap=at-lastPcm;
                            maxSourceGap=Math.max(maxSourceGap,gap);
                            long depleted=depletedSince==0?0:at-depletedSince;
                            maxDepleted=Math.max(maxDepleted,depleted);
                            if(gap>35_000_000 || depleted>0)
                                E4JourneyEvidence.record(this,"E4R_PCM_GAP mode="+(baselineAutomatic?"baseline":"boundary")+
                                        " sourceUs="+gap/1000+" depletedUs="+depleted/1000+
                                        " queuedFrames="+queued+" underruns="+output.getUnderrunCount()+" auto="+automaticQueued.get());
                        } else E4JourneyEvidence.record(this,"E4R_AUDIO_FIRST_PCM us="+((at-opening)/1000)+
                                " sinceStopUs="+(lastAudioStopNanos==0?0:(at-lastAudioStopNanos)/1000));
                        lastPcm=at;emptySince=depletedSince=0;
                        for(int i=0;i<size;i++)if(samples[i]!=0)nonzero++;
                        totalValues+=size;
                    }
                    if(at-window>=3_000_000_000L) {
                        int underruns=output.getUnderrunCount();
                        E4JourneyEvidence.record(this,"E4R_AUDIO_WINDOW mode="+(baselineAutomatic?"baseline":"boundary")+
                                " pcmValues="+totalValues+" nonzero="+nonzero+" queuedFrames="+queued+
                                " maxSourceUs="+maxSourceGap/1000+" depletedUs="+maxDepleted/1000+
                                " underruns="+(underruns-lastUnderruns));
                        window=at;nonzero=totalValues=maxSourceGap=maxDepleted=0;lastUnderruns=underruns;
                    }
                }
                if (size == 0) { SystemClock.sleep(5); continue; }
                if (BuildConfig.E4B_JOURNEY && !e4BLoggedAudioSamples) {
                    e4BLoggedAudioSamples = true;
                    android.util.Log.i("PlumpE4B", "E4B_AUDIO_PCM_BUFFER samples=" + size);
                    E4JourneyEvidence.record(this, "AUDIO_PCM_BUFFER samples=" + size);
                }
                int written = 0;
                while (written < size && running.get() && sessionOwner.isCurrentRun(hostToken, token)) {
                    int result = output.write(samples, written, size - written, AudioTrack.WRITE_NON_BLOCKING);
                    if (result < 0) throw new IllegalStateException("PCM output failed: " + result);
                    if (result == 0) SystemClock.sleep(3);
                    else {written += result;submitted+=result/2;}
                }
            }
        } catch (Exception failure) {
            running.set(false);
            if (sessionOwner.noteAudioFailure(hostToken, token))
                error("DS sound unavailable: " + failure.getMessage(), token);
        } finally {
            if (output != null) try {
                lastAudioStopNanos=System.nanoTime();
                if(BuildConfig.E4M_RUNTIME)E4JourneyEvidence.record(this,"E4R_AUDIO_STOP auto="+automaticQueued.get()+
                        " submitted="+submitted+" played="+Integer.toUnsignedLong(output.getPlaybackHeadPosition())+
                        " underruns="+output.getUnderrunCount());
                output.pause();
                output.flush();
            } catch (IllegalStateException ignored) {
            } finally {
                // An uninitialized or invalidated track can throw before it is flushed.
                try { output.release(); } catch (IllegalStateException ignored) { }
            }
        }
    }

    private void resetGameplayInput() {
        boolean current = coreReady && hostToken != null && sessionOwner.isCurrentHost(hostToken);
        final long ticket;
        synchronized (captureInputGate) {
            ticket = captureInputGate.stop();
            capturePresses = liveButtonMask = 0;
            captureInputWindow = false;
            if (current) {
                NativeDs.touch(false, 0, 0);
                NativeDs.buttons(0);
            }
        }
        runOnUiThread(() -> captureInputGate.resetOnUiThread(ticket, () -> {
            if (bottom != null) bottom.release();
            if (left != null) left.releaseAll();
            if (right != null) right.releaseAll();
        }));
    }

    private boolean stopAndSave() { return stopAndSaveResult(false).permitsRetirement(); }

    private EmulatorSessionOwner.StopResult stopAndSaveResult(boolean explicitRetry) {
        running.set(false);
        frameCheckpointMailbox.cancelPending();
        nextCaptureGapFrame=0;
        long stopStart=System.nanoTime();
        resetGameplayInput();
        long joinStart=System.nanoTime();
        boolean coreStopped = GameplayThreads.joinCore(emulatorThread);
        long coreDone=System.nanoTime();
        boolean audioStopped = GameplayThreads.joinAudio(audioThread);
        if(BuildConfig.E4M_RUNTIME)E4JourneyEvidence.record(this,"E4R_QUIESCE inputUs="+((joinStart-stopStart)/1000)+
                " frameJoinUs="+((coreDone-joinStart)/1000)+" audioJoinUs="+((System.nanoTime()-coreDone)/1000));
        if (!coreStopped || !audioStopped) {
            message("DS threads did not stop; save and core unload blocked");
            return EmulatorSessionOwner.StopResult.legacy(false);
        }
        emulatorThread = audioThread = null;
        if (!periodicSave.drain()) return EmulatorSessionOwner.StopResult.AUTOSAVE_UNRESOLVED;
        if (coreReady) NativeDs.clearAudio();
        try {
            return "production".equals(BuildConfig.FLAVOR) ?
                    saveCartridgeResult(true, 0, explicitRetry) : EmulatorSessionOwner.StopResult.legacy(save(true, 0));
        } catch (OutOfMemoryError unavailable) {
            return EmulatorSessionOwner.StopResult.SAVE_MEMORY_UNAVAILABLE;
        }
    }

    private boolean save(boolean report, long callbackRun) {
        if(BuildConfig.E4L_GENERAL && e4Active==null) {
            try {
                return e4Bridge.ownership().run(VirtualSdGenerationStore.NO_CANCELLATION,()->{
                    // Cartridge generations and timeline metadata consume capacity too.
                    long begin=System.nanoTime();
                    if(loaded && NativeDs.saveSize()>0) e4Bridge.ownership().require(8L*1024*1024);
                    if(BuildConfig.E4M_RUNTIME)E4JourneyEvidence.record(this,"E4R_STAGE stage=native-save-admission us="+((System.nanoTime()-begin)/1000));
                    return saveCartridge(report,callbackRun);
                });
            } catch(IOException failure) {
                if(callbackRun!=0)sessionOwner.noteSaveFailure(hostToken,callbackRun);
                message("Cartridge save blocked: "+failure.getMessage());
                return false;
            }
        }
        if (BuildConfig.E4_SLICE) {
            // This exact CC0 homebrew writes the FAT DLDI disk, not cartridge
            // SRAM. The normal cartridge timeline's promotion contract does
            // not apply. A successful pause is not a virtual-SD commit:
            // ONLY commitE4BeforeUnload may publish that storage generation.
            return true;
        }
        return saveCartridge(report,callbackRun);
    }

    private boolean saveCartridge(boolean report,long callbackRun) {
        return saveCartridgeResult(report,callbackRun,false).permitsRetirement();
    }

    private EmulatorSessionOwner.StopResult saveCartridgeResult(boolean report,long callbackRun,boolean explicitRetry) {
        GameSaveStore destination = activeSaveStore == null ? saveStore : activeSaveStore;
        if (!loaded || frames == 0 || gameId == null || destination == null) return EmulatorSessionOwner.StopResult.legacy(true);
        String branchId = activeBranch == null ? null : activeBranch.id;
        boolean writeAttempted = false;
        try {
            if (activeIdentity == null || timelineStore == null)
                throw new IOException("Active timeline identity is unavailable; cartridge save blocked");
            timelineStore.checkSaveAdmission(activeIdentity,destination,explicitRetry);
            long verifyStart=System.nanoTime();
            int size = NativeDs.saveSize();
            if (size == 0) {
                // Zero can also mean the core's SRAM is unavailable. It may
                // skip capture only if the verified timeline has no native save.
                timelineStore.assertNoNativeSave(activeIdentity, branchId, destination);
                return EmulatorSessionOwner.StopResult.legacy(true);
            }
            if (size < 0 || size > 1024 * 1024)
                throw new IOException("Unsupported DS SRAM size " + size + "; existing progress not flushed");
            byte[] data;
            try {
                data = NativeDs.snapshot();
            } catch (OutOfMemoryError exhausted) {
                // The JNI byte-array allocation failed before either save store was touched.
                throw new IOException("Insufficient memory for a complete DS cartridge SRAM snapshot");
            }
            if (data == null || data.length != size)
                throw new IOException("DS cartridge SRAM returned no complete snapshot");
            long extractEnd = System.nanoTime();
            if ("production".equals(BuildConfig.FLAVOR)) {
                timelineStore.flushNativeIfChanged(activeIdentity,branchId,destination,data,explicitRetry);
                return EmulatorSessionOwner.StopResult.legacy(true);
            }
            // This verifies the committed owner before either reusing or writing the journal.
            // Do not let an idle flush replace the last different, older generation.
            boolean unchanged = timelineStore.matchesVerifiedNative(activeIdentity, branchId, destination, data);
            if(BuildConfig.E4M_RUNTIME)E4JourneyEvidence.record(this,"E4R_NATIVE_SAVE assertUs="+((System.nanoTime()-extractEnd)/1000)+
                    " extractUs="+((extractEnd-verifyStart)/1000));
            long saveStart=BuildConfig.E4M_RUNTIME?android.os.SystemClock.elapsedRealtime():0;
            if (unchanged) {
                if (BuildConfig.E4M_RUNTIME) E4JourneyEvidence.record(this,"E4M_CARTRIDGE_UNCHANGED rom="+gameId+" sha256="+ActiveTimelineStore.sha256(data)+
                        " branch="+(branchId==null?"canonical":branchId)+" ms="+(android.os.SystemClock.elapsedRealtime()-saveStart));
                return EmulatorSessionOwner.StopResult.legacy(true);
            }
            writeAttempted = true;
            long journalStart=System.nanoTime();
            destination.write(gameId, data);
            long selectorStart=System.nanoTime();
            ActiveTimelineStore.SelectionResult pointer = timelineStore.recordDurableSave(
                    activeIdentity, branchId, destination, data);
            if (!pointer.committed || pointer.nativeGeneration <= 0 ||
                    !ActiveTimelineStore.sha256(data).equals(pointer.nativeSha256))
                throw new IOException("Active timeline native generation failed post-write verification");
            if(BuildConfig.E4M_RUNTIME){
                nativeProgressChanged=true;
                E4JourneyEvidence.record(this,"E4R_NATIVE_SAVE journalUs="+((selectorStart-journalStart)/1000)+" selectorUs="+((System.nanoTime()-selectorStart)/1000));
            }
            if(BuildConfig.E4L_GENERAL)
                E4JourneyEvidence.record(this,(BuildConfig.E4M_RUNTIME?"E4M_CARTRIDGE_COMMITTED":"E4L_CARTRIDGE_COMMITTED")+" rom="+gameId+
                        " generation="+pointer.nativeGeneration+" sha256="+pointer.nativeSha256+
                        (BuildConfig.E4M_RUNTIME?" branch="+(branchId==null?"canonical":branchId):"")+
                        (BuildConfig.E4M_RUNTIME?" ms="+(android.os.SystemClock.elapsedRealtime()-saveStart):""));
            return EmulatorSessionOwner.StopResult.legacy(true);
        } catch (IOException failure) {
            if (writeAttempted && activeIdentity != null && timelineStore != null)
                timelineStore.recordNativeFlushFailure(activeIdentity, branchId, destination, failure);
            boolean manualReadRetry=failure instanceof ActiveTimelineStore.SaveReadRefused;
            boolean uncertain=failure instanceof ActiveTimelineStore.SavePublicationUnresolved;
            boolean admitted = callbackRun != 0 && sessionOwner.noteSaveFailure(hostToken, callbackRun, manualReadRetry);
            if (report) message(manualReadRetry || uncertain ? failure.getMessage() :
                    "DS cartridge SRAM NOT saved: " + failure.getMessage());
            else if (admitted) runOnUiThread(() -> {
                if (sessionOwner.takeSaveFailureNotice(hostToken, callbackRun))
                    message("DS periodic cartridge save failed: " + failure.getMessage());
            });
            if (uncertain) return EmulatorSessionOwner.StopResult.SAVE_PUBLICATION_UNCERTAIN;
            if (manualReadRetry) return EmulatorSessionOwner.StopResult.SAVE_READ_UNAVAILABLE;
            return EmulatorSessionOwner.StopResult.legacy(false);
        }
    }

    private boolean supportsCoherentCheckpoint() {
        return BuildConfig.E4M_RUNTIME && activeRuntime!=null &&
                activeRuntime.mode==E4MAdmission.CARTRIDGE && !activeRuntime.sd() &&
                activeRuntime.sram>0 && e4Active==null && activeIdentity!=null &&
                DsCheckpointPair.CORE.equals(activeIdentity.coreBinarySha256);
    }

    private VirtualSdGenerationStore.TransactionControl checkpointControl() {
        return new VirtualSdGenerationStore.TransactionControl() {
            public void checkCancellation() throws IOException {
                if(e4Destroyed || Thread.currentThread().isInterrupted())
                    throw new IOException("Checkpoint operation canceled");
            }
            public boolean authorizePublication(String id) {return !e4Destroyed && !Thread.currentThread().isInterrupted();}
            public void publicationResolved(String id,VirtualSdGenerationStore.Outcome result) {}
        };
    }

    private boolean checkpointMenuReady() {
        return supportsCoherentCheckpoint() && loaded && coreReady && userPaused &&
                !e4Destroyed && !e4Switching && !runtimePrompt && !runtimePicker && runtimeRead==null &&
                RUNTIME_HANDOFF.owns(runtimeClient);
    }

    private void checkpointMenu() {
        if(!supportsCoherentCheckpoint() || !loaded) {
            message("Machine checkpoints are available only for supported DS cartridge saves; SD states disabled.");
            return;
        }
        if(!checkpointMenuReady()) {message("Pause the game before using States.");return;}
        if(activeBranch!=null) {
            new android.app.AlertDialog.Builder(this).setTitle("Historical branch")
                    .setMessage("Progress is branch-local. Return to the latest canonical native save? The branch is preserved.")
                    .setNegativeButton("Cancel",null)
                    .setPositiveButton("Return canonical",(d,w)->checkpointOperation(
                            EmulatorSessionOwner.CoherentAction.RETURN_CANONICAL,null)).show();
            return;
        }
        new android.app.AlertDialog.Builder(this).setTitle("Cartridge checkpoints")
                .setItems(new String[]{"Create checkpoint","Exact canonical resume","Restore as new historical branch","Reopen existing historical branch","Recovery candidates"},
                        (d,w)-> {
                            if(w==0) checkpointOperation(null,null);
                            else if(w==3) chooseExistingBranch();
                            else if(w==4) offerRecoveryCandidates();
                            else chooseCheckpoint(w==1?EmulatorSessionOwner.CoherentAction.EXACT_CANONICAL:
                                    EmulatorSessionOwner.CoherentAction.HISTORICAL);
                        }).setNegativeButton("Cancel",null).show();
    }

    private void chooseExistingBranch() {
        if(!checkpointMenuReady())return;
        e4Switching=true;
        final CheckpointStore.Identity identity=activeIdentity;
        new Thread(()->{
            java.util.List<HistoricalBranchStore.BranchChoice> choices=new java.util.ArrayList<>();
            try {
                choices=e4Bridge.ownership().run(checkpointControl(),()->branchStore.listCoherent(identity,checkpointStore));
            } catch(IOException | RuntimeException | OutOfMemoryError failure) {
                message("Historical branch list unavailable: "+failure.getMessage());
            }
            final java.util.List<HistoricalBranchStore.BranchChoice> list=choices;
            runOnUiThread(()->{
                e4Switching=false;
                if(e4Destroyed){maybeRetireRuntimeHost();return;}
                if(!checkpointMenuReady() || !identity.sameAs(activeIdentity))return;
                if(list.isEmpty()){message("No verified historical branches available.");return;}
                String[] labels=new String[list.size()];
                for(int j=0;j<labels.length;j++)labels[j]="Branch "+list.get(j).id.substring(0,8)+
                        " — native generation "+list.get(j).generation;
                new android.app.AlertDialog.Builder(this).setTitle("Reopen historical native progress")
                        .setItems(labels,(d,w)->checkpointOperation(EmulatorSessionOwner.CoherentAction.OPEN_EXISTING_BRANCH,list.get(w).id))
                        .setNegativeButton("Cancel",null).show();
            });
        },"Plump-branch-list").start();
    }

    private void offerRecoveryCandidates() {
        if(!checkpointMenuReady())return;
        if(activeBranch!=null) {
            message("Historical native progress reopened. Exact historical resume is unsupported.");
            return;
        }
        e4Switching=true;
        final CheckpointStore.Identity identity=activeIdentity;
        new Thread(()->{
            java.util.List<CheckpointStore.Record> valid=new java.util.ArrayList<>();
            java.util.List<Boolean> exact=new java.util.ArrayList<>(),replayed=new java.util.ArrayList<>();
            try {
                e4Bridge.ownership().run(checkpointControl(),()->{
                    var records=checkpointStore.listMetadata(identity);
                    java.util.Collections.reverse(records);
                    for(var r:records) {
                        if(!r.coherent())continue;
                        try {
                            var pair=checkpointStore.readPair(r.id,identity);
                            boolean eligible=timelineStore.exactCanonicalEligible(identity,saveStore,pair);
                            valid.add(pair.record);exact.add(eligible);replayed.add(checkpointStore.replayVerified(pair.record));
                        }catch(IOException invalid) {
                            E4JourneyEvidence.record(this,"E4Q_RECOVERY_REJECTED id="+r.id+" detail="+invalid.getMessage());
                        }
                    }
                    return null;
                });
            }catch(IOException | RuntimeException | OutOfMemoryError failure) {message("Recovery verification incomplete; native fallback available");}
            runOnUiThread(()->{
                e4Switching=false;
                if(e4Destroyed){maybeRetireRuntimeHost();return;}
                if(!checkpointMenuReady() || !identity.sameAs(activeIdentity))return;
                String[] labels=new String[valid.size()+1];
                labels[0]="Native save fallback";
                for(int j=0;j<valid.size();j++) {
                    var r=valid.get(j);
                    labels[j+1]=(r.kind==CheckpointStore.Kind.AUTO?"Auto":"Manual")+" · gen "+r.nativeGeneration+
                            " · frame "+r.captureFrame+" · "+r.id.substring(0,8)+" · "+
                            (exact.get(j)?"exact eligible":"isolated history only")+" · "+
                            (replayed.get(j)?"replay verified":"structural only");
                }
                E4JourneyEvidence.record(this,"E4Q_RECOVERY_OPTIONS rom="+identity.romSha256+" candidates="+valid.size());
                new android.app.AlertDialog.Builder(this).setTitle("Choose verified recovery")
                        .setItems(labels,(d,w)->{
                            if(w==0){E4JourneyEvidence.record(this,"E4Q_NATIVE_FALLBACK rom="+identity.romSha256);togglePause();}
                            else {int j=w-1;checkpointOperation(exact.get(j)?EmulatorSessionOwner.CoherentAction.EXACT_CANONICAL:
                                    EmulatorSessionOwner.CoherentAction.HISTORICAL,valid.get(j).id);}
                        }).setNegativeButton("Stay paused",null).show();
            });
        },"Plump-recovery-verify").start();
    }

    private void chooseCheckpoint(EmulatorSessionOwner.CoherentAction action) {
        if(!checkpointMenuReady())return;
        e4Switching=true;
        final CheckpointStore.Identity identity=activeIdentity;
        new Thread(()->{
            java.util.List<CheckpointStore.Record> records=new java.util.ArrayList<>();
            try {
                records=e4Bridge.ownership().run(checkpointControl(),()->checkpointStore.listValid(identity));
                records.removeIf(r->!r.coherent());
                java.util.Collections.reverse(records);
            } catch(IOException | RuntimeException failure) {message("Checkpoint list unavailable: "+failure.getMessage());}
            final java.util.List<CheckpointStore.Record> list=records;
            runOnUiThread(()->{
                e4Switching=false;
                if(e4Destroyed){maybeRetireRuntimeHost();return;}
                if(!checkpointMenuReady() || !identity.sameAs(activeIdentity))return;
                if(list.isEmpty()){message("No verified coherent checkpoints available.");return;}
                String[] labels=new String[list.size()];
                for(int i=0;i<labels.length;i++) {
                    CheckpointStore.Record r=list.get(i);
                    labels[i]="Native generation "+r.nativeGeneration+" · frame "+r.captureFrame+" · "+r.id.substring(0,8)+" · "+r.kind;
                }
                new android.app.AlertDialog.Builder(this).setTitle(action==EmulatorSessionOwner.CoherentAction.EXACT_CANONICAL?
                        "Exact resume — must match canonical":"Restore isolated history")
                        .setItems(labels,(d,w)->checkpointOperation(action,list.get(w).id))
                        .setNegativeButton("Cancel",null).show();
            });
        },"Plump-checkpoint-list").start();
    }

    private void checkpointOperation(EmulatorSessionOwner.CoherentAction action,String id) {
        if(!checkpointMenuReady())return;
        e4Switching=true;
        message("Verifying checkpoint transaction…");
        new Thread(()->{
            RuntimeImportMemory sampler=new RuntimeImportMemory(this);
            sampler.stage(action==null?"checkpoint-capture":"checkpoint-"+action.name());
            long start=SystemClock.elapsedRealtimeNanos();
            try {
                if(action==null) {
                    CheckpointStore.Record record=sessionOwner.createManualCheckpoint(hostToken,checkpointControl());
                    lastAutoRecord=record;
                    long elapsed=(SystemClock.elapsedRealtimeNanos()-start)/1000000;
                    File slot=new File(new File(ProductionSaveRoots.open(DsActivity.this),"checkpoints"),"slot-"+record.id);
                    long allocated=0;
                    try {
                        for(String f:new String[]{"machine.bin","native.bin","manifest.pcm"})
                            allocated+=Os.stat(new File(slot,f).getAbsolutePath()).st_blocks*512L;
                    } catch(android.system.ErrnoException ignored) {allocated=-1;}
                    E4JourneyEvidence.record(this,"E4P_CHECKPOINT_COMMITTED id="+record.id+" nativeGeneration="+
                            record.nativeGeneration+" nativeSha="+record.nativeSha256+" machineSha="+record.machineSha256+
                            " frame="+record.captureFrame+" bytes="+record.machineLength+" allocated="+allocated+" ms="+elapsed);
                    message("Checkpoint verified and saved. Game remains paused.");
                } else {
                    EmulatorSessionOwner.RestoreResult r=sessionOwner.restoreCoherentCheckpoint(hostToken,id,action,checkpointControl());
                    E4JourneyEvidence.record(this,"E4P_"+action.name()+" result="+r.disposition+" checkpoint="+id+
                            " branch="+r.branchId+" ms="+((SystemClock.elapsedRealtimeNanos()-start)/1000000)+
                            (r.error==null?"":" detail="+r.error));
                    message(r.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED?
                            (activeBranch==null?"Canonical timeline restored — paused":"Historical branch restored — isolated saves, paused"):
                            r.error);
                }
            } catch(IOException | RuntimeException | OutOfMemoryError failure) {
                E4JourneyEvidence.record(this,"E4P_CHECKPOINT_REFUSED "+failure.getClass().getSimpleName());
                message("Checkpoint not confirmed: "+failure.getMessage());
            } finally {
                sampler.finish();
                runOnUiThread(()->{
                    e4Switching=false;
                    if(e4Destroyed)maybeRetireRuntimeHost();
                    else if(loaded) {userPaused=true;pauseButton.setText("Resume");}
                });
            }
        },"Plump-coherent-checkpoint").start();
    }

    private void offerCanonicalRecovery() {
        RuntimeResume offer=runtimeRecoveryOffer;
        runtimeRecoveryOffer=null;
        if(offer==null || e4Destroyed || loaded || e4Switching)return;
        new android.app.AlertDialog.Builder(this).setTitle("Timeline recovery required")
                .setMessage("An interrupted or invalid timeline prevents automatic reopening. Open the latest verified canonical cartridge save? No machine state will be loaded; all histories remain preserved.")
                .setNegativeButton("Cancel",null)
                .setPositiveButton("Open canonical",(d,w)->startRuntimeOpen(offer.rom,offer.admission,false,true)).show();
    }

    private boolean reopenCoherentTimeline(HistoricalBranchStore.Branch branch,byte[] nativeSave,byte[] machine) {
        byte[] rom=activeRom;
        if(!supportsCoherentCheckpoint() || rom==null || nativeSave==null || nativeSave.length!=activeRuntime.sram)
            return false;
        activeBranch=branch;
        activeSaveStore=branch==null?saveStore:branch.saves;
        lastAutoRecord=null;nativeProgressChanged=false;
        userPaused=true;
        try {
            if(initializeForTimeline(branch)!=null || NativeDs.load(rom)!=null)return false;
            nativeGameLoaded=true;
            if(NativeDs.saveSize()!=nativeSave.length)return false;
            String issue=machine==null?NativeDs.restore(nativeSave):
                    NativeDs.restoreCoherentCheckpoint(machine,nativeSave);
            if(issue!=null || !Arrays.equals(nativeSave,NativeDs.snapshot()))return false;
            loaded=true;
            frames=0;
            E4JourneyEvidence.record(this,"E4P_NATIVE_REOPEN machine="+(machine!=null)+
                    " branch="+(branch==null?"canonical":branch.id)+" nativeSha="+ActiveTimelineStore.sha256(nativeSave)+
                    (machine==null?"":" mainRamVerified=4194304 machineSha="+ActiveTimelineStore.sha256(machine)));
            return true;
        } catch(RuntimeException | OutOfMemoryError failure) {return false;}
    }

    private EmulatorSessionOwner.RestoreDisposition restoreBranch(HistoricalBranchStore.Branch branch) {
        byte[] rom = activeRom;
        if (branch == null || rom == null || gameId == null || !gameId.equals(branch.identity.romSha256))
            return EmulatorSessionOwner.RestoreDisposition.FAILED;
        if(ordinaryNativeRoute(branch.systemDirectory.toFile(),branch.coreDataDirectory.toFile())!=null)
            return EmulatorSessionOwner.RestoreDisposition.FAILED;
        activeBranch = branch;
        activeSaveStore = branch.saves; // Branch routing is installed before state load can touch EEPROM.
        try {
            retireCoreWithoutSave();
            String issue = NativeDs.initialize(branch.systemDirectory.toString(), branch.coreDataDirectory.toString());
            if (issue != null) throw new IllegalStateException(issue);
            coreReady = true;
            reattachSurfaces();
            issue = NativeDs.load(rom);
            if (issue != null) throw new IllegalStateException(issue);
            nativeGameLoaded = true;
            issue = NativeDs.restoreCheckpoint(branch.machineState(), branch.nativeSave());
            if (issue != null) throw new IllegalStateException(issue);
            loaded = true;
            frames = 0;
            userPaused = true;
            return EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED;
        } catch (RuntimeException restoreFailure) {
            android.util.Log.e("PlumpDS", "Historical DS restore failed; retiring the core and preserving both timelines",
                    restoreFailure);
        }
        try { retireCoreWithoutSave(); } catch (RuntimeException ignored) { }
        return EmulatorSessionOwner.RestoreDisposition.FAILED;
    }

    private String ordinaryNativeRoute(File system,File coreData) {
        if (!"production".equals(BuildConfig.FLAVOR)) return null;
        try {
            java.nio.file.Path root=ProductionSaveRoots.open(this).toPath();
            NativeStorePaths.require(root,system.toPath());
            NativeStorePaths.require(root,coreData.toPath());
            return null;
        } catch(IOException badRoute) { return "DS save library could not be verified; saved files were kept."; }
    }

    private String initializeForTimeline(HistoricalBranchStore.Branch branch) {
        File system = branch == null ? systemDirectory : branch.systemDirectory.toFile();
        File coreData = branch == null ? canonicalCoreDirectory : branch.coreDataDirectory.toFile();
        String route=ordinaryNativeRoute(system,coreData);
        if(route!=null) return route;
        retireCoreWithoutSave();
        String issue = NativeDs.initialize(system.getAbsolutePath(), coreData.getAbsolutePath());
        if (issue != null) return issue;
        coreReady = true;
        reattachSurfaces();
        return null;
    }

    private void reattachSurfaces() {
        if (topDisplay != null && topDisplay.getHolder().getSurface().isValid())
            NativeDs.topSurface(topDisplay.getHolder().getSurface());
        if (bottom != null && bottom.getHolder().getSurface().isValid())
            NativeDs.bottomSurface(bottom.getHolder().getSurface());
    }

    private void retireCoreWithoutSave() {
        if (coreReady) NativeDs.shutdown();
        coreReady = nativeGameLoaded = loaded = false;
        frames = 0;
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
        foreground=true;
        if ("production".equals(BuildConfig.FLAVOR) && loaded && userPaused)
            pauseButton.setText(sessionOwner.needsPauseRetry(hostToken) ? R.string.pause_retry : R.string.pause_resume);
        if(BuildConfig.E4M_RUNTIME && supportsCoherentCheckpoint()) {
            if(loaded && !userPaused && !e4Switching && !runtimePrompt && !runtimePicker &&
                    !sessionOwner.isCurrentRun(hostToken,runToken))resumeRuntimeAsync();
            return;
        }
        if (loaded && !userPaused && !e4Switching && !runtimePrompt && !runtimePicker && !sessionOwner.resume(hostToken))
            message("DS resume blocked; prior stop, save or receipt is unresolved");
        documentImport.resume();
    }

    @Override protected void onPause() {
        foreground=false;
        if (documentImport.pause()) {
            runtimeOpenButton.setText(R.string.cartridge_open);
            message(getString(R.string.cartridge_backgrounded));
        }
        if(BuildConfig.E4M_RUNTIME && supportsCoherentCheckpoint() && hostToken!=null) {
            if(!e4Switching || automaticQueued.get() || periodicStoppedForBackground || runtimeResumePending) {
                stopForLifecycle();
                if(!e4Switching)queueLifecyclePause(runtimePicker?"switch":"background");
            }
        } else if (hostToken != null && !(BuildConfig.E4_SLICE && e4Switching)) {
            final EmulatorSessionOwner.HostToken pauseHost = hostToken;
            String reason = runtimePicker ? "switch" : "background";
            if ("production".equals(BuildConfig.FLAVOR)) {
                EmulatorSessionOwner.PauseDetails details = sessionOwner.pauseWithDetails(pauseHost, reason);
                if (!details.saved()) reportPauseFailure(pauseHost, details,
                        "DS background pause unresolved; core switch and resume are blocked");
            } else if (!sessionOwner.pause(pauseHost, reason)) {
                message("DS background pause unresolved; core switch and resume are blocked");
            }
        }
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        if(BuildConfig.E4M_RUNTIME)state.putBoolean("runtime-picker",runtimePicker);
        super.onSaveInstanceState(state);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if(BuildConfig.DEBUG && BuildConfig.E4M_RUNTIME && !e4Destroyed &&
                RUNTIME_HANDOFF.owns(runtimeClient)) {
            if(intent.hasExtra("dev.plump.emulator.E4S_ROLL")&&!e4Switching)
                testRollingRetention=intent.getBooleanExtra("dev.plump.emulator.E4S_ROLL",false);
            if(intent.hasExtra("dev.plump.emulator.E4R_BASELINE")&&!e4Switching)
                baselineAutomatic=intent.getBooleanExtra("dev.plump.emulator.E4R_BASELINE",false);
            if(intent.hasExtra("dev.plump.emulator.E4R_DELAY_PUBLICATION_MS"))
                testPublicationDelayMs=Math.max(0,Math.min(8000,intent.getIntExtra("dev.plump.emulator.E4R_DELAY_PUBLICATION_MS",0)));
            if(intent.getBooleanExtra("dev.plump.emulator.E4R_CANCEL_PUBLICATION",false))testCancelPublication=true;
            if(intent.getBooleanExtra("dev.plump.emulator.E4R_FAIL_CAPTURE",false))failNextCapture=true;
            if(intent.getBooleanExtra("dev.plump.emulator.E4R_HOLD_CAPTURE",false))holdNextCapture=true;
            if(intent.hasExtra("dev.plump.emulator.E4Q_INTERVAL_MS"))
                automaticIntervalMs=Math.max(5000,Math.min(600000,intent.getLongExtra("dev.plump.emulator.E4Q_INTERVAL_MS",120000)));
            if(intent.hasExtra("dev.plump.emulator.E4Q_HISTORY_LIMIT"))
                automaticHistoryLimit=Math.max(1,Math.min(16,intent.getIntExtra("dev.plump.emulator.E4Q_HISTORY_LIMIT",8)));
            if(intent.getBooleanExtra("dev.plump.emulator.E4Q_HOLD_PUBLICATION",false))
                testHoldCheckpointPublication=true;
            if(intent.getBooleanExtra("dev.plump.emulator.E4O_RECREATE_ON_ADMISSION",false))
                testRecreateOnAdmission=true;
            if(intent.getBooleanExtra("dev.plump.emulator.E4O_RECREATE",false))
                recreate();
        }
    }

    private void maybeRetireRuntimeHost() {
        if(!e4Destroyed || runtimeRetiring || e4Switching || runtimeRead!=null ||
                !RUNTIME_HANDOFF.owns(runtimeClient))return;
        runtimeRetiring=true;
        // On retry, keep original bytes: close may already have unloaded game.
        if(runtimeKeepProgress && retiringSnapshot==null && loaded &&
                activeRom!=null && activeRuntime!=null)
            retiringSnapshot=new RuntimeResume(activeRom,activeRuntime,userPaused);
        finishRuntimeMemory();
        E4JourneyEvidence.record(this,"E4O_HANDOFF_RETIRE_START snapshot="+(retiringSnapshot!=null));
        EmulatorSessionOwner.HostToken token=hostToken;
        final long retiredFrame=frames;
        new Thread(()->{
            boolean clean=token==null || sessionOwner.closeHost(token);
            runOnUiThread(()->{
                runtimeRetiring=false;
                if(clean)hostToken=null;
                E4JourneyEvidence.record(this,"E4O_HANDOFF_RETIRE_DONE success="+clean);
                RuntimeResume snapshot=clean?retiringSnapshot:null;
                CheckpointStore.Record boundary=lastAutoRecord;
                if(snapshot!=null && boundary!=null && retiredFrame>0 && boundary.captureFrame==retiredFrame &&
                        boundary.identity.romSha256.equals(snapshot.admission.sha))
                    snapshot=new RuntimeResume(snapshot.rom,snapshot.admission,snapshot.paused,boundary.id);
                if(clean)retiringSnapshot=null;
                RUNTIME_HANDOFF.retired(runtimeClient,clean,snapshot);
            });
        },"Plump-runtime-retirement").start();
    }

    @Override protected void onDestroy() {
        documentImport.close();
        if(BuildConfig.E4M_RUNTIME) {
            e4Destroyed=true;
            synchronized(automaticLifecycleGate) {
                foreground=false;
                if(automaticQueued.get()){periodicStoppedForBackground=true;running.set(false);frameCheckpointMailbox.cancelPending();}
            }
            runtimeKeepProgress=!isFinishing() || isChangingConfigurations() ||
                    RUNTIME_HANDOFF.hasReplacement(runtimeClient);
            RUNTIME_HANDOFF.withdrawn(runtimeClient);
            pendingRuntimeUri=null;runtimePrompt=false;
            E4JourneyEvidence.record(this,"E4O_ACTIVITY_DESTROY read="+(runtimeRead!=null)+
                    " switching="+e4Switching+" retain="+runtimeKeepProgress);
            if(runtimeRead!=null)cancelRuntimeRead();
            maybeRetireRuntimeHost();
        } else if (BuildConfig.E4_SLICE) {
            e4Destroyed = true;
            if (!e4Switching && hostToken != null) {
                // Allocation, native close and hashing must not block Android's UI thread.
                new Thread(() -> {
                    if (!sessionOwner.closeHost(hostToken))
                        android.util.Log.e("PlumpE4A", "E4A close unresolved; app restart must reconcile safely");
                }, "Plump-E4A-close-worker").start();
            }
        } else if (ordinaryHost != null) {
            e4Destroyed = true;
            ordinaryHost.destroy(hostToken);
        } else if (hostToken != null && !sessionOwner.closeHost(hostToken))
            android.util.Log.e("PlumpDS", "DS host close unresolved; retaining core ownership to prevent unsafe reuse");
        super.onDestroy();
    }
}

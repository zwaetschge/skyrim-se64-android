/* SE64 M3 shell activity: SDLActivity subclass that (1) wires app-storage
 * paths to the native shell before SDL_main starts, (2) runs the SAF import
 * of the user-selected Skyrim Data folder with a SHA-256 manifest, and
 * (3) prepares the app-storage saves directory. The native side is the
 * driver-entry stub in app/src/main/cpp/se64_main.c. */
package com.plum.se64;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.hardware.input.InputManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.TextView;
import android.view.Gravity;
import android.graphics.Color;
import android.os.PowerManager;
import android.util.Log;
import android.view.View;
import android.view.MotionEvent;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import org.libsdl.app.SDLControllerManager;
import android.view.WindowManager;

import org.libsdl.app.SDLActivity;
import org.libsdl.app.SDLSurface;
import org.libsdl.app.TouchGamepad;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.nio.file.Files;
import android.widget.RelativeLayout;

public class Se64Activity extends SDLActivity {
    private static final String TAG = "se64";
    private static final int REQUEST_DATA_TREE = 0x5334;
    private static final int REQUEST_IMAGE_FILE = 0x5335;
    private static final int REQUEST_INPUT_FILE = 0x5336;
    private static final int REQUEST_RECORD_AUDIO = 0x5337;

    private File dataDir;      /* imported Skyrim Data tree (app storage) */
    private File savesDir;     /* player saves (app storage, never SAF) */
    private File filesDir;     /* general app files */
    private File runDir;       /* OBB run directory used as the original game's cwd */
    private File manifestFile;
    private File imageFile;    /* staged game image (SAF single-file import) */
    private File inputFile;    /* staged driver input fixture */
    private boolean dataReady;
    private PowerManager.WakeLock importWake;
    private Se64TouchControls touchControls;
    private Se64TextInputView textInput;
    private Se64FrameView frameView;
    private CoopSidecarManager coopSidecar; /* null when solo (se64.coop absent) */
    private Se64VoiceEngine voiceEngine;    /* null when solo (se64.coop absent) */
    private CoopOverlayView coopOverlay;    /* null when solo (se64.coop absent) */
    private Se64SkseOverlayView skseOverlay; /* null unless SKSE/Prisma/SMF UI mod deployed */
    private Se64InGameMenuOverlay inGameMenu; /* unified Skyrim side-drawer menu: Co-op + Voice + Touch + Tools */
    private boolean selectButtonHeld; /* tracks Select/Back gamepad chord for Select+L1 (menu) / Select+R1 (mic) / Select+Start (native Co-op) */
    private boolean l3ButtonHeld; /* tracks L3 for L3+R3 native Skyrim Co-op MessageBoxMenu chord */
    private int extraButtonCKeyCode; /* mapped Android KeyEvent.KEYCODE_* for handheld M1 (KEYCODE_BUTTON_C), 0=off */
    private int extraButtonZKeyCode; /* mapped Android KeyEvent.KEYCODE_* for handheld M2 (KEYCODE_BUTTON_Z), 0=off */
    private Se64SkseUiShmBridge ctxShmBridge; /* lock-free live game-context telemetry for adaptive touch */
    private Se64PerfCtlBridge perfCtlBridge;  /* nt85: live color grade + ADPF/thermal/VFS telemetry */
    private int timedAutosaveMin;
    private long lastAutosaveUptimeMs;
    private TextView autosaveToast;
    private static final long AUTOSAVE_POLL_MS = 15_000L;
    private final Runnable autosavePollTask = new Runnable() {
        @Override public void run() {
            if (!lifecycle.active() || timedAutosaveMin <= 0) return;
            long now = android.os.SystemClock.uptimeMillis();
            if (lastAutosaveUptimeMs == 0L) lastAutosaveUptimeMs = now;
            long intervalMs = timedAutosaveMin * 60_000L;
            if (now - lastAutosaveUptimeMs >= intervalMs && isSafeForTimedAutosave(lastCtxFlags)) {
                lastAutosaveUptimeMs = now;
                triggerQuicksaveNow();
            }
            progressHandler.postDelayed(this, AUTOSAVE_POLL_MS);
        }
    };
    private int lastCtxFlags = -1;
    private static final long CTX_POLL_MS = 125L;
    private final Runnable ctxPollTask = new Runnable() {
        @Override public void run() {
            if (!lifecycle.active()) return;
            if (ctxShmBridge != null) {
                int flags = ctxShmBridge.readCtxFlags();
                if (flags != lastCtxFlags) {
                    lastCtxFlags = flags;
                    if (touchControls != null) touchControls.setGameContext(flags);
                    if (inGameMenu != null) inGameMenu.setLiveGameContext(flags);
                }
            }
            progressHandler.postDelayed(this, CTX_POLL_MS);
        }
    };
    private InputManager inputManager;
    private final InputManager.InputDeviceListener inputDeviceListener = new InputManager.InputDeviceListener() {
        @Override public void onInputDeviceAdded(int deviceId) { updatePhysicalGamepadState(); }
        @Override public void onInputDeviceRemoved(int deviceId) { updatePhysicalGamepadState(); }
        @Override public void onInputDeviceChanged(int deviceId) { updatePhysicalGamepadState(); }
    };
    private final Se64Lifecycle lifecycle = new Se64Lifecycle();
    private boolean startupFailed;
    private android.widget.LinearLayout bootProgressCard;
    private TextView bootProgressTitle;
    private android.widget.ProgressBar bootProgressBar;
    private TextView bootProgressDetail;
    private TextView bootProgressHint;
    private boolean bootProgressDismissed;
    private long bootProgressStartUptimeMs;
    private boolean bootProgressWarmCache;
    private int bootProgressPermille;
    private long bootProgressShmInitSeq = -1L;
    private long bootProgressShmInitMs = -1L;
    private final Se64SkseUiShmBridge.Snapshot bootProgressShmSnap = new Se64SkseUiShmBridge.Snapshot();
    private final Handler progressHandler = new Handler(Looper.getMainLooper());
    /* Auto-hide: once THIS process publishes a fresh live menu/world context (CTX_VALID),
       or as a safety net after 60 s of complete I/O+JIT inactivity post-Vulkan-init. */
    private static final long BOOT_PROGRESS_IDLE_MS = 60_000;
    private long bootProgressLastReads = -1;
    private long bootProgressLastJitBytes = -1;
    private long bootProgressLastChange;
    private long measureJitCacheBytes() {
        if (filesDir == null) return 0L;
        File dir = new File(filesDir, "jit-cache");
        File[] list = dir.listFiles();
        if (list == null) return 0L;
        long total = 0L;
        for (File f : list) {
            if (f.isFile()) total += f.length();
        }
        return total;
    }

    private boolean isLazyJitRuntime() {
        String libDir = getApplicationInfo().nativeLibraryDir;
        if (libDir == null) return false;
        return new File(libDir, "libse64jit.so").isFile()
                && !new File(libDir, "libse64native.so").isFile();
    }

    private final Runnable updateBootProgress = new Runnable() {
        @Override public void run() {
            if (!lifecycle.active() || bootProgressDismissed || bootProgressCard == null) return;
            long now = android.os.SystemClock.uptimeMillis();
            if (bootProgressStartUptimeMs == 0L) bootProgressStartUptimeMs = now;
            long elapsedSec = (now - bootProgressStartUptimeMs) / 1000L;
            // Instant auto-hide as soon as THIS session (fresh seq/timestamp, never stale SHM!)
            // publishes a live menu / loading / world context.
            if (elapsedSec >= 6 && ctxShmBridge != null
                    && ctxShmBridge.readSnapshot(bootProgressShmSnap)
                    && (bootProgressShmSnap.seq != bootProgressShmInitSeq
                        || bootProgressShmSnap.updatedMs != bootProgressShmInitMs)
                    && (bootProgressShmSnap.ctxFlags & Se64SkseUiShmBridge.CTX_VALID) != 0) {
                Log.i(TAG, "boot progress: fresh live game context active (seq="
                        + bootProgressShmSnap.seq + "); hiding banner");
                dismissBootProgress();
                return;
            }
            long[] measured = nativeReadProgress();
            long reads = (measured != null && measured.length == 2) ? measured[0] : 0L;
            long bytes = (measured != null && measured.length == 2) ? measured[1] : 0L;
            boolean lazy = isLazyJitRuntime();
            long jitBytes = lazy ? measureJitCacheBytes() : 0L;

            Se64BootProgress.State st = Se64BootProgress.compute(
                    reads, bytes, lazy, jitBytes, bootProgressWarmCache, elapsedSec, bootProgressPermille);
            bootProgressPermille = st.permille;
            if (bootProgressTitle != null) bootProgressTitle.setText(st.title);
            if (bootProgressBar != null) bootProgressBar.setProgress(st.permille);
            if (bootProgressDetail != null) bootProgressDetail.setText(st.detail);
            if (bootProgressHint != null) bootProgressHint.setText(st.hint);

            boolean changed = (reads != bootProgressLastReads) || (jitBytes != bootProgressLastJitBytes);
            if (changed) {
                bootProgressLastReads = reads;
                bootProgressLastJitBytes = jitBytes;
                bootProgressLastChange = now;
            } else if (reads >= 400 && (!lazy || jitBytes >= 18_000_000L)
                    && now - bootProgressLastChange >= BOOT_PROGRESS_IDLE_MS) {
                Log.i(TAG, "boot progress idle at " + reads + " reads / " + jitBytes + " jitB; hiding banner");
                dismissBootProgress();
                return;
            }
            progressHandler.postDelayed(this, 500);
        }
    };

    /* Implemented in app/src/main/cpp/se64_main.c (libmain.so). */
    public static native void nativeSetPaths(String dataDir, String savesDir, String filesDir, String profileDir, String privateDir);
    public static native void nativeSetDisplayRotation(int rotation);
    public static native void nativeSetAppLifecycle(int flags);
    public static native long[] nativeReadProgress();
    public static native void nativeBackKey(boolean down);
    public static native void nativeBackPressed();
    public static native void nativeImportFinished(int copied, int verified, int failed, long bytes, long ms);
    /* libmain.so driver build (SE64_ANDROID_DRIVER): packaged .so dir + argv paths. */
    public static native void nativeSetRuntime(String nativeLibDir, String image, String input, String output);
    public static native void nativeRequestShutdown();

    static void requestCleanShutdown() {
        try {
            nativeRequestShutdown();
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "nativeRequestShutdown unavailable: " + e);
        } catch (Throwable t) {
            Log.w(TAG, "nativeRequestShutdown failed: " + t);
        }
    }

    @Override
    protected String[] getLibraries() {
        return new String[]{"SDL2", "main"};
    }

    @Override
    protected String[] getArguments() {
        return new String[]{"--se64-m3-shell"};
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyImmersiveFullscreen();
        Se64Diagnostics.logFingerprint();
        Se64Diagnostics.logExternalState();
        filesDir = getFilesDir();
        File obbRoot = getObbDir();
        runDir = obbRoot == null ? new File(filesDir, "run") : new File(obbRoot, "run");
        File obbRunData = new File(new File(runDir, "Game"), "Data");
        dataDir = obbRunData;
        /* Private persistent storage is independent of OBB/run replacement. */
        String playerProfile = getSharedPreferences("se64", MODE_PRIVATE).getString("playerProfile", "default");
        File profileDir;
        try {
            profileDir = Se64PlayerProfile.prepare(filesDir, playerProfile);
            Log.i(TAG, "persistent profile ready uid=" + android.os.Process.myUid()
                    + " canonical=" + profileDir);
        } catch (Exception e) {
            Log.e(TAG, "persistent profile preparation failed", e);
            showStartupError(getString(R.string.se64_prepare_failed, e.getMessage()));
            return;
        }
        savesDir = new File(profileDir, "Documents/My Games/Skyrim Special Edition GOG/Saves");
        manifestFile = new File(filesDir, "data-manifest.tsv");
        imageFile = new File(runDir, "Game-image.bin");
        inputFile = new File(runDir, "Game-input.bin");
        if (!runDir.isDirectory() && !runDir.mkdirs()) Log.e(TAG, "cannot create OBB run dir " + runDir);
        stageRunInputs(obbRoot);
        try {
            boolean aeActive = Se64ConfigStore.syncAnniversaryPrefs(runDir, profileDir);
            Se64ConfigStore.syncAspectFovIni(runDir, profileDir, Se64ConfigStore.readGraphics(runDir));
            Log.i(TAG, "anniversary prefs synced aeActive=" + aeActive);
        } catch (Exception e) {
            Log.w(TAG, "syncAnniversaryPrefs failed: " + e.getMessage());
        }
        try {
            if (Se64SksePexGenerator.ensureSksePexUpToDate(runDir)) {
                Log.i(TAG, "upgraded deployed SKSE.pex with GetScriptVersionRelease=72");
            }
        } catch (Exception e) {
            Log.w(TAG, "ensureSksePexUpToDate failed: " + e.getMessage());
        }
        if (Files.isSymbolicLink(dataDir.toPath()) && !dataDir.delete())
            Log.e(TAG, "cannot remove stale Game/Data symlink " + dataDir);
        File[] existingData = dataDir.listFiles();
        boolean obbDataPresent = dataDir.isDirectory();
        dataReady = existingData != null && existingData.length > 0;
        try { new File(runDir, "Game").mkdirs(); new File(runDir, "WritableData").mkdirs();
            new File(runDir, "LocalAppData").mkdirs(); new File(runDir, "Documents").mkdirs();
            new File(runDir, "captures").mkdirs(); new File(runDir, "logs").mkdirs();
            if (!dataDir.isDirectory() && !dataDir.mkdirs()) Log.e(TAG, "cannot create real Game/Data " + dataDir);
        } catch (Exception e) { Log.e(TAG, "run dir setup failed", e); }
        Se64Diagnostics.logDir("filesDir", filesDir);
        Se64Diagnostics.logDir("dataDir", dataDir);
        Se64Diagnostics.logDir("savesDir", savesDir);
        Se64Diagnostics.logNativeLibs(this);
        installTouchControls();
        try {
            /* libmain.so was loaded by SDLActivity.onCreate() above. */
            nativeSetPaths(dataDir.getAbsolutePath(), savesDir.getAbsolutePath(), runDir.getAbsolutePath(), profileDir.getAbsolutePath(), filesDir.getAbsolutePath());
            publishDisplayRotation();
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "nativeSetPaths failed (libmain not loaded?): " + e);
            showStartupError(getString(R.string.se64_init_failed, e.getMessage()));
            return;
        }
        if (dataReady || obbDataPresent) {
            if (dataReady) {
                Log.i(TAG, "using GOG Data from OBB run directory: " + dataDir);
            } else {
                Log.e(TAG, "OBB Data directory exists but cannot be listed; skipping SAF picker: " + dataDir);
            }
            nativeImportFinished(0, 0, 0, 0, 0);
        } else {
            pickDataFolder();
        }
        ensureDriverInputs();
    }

    /* Re-applied on every event after which Android may have shown the bars
     * again: create, resume, focus gain, surface/configuration change and any
     * system-UI visibility change. Immediate plus one delayed pass, because the
     * system shows the navigation bar after the focus callback on resume. */
    private final Runnable immersiveRunnable = new Runnable() {
        @Override public void run() { Se64Immersive.apply(Se64Immersive.forWindow(getWindow())); }
    };

    private void applyImmersiveFullscreen() {
        immersiveRunnable.run();
        View decor = getWindow().getDecorView();
        decor.removeCallbacks(immersiveRunnable);
        decor.postDelayed(immersiveRunnable, 300);
    }

    private void publishDisplayRotation() {
        try {
            android.view.Display display = getDisplay();
            if (display != null) nativeSetDisplayRotation(display.getRotation());
        } catch (Throwable t) {
            Log.w(TAG, "publishDisplayRotation failed: " + t);
        }
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyImmersiveFullscreen();
        publishDisplayRotation();
    }

    @Override
    public void onSystemUiVisibilityChange(int visibility) {
        super.onSystemUiVisibilityChange(visibility);
        applyImmersiveFullscreen();
    }

    private Se64FocusResume.Target focusTarget(final KeyEvent joystickEvent) {
        return new Se64FocusResume.Target() {
            @Override public boolean surfaceHasFocus() { return mSurface != null && mSurface.hasFocus(); }
            @Override public void requestSurfaceFocus() { if (mSurface != null) mSurface.requestFocus(); }
            @Override public boolean textInputShown() { return textInput != null && textInput.isShown64(); }
            @Override public void hideTextInput() { if (textInput != null) textInput.hide(); }
            @Override public void cancelTouchState() {
                if (touchControls != null) touchControls.cancelTouchState();
                else TouchGamepad.reset();
            }
            @Override public boolean dispatchJoystickKey() {
                return mSurface != null && joystickEvent != null
                        && SDLActivity.handleKeyEvent(mSurface, joystickEvent.getKeyCode(), joystickEvent, null);
            }
        };
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersiveFullscreen();
        Se64FocusResume.onWindowFocusChanged(hasFocus, focusTarget(null));
        lifecycle.focused(hasFocus);
        publishLifecycle("focus");
    }

    /* Called from native (se64_main.c) when the driver actually starts. Keeps
     * the process foreground for the whole run; failures never affect the
     * driver. */
    public static void driverStarted() {
        Log.i(TAG, "driver started: keeping screen on and process foreground");
        try {
            Se64DriverService.start(SDLActivity.getContext());
        } catch (Exception e) {
            Log.e(TAG, "driver foreground service start failed: " + e);
        }
    }

    /* Called from native when the driver child/main exits. kind/code/signal
     * mirror se64_exit_record64.h (UNKNOWN=0, NORMAL=1, SIGNAL=2, STOP=3). */
    public static void driverExit(int kind, int code, int signal, long runtimeMs, long lastFrame) {
        String description = Se64DriverExit.describe(kind, code, signal, runtimeMs, lastFrame);
        Log.i(TAG, "DRIVER EXIT: " + description);
        Context context = SDLActivity.getContext();
        if (context instanceof Se64Activity) {
            ((Se64Activity) context).stopCoopSidecar();
        }
        if (context instanceof Se64Activity && (kind != 1 || code != 0)) {
            Se64Activity activity = (Se64Activity) context;
            String message = kind == Se64DriverExit.KIND_NORMAL && code == 7 && lastFrame == 0
                    ? activity.getString(R.string.se64_profile_failed)
                    : description;
            activity.showGameError(R.string.se64_stopped, message);
        }
        try {
            Se64DriverService.stop(SDLActivity.getContext());
        } catch (Exception e) {
            Log.w(TAG, "driver foreground service stop failed: " + e);
        }
        // The native watchdog reports the real wait status before this call.
        // Finish on the UI thread after a successful original Quit; SDL's
        // ordinary Activity teardown then joins its own native shell thread.
        if (Se64DriverExit.shouldFinishActivity(kind, code, signal)) {
            if (context instanceof Se64Activity) {
                final Se64Activity activity = (Se64Activity) context;
                activity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (!activity.isFinishing() && !activity.isDestroyed()) activity.finish();
                    }
                });
            }
        }
    }

    private void showStartupError(String message) {
        showGameError(R.string.se64_start_failed, message);
    }

    private void showGameError(int title, String message) {
        startupFailed = true;
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            new AlertDialog.Builder(this).setTitle(title)
                    .setMessage(getString(R.string.se64_error_details, message))
                    .setCancelable(false).setPositiveButton(R.string.se64_close, (dialog, which) -> finish())
                    .show();
        });
    }

    // The transparent controller overlay consumes fingers. Physical mouse
    // buttons/motion and gamepad axes belong to SDL's actual surface instead.
    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if ((event.getSource() & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
                && mSurface != null) return mSurface.onTouch(mSurface, event);
        if (touchControls != null && event.getActionMasked() == MotionEvent.ACTION_DOWN)
            touchControls.setPadHidden(false);
        return super.dispatchTouchEvent(event);
    }

    private static boolean fromGamepad(InputEvent event) {
        int src = event.getSource();
        return (src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                || (src & InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD;
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (touchControls != null && fromGamepad(event)) touchControls.setPadHidden(true);
        if ((event.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK)
            return SDLControllerManager.handleJoystickMotionEvent(event);
        if ((event.getSource() & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
                && mSurface != null) return mSurface.dispatchGenericMotionEvent(event);
        return super.dispatchGenericMotionEvent(event);
    }

    private void installTouchControls() {
        if (mLayout == null) {
            Log.e(TAG, "SDL layout is unavailable; touch controls disabled");
            return;
        }
        File layoutFile = new File(getFilesDir(), "touch-layout.json");
        frameView = new Se64FrameView(this, runDir);
        frameView.setLayoutParams(new RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                RelativeLayout.LayoutParams.MATCH_PARENT));
        frameView.setClickable(false);
        mLayout.addView(frameView);
        frameView.setActive(lifecycle.active());
        touchControls = new Se64TouchControls(this, layoutFile);
        frameView.setFrameSizeListener(touchControls::setGuestFrameSize);
        touchControls.setLayoutParams(new RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                RelativeLayout.LayoutParams.MATCH_PARENT));
        touchControls.setClickable(true);
        mLayout.addView(touchControls);
        // Soft keyboard for the original's text fields (RaceSexMenu name, saves):
        // a 1-px focus target beneath the overlay; the overlay's KB button toggles it.
        textInput = new Se64TextInputView(this);
        textInput.setLayoutParams(new RelativeLayout.LayoutParams(1, 1));
        textInput.setStateListener(shown -> {
            Se64FocusResume.onTextInputVisibility(shown, focusTarget(null));
            if (touchControls != null) touchControls.postInvalidate();
        });
        mLayout.addView(textInput);
        touchControls.setKeyboardHost(new Se64TouchControls.KeyboardHost() {
            @Override public void toggleKeyboard() {
                if (textInput.isShown64()) { textInput.hide(); if (mSurface != null) mSurface.requestFocus(); }
                else textInput.show();
            }
            @Override public boolean keyboardShown() { return textInput.isShown64(); }
        });
        float d = getResources().getDisplayMetrics().density;
        boolean lazyRt = isLazyJitRuntime();
        long initialJitBytes = lazyRt ? measureJitCacheBytes() : 0L;
        bootProgressWarmCache = lazyRt && initialJitBytes >= 15_000_000L;
        bootProgressStartUptimeMs = android.os.SystemClock.uptimeMillis();
        bootProgressLastChange = bootProgressStartUptimeMs;
        Se64BootProgress.State initState = Se64BootProgress.compute(
                0L, 0L, lazyRt, initialJitBytes, bootProgressWarmCache, 0L, 0);
        bootProgressPermille = initState.permille;

        bootProgressCard = new android.widget.LinearLayout(this);
        bootProgressCard.setOrientation(android.widget.LinearLayout.VERTICAL);
        bootProgressCard.setGravity(Gravity.CENTER_HORIZONTAL);
        bootProgressCard.setFocusable(false);
        bootProgressCard.setPadding(Math.round(18 * d), Math.round(11 * d), Math.round(18 * d), Math.round(10 * d));
        bootProgressCard.setBackground(Se64SkyrimTheme.panelBg(
                d, Se64SkyrimTheme.BG_SURFACE, lazyRt ? Se64SkyrimTheme.BORDER_GOLD : Se64SkyrimTheme.BORDER_IRON, false));

        bootProgressTitle = new TextView(this);
        bootProgressTitle.setText(initState.title);
        bootProgressTitle.setTextColor(lazyRt ? 0xFFF2D898 : Se64SkyrimTheme.TEXT_PRIMARY);
        bootProgressTitle.setTypeface(android.graphics.Typeface.SERIF, android.graphics.Typeface.BOLD);
        bootProgressTitle.setTextSize(13);
        bootProgressTitle.setGravity(Gravity.CENTER);
        bootProgressCard.addView(bootProgressTitle);

        bootProgressBar = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bootProgressBar.setMax(1000);
        bootProgressBar.setProgress(initState.permille);
        android.graphics.drawable.GradientDrawable track = new android.graphics.drawable.GradientDrawable();
        track.setColor(0xFF232730);
        track.setCornerRadius(4 * d);
        android.graphics.drawable.GradientDrawable fill = new android.graphics.drawable.GradientDrawable();
        fill.setColor(0xFFD4AF37);
        fill.setCornerRadius(4 * d);
        android.graphics.drawable.ClipDrawable clip = new android.graphics.drawable.ClipDrawable(
                fill, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL);
        android.graphics.drawable.LayerDrawable barDrawable = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{track, clip});
        barDrawable.setId(0, android.R.id.background);
        barDrawable.setId(1, android.R.id.progress);
        bootProgressBar.setProgressDrawable(barDrawable);
        android.widget.LinearLayout.LayoutParams barLp = new android.widget.LinearLayout.LayoutParams(
                Math.round(320 * d), Math.round(8 * d));
        barLp.topMargin = Math.round(7 * d);
        barLp.bottomMargin = Math.round(6 * d);
        bootProgressCard.addView(bootProgressBar, barLp);

        bootProgressDetail = new TextView(this);
        bootProgressDetail.setText(initState.detail);
        bootProgressDetail.setTextColor(Se64SkyrimTheme.TEXT_PRIMARY);
        bootProgressDetail.setTypeface(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.NORMAL);
        bootProgressDetail.setTextSize(11.5f);
        bootProgressDetail.setGravity(Gravity.CENTER);
        bootProgressCard.addView(bootProgressDetail);

        bootProgressHint = new TextView(this);
        bootProgressHint.setText(initState.hint);
        bootProgressHint.setTextColor(0xFFA8A399);
        bootProgressHint.setTypeface(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.NORMAL);
        bootProgressHint.setTextSize(10.5f);
        bootProgressHint.setGravity(Gravity.CENTER);
        android.widget.LinearLayout.LayoutParams hintLp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = Math.round(3 * d);
        bootProgressCard.addView(bootProgressHint, hintLp);

        RelativeLayout.LayoutParams progressLayout = new RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.WRAP_CONTENT, RelativeLayout.LayoutParams.WRAP_CONTENT);
        progressLayout.addRule(RelativeLayout.ALIGN_PARENT_TOP);
        progressLayout.addRule(RelativeLayout.CENTER_HORIZONTAL);
        progressLayout.topMargin = Math.round(52 * d);
        mLayout.addView(bootProgressCard, progressLayout);
        bootProgressCard.setOnClickListener(view -> dismissBootProgress());
        bootProgressCard.setOnLongClickListener(view -> { openCoopSetupDialog(); return true; });
        initCoopIfEnabled();
        initSkseOverlayIfPresent();
        initInGameMenuOverlay();
        ctxShmBridge = new Se64SkseUiShmBridge(runDir);
        if (ctxShmBridge.readSnapshot(bootProgressShmSnap)) {
            bootProgressShmInitSeq = bootProgressShmSnap.seq;
            bootProgressShmInitMs = bootProgressShmSnap.updatedMs;
        }
        applyUiConfigToTouch();
        registerInputDeviceMonitor();
        maybeHandleCoopSetupIntent(getIntent());
        publishLifecycle("views-ready");
        Log.i(TAG, "touch controls mode=" + touchControls.getTouchMode().id
                + " enabled=" + touchControls.touchEnabled()
                + " gamepad=" + touchControls.isPhysicalGamepadPresent()
                + "; layout=" + layoutFile.getAbsolutePath());
    }

    private void applyUiConfigToTouch() {
        Se64ConfigStore.UiConfig ui = Se64ConfigStore.readUiConfig(runDir);
        extraButtonCKeyCode = ui.extraButtonC != null ? ui.extraButtonC.androidKeyCode : 0;
        extraButtonZKeyCode = ui.extraButtonZ != null ? ui.extraButtonZ.androidKeyCode : 0;
        if (touchControls == null) return;
        touchControls.setOpacityPercent(ui.touchOpacity);
        touchControls.setContextAdaptive(ui.touchContextAdaptive);
        touchControls.setPhysicalGamepadPresent(!findPhysicalGamepadName().isEmpty());
        touchControls.setTouchMode(ui.touchMode);
    }

    private void registerInputDeviceMonitor() {
        try {
            inputManager = (InputManager) getSystemService(Context.INPUT_SERVICE);
            if (inputManager != null) {
                inputManager.registerInputDeviceListener(inputDeviceListener, progressHandler);
            }
        } catch (Throwable t) {
            Log.w(TAG, "InputManager listener unavailable: " + t.getMessage());
        }
    }

    private void updatePhysicalGamepadState() {
        if (touchControls == null) return;
        String gp = findPhysicalGamepadName();
        touchControls.setPhysicalGamepadPresent(!gp.isEmpty());
    }

    private String findPhysicalGamepadName() {
        try {
            int[] ids = InputDevice.getDeviceIds();
            for (int id : ids) {
                InputDevice dev = InputDevice.getDevice(id);
                if (dev == null || dev.isVirtual()) continue;
                int src = dev.getSources();
                boolean isGp = (src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
                boolean isJoy = (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
                if (!isGp && !isJoy) continue;
                String name = dev.getName();
                if (name == null) continue;
                String lower = name.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("fingerprint") || lower.contains("uinput")
                        || lower.contains("touch") || lower.contains("sensor")) continue;
                return name;
            }
        } catch (Throwable ignore) {}
        return "";
    }

    private void initInGameMenuOverlay() {
        if (runDir == null || mLayout == null || inGameMenu != null) return;
        inGameMenu = new Se64InGameMenuOverlay(this, runDir, filesDir, new Se64InGameMenuOverlay.Host() {
            @Override public void onCoopEnabled() { initCoopIfEnabled(); }
            @Override public void onCoopDisabled() { teardownCoop(); }
            @Override public void onCoopNativeUiChanged(boolean nativeUi) {
                if (coopOverlay != null) coopOverlay.setNativeUiMode(nativeUi);
            }
            @Override public void onTouchModeChanged(Se64ConfigStore.TouchMode mode, int opacityPct, boolean contextAdaptive) {
                if (touchControls != null) {
                    touchControls.setOpacityPercent(opacityPct);
                    touchControls.setContextAdaptive(contextAdaptive);
                    touchControls.setTouchMode(mode);
                }
            }
            @Override public void onVoiceConfigChanged(Se64ConfigStore.VoiceMode mode, int vadThresholdPct, int masterVolumePct) {
                if (voiceEngine != null) {
                    voiceEngine.setMode(mode);
                    voiceEngine.setVadThresholdPct(vadThresholdPct);
                    voiceEngine.setMasterVolumePct(masterVolumePct);
                }
                if (mode != Se64ConfigStore.VoiceMode.OFF && CoopSidecarManager.isCoopEnabled(runDir)) {
                    ensureMicPermissionIfNeeded();
                }
            }
            @Override public void onRequestMicPermission() {
                requestMicPermissionNow();
            }
            @Override public Se64VoiceEngine getVoiceEngine() { return voiceEngine; }
            @Override public void onToggleKeyboard() {
                if (textInput == null) return;
                if (textInput.isShown64()) { textInput.hide(); if (mSurface != null) mSurface.requestFocus(); }
                else textInput.show();
            }
            @Override public void onToggleConsole() {
                if (textInput == null) return;
                textInput.toggleConsoleWithKeyboard(() -> {
                    if (mSurface != null) mSurface.requestFocus();
                });
            }
            @Override public boolean hasSkseUi() { return skseOverlay != null; }
            @Override public void onOpenSksePanel() { if (skseOverlay != null) skseOverlay.togglePanel(); }
            @Override public void onOpenPhysiqueWheel() { if (skseOverlay != null) skseOverlay.toggleWheel(); }
            @Override public String describePhysicalGamepad() { return findPhysicalGamepadName(); }
            @Override public void onOpenTouchLayoutEditor() {
                if (touchControls != null) {
                    touchControls.setLayoutEditMode(true, () -> {
                        if (inGameMenu != null) inGameMenu.bringToFront();
                    });
                }
            }
            @Override public void onColorGradeChanged(int mode) {
                if (perfCtlBridge != null) perfCtlBridge.setColorGrade(mode);
                if (runDir != null) {
                    try {
                        Se64ConfigStore.GraphicsConfig gc = Se64ConfigStore.readGraphics(runDir);
                        gc.colorGrade = mode;
                        Se64ConfigStore.applyGraphics(runDir, gc, null);
                    } catch (Throwable t) {
                        Log.w(TAG, "persist colorGrade failed: " + t.getMessage());
                    }
                }
            }
            @Override public void onTimedAutosaveChanged(int minutes) {
                timedAutosaveMin = minutes;
                lastAutosaveUptimeMs = android.os.SystemClock.uptimeMillis();
                progressHandler.removeCallbacks(autosavePollTask);
                if (lifecycle.active() && timedAutosaveMin > 0) {
                    progressHandler.postDelayed(autosavePollTask, AUTOSAVE_POLL_MS);
                }
            }
            @Override public Se64PerfCtlBridge getPerfCtlBridge() { return perfCtlBridge; }
        });
        if (perfCtlBridge == null) {
            perfCtlBridge = new Se64PerfCtlBridge(runDir);
        }
        Se64ConfigStore.UiConfig uiCfg = Se64ConfigStore.readUiConfig(runDir);
        timedAutosaveMin = uiCfg.timedAutosaveMin;
        lastAutosaveUptimeMs = android.os.SystemClock.uptimeMillis();
        inGameMenu.setLayoutParams(new RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                RelativeLayout.LayoutParams.MATCH_PARENT));
        mLayout.addView(inGameMenu);
        inGameMenu.setActive(lifecycle.active());
    }

    private static boolean isSafeForTimedAutosave(int ctxFlags) {
        if (ctxFlags < 0) return false;
        if ((ctxFlags & Se64SkseUiShmBridge.CTX_VALID) == 0) return false;
        if ((ctxFlags & Se64SkseUiShmBridge.CTX_IN_WORLD) == 0) return false;
        int unsafe = Se64SkseUiShmBridge.CTX_MAIN_MENU
                | Se64SkseUiShmBridge.CTX_LOADING
                | Se64SkseUiShmBridge.CTX_DIALOGUE
                | Se64SkseUiShmBridge.CTX_INVENTORY
                | Se64SkseUiShmBridge.CTX_MAP
                | Se64SkseUiShmBridge.CTX_LOCKPICK
                | Se64SkseUiShmBridge.CTX_TEXT_INPUT
                | Se64SkseUiShmBridge.CTX_WEAPON_DRAWN;
        return (ctxFlags & unsafe) == 0;
    }

    private void triggerQuicksaveNow() {
        Log.i(TAG, "nt85 timed autosave: injecting F5 quicksave");
        SDLActivity.onNativeKeyDown(android.view.KeyEvent.KEYCODE_F5);
        progressHandler.postDelayed(() -> SDLActivity.onNativeKeyUp(android.view.KeyEvent.KEYCODE_F5), 90L);
        showAutosavePill();
    }

    private void showAutosavePill() {
        if (mLayout == null) return;
        if (autosaveToast == null) {
            float d = getResources().getDisplayMetrics().density;
            autosaveToast = new TextView(this);
            autosaveToast.setText(Se64I18n.tr(this, "Auto-Speichern...", "Auto-Saving..."));
            autosaveToast.setTextColor(0xFFF0DCAC);
            autosaveToast.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11.5f);
            autosaveToast.setPadding((int) (12 * d), (int) (5 * d), (int) (12 * d), (int) (5 * d));
            autosaveToast.setBackground(Se64SkyrimTheme.insetBg(d, Se64SkyrimTheme.BORDER_GOLD));
            RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(
                    RelativeLayout.LayoutParams.WRAP_CONTENT, RelativeLayout.LayoutParams.WRAP_CONTENT);
            lp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
            lp.addRule(RelativeLayout.ALIGN_PARENT_END);
            lp.topMargin = (int) (12 * d);
            lp.rightMargin = (int) (16 * d);
            autosaveToast.setLayoutParams(lp);
            mLayout.addView(autosaveToast);
        }
        autosaveToast.setVisibility(View.VISIBLE);
        autosaveToast.bringToFront();
        progressHandler.postDelayed(() -> {
            if (autosaveToast != null) autosaveToast.setVisibility(View.GONE);
        }, 2000L);
    }

    private void initSkseOverlayIfPresent() {
        if (runDir == null || mLayout == null) return;
        if (!Se64SkseUiShmBridge.isUiModPresent(runDir)) return;
        if (skseOverlay == null) {
            skseOverlay = new Se64SkseOverlayView(this, runDir);
            skseOverlay.setLayoutParams(new RelativeLayout.LayoutParams(
                    RelativeLayout.LayoutParams.MATCH_PARENT,
                    RelativeLayout.LayoutParams.MATCH_PARENT));
            mLayout.addView(skseOverlay);
            skseOverlay.setActive(lifecycle.active());
        }
    }

    private final CoopOverlayView.Host coopHost = new CoopOverlayView.Host() {
        @Override public void onCoopEnabled() { initCoopIfEnabled(); }
        @Override public void onCoopDisabled() { teardownCoop(); }
    };

    /** Opt-in co-op setup: strict no-op (zero views, zero processes) when se64.coop is absent. */
    private void initCoopIfEnabled() {
        if (runDir == null || !CoopSidecarManager.isCoopEnabled(runDir)) return;
        if (coopSidecar == null) {
            String nativeLibDir = getApplicationInfo().nativeLibraryDir;
            coopSidecar = new CoopSidecarManager(runDir, filesDir, nativeLibDir, new CoopSidecarManager.Logger() {
                @Override public void info(String msg) { Log.i(TAG, msg); }
                @Override public void warn(String msg) { Log.w(TAG, msg); }
                @Override public void error(String msg, Throwable t) { Log.e(TAG, msg, t); }
            });
        }
        coopSidecar.ensureRunning();
        if (voiceEngine == null) {
            voiceEngine = new Se64VoiceEngine(this, runDir);
        }
        voiceEngine.start();
        if (voiceEngine.getMode() != Se64ConfigStore.VoiceMode.OFF) {
            ensureMicPermissionIfNeeded();
        }
        if (coopOverlay == null && mLayout != null) {
            coopOverlay = new CoopOverlayView(this, runDir, filesDir, coopHost);
            coopOverlay.setLayoutParams(new RelativeLayout.LayoutParams(
                    RelativeLayout.LayoutParams.MATCH_PARENT,
                    RelativeLayout.LayoutParams.MATCH_PARENT));
            mLayout.addView(coopOverlay);
            coopOverlay.setActive(lifecycle.active());
        }
    }

    private void ensureMicPermissionIfNeeded() {
        try {
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQUEST_RECORD_AUDIO);
            }
        } catch (Throwable ignore) {}
    }

    private void requestMicPermissionNow() {
        try {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQUEST_RECORD_AUDIO);
        } catch (Throwable ignore) {}
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_RECORD_AUDIO) {
            if (voiceEngine != null) voiceEngine.refreshPermissionState();
            if (inGameMenu != null) inGameMenu.onMicPermissionResult();
        }
    }

    private void stopCoopSidecar() {
        if (voiceEngine != null) voiceEngine.close();
        if (coopSidecar != null) coopSidecar.stop();
    }

    private void teardownCoop() {
        stopCoopSidecar();
        voiceEngine = null;
        coopSidecar = null;
        if (coopOverlay != null) {
            coopOverlay.close();
            if (mLayout != null) mLayout.removeView(coopOverlay);
            coopOverlay = null;
        }
    }

    /** Opens the in-game Skyrim Co-op panel (falls back to setup dialog if menu not mounted). */
    public void openCoopSetupDialog() {
        if (runDir == null || isFinishing() || isDestroyed()) return;
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (inGameMenu != null) {
                inGameMenu.openToTab(0);
            } else {
                CoopOverlayView.showSetupDialog(this, runDir, filesDir, coopHost, null);
            }
        });
    }

    private void maybeHandleCoopSetupIntent(Intent intent) {
        if (intent == null) return;
        if ("com.plum.se64.ACTION_COOP_SETUP".equals(intent.getAction())
                || intent.getBooleanExtra("se64_coop_setup", false)) {
            openCoopSetupDialog();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        maybeHandleCoopSetupIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveFullscreen();
        boolean focused = hasWindowFocus();
        Se64FocusResume.onResume(focused, focusTarget(null));
        lifecycle.resumed(true);
        lifecycle.focused(focused);
        if (coopSidecar != null) coopSidecar.ensureRunning();
        if (voiceEngine != null) voiceEngine.start();
        publishLifecycle("resume");
    }

    @Override
    protected void onPause() {
        lifecycle.resumed(false);
        publishLifecycle("pause");
        stopCoopSidecar();
        if (textInput != null && textInput.isShown64()) textInput.hide();
        if (touchControls != null) touchControls.cancelTouchState();
        else TouchGamepad.reset();
        super.onPause();
    }

    private void publishLifecycle(String reason) {
        int flags = lifecycle.flags();
        nativeSetAppLifecycle(flags);
        if (frameView != null) frameView.setActive(lifecycle.active());
        if (coopOverlay != null) coopOverlay.setActive(lifecycle.active());
        if (skseOverlay != null) skseOverlay.setActive(lifecycle.active());
        if (inGameMenu != null) inGameMenu.setActive(lifecycle.active());
        progressHandler.removeCallbacks(updateBootProgress);
        if (lifecycle.active() && !bootProgressDismissed && bootProgressCard != null)
            progressHandler.post(updateBootProgress);
        progressHandler.removeCallbacks(ctxPollTask);
        if (lifecycle.active() && ctxShmBridge != null)
            progressHandler.post(ctxPollTask);
        progressHandler.removeCallbacks(autosavePollTask);
        if (lifecycle.active() && timedAutosaveMin > 0)
            progressHandler.postDelayed(autosavePollTask, AUTOSAVE_POLL_MS);
        Log.i(TAG, "lifecycle " + reason + " flags=" + flags);
    }

    @Override protected SDLSurface createSDLSurface(Context context) {
        return new SDLSurface(context) {
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
                super.surfaceChanged(holder, format, w, h);
                applyImmersiveFullscreen();
                publishDisplayRotation();
                // Publish only after SDL accepted size/orientation and started
                // or resumed its thread. No callback-order assumption.
                lifecycle.surface(mIsSurfaceReady && w > 0 && h > 0);
                publishLifecycle("surface-ready");
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                lifecycle.surface(false);
                publishLifecycle("surface-lost");
                super.surfaceDestroyed(holder);
            }
        };
    }

    @Override protected void onStop() {
        lifecycle.resumed(false);
        publishLifecycle("stop");
        super.onStop();
    }

    @Override protected void onDestroy() {
        lifecycle.resumed(false);
        lifecycle.focused(false);
        lifecycle.surface(false);
        publishLifecycle("destroy");
        teardownCoop();
        if (inputManager != null) {
            try { inputManager.unregisterInputDeviceListener(inputDeviceListener); } catch (Throwable ignore) {}
            inputManager = null;
        }
        if (ctxShmBridge != null) {
            ctxShmBridge.close();
            ctxShmBridge = null;
        }
        if (perfCtlBridge != null) {
            perfCtlBridge.close();
            perfCtlBridge = null;
        }
        progressHandler.removeCallbacks(autosavePollTask);
        if (inGameMenu != null) {
            inGameMenu.close();
            if (mLayout != null) mLayout.removeView(inGameMenu);
            inGameMenu = null;
        }
        if (skseOverlay != null) {
            skseOverlay.close();
            if (mLayout != null) mLayout.removeView(skseOverlay);
            skseOverlay = null;
        }
        if (!isChangingConfigurations()) {
            Se64DriverService.stop(this);
        }
        super.onDestroy();
        // Terminate the isolated game process after clean SDL/driver teardown so Android
        // never reuses stale SDL2 window or native static state on the next Play tap
        // (SDL_CreateWindow would fail with "Android only supports one window" and
        // se64_watch.kill_request would stay 1). Se64LauncherActivity lives in :launcher.
        if (!isChangingConfigurations()) {
            requestCleanShutdown();
            Log.i(TAG, "exiting game process cleanly for fresh next launch");
            android.os.Process.killProcess(android.os.Process.myPid());
        }
    }

    @Override public void onLowMemory() {
        Log.w(TAG, "low memory: guest state retained");
        super.onLowMemory();
    }

    @Override public void onTrimMemory(int level) {
        Log.w(TAG, "trim memory level=" + level + " active=" + lifecycle.active());
        super.onTrimMemory(level);
    }

    // Both Android's system back and SDL's native manualBackButton route to
    // the original Escape input, including a real key-up. No Activity finish.
    private void dismissBootProgress() {
        bootProgressDismissed = true;
        progressHandler.removeCallbacks(updateBootProgress);
        if (bootProgressCard != null) bootProgressCard.setVisibility(View.GONE);
    }

    @Override public void onBackPressed() {
        dismissBootProgress();
        if (touchControls != null && touchControls.isLayoutEditMode()) {
            touchControls.setLayoutEditMode(false, null);
            return;
        }
        if (inGameMenu != null && inGameMenu.isMenuOpen()) {
            inGameMenu.setMenuOpen(false);
            return;
        }
        if (skseOverlay != null && skseOverlay.isAnyOverlayOpen()) {
            skseOverlay.dismissOverlays();
            return;
        }
        nativeBackPressed();
    }
    @Override public void superOnBackPressed() { onBackPressed(); }
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        int action = event.getAction();

        /* Gamepad chords: Select+L1 toggles Side-Drawer Menu, Select+R1 toggles Mic Mute / holds PTT */
        if (keyCode == KeyEvent.KEYCODE_BUTTON_SELECT) {
            if (action == KeyEvent.ACTION_DOWN) selectButtonHeld = true;
            else if (action == KeyEvent.ACTION_UP) {
                selectButtonHeld = false;
                if (voiceEngine != null && voiceEngine.isPttHeld()) voiceEngine.setPttHeld(false);
            }
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_THUMBL) {
            if (action == KeyEvent.ACTION_DOWN) l3ButtonHeld = true;
            else if (action == KeyEvent.ACTION_UP) l3ButtonHeld = false;
        }
        /* Wave 25: Select+Start or L3+R3 opens Skyrim's native MessageBoxMenu Co-op UI directly in-game! */
        if (((selectButtonHeld && keyCode == KeyEvent.KEYCODE_BUTTON_START)
                || (l3ButtonHeld && keyCode == KeyEvent.KEYCODE_BUTTON_THUMBR))
                && coopOverlay != null) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                coopOverlay.sendOpenNativeMenu();
            }
            return true;
        }
        if (selectButtonHeld && keyCode == KeyEvent.KEYCODE_BUTTON_L1) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && inGameMenu != null) {
                inGameMenu.toggleMenu();
            }
            return true;
        }
        if (selectButtonHeld && keyCode == KeyEvent.KEYCODE_BUTTON_R1 && voiceEngine != null) {
            if (voiceEngine.getMode() == Se64ConfigStore.VoiceMode.PTT) {
                if (action == KeyEvent.ACTION_DOWN) voiceEngine.setPttHeld(true);
                else if (action == KeyEvent.ACTION_UP) voiceEngine.setPttHeld(false);
            } else if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                voiceEngine.toggleMute();
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_R1 && action == KeyEvent.ACTION_UP
                && voiceEngine != null && voiceEngine.isPttHeld()) {
            voiceEngine.setPttHeld(false);
        }

        /* Extra handheld buttons (e.g. Retroid Pocket Nova M1=BUTTON_C, M2=BUTTON_Z) -> mapped Skyrim keyboard key */
        if ((keyCode == KeyEvent.KEYCODE_BUTTON_C && extraButtonCKeyCode > 0)
                || (keyCode == KeyEvent.KEYCODE_BUTTON_Z && extraButtonZKeyCode > 0)) {
            int mapped = (keyCode == KeyEvent.KEYCODE_BUTTON_C) ? extraButtonCKeyCode : extraButtonZKeyCode;
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                dismissBootProgress();
                SDLActivity.onNativeKeyDown(mapped);
            } else if (action == KeyEvent.ACTION_UP) {
                SDLActivity.onNativeKeyUp(mapped);
            }
            return true;
        }

        /* When the Side-Drawer is open, route Gamepad navigation (D-Pad / A / B / L1 / R1) to the menu */
        if (inGameMenu != null && inGameMenu.isMenuOpen() && inGameMenu.handleGamepadKey(event)) {
            return true;
        }

        /* Wave 25: In-world Activate (Gamepad A / Keyboard E) near a downed ally or aimed at partner puppet.
         * Never consumes the key so normal doors/chests/NPCs still activate normally in Skyrim. */
        if (coopOverlay != null
                && action == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0
                && (keyCode == KeyEvent.KEYCODE_BUTTON_A || keyCode == KeyEvent.KEYCODE_E)
                && (inGameMenu == null || !inGameMenu.isMenuOpen())) {
            int blockedMenus = Se64SkseUiShmBridge.CTX_MAIN_MENU
                    | Se64SkseUiShmBridge.CTX_LOADING
                    | Se64SkseUiShmBridge.CTX_DIALOGUE
                    | Se64SkseUiShmBridge.CTX_INVENTORY
                    | Se64SkseUiShmBridge.CTX_MAP
                    | Se64SkseUiShmBridge.CTX_LOCKPICK
                    | Se64SkseUiShmBridge.CTX_TEXT_INPUT;
            if (lastCtxFlags <= 0 || (lastCtxFlags & blockedMenus) == 0) {
                coopOverlay.sendInteractPartner();
            }
        }

        if (action == KeyEvent.ACTION_DOWN) {
            dismissBootProgress();
            if (skseOverlay != null && skseOverlay.handleKeyDown(keyCode)) return true;
        }
        if (touchControls != null && action == KeyEvent.ACTION_DOWN
                && fromGamepad(event)) touchControls.setPadHidden(true);
        if (keyCode == KeyEvent.KEYCODE_BACK
                && (event.getSource() & InputDevice.SOURCE_MOUSE) != InputDevice.SOURCE_MOUSE
                && (event.getSource() & InputDevice.SOURCE_MOUSE_RELATIVE) != InputDevice.SOURCE_MOUSE_RELATIVE) {
            if (inGameMenu != null && inGameMenu.isMenuOpen()) {
                if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    inGameMenu.setMenuOpen(false);
                }
                return true;
            }
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0)
                nativeBackKey(true);
            else if (action == KeyEvent.ACTION_UP) nativeBackKey(false);
            return true;
        }
        /* Media Keys Fix: let Android hardware/headset media & volume keys pass through natively */
        boolean volumeOrCamera = keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
                || keyCode == KeyEvent.KEYCODE_CAMERA
                || keyCode == KeyEvent.KEYCODE_ZOOM_IN
                || keyCode == KeyEvent.KEYCODE_ZOOM_OUT
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
                || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE
                || keyCode == KeyEvent.KEYCODE_MEDIA_NEXT
                || keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS
                || keyCode == KeyEvent.KEYCODE_MEDIA_STOP;
        if (Se64FocusResume.beforeSuperDispatchKey(
                SDLControllerManager.isDeviceSDLJoystick(event.getDeviceId()),
                volumeOrCamera, SDLActivity.mBrokenLibraries, focusTarget(event))) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void ensureDriverInputs() {
        if (startupFailed) return;
        if (!imageFile.isFile()) pickGameFile(imageFile, "game image", REQUEST_IMAGE_FILE);
        else if (!inputFile.isFile()) pickGameFile(inputFile, "driver input", REQUEST_INPUT_FILE);
        else wireRuntime();
    }

    private void copyObbFile(File source, File dest) {
        if (dest.isFile() || source == null || !source.isFile()) return;
        File part = new File(dest.getAbsolutePath() + ".part");
        long bytes = 0;
        try (InputStream in = new FileInputStream(source);
             OutputStream out = new FileOutputStream(part)) {
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); bytes += n; }
            if (!part.renameTo(dest)) throw new IllegalStateException("rename failed");
            Log.i(TAG, "staged OBB " + source.getName() + ": " + bytes + " bytes -> " + dest);
        } catch (Exception e) {
            part.delete();
            Log.e(TAG, "OBB staging failed for " + source + ": " + e);
        }
    }

    private void stageRunInputs(File obbRoot) {
        if (obbRoot == null) return;
        File[] names = {
            new File("Game-image.bin"), new File("Game-input.bin"),
            new File("source-file.bin"), new File("redist-d3dx9_42.image"),
            new File("redist-x3daudio1_7.image")
        };
        for (File name : names) {
            File target = new File(runDir, name.getName());
            File source = new File(obbRoot, name.getName());
            if (!source.isFile()) source = new File(new File(obbRoot, "run"), name.getName());
            if (!target.isFile()) copyObbFile(source, target);
        }
        File gameDir = new File(runDir, "Game");
        File runData = new File(gameDir, "Data");
        if (Files.isSymbolicLink(runData.toPath())) runData.delete();
        File sourceData = new File(obbRoot, "Data");
        if (!sourceData.isDirectory()) sourceData = new File(new File(obbRoot, "run/Game"), "Data");
        if (!runData.isDirectory() && sourceData.isDirectory()) {
            if (!gameDir.isDirectory()) gameDir.mkdirs();
            if (!sourceData.renameTo(runData))
                Log.e(TAG, "cannot move OBB Data into real run/Game/Data: " + sourceData);
        }
    }

    /* --- game image / driver input import (SAF single files) ------------- */

    private void wireRuntime() {
        if (startupFailed) return;
        /* Wave 25: Propagate Android system locale (DE/EN) into C11 native Skyrim Co-op HUD & menus. */
        try {
            String lang = java.util.Locale.getDefault().getLanguage();
            if (lang != null && !lang.isEmpty()) {
                android.system.Os.setenv("SE64_LANG", lang, true);
            }
        } catch (Throwable ignore) {}
        /* Export configured Custom / Bundled / System Vulkan driver into native child env. */
        try {
            Se64VulkanDriverStore.ResolvedDriver vk = Se64VulkanDriverStore.resolveActive(this, runDir);
            android.system.Os.setenv("SE64_VK_DRIVER", vk.mode, true);
            android.system.Os.setenv("SE64_VK_DRIVER_DIR", vk.driverDir != null ? vk.driverDir : "", true);
            android.system.Os.setenv("SE64_VK_DRIVER_LIB", vk.libraryName != null ? vk.libraryName : "", true);
            android.system.Os.setenv("SE64_VK_DRIVER_NAME", vk.displayName != null ? vk.displayName : "", true);
            Log.i(TAG, "vulkan_driver configured mode=" + vk.mode + " name=" + vk.displayName
                    + " path=" + vk.driverDir + vk.libraryName);
        } catch (Throwable t) {
            Log.w(TAG, "vulkan_driver env setup failed: " + t.getMessage());
        }
        String nativeLibDir = getApplicationInfo().nativeLibraryDir;
        File output = new File(runDir, "native.bin");
        try {
            nativeSetRuntime(nativeLibDir, imageFile.getAbsolutePath(),
                    inputFile.getAbsolutePath(), output.getAbsolutePath());
            Log.i(TAG, "runtime wired: libdir=" + nativeLibDir + " image=" + imageFile.length()
                    + "B input=" + inputFile.length() + "B");
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "nativeSetRuntime failed (libmain not loaded?): " + e);
        }
    }

    private void pickGameFile(File dest, String what, int request) {
        try {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("*/*");
            startActivityForResult(pick, request);
            Log.i(TAG, "SAF picker launched for " + what + " -> " + dest);
        } catch (Exception e) {
            Log.e(TAG, "SAF picker unavailable for " + what + ": " + e);
        }
    }

    /** Streams a SAF document to dest with a bounded SHA-256 manifest line;
     * crash-safe .part + rename like the tree import. Returns the hex hash or null. */
    private String importDocument(Uri uri, File dest) {
        File part = new File(dest.getAbsolutePath() + ".part");
        MessageDigest md = null;
        long bytes = 0, start = android.os.SystemClock.elapsedRealtime();
        try {
            md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = getContentResolver().openInputStream(uri);
                 OutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[1 << 20];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    md.update(buf, 0, n);
                    bytes += n;
                }
            }
            if (!part.renameTo(dest)) throw new IllegalStateException("rename failed");
        } catch (Exception e) {
            part.delete();
            Log.e(TAG, "import " + dest.getName() + " failed: " + e);
            return null;
        }
        StringBuilder sb = new StringBuilder(64);
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        String hash = sb.toString();
        Log.i(TAG, "imported " + dest.getName() + ": " + bytes + " bytes sha256=" + hash
                + " ms=" + (android.os.SystemClock.elapsedRealtime() - start));
        return hash;
    }

    /* --- SAF import ------------------------------------------------------ */

    private void pickDataFolder() {
        try {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(pick, REQUEST_DATA_TREE);
            Log.i(TAG, "SAF tree picker launched");
        } catch (Exception e) {
            Log.e(TAG, "SAF picker unavailable: " + e);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQUEST_IMAGE_FILE || request == REQUEST_INPUT_FILE) {
            File dest = request == REQUEST_IMAGE_FILE ? imageFile : inputFile;
            if (result != Activity.RESULT_OK || data == null || data.getData() == null) {
                Log.w(TAG, "SAF picker for " + dest.getName() + " cancelled (result=" + result + ")");
                return;
            }
            if (importDocument(data.getData(), dest) == null) return;
            ensureDriverInputs();
            return;
        }
        if (request != REQUEST_DATA_TREE) return;
        if (result != Activity.RESULT_OK || data == null || data.getData() == null) {
            Log.w(TAG, "SAF picker cancelled/failed (result=" + result + "); shell continues without Data");
            return;
        }
        final Uri treeUri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Log.i(TAG, "persisted SAF permission for " + treeUri);
        } catch (SecurityException e) {
            Log.w(TAG, "persistable permission denied (import still possible this session): " + e);
        }
        startImport(treeUri);
    }

    private void startImport(final Uri treeUri) {
        final Context ctx = getApplicationContext();
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            importWake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "se64:import");
            importWake.acquire(/* 4h, bounded */ 4 * 60 * 60 * 1000L);
        } catch (Exception e) {
            Log.w(TAG, "wake lock unavailable: " + e);
        }
        final File destRoot = dataDir;
        final File manifest = manifestFile;
        Thread t = new Thread(() -> {
            Thread.currentThread().setName("se64-import");
            Log.i(TAG, "import start: " + treeUri + " -> " + destRoot);
            Se64SafImport.Result r = Se64SafImport.importTree(ctx, treeUri, destRoot, manifest);
            Log.i(TAG, "import stats: copied=" + r.filesCopied + " verified=" + r.filesVerifiedSkipped
                    + " failed=" + r.filesFailed + " bytes=" + r.bytesCopied
                    + " ms=" + r.msElapsed + " manifestEntries=" + r.manifestEntries);
            try {
                nativeImportFinished(r.filesCopied, r.filesVerifiedSkipped, r.filesFailed,
                        r.bytesCopied, r.msElapsed);
            } catch (UnsatisfiedLinkError e) {
                Log.w(TAG, "nativeImportFinished: " + e);
            }
            if (importWake != null) { try { importWake.release(); } catch (Exception ignore) {} }
        });
        t.setDaemon(true);
        t.start();
    }
}

package com.plum.se64;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Skyrim SE64 Console-Grade Startup Launcher & Options Menu running cleanly in {@code :launcher}
 * before the native game starts. Pure {@code android.* + java.*} (zero AndroidX, zero JNI).
 *
 * <p>Architecture:
 * <ul>
 *   <li>Instant cold boot (&lt;50 ms to Frame 1): fast config files bind synchronously; heavy
 *       runtime / save / voice / Vortex mod scans run asynchronously off the UI thread.</li>
 *   <li>Left Navigation Rail + spacious right content stage tailored for 16:9 handhelds
 *       (touchscreen &amp; full Gamepad D-Pad / L1 / R1 / Start navigation).</li>
 *   <li>Custom tactile Skyrim controls (Segmented Controls, animated Obsidian/Gold Toggle Rows,
 *       custom diamond-thumb SeekBar) with debounced auto-save on change.</li>
 * </ul>
 */
public class Se64LauncherActivity extends Activity {
    private static final String TAG = "se64-launcher";
    private static final String PREFS_NAME = "se64_launcher";
    private static final String KEY_RECENT_SERVERS = "recent_servers";
    private static final String KEY_GOG_TREE_URI = "saf_gog_tree_uri";
    private static final String KEY_STEAM_TREE_URI = "saf_steam_tree_uri";
    private static final int REQUEST_MOD_FILES = 0x6401;
    private static final int REQUEST_GOG_TREE = 0x6402;
    private static final int REQUEST_STEAM_TREE = 0x6403;
    private static final int REQUEST_MOD_FOLDER = 0x6404;
    private static final int REQUEST_MODPACK_FOLDER = 0x6405;
    private static final int REQUEST_VK_DRIVER = 0x6406;
    private static final int REQUEST_EXPORT_LOG = 0x6407;

    private static final int COL_BG_CARD = Se64SkyrimTheme.BG_PANEL_SOLID;
    private static final int COL_BG_ITEM = Se64SkyrimTheme.BG_INSET;
    private static final int COL_BG_BTN = Se64SkyrimTheme.BG_BTN;
    private static final int COL_BG_GOLD = Se64SkyrimTheme.BG_PRIMARY;
    private static final int COL_BORDER_SLATE = Se64SkyrimTheme.BORDER_IRON;
    private static final int COL_BORDER_GOLD = Se64SkyrimTheme.BORDER_GOLD;
    private static final int COL_TEXT_PRIMARY = Se64SkyrimTheme.TEXT_BRIGHT;
    private static final int COL_TEXT_MUTED = Se64SkyrimTheme.TEXT_MUTED;
    private static final int COL_TEXT_GOLD = Se64SkyrimTheme.TEXT_GOLD;
    private static final int COL_OK = Se64SkyrimTheme.STATUS_OK;
    private static final int COL_WARN = Se64SkyrimTheme.STATUS_WARN;
    private static final int COL_ERR = Se64SkyrimTheme.STATUS_ERR;

    private static final int[] FPS_OPTIONS = {30, 40, 60, 0};
    private static final String[] SHARP_OPTIONS = {"0.0", "0.2", "0.5"};
    private static final int[] TOUCH_OPACITY_OPTIONS = {35, 55, 75};
    private static final int[] AUTOSAVE_OPTIONS = {0, 3, 5, 10, 15};

    private float density;
    private File runDir;
    private File profileDir;
    private boolean suppressUiEvents;
    private int activeTab = 0;
    private String uiBuiltLocales;
    private boolean initialLoadComplete;
    private long lastAsyncScanMs;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "se64-launcher-io");
        t.setDaemon(true);
        return t;
    });
    private final Runnable pendingAutoSave = this::flushAutoSaveAsync;

    /* Loaded live state */
    private Se64ConfigStore.LanguageState langState = new Se64ConfigStore.LanguageState();
    private List<String> availableVoices = new ArrayList<>();
    private Se64ConfigStore.GraphicsConfig gfxConfig = new Se64ConfigStore.GraphicsConfig();
    private Se64ConfigStore.UiConfig uiConfig = new Se64ConfigStore.UiConfig();
    private CoopSidecarManager.CoopConfig coopConfig = new CoopSidecarManager.CoopConfig();
    private Se64VortexModTabController modTabController;
    private final List<String> recentServers = new ArrayList<>();
    private boolean linkVoiceToText = true;
    private int savedGamesCount;
    private long jitCacheBytes;
    private Se64SavePreview.LatestSave latestSave;
    private Se64GameBuilder.RuntimeStatus runtimeStatus = new Se64GameBuilder.RuntimeStatus();
    private Uri gogTreeUri;
    private Uri steamTreeUri;
    private final AtomicBoolean buildCancelFlag = new AtomicBoolean(false);
    private volatile boolean buildRunning;

    /* NexusPlay / DroidDeck Motion & Atmosphere Layer */
    private Se64LauncherMotion.AmbientBackdropView ambientBackdrop;
    private Se64LauncherMotion.RailGlideView railGlide;
    private Se64LauncherMotion.FocusGlideOverlay focusGlide;
    private Se64LauncherMotion.LaunchFloodOverlay launchFlood;
    private Se64LauncherMotion.ConsoleActionBar consoleActionBar;
    private boolean controllerInputMode;
    private android.view.GestureDetector tabSwipeDetector;
    private int stickRepeatKey;
    private final Runnable stickRepeatTask = new Runnable() {
        @Override public void run() {
            if (stickRepeatKey == 0 || isFinishing() || isDestroyed()) return;
            dispatchDirectionalKey(stickRepeatKey);
            mainHandler.postDelayed(this, 135L);
        }
    };

    /* Left Navigation Rail */
    private TextView railEditionText;
    private final Se64SkyrimTheme.NavRailItem[] navItems = new Se64SkyrimTheme.NavRailItem[5];
    private View statusDotView;
    private TextView railStatusText;
    private final View[] tabPages = new View[5];

    /* Tab 0: Start Hero Dashboard */
    private TextView heroEditionTitle;
    private TextView heroSubtitle;
    private LinearLayout heroSaveStrip;
    private ImageView heroSaveThumb;
    private TextView heroSavePrimary;
    private TextView heroSaveMeta;
    private Button heroPlayBtn;
    private Button quickCoopBtn;
    private LinearLayout quickStartBanner;
    private Se64SkyrimTheme.StatTile statGraphics;
    private Se64SkyrimTheme.StatTile statPerformance;
    private Se64SkyrimTheme.StatTile statMods;
    private Se64SkyrimTheme.StatTile statSaves;
    private Spinner textLangSpinner;
    private Spinner voiceSpinner;
    private Se64SkyrimTheme.ToggleRow linkVoiceToggle;
    private Se64SkyrimTheme.ToggleRow dlgSubtitlesToggle;
    private Se64SkyrimTheme.ToggleRow genSubtitlesToggle;
    private Se64SkyrimTheme.ToggleRow aeQuickToggle;

    /* Tab 1: Options (Tactile Skyrim Controls) */
    private Se64SkyrimTheme.SegmentedControl qualitySeg;
    private TextView qualityHintText;
    private Se64SkyrimTheme.SegmentedControl aspectRatioSeg;
    private Se64SkyrimTheme.SegmentedControl fovPresetSeg;
    private TextView fovHintText;
    private TextView renderScaleValueText;
    private SeekBar renderScaleSeek;
    private TextView chip75;
    private TextView chip80;
    private TextView chip100;
    private LinearLayout fsrSection;
    private Se64SkyrimTheme.ToggleRow fsrToggle;
    private Se64SkyrimTheme.SegmentedControl fsrSharpSeg;
    private Se64SkyrimTheme.SegmentedControl colorGradeSeg;
    private Se64SkyrimTheme.SegmentedControl fpsCapSeg;
    private Se64SkyrimTheme.SegmentedControl hzSeg;
    private Se64SkyrimTheme.SegmentedControl touchModeSeg;
    private LinearLayout touchDetailsSection;
    private Se64SkyrimTheme.SegmentedControl touchOpacitySeg;
    private Se64SkyrimTheme.ToggleRow touchAdaptiveToggle;
    private Se64SkyrimTheme.SegmentedControl timedAutosaveSeg;
    private Spinner extraBtnCSpinner;
    private Spinner extraBtnZSpinner;
    private Se64SkyrimTheme.ToggleRow thermalStepdownToggle;
    private Se64SkyrimTheme.ToggleRow perfBoostToggle;
    private Se64SkyrimTheme.ToggleRow fix1pToggle;
    private Se64SkyrimTheme.SegmentedControl vkDriverSeg;
    private String[] vkDriverModeOrder;
    private TextView vkDriverStatusText;
    private Button vkDriverImportBtn, vkDriverResetBtn, vkDriverSwitchBtn;
    private Se64SkyrimTheme.ToggleRow shadowCadenceToggle;
    private Se64SkyrimTheme.ToggleRow engineFixesToggle;

    /* Tab 2: Co-op & Server */
    private EditText coopUriEdit;
    private TextView coopValidateText;
    private EditText coopNameEdit;
    private Se64SkyrimTheme.ToggleRow coopActiveActorsToggle;
    private LinearLayout recentServersBox;
    private TextView coopModParityText;

    /* Tab 4: Game Data & Anniversary Edition */
    private TextView runtimeStatusText;
    private TextView gogFolderLabel;
    private TextView steamFolderLabel;
    private ProgressBar builderProgressBar;
    private TextView builderLogText;
    private Button buildStartBtn;
    private Button buildCancelBtn;
    private TextView aeStatusBanner;
    private Se64SkyrimTheme.ToggleRow aeEnableToggle;

    private boolean isDe() {
        return Se64I18n.isGerman(this);
    }

    private String tr(String de, String en) {
        return Se64I18n.tr(isDe(), de, en);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        uiBuiltLocales = getResources().getConfiguration().getLocales().toLanguageTags();
        density = getResources().getDisplayMetrics().density;

        File filesDir = getFilesDir();
        File obbRoot = getObbDir();
        runDir = obbRoot == null ? new File(filesDir, "run") : new File(obbRoot, "run");
        try {
            profileDir = Se64PlayerProfile.prepare(filesDir, "default");
        } catch (IOException e) {
            Log.e(TAG, "profile prepare failed", e);
            profileDir = new File(filesDir, "profiles/default");
        }

        /* Fast synchronous load (<3 ms): tiny config files so Frame 1 is populated immediately */
        loadRecentServers();
        loadSavedTreeUris();
        gfxConfig = Se64ConfigStore.readGraphics(runDir);
        uiConfig = Se64ConfigStore.readUiConfig(runDir);
        coopConfig = CoopSidecarManager.readCoopConfig(runDir);
        availableVoices.add("en");

        suppressUiEvents = true;
        buildUi();
        bindFastConfigToUi();
        suppressUiEvents = false;

        if (getWindow() != null && getWindow().getDecorView() != null) {
            getWindow().getDecorView().post(() -> {
                applyImmersiveSafe();
                if (heroPlayBtn != null) heroPlayBtn.requestFocus();
            });
        }

        /* Heavy filesystem/mod/runtime scan runs cleanly off the UI thread */
        setStatus(tr("Lade Spieldaten & Mods...", "Scanning game data & mods..."), COL_TEXT_GOLD);
        reloadHeavyStateAsync();
        inspectSavedSafFoldersAsync();
        handleIncomingNxmIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingNxmIntent(intent);
    }

    private void handleIncomingNxmIntent(Intent intent) {
        if (intent == null || intent.getData() == null) return;
        Uri u = intent.getData();
        String scheme = u.getScheme();
        if ("se64coop".equalsIgnoreCase(scheme)) {
            final String raw = u.toString();
            intent.setData(null);
            final String err = CoopSidecarManager.validateInviteUri(raw);
            if (err != null) {
                mainHandler.post(() -> setStatus(tr("Ung\u00FCltiger Co-op Link: ", "Invalid Co-op link: ") + err, COL_TEXT_GOLD));
                return;
            }
            CoopSidecarManager.ParsedInvite pi = CoopSidecarManager.parseInviteUri(raw);
            File rd = runDir;
            if (rd == null) return;
            CoopSidecarManager.CoopConfig existing = CoopSidecarManager.readCoopConfig(rd);
            final String nextUri = raw.trim();
            final String nextName = !existing.displayName.isEmpty() ? existing.displayName : "Dovahkiin";
            try {
                CoopSidecarManager.writeCoopConfig(rd, nextUri, nextName, true);
                java.util.List<String> rec = new java.util.ArrayList<>(Se64ConfigStore.readRecentCoopServers(rd));
                rec.remove(nextUri);
                rec.add(0, nextUri);
                Se64ConfigStore.saveRecentCoopServers(rd, rec);

                final String hostDisp = pi != null ? (pi.host + ":" + pi.port) : "Co-op";
                mainHandler.post(() -> setStatus(
                        tr("\uD83D\uDD12 Co-op Server gespeichert: ", "\uD83D\uDD12 Co-op server saved: ") + hostDisp,
                        COL_TEXT_GOLD));
            } catch (Throwable t) {
                mainHandler.post(() -> setStatus(tr("Co-op Speichern fehlgeschlagen", "Failed to save Co-op link"), COL_TEXT_GOLD));
            }
            return;
        }
        if (!"nxm".equalsIgnoreCase(scheme)) return;
        final String raw = u.toString();
        intent.setData(null);
        mainHandler.post(() -> {
            selectTab(3, true);
            if (modTabController != null) modTabController.handleNxmUri(raw);
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacks(pendingAutoSave);
        mainHandler.removeCallbacks(stickRepeatTask);
        if (ambientBackdrop != null) ambientBackdrop.setActive(false);
        ioExecutor.shutdownNow();
    }

    @Override
    protected void onPause() {
        super.onPause();
        mainHandler.removeCallbacks(stickRepeatTask);
        stickRepeatKey = 0;
        if (ambientBackdrop != null) ambientBackdrop.setActive(false);
    }

    private void applyImmersiveSafe() {
        try {
            if (getWindow() != null && getWindow().getDecorView() != null) {
                Se64Immersive.apply(Se64Immersive.forWindow(getWindow()));
            }
        } catch (Throwable t) {
            Log.w(TAG, "immersive apply skipped: " + t.getMessage());
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersiveSafe();
        if (focusGlide != null) focusGlide.setSuppressed(!hasFocus);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!getResources().getConfiguration().getLocales().toLanguageTags().equals(uiBuiltLocales)) {
            recreate();
            return;
        }
        applyImmersiveSafe();
        if (launchFlood != null) launchFlood.reset();
        if (ambientBackdrop != null) ambientBackdrop.setActive(true);
        if (hasPhysicalGamepadConnected()) setControllerInputMode(true);
        /* Avoid re-scanning 160 mods on initial launch; refresh asynchronously when returning from game */
        if (initialLoadComplete && System.currentTimeMillis() - lastAsyncScanMs > 2500L) {
            reloadHeavyStateAsync();
        }
    }

    private boolean hasPhysicalGamepadConnected() {
        try {
            int[] ids = android.view.InputDevice.getDeviceIds();
            for (int id : ids) {
                android.view.InputDevice dev = android.view.InputDevice.getDevice(id);
                if (dev == null || dev.isVirtual()) continue;
                int src = dev.getSources();
                boolean gp = (src & android.view.InputDevice.SOURCE_GAMEPAD) == android.view.InputDevice.SOURCE_GAMEPAD;
                boolean joy = (src & android.view.InputDevice.SOURCE_JOYSTICK) == android.view.InputDevice.SOURCE_JOYSTICK;
                if (!gp && !joy) continue;
                String name = dev.getName();
                if (name == null) continue;
                String low = name.toLowerCase(Locale.ROOT);
                if (low.contains("fingerprint") || low.contains("uinput")
                        || low.contains("touch") || low.contains("sensor")) continue;
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void setControllerInputMode(boolean enabled) {
        controllerInputMode = enabled;
        if (focusGlide != null) focusGlide.setControllerMode(enabled);
        if (consoleActionBar != null) consoleActionBar.update(enabled, activeTab);
    }

    private void triggerNavHaptic(View v) {
        try {
            View target = v != null ? v : getWindow().getDecorView();
            if (target != null) {
                target.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
            }
        } catch (Throwable ignored) {}
    }

    private void dispatchDirectionalKey(int dpadKeyCode) {
        setControllerInputMode(true);
        KeyEvent down = new KeyEvent(KeyEvent.ACTION_DOWN, dpadKeyCode);
        KeyEvent up = new KeyEvent(KeyEvent.ACTION_UP, dpadKeyCode);
        dispatchKeyEvent(down);
        dispatchKeyEvent(up);
    }

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        if (ev.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
            setControllerInputMode(false);
        }
        if (tabSwipeDetector != null && ev.getPointerCount() == 1) {
            tabSwipeDetector.onTouchEvent(ev);
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean onGenericMotionEvent(android.view.MotionEvent event) {
        int src = event.getSource();
        if ((src & android.view.InputDevice.SOURCE_JOYSTICK) == android.view.InputDevice.SOURCE_JOYSTICK
                && event.getAction() == android.view.MotionEvent.ACTION_MOVE) {
            float hx = event.getAxisValue(android.view.MotionEvent.AXIS_HAT_X);
            float hy = event.getAxisValue(android.view.MotionEvent.AXIS_HAT_Y);
            float lx = event.getAxisValue(android.view.MotionEvent.AXIS_X);
            float ly = event.getAxisValue(android.view.MotionEvent.AXIS_Y);
            float ax = Math.abs(hx) > 0.5f ? hx : lx;
            float ay = Math.abs(hy) > 0.5f ? hy : ly;

            int dirKey = 0;
            if (Math.abs(ax) > 0.52f || Math.abs(ay) > 0.52f) {
                if (Math.abs(ax) > Math.abs(ay)) {
                    dirKey = ax < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT;
                } else {
                    dirKey = ay < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
                }
            }
            if (dirKey != stickRepeatKey) {
                mainHandler.removeCallbacks(stickRepeatTask);
                stickRepeatKey = dirKey;
                if (dirKey != 0) {
                    dispatchDirectionalKey(dirKey);
                    mainHandler.postDelayed(stickRepeatTask, 340L);
                }
            }

            /* Right analog stick smoothly scrolls the current page */
            float rz = event.getAxisValue(android.view.MotionEvent.AXIS_RZ);
            if (Math.abs(rz) > 0.25f && tabPages[activeTab] instanceof ScrollView) {
                ((ScrollView) tabPages[activeTab]).smoothScrollBy(0, Math.round(rz * dp(26)));
            }
            return true;
        }
        return super.onGenericMotionEvent(event);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int kc = event.getKeyCode();
            if (kc == KeyEvent.KEYCODE_DPAD_UP || kc == KeyEvent.KEYCODE_DPAD_DOWN
                    || kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT
                    || kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER
                    || kc == KeyEvent.KEYCODE_BUTTON_A || kc == KeyEvent.KEYCODE_BUTTON_B
                    || kc == KeyEvent.KEYCODE_BUTTON_X || kc == KeyEvent.KEYCODE_BUTTON_Y
                    || kc == KeyEvent.KEYCODE_BUTTON_L1 || kc == KeyEvent.KEYCODE_BUTTON_R1
                    || kc == KeyEvent.KEYCODE_BUTTON_START || kc == KeyEvent.KEYCODE_TAB) {
                setControllerInputMode(true);
                if (focusGlide != null) {
                    View cur = getCurrentFocus();
                    if (cur != null) focusGlide.trackView(cur);
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BUTTON_L1) {
            selectTab((activeTab + 4) % 5, true);
            focusTabPrimaryControl(activeTab);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_R1) {
            selectTab((activeTab + 1) % 5, true);
            focusTabPrimaryControl(activeTab);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_X && activeTab != 1) {
            selectTab(1, true);
            focusTabPrimaryControl(1);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_Y && activeTab != 3) {
            selectTab(3, true);
            focusTabPrimaryControl(3);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_START) {
            launchGameSolo();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_B && activeTab != 0) {
            selectTab(0, true);
            if (heroPlayBtn != null) heroPlayBtn.requestFocus();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void focusTabPrimaryControl(int tab) {
        View target = (tab == 0 && heroPlayBtn != null) ? heroPlayBtn : navItems[tab];
        if (target != null) {
            target.post(target::requestFocus);
        }
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (!getResources().getConfiguration().getLocales().toLanguageTags().equals(uiBuiltLocales)) {
            recreate();
        } else if (railGlide != null) {
            railGlide.post(railGlide::syncLayoutNow);
        }
    }

    /* ==================== UI Construction (Left Rail + Content Stage) ==================== */

    private void buildUi() {
        FrameLayout rootStack = new FrameLayout(this);

        /* Layer 0: Living Ambient Artwork + Per-Tab Mood + Skyrim Particles */
        ambientBackdrop = new Se64LauncherMotion.AmbientBackdropView(this, density);
        rootStack.addView(ambientBackdrop, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        /* Layer 1: Translucent Rail + Content Stage + Dynamic Console Prompt Bar */
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.HORIZONTAL);
        shell.setBackgroundColor(0x00000000);

        /* 1. Left Navigation Rail (console-grade 16:9 layout, saves vertical height) */
        LinearLayout rail = new LinearLayout(this);
        rail.setOrientation(LinearLayout.VERTICAL);
        rail.setBackgroundColor(0xD80A0D12);
        rail.setPadding(0, dp(14), 0, dp(10));

        /* Masthead: Skyrim Crest + Title */
        LinearLayout brandRow = new LinearLayout(this);
        brandRow.setOrientation(LinearLayout.HORIZONTAL);
        brandRow.setGravity(Gravity.CENTER_VERTICAL);
        brandRow.setPadding(dp(14), dp(2), dp(12), dp(10));

        brandRow.addView(Se64SkyrimTheme.makeCrestView(this, density, 32));

        LinearLayout brandCol = new LinearLayout(this);
        brandCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams bcLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        bcLp.leftMargin = dp(10);

        TextView brandTitle = new TextView(this);
        brandTitle.setText("SKYRIM");
        brandTitle.setTypeface(Typeface.SERIF, Typeface.BOLD);
        brandTitle.setTextColor(COL_TEXT_PRIMARY);
        brandTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        brandTitle.setLetterSpacing(0.16f);
        brandCol.addView(brandTitle);

        railEditionText = new TextView(this);
        railEditionText.setText("SPECIAL EDITION");
        railEditionText.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        railEditionText.setTextColor(COL_TEXT_GOLD);
        railEditionText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.6f);
        railEditionText.setLetterSpacing(0.14f);
        railEditionText.setSingleLine(true);
        railEditionText.setEllipsize(TextUtils.TruncateAt.END);
        brandCol.addView(railEditionText);

        brandRow.addView(brandCol, bcLp);
        rail.addView(brandRow);

        View topDiv = Se64SkyrimTheme.makeDivider(this, density, true);
        LinearLayout.LayoutParams tdLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(9));
        tdLp.leftMargin = dp(10);
        tdLp.rightMargin = dp(10);
        tdLp.bottomMargin = dp(8);
        rail.addView(topDiv, tdLp);

        /* 5 Vertical Navigation Destinations with shared spring-gliding active rail bar */
        FrameLayout navWrap = new FrameLayout(this);
        railGlide = new Se64LauncherMotion.RailGlideView(this, density);
        navWrap.addView(railGlide, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout navCol = new LinearLayout(this);
        navCol.setOrientation(LinearLayout.VERTICAL);
        int[] icons = {
                Se64SkyrimTheme.ICON_PLAY,
                Se64SkyrimTheme.ICON_OPTIONS,
                Se64SkyrimTheme.ICON_COOP,
                Se64SkyrimTheme.ICON_MODS,
                Se64SkyrimTheme.ICON_DATA
        };
        String[] navLabels = {
                getString(R.string.se64_play),
                getString(R.string.se64_options),
                getString(R.string.se64_multi),
                getString(R.string.se64_mods),
                getString(R.string.se64_data)
        };
        for (int i = 0; i < 5; i++) {
            final int idx = i;
            Se64SkyrimTheme.NavRailItem item = new Se64SkyrimTheme.NavRailItem(this, density, icons[i], navLabels[i]);
            item.setGlideManaged(true);
            item.setOnClickListener(v -> selectTab(idx, true));
            LinearLayout.LayoutParams nlLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) nlLp.topMargin = dp(2);
            navCol.addView(item, nlLp);
            navItems[i] = item;
        }
        navWrap.addView(navCol, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        rail.addView(navWrap, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        /* Flexible spacer */
        rail.addView(new View(this), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        /* Compact live status footer inside the rail */
        View railRule = new View(this);
        railRule.setBackgroundColor(Se64SkyrimTheme.BORDER_SUBTLE);
        LinearLayout.LayoutParams rrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        rrLp.leftMargin = dp(14);
        rrLp.rightMargin = dp(14);
        rrLp.bottomMargin = dp(8);
        rail.addView(railRule, rrLp);

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setPadding(dp(14), dp(2), dp(12), dp(4));

        statusDotView = new View(this);
        statusDotView.setBackground(Se64SkyrimTheme.panelBg(density, COL_OK, COL_OK, false));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(7), dp(7));
        dotLp.rightMargin = dp(8);
        statusRow.addView(statusDotView, dotLp);

        railStatusText = new TextView(this);
        railStatusText.setText(tr("Bereit.", "Ready."));
        railStatusText.setTextColor(COL_TEXT_MUTED);
        railStatusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        railStatusText.setMaxLines(2);
        railStatusText.setEllipsize(TextUtils.TruncateAt.END);
        statusRow.addView(railStatusText, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        rail.addView(statusRow);

        TextView gamepadHint = new TextView(this);
        gamepadHint.setText(isLazyJitBuild() ? "\u26A1 Direct Lazy JIT" : "Static AOT Engine");
        gamepadHint.setTextColor(0xFF6B7380);
        gamepadHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f);
        gamepadHint.setPadding(dp(14), dp(2), dp(12), dp(2));
        gamepadHint.setSingleLine(true);
        rail.addView(gamepadHint);

        shell.addView(rail, new LinearLayout.LayoutParams(
                dp(210), LinearLayout.LayoutParams.MATCH_PARENT));

        /* Crisp vertical hairline separator between Rail and Content Stage */
        View railSep = new View(this);
        railSep.setBackgroundColor(Se64SkyrimTheme.BORDER_SUBTLE);
        shell.addView(railSep, new LinearLayout.LayoutParams(
                Math.max(1, dp(1)), LinearLayout.LayoutParams.MATCH_PARENT));

        /* 2. Right Content Stage + Dynamic Console/Touch Action Bar */
        LinearLayout rightStage = new LinearLayout(this);
        rightStage.setOrientation(LinearLayout.VERTICAL);

        FrameLayout contentFrame = new FrameLayout(this);
        contentFrame.setPadding(dp(14), dp(12), dp(14), dp(8));
        tabPages[0] = buildStartHeroPage();
        tabPages[1] = buildOptionsPage();
        tabPages[2] = buildCoopPage();
        tabPages[3] = buildModsPage();
        tabPages[4] = buildDataAePage();
        for (int i = 0; i < 5; i++) {
            contentFrame.addView(tabPages[i], new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        }
        rightStage.addView(contentFrame, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        View barSep = new View(this);
        barSep.setBackgroundColor(Se64SkyrimTheme.BORDER_SUBTLE);
        rightStage.addView(barSep, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));

        consoleActionBar = new Se64LauncherMotion.ConsoleActionBar(this, density, isDe());
        rightStage.addView(consoleActionBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        shell.addView(rightStage, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        rootStack.addView(shell, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        /* Layer 2: Global 4-Edge Elastic Controller Focus Frame (FocusGlide) */
        focusGlide = new Se64LauncherMotion.FocusGlideOverlay(this, density);
        rootStack.addView(focusGlide, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        /* Layer 3: Radial Gold-Obsidian Launch Flood Transition */
        launchFlood = new Se64LauncherMotion.LaunchFloodOverlay(this, density);
        rootStack.addView(launchFlood, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        rootStack.getViewTreeObserver().addOnGlobalFocusChangeListener((oldFocus, newFocus) -> {
            if (focusGlide != null && newFocus != null) {
                focusGlide.trackView(newFocus);
            }
        });

        /* Horizontal touch swipe switches tabs smoothly without hijacking SeekBar/EditText drags */
        tabSwipeDetector = new android.view.GestureDetector(this, new android.view.GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onFling(android.view.MotionEvent e1, android.view.MotionEvent e2, float vx, float vy) {
                if (e1 == null || e2 == null) return false;
                View cur = getCurrentFocus();
                if (cur instanceof SeekBar || cur instanceof EditText) return false;
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                if (Math.abs(dx) > dp(96) && Math.abs(dx) > Math.abs(dy) * 1.9f && Math.abs(vx) > dp(220)) {
                    if (dx < 0 && activeTab < 4) {
                        selectTab(activeTab + 1, true);
                        return true;
                    } else if (dx > 0 && activeTab > 0) {
                        selectTab(activeTab - 1, true);
                        return true;
                    }
                }
                return false;
            }
        });

        setContentView(rootStack);
        selectTab(0, false);
        setControllerInputMode(hasPhysicalGamepadConnected());
    }

    /* ==================== Tab 0: Start Hero Dashboard ==================== */

    private View buildStartHeroPage() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        /* A. Hero Launch Banner */
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setBackground(Se64SkyrimTheme.heroPanelBg(density));
        hero.setPadding(dp(20), dp(16), dp(20), dp(16));

        LinearLayout heroLeft = new LinearLayout(this);
        heroLeft.setOrientation(LinearLayout.VERTICAL);

        TextView eyebrow = new TextView(this);
        eyebrow.setText("THE ELDER SCROLLS V");
        eyebrow.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        eyebrow.setTextColor(COL_TEXT_GOLD);
        eyebrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f);
        eyebrow.setLetterSpacing(0.20f);
        heroLeft.addView(eyebrow);

        heroEditionTitle = new TextView(this);
        heroEditionTitle.setText("SKYRIM SPECIAL EDITION");
        heroEditionTitle.setTypeface(Typeface.SERIF, Typeface.BOLD);
        heroEditionTitle.setTextColor(COL_TEXT_PRIMARY);
        heroEditionTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.6f);
        heroEditionTitle.setLetterSpacing(0.06f);
        heroEditionTitle.setSingleLine(true);
        heroEditionTitle.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams htLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        htLp.topMargin = dp(2);
        heroLeft.addView(heroEditionTitle, htLp);

        heroSubtitle = new TextView(this);
        heroSubtitle.setText("1920\u00D71080 Nativ  \u00B7  60 FPS @ 120 Hz");
        heroSubtitle.setTextColor(COL_TEXT_MUTED);
        heroSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.4f);
        heroSubtitle.setMaxLines(2);
        heroSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams hsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hsLp.topMargin = dp(4);
        heroLeft.addView(heroSubtitle, hsLp);

        /* Live Latest-Save Preview Card (real .ess thumbnail + character/level/location) */
        heroSaveStrip = new LinearLayout(this);
        heroSaveStrip.setOrientation(LinearLayout.HORIZONTAL);
        heroSaveStrip.setGravity(Gravity.CENTER_VERTICAL);
        heroSaveStrip.setBackground(Se64SkyrimTheme.panelBg(density, 0xB80E121A, Se64SkyrimTheme.BORDER_SUBTLE, false));
        heroSaveStrip.setPadding(dp(8), dp(6), dp(10), dp(6));
        heroSaveStrip.setFocusable(true);
        heroSaveStrip.setClickable(true);
        heroSaveStrip.setOnClickListener(v -> launchGameSolo());
        Se64SkyrimTheme.attachTactileFeedback(heroSaveStrip, 0.985f, 1.0f);
        heroSaveStrip.setVisibility(View.GONE);

        FrameLayout thumbFrame = new FrameLayout(this);
        thumbFrame.setBackground(Se64SkyrimTheme.panelBg(density, 0xFF0A0C10, COL_BORDER_GOLD, false));
        thumbFrame.setPadding(dp(1), dp(1), dp(1), dp(1));
        heroSaveThumb = new ImageView(this);
        heroSaveThumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbFrame.addView(heroSaveThumb, new FrameLayout.LayoutParams(dp(92), dp(54)));
        heroSaveStrip.addView(thumbFrame);

        LinearLayout saveTextCol = new LinearLayout(this);
        saveTextCol.setOrientation(LinearLayout.VERTICAL);
        heroSavePrimary = new TextView(this);
        heroSavePrimary.setTextColor(Se64SkyrimTheme.TEXT_BRIGHT);
        heroSavePrimary.setTypeface(Typeface.SERIF, Typeface.BOLD);
        heroSavePrimary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.6f);
        heroSavePrimary.setSingleLine(true);
        heroSavePrimary.setEllipsize(TextUtils.TruncateAt.END);
        saveTextCol.addView(heroSavePrimary);

        heroSaveMeta = new TextView(this);
        heroSaveMeta.setTextColor(COL_TEXT_GOLD);
        heroSaveMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.4f);
        heroSaveMeta.setSingleLine(true);
        heroSaveMeta.setEllipsize(TextUtils.TruncateAt.END);
        saveTextCol.addView(heroSaveMeta, topMargin(2));

        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        stLp.leftMargin = dp(10);
        heroSaveStrip.addView(saveTextCol, stLp);
        heroLeft.addView(heroSaveStrip, topMargin(8));

        LinearLayout.LayoutParams hlLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        hlLp.rightMargin = dp(18);
        hero.addView(heroLeft, hlLp);

        /* Right side of Hero: Primary PLAY CTA + Secondary Multiplayer CTA */
        LinearLayout heroActions = new LinearLayout(this);
        heroActions.setOrientation(LinearLayout.VERTICAL);

        heroPlayBtn = Se64SkyrimTheme.makeHeroPlayButton(this, density, getString(R.string.se64_hero));
        heroPlayBtn.setOnClickListener(v -> launchGameSolo());
        heroActions.addView(heroPlayBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        quickCoopBtn = Se64SkyrimTheme.makeSecondaryButton(this, density, tr("MEHRSPIELER", "MULTIPLAYER"));
        quickCoopBtn.setTypeface(Typeface.SERIF, Typeface.BOLD);
        quickCoopBtn.setLetterSpacing(0.08f);
        quickCoopBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f);
        quickCoopBtn.setSingleLine(true);
        quickCoopBtn.setEllipsize(TextUtils.TruncateAt.END);
        quickCoopBtn.setOnClickListener(v -> launchGameCoopFromAnywhere());
        heroActions.addView(quickCoopBtn, topMargin(7));

        hero.addView(heroActions, new LinearLayout.LayoutParams(
                dp(210), LinearLayout.LayoutParams.WRAP_CONTENT));
        col.addView(hero);

        /* A2. First-run Quick-Start Setup Banner (auto-hides once game data is ready) */
        quickStartBanner = new LinearLayout(this);
        quickStartBanner.setOrientation(LinearLayout.HORIZONTAL);
        quickStartBanner.setGravity(Gravity.CENTER_VERTICAL);
        quickStartBanner.setBackground(Se64SkyrimTheme.panelBg(density, 0xFF1F1A11, COL_BORDER_GOLD, false));
        quickStartBanner.setPadding(dp(16), dp(11), dp(16), dp(11));
        quickStartBanner.setVisibility(View.GONE);

        LinearLayout qsTextCol = new LinearLayout(this);
        qsTextCol.setOrientation(LinearLayout.VERTICAL);

        TextView qsTitle = new TextView(this);
        qsTitle.setText(isLazyJitBuild()
                ? tr("\u26A1 Schnellstart \u2014 Direct Lazy JIT Edition", "\u26A1 Quick Start \u2014 Direct Lazy JIT Edition")
                : tr("Spieldaten einrichten", "Set Up Game Data"));
        qsTitle.setTextColor(COL_TEXT_GOLD);
        qsTitle.setTypeface(Typeface.SERIF, Typeface.BOLD);
        qsTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f);
        qsTextCol.addView(qsTitle);

        TextView qsBody = new TextView(this);
        qsBody.setText(isLazyJitBuild()
                ? tr("1. W\u00E4hle deinen legal erworbenen GOG-Skyrim-SE-1.6.1179-Ordner (kein PC n\u00F6tig).\n"
                        + "2. Tippe auf \u201EBauen / Pr\u00FCfen\u201C und dann SPIELEN. Boot #1 baut den JIT-Cache (~1\u20132 Min.), danach startet es in Sekunden.",
                        "1. Select your legally owned GOG Skyrim SE 1.6.1179 folder (no PC needed).\n"
                        + "2. Tap 'Build / Verify', then PLAY. First boot builds the JIT cache (~1\u20132 min), then launches in seconds.")
                : tr("W\u00E4hle unter \u201ESpieldaten\u201C deinen GOG-Skyrim-SE-1.6.1179-Ordner und tippe auf \u201EBauen / Pr\u00FCfen\u201C.",
                        "Select your GOG Skyrim SE 1.6.1179 folder under 'Game Data' and tap 'Build / Verify'."));
        qsBody.setTextColor(COL_TEXT_PRIMARY);
        qsBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
        qsBody.setLineSpacing(dp(2), 1f);
        qsTextCol.addView(qsBody, topMargin(3));

        LinearLayout.LayoutParams qsTextLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        qsTextLp.rightMargin = dp(12);
        quickStartBanner.addView(qsTextCol, qsTextLp);

        Button qsBtn = Se64SkyrimTheme.makePrimaryButton(this, density,
                tr("Spieldaten einrichten \u2192", "Set Up Game Data \u2192"));
        qsBtn.setSingleLine(true);
        qsBtn.setPadding(dp(14), dp(8), dp(14), dp(8));
        qsBtn.setOnClickListener(v -> selectTab(4, true));
        quickStartBanner.addView(qsBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        col.addView(quickStartBanner, topMargin(10));

        /* B. 4-Column Quick Status Strip (tappable shortcuts into Options / Mods / Game Data) */
        LinearLayout statRow = new LinearLayout(this);
        statRow.setOrientation(LinearLayout.HORIZONTAL);

        statGraphics = new Se64SkyrimTheme.StatTile(this, density, getString(R.string.se64_graphics));
        statGraphics.setOnClickListener(v -> selectTab(1, true));
        statPerformance = new Se64SkyrimTheme.StatTile(this, density, getString(R.string.se64_ui_frame));
        statPerformance.setOnClickListener(v -> selectTab(1, true));
        statMods = new Se64SkyrimTheme.StatTile(this, density, getString(R.string.se64_mods));
        statMods.setOnClickListener(v -> selectTab(3, true));
        statSaves = new Se64SkyrimTheme.StatTile(this, density, getString(R.string.se64_saves));
        statSaves.setOnClickListener(v -> selectTab(4, true));

        statRow.addView(statGraphics, statLp(0));
        statRow.addView(statPerformance, statLp(8));
        statRow.addView(statMods, statLp(8));
        statRow.addView(statSaves, statLp(8));
        col.addView(statRow, topMargin(10));

        /* C. Bottom 2-Column Quick Settings (Language/Voice + Subtitles/Edition) */
        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);

        /* Left Quick Card: Language & Voiceover (stacked full-width spinners -> zero truncation!) */
        LinearLayout langCard = makeCard();
        langCard.addView(makeSectionTitle(getString(R.string.se64_ui_language)));
        langCard.addView(Se64SkyrimTheme.makeDivider(this, density, false));

        langCard.addView(makeFieldLabel(getString(R.string.se64_ui_text)), topMargin(2));
        textLangSpinner = makeSpinner();
        List<String> langLabels = new ArrayList<>();
        for (Se64ConfigStore.LanguageSpec l : Se64ConfigStore.LanguageSpec.values()) {
            langLabels.add(l.label);
        }
        setSpinnerItems(textLangSpinner, langLabels);
        textLangSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (suppressUiEvents || !initialLoadComplete) return;
                Se64ConfigStore.LanguageSpec spec = Se64ConfigStore.LanguageSpec.values()[pos];
                if (spec == langState.textLang) return;
                langState.textLang = spec;
                if (linkVoiceToText) {
                    int vi = availableVoices.indexOf(spec.defaultVoice);
                    if (vi >= 0 && voiceSpinner != null) {
                        suppressUiEvents = true;
                        voiceSpinner.setSelection(vi);
                        langState.voiceCode = spec.defaultVoice;
                        suppressUiEvents = false;
                    }
                }
                refreshDashboardAndBadges();
                scheduleAutoSave();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        langCard.addView(textLangSpinner);

        langCard.addView(makeFieldLabel(getString(R.string.se64_ui_voice)), topMargin(6));
        voiceSpinner = makeSpinner();
        voiceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (suppressUiEvents || !initialLoadComplete) return;
                String vc = (pos >= 0 && pos < availableVoices.size()) ? availableVoices.get(pos) : langState.voiceCode;
                if (vc.equals(langState.voiceCode)) return;
                langState.voiceCode = vc;
                refreshDashboardAndBadges();
                scheduleAutoSave();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        langCard.addView(voiceSpinner);

        linkVoiceToggle = new Se64SkyrimTheme.ToggleRow(this, density,
                getString(R.string.se64_ui_match), null);
        linkVoiceToggle.setChecked(true);
        linkVoiceToggle.setOnToggleListener(checked -> {
            linkVoiceToText = checked;
            if (!suppressUiEvents && checked && textLangSpinner != null) {
                Se64ConfigStore.LanguageSpec spec =
                        Se64ConfigStore.LanguageSpec.values()[textLangSpinner.getSelectedItemPosition()];
                int vi = availableVoices.indexOf(spec.defaultVoice);
                if (vi >= 0 && voiceSpinner != null) {
                    voiceSpinner.setSelection(vi);
                    langState.voiceCode = spec.defaultVoice;
                }
                refreshDashboardAndBadges();
                scheduleAutoSave();
            }
        });
        langCard.addView(linkVoiceToggle, topMargin(4));

        quickRow.addView(langCard, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1.05f));

        /* Right Quick Card: Subtitles & Anniversary Edition */
        LinearLayout subCard = makeCard();
        subCard.addView(makeSectionTitle(getString(R.string.se64_ui_subs)));
        subCard.addView(Se64SkyrimTheme.makeDivider(this, density, false));

        dlgSubtitlesToggle = new Se64SkyrimTheme.ToggleRow(this, density,
                getString(R.string.se64_ui_dialogue), null);
        dlgSubtitlesToggle.setOnToggleListener(c -> {
            if (!suppressUiEvents) scheduleAutoSave();
        });
        subCard.addView(dlgSubtitlesToggle, topMargin(2));

        genSubtitlesToggle = new Se64SkyrimTheme.ToggleRow(this, density,
                getString(R.string.se64_ui_general), null);
        genSubtitlesToggle.setOnToggleListener(c -> {
            if (!suppressUiEvents) scheduleAutoSave();
        });
        subCard.addView(genSubtitlesToggle, topMargin(1));

        aeQuickToggle = new Se64SkyrimTheme.ToggleRow(this, density,
                getString(R.string.se64_ui_ae),
                getString(R.string.se64_ui_ae_hint));
        aeQuickToggle.setOnToggleListener(c -> {
            if (!suppressUiEvents) onAeToggleRequested(c);
        });
        subCard.addView(aeQuickToggle, topMargin(2));

        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 0.95f);
        scLp.leftMargin = dp(10);
        quickRow.addView(subCard, scLp);

        col.addView(quickRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        ((LinearLayout.LayoutParams) quickRow.getLayoutParams()).topMargin = dp(10);

        scroll.addView(col);
        return scroll;
    }

    /* ==================== Tab 1: Options (Tactile Segmented & Toggle Controls) ==================== */

    private View buildOptionsPage() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        boolean de = isDe();

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        /* Left Column: Graphics & Visuals */
        LinearLayout left = makeCard();
        left.addView(makeSectionTitle(tr("Grafik & Darstellung", "Graphics & Display")));
        left.addView(Se64SkyrimTheme.makeDivider(this, density, false));

        left.addView(makeFieldLabel(tr("Grafik-Qualit\u00E4t", "Graphics Quality")));
        String[] qualityShort = de
                ? new String[]{"Niedrig", "Mittel", "Cool 60", "Hoch", "Ultra"}
                : new String[]{"Low", "Medium", "Cool 60", "High", "Ultra"};
        qualitySeg = new Se64SkyrimTheme.SegmentedControl(this, density, qualityShort);
        qualityHintText = new TextView(this);
        qualityHintText.setTextColor(COL_TEXT_MUTED);
        qualityHintText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.6f);
        qualitySeg.setOnSelectListener(idx -> {
            Se64ConfigStore.QualityPreset q = Se64ConfigStore.QualityPreset.values()[idx];
            qualityHintText.setText(q.summary(isDe()));
            if (!suppressUiEvents) {
                refreshDashboardAndBadges();
                scheduleAutoSave();
            }
        });
        left.addView(qualitySeg);
        left.addView(qualityHintText, topMargin(4));

        /* Aspect Ratio Selector (16:9, 16:10, 4:3 for Z Fold / tablets) */
        left.addView(makeFieldLabel(tr("Seitenverh\u00E4ltnis", "Aspect Ratio")), topMargin(8));
        Se64ConfigStore.AspectRatio[] aspectVals = Se64ConfigStore.AspectRatio.values();
        String[] aspectLabels = new String[aspectVals.length];
        for (int i = 0; i < aspectVals.length; i++) {
            aspectLabels[i] = aspectVals[i].label(isDe());
        }
        aspectRatioSeg = new Se64SkyrimTheme.SegmentedControl(this, density, aspectLabels);
        aspectRatioSeg.setOnSelectListener(idx -> {
            int pct = renderScaleSeek != null ? (50 + renderScaleSeek.getProgress() * 5) : 100;
            updateRenderScaleUi(pct);
            updateFovHintUi();
            if (!suppressUiEvents) {
                refreshDashboardAndBadges();
                scheduleAutoSave();
            }
        });
        left.addView(aspectRatioSeg);

        /* Field of View (FOV) Selector: Auto (aspect-aware) or fixed presets */
        left.addView(makeFieldLabel(getString(R.string.se64_fov_section)), topMargin(8));
        Se64ConfigStore.FovPreset[] fovVals = Se64ConfigStore.FovPreset.values();
        String[] fovLabels = new String[fovVals.length];
        for (int i = 0; i < fovVals.length; i++) {
            fovLabels[i] = fovVals[i] == Se64ConfigStore.FovPreset.AUTO
                    ? getString(R.string.se64_fov_auto)
                    : fovVals[i].label(isDe());
        }
        fovPresetSeg = new Se64SkyrimTheme.SegmentedControl(this, density, fovLabels);
        fovPresetSeg.setOnSelectListener(idx -> {
            updateFovHintUi();
            if (!suppressUiEvents) {
                refreshDashboardAndBadges();
                scheduleAutoSave();
            }
        });
        left.addView(fovPresetSeg);

        fovHintText = new TextView(this);
        fovHintText.setTextColor(COL_TEXT_MUTED);
        fovHintText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        left.addView(fovHintText, topMargin(3));

        /* Render Scale Header + 1-Tap Chips + Custom Gold SeekBar */
        LinearLayout scaleHdr = new LinearLayout(this);
        scaleHdr.setOrientation(LinearLayout.HORIZONTAL);
        scaleHdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView scaleLbl = makeFieldLabel(tr("Render-Skala", "Render Scale"));
        scaleLbl.setPadding(0, 0, 0, 0);
        scaleHdr.addView(scaleLbl);

        renderScaleValueText = new TextView(this);
        renderScaleValueText.setTextColor(COL_TEXT_GOLD);
        renderScaleValueText.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        renderScaleValueText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f);
        renderScaleValueText.setGravity(Gravity.END);
        scaleHdr.addView(renderScaleValueText, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        left.addView(scaleHdr, topMargin(10));

        renderScaleSeek = new SeekBar(this);
        renderScaleSeek.setMax(10); /* 0..10 => 50%..100% in 5% steps */
        renderScaleSeek.setProgress(10); /* 100% native default */
        Se64SkyrimTheme.styleSeekBar(renderScaleSeek, density);
        renderScaleSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                int pct = 50 + prog * 5;
                updateRenderScaleUi(pct);
                if (!suppressUiEvents) {
                    refreshDashboardAndBadges();
                    scheduleAutoSave();
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        left.addView(renderScaleSeek, topMargin(2));

        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chip75 = Se64SkyrimTheme.makeQuickChip(this, density, "75% (810p)");
        chip80 = Se64SkyrimTheme.makeQuickChip(this, density, "80% FSR");
        chip100 = Se64SkyrimTheme.makeQuickChip(this, density, tr("100% Nativ", "100% Native"));
        chip75.setOnClickListener(v -> applyScalePreset(75, true));
        chip80.setOnClickListener(v -> applyScalePreset(80, true));
        chip100.setOnClickListener(v -> applyScalePreset(100, false));
        chipRow.addView(chip75, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams c80Lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        c80Lp.leftMargin = dp(6);
        chipRow.addView(chip80, c80Lp);
        LinearLayout.LayoutParams c100Lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f);
        c100Lp.leftMargin = dp(6);
        chipRow.addView(chip100, c100Lp);
        left.addView(chipRow, topMargin(4));

        /* Conditional FSR section (auto-collapses cleanly at 100% Native!) */
        fsrSection = new LinearLayout(this);
        fsrSection.setOrientation(LinearLayout.VERTICAL);

        fsrToggle = new Se64SkyrimTheme.ToggleRow(this, density,
                "AMD FSR 1.0 Upscaling",
                tr("Skaliert scharf auf 1080p hoch", "Crisp spatial upscaling to 1080p"));
        fsrToggle.setOnToggleListener(checked -> {
            if (fsrSharpSeg != null) fsrSharpSeg.setEnabled(checked);
            if (!suppressUiEvents) {
                refreshDashboardAndBadges();
                scheduleAutoSave();
            }
        });
        fsrSection.addView(fsrToggle, topMargin(6));

        fsrSection.addView(makeFieldLabel(tr("FSR-Sch\u00E4rfe", "FSR Sharpness")), topMargin(4));
        String[] sharpShort = de
                ? new String[]{"0.0 Scharf", "0.2 Standard", "0.5 Weich"}
                : new String[]{"0.0 Sharp", "0.2 Standard", "0.5 Soft"};
        fsrSharpSeg = new Se64SkyrimTheme.SegmentedControl(this, density, sharpShort);
        fsrSharpSeg.setOnSelectListener(idx -> {
            if (!suppressUiEvents) scheduleAutoSave();
        });
        fsrSection.addView(fsrSharpSeg);
        left.addView(fsrSection);

        left.addView(makeFieldLabel(tr("Farbstil (ENB-Look \u00B7 0 FPS Kosten)", "Color Style (ENB Look \u00B7 0 FPS Cost)")), topMargin(10));
        colorGradeSeg = new Se64SkyrimTheme.SegmentedControl(this, density, Se64PerfCtlBridge.colorShortLabels(de));
        colorGradeSeg.setOnSelectListener(idx -> {
            if (!suppressUiEvents) {
                refreshDashboardAndBadges();
                scheduleAutoSave();
            }
        });
        left.addView(colorGradeSeg);

        /* System & Engine Fixes placed cleanly below Color Style on Left to balance both columns */
        left.addView(makeFieldLabel(tr("Engine & Stabilit\u00E4t", "Engine & Stability")), topMargin(12));
        thermalStepdownToggle = new Se64SkyrimTheme.ToggleRow(this, density,
                "Thermal Step-Down",
                tr("Regelt bei Hitze sanft 60 \u2192 40 \u2192 30 FPS", "Steps down 60 \u2192 40 \u2192 30 FPS under heat"));
        thermalStepdownToggle.setOnToggleListener(c -> { if (!suppressUiEvents) scheduleAutoSave(); });
        left.addView(thermalStepdownToggle);

        perfBoostToggle = new Se64SkyrimTheme.ToggleRow(this, density,
                "ADPF-Boost & Core-Pinning",
                tr("H\u00E4lt den Hauptthread auf schnellen Kernen", "Pins main render thread to prime cores"));
        perfBoostToggle.setOnToggleListener(c -> { if (!suppressUiEvents) scheduleAutoSave(); });
        left.addView(perfBoostToggle);

        row.addView(left, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        /* Right Column: Performance, Controls & Fixes */
        LinearLayout right = makeCard();
        right.addView(makeSectionTitle(tr("Leistung & Steuerung", "Performance & Controls")));
        right.addView(Se64SkyrimTheme.makeDivider(this, density, false));

        right.addView(makeFieldLabel(tr("Bildrate (FPS-Limit)", "Frame Rate (FPS Cap)")));
        String[] fpsShort = de
                ? new String[]{"30 FPS", "40 FPS", "60 FPS \u2605", "Max"}
                : new String[]{"30 FPS", "40 FPS", "60 FPS \u2605", "Max"};
        fpsCapSeg = new Se64SkyrimTheme.SegmentedControl(this, density, fpsShort);
        fpsCapSeg.setOnSelectListener(idx -> {
            if (!suppressUiEvents) {
                refreshDashboardAndBadges();
                scheduleAutoSave();
            }
        });
        right.addView(fpsCapSeg);

        right.addView(makeFieldLabel(tr("Bildwiederholrate", "Display Refresh Rate")), topMargin(8));
        hzSeg = new Se64SkyrimTheme.SegmentedControl(this, density, new String[]{
                tr("120 Hz (Empfohlen)", "120 Hz (Recommended)"),
                "60 Hz"
        });
        hzSeg.setOnSelectListener(idx -> {
            if (!suppressUiEvents) {
                refreshDashboardAndBadges();
                scheduleAutoSave();
            }
        });
        right.addView(hzSeg);

        right.addView(makeFieldLabel(tr("Touch-Controller", "Touch Controller")), topMargin(8));
        String[] touchShort = de
                ? new String[]{"Auto", "Immer An", "Aus"}
                : new String[]{"Auto", "Always On", "Off"};
        touchModeSeg = new Se64SkyrimTheme.SegmentedControl(this, density, touchShort);
        touchModeSeg.setOnSelectListener(idx -> {
            updateTouchSectionVisibility(idx);
            if (!suppressUiEvents) {
                refreshDashboardAndBadges();
                scheduleAutoSave();
            }
        });
        right.addView(touchModeSeg);

        touchDetailsSection = new LinearLayout(this);
        touchDetailsSection.setOrientation(LinearLayout.VERTICAL);

        touchDetailsSection.addView(makeFieldLabel(tr("Touch-Deckkraft", "Touch Opacity")), topMargin(6));
        touchOpacitySeg = new Se64SkyrimTheme.SegmentedControl(this, density, new String[]{"35 %", "55 %", "75 %"});
        touchOpacitySeg.setOnSelectListener(idx -> {
            if (!suppressUiEvents) scheduleAutoSave();
        });
        touchDetailsSection.addView(touchOpacitySeg);

        touchAdaptiveToggle = new Se64SkyrimTheme.ToggleRow(this, density,
                tr("Situationsangepasstes Layout", "Context-Adaptive Touch Layout"),
                tr("Blendet Tasten je nach Men\u00FC / Kampf ein", "Adapts controls for Menu / Explore / Combat"));
        touchAdaptiveToggle.setOnToggleListener(c -> {
            if (!suppressUiEvents) {
                refreshDashboardAndBadges();
                scheduleAutoSave();
            }
        });
        touchDetailsSection.addView(touchAdaptiveToggle, topMargin(4));
        right.addView(touchDetailsSection);

        right.addView(makeFieldLabel(tr("Auto-Speichern (Im Spiel)", "Auto-Save (In-Game)")), topMargin(8));
        String[] asShort = de
                ? new String[]{"Aus", "3 Min", "5 Min", "10 Min", "15 Min"}
                : new String[]{"Off", "3m", "5m", "10m", "15m"};
        timedAutosaveSeg = new Se64SkyrimTheme.SegmentedControl(this, density, asShort);
        timedAutosaveSeg.setOnSelectListener(idx -> {
            if (!suppressUiEvents) scheduleAutoSave();
        });
        right.addView(timedAutosaveSeg);

        /* Extra Handheld Buttons (M1 = BUTTON_C, M2 = BUTTON_Z) */
        right.addView(makeFieldLabel(getString(R.string.se64_extra_btn_section)), topMargin(8));
        List<String> extraLabels = new ArrayList<>();
        for (Se64ConfigStore.ExtraButtonAction a : Se64ConfigStore.ExtraButtonAction.values()) {
            extraLabels.add(a.label(isDe()));
        }
        LinearLayout extraRow = new LinearLayout(this);
        extraRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout m1Col = new LinearLayout(this);
        m1Col.setOrientation(LinearLayout.VERTICAL);
        TextView m1Lbl = new TextView(this);
        m1Lbl.setText(getString(R.string.se64_extra_btn_m1));
        m1Lbl.setTextColor(COL_TEXT_MUTED);
        m1Lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        m1Col.addView(m1Lbl);
        extraBtnCSpinner = makeSpinner();
        setSpinnerItems(extraBtnCSpinner, extraLabels);
        extraBtnCSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (!suppressUiEvents && initialLoadComplete) scheduleAutoSave();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        m1Col.addView(extraBtnCSpinner, topMargin(2));
        extraRow.addView(m1Col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout m2Col = new LinearLayout(this);
        m2Col.setOrientation(LinearLayout.VERTICAL);
        TextView m2Lbl = new TextView(this);
        m2Lbl.setText(getString(R.string.se64_extra_btn_m2));
        m2Lbl.setTextColor(COL_TEXT_MUTED);
        m2Lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        m2Col.addView(m2Lbl);
        extraBtnZSpinner = makeSpinner();
        setSpinnerItems(extraBtnZSpinner, extraLabels);
        extraBtnZSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (!suppressUiEvents && initialLoadComplete) scheduleAutoSave();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        m2Col.addView(extraBtnZSpinner, topMargin(2));
        LinearLayout.LayoutParams m2Lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        m2Lp.leftMargin = dp(8);
        extraRow.addView(m2Col, m2Lp);
        right.addView(extraRow, topMargin(2));

        TextView extraHint = new TextView(this);
        extraHint.setText(getString(R.string.se64_extra_btn_hint));
        extraHint.setTextColor(COL_TEXT_MUTED);
        extraHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f);
        right.addView(extraHint, topMargin(3));

        /* Custom Vulkan Driver Selector + SAF Import (.zip / .so) */
        right.addView(makeFieldLabel(getString(R.string.se64_vk_section)), topMargin(10));
        boolean hasTurnip = Se64VulkanDriverStore.hasBundledTurnip(this);
        vkDriverModeOrder = hasTurnip
                ? new String[]{
                        Se64VulkanDriverStore.MODE_AUTO,
                        Se64VulkanDriverStore.MODE_TURNIP,
                        Se64VulkanDriverStore.MODE_SYSTEM,
                        Se64VulkanDriverStore.MODE_CUSTOM}
                : new String[]{
                        Se64VulkanDriverStore.MODE_AUTO,
                        Se64VulkanDriverStore.MODE_SYSTEM,
                        Se64VulkanDriverStore.MODE_CUSTOM};
        String[] vkLabels = hasTurnip
                ? new String[]{
                        getString(R.string.se64_vk_mode_auto),
                        getString(R.string.se64_vk_mode_turnip),
                        getString(R.string.se64_vk_mode_system),
                        getString(R.string.se64_vk_mode_custom)}
                : new String[]{
                        getString(R.string.se64_vk_mode_auto),
                        getString(R.string.se64_vk_mode_system),
                        getString(R.string.se64_vk_mode_custom)};
        vkDriverSeg = new Se64SkyrimTheme.SegmentedControl(this, density, vkLabels);
        vkDriverSeg.setOnSelectListener(idx -> {
            if (!suppressUiEvents) onVulkanDriverModeSelected(idx);
        });
        right.addView(vkDriverSeg);

        vkDriverStatusText = new TextView(this);
        vkDriverStatusText.setTextColor(COL_TEXT_MUTED);
        vkDriverStatusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.0f);
        vkDriverStatusText.setPadding(dp(2), dp(5), dp(2), dp(2));
        right.addView(vkDriverStatusText);

        LinearLayout vkBtnRow = new LinearLayout(this);
        vkBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        vkDriverImportBtn = Se64SkyrimTheme.makeSecondaryButton(this, density, getString(R.string.se64_vk_btn_import));
        vkDriverImportBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        vkDriverImportBtn.setOnClickListener(v -> launchVulkanDriverPicker());
        vkDriverSwitchBtn = Se64SkyrimTheme.makeSecondaryButton(this, density, getString(R.string.se64_vk_btn_choose));
        vkDriverSwitchBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        vkDriverSwitchBtn.setVisibility(View.GONE);
        vkDriverSwitchBtn.setOnClickListener(v -> showInstalledVulkanDriverChooser());
        vkDriverResetBtn = Se64SkyrimTheme.makeSecondaryButton(this, density, getString(R.string.se64_vk_btn_reset));
        vkDriverResetBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        vkDriverResetBtn.setOnClickListener(v -> resetOrRemoveVulkanDriver());
        vkBtnRow.addView(vkDriverImportBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f));
        vkBtnRow.addView(vkDriverSwitchBtn, btnMarginLeft(6));
        vkBtnRow.addView(vkDriverResetBtn, btnMarginLeft(6));
        right.addView(vkBtnRow, topMargin(4));
        refreshVulkanDriverUi();

        right.addView(makeFieldLabel(tr("Renderer- & Mod-Fixes", "Renderer & Stability Fixes")), topMargin(10));
        fix1pToggle = new Se64SkyrimTheme.ToggleRow(this, density,
                tr("1P-Tiefenfix (Adreno)", "First-Person Depth Fix (Adreno)"), null);
        fix1pToggle.setOnToggleListener(c -> { if (!suppressUiEvents) scheduleAutoSave(); });
        right.addView(fix1pToggle);

        shadowCadenceToggle = new Se64SkyrimTheme.ToggleRow(this, density,
                tr("Schatten-Kadenz (experimentell)", "Shadow Cadence (experimental)"), null);
        shadowCadenceToggle.setOnToggleListener(c -> { if (!suppressUiEvents) scheduleAutoSave(); });
        right.addView(shadowCadenceToggle);

        engineFixesToggle = new Se64SkyrimTheme.ToggleRow(this, density,
                tr("Engine- & Stabilit\u00E4ts-Fixes", "Engine & Stability Fixes"), null);
        engineFixesToggle.setOnToggleListener(c -> { if (!suppressUiEvents) scheduleAutoSave(); });
        right.addView(engineFixesToggle);

        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        rLp.leftMargin = dp(10);
        row.addView(right, rLp);

        scroll.addView(row);
        return scroll;
    }

    private void applyScalePreset(int pct, boolean enableFsr) {
        suppressUiEvents = true;
        try {
            if (renderScaleSeek != null) {
                renderScaleSeek.setProgress(Math.max(0, Math.min(10, (pct - 50) / 5)));
            }
            if (fsrToggle != null) {
                fsrToggle.setChecked(enableFsr && pct < 100);
            }
            updateRenderScaleUi(pct);
        } finally {
            suppressUiEvents = false;
        }
        refreshDashboardAndBadges();
        scheduleAutoSave();
    }

    private Se64ConfigStore.AspectRatio selectedAspectRatio() {
        if (aspectRatioSeg != null) {
            int idx = aspectRatioSeg.getSelectedIndex();
            Se64ConfigStore.AspectRatio[] vals = Se64ConfigStore.AspectRatio.values();
            if (idx >= 0 && idx < vals.length) return vals[idx];
        }
        return Se64ConfigStore.AspectRatio.ASPECT_16_9;
    }

    private Se64ConfigStore.FovPreset selectedFovPreset() {
        if (fovPresetSeg != null) {
            int idx = fovPresetSeg.getSelectedIndex();
            Se64ConfigStore.FovPreset[] vals = Se64ConfigStore.FovPreset.values();
            if (idx >= 0 && idx < vals.length) return vals[idx];
        }
        return Se64ConfigStore.FovPreset.AUTO;
    }

    private void updateFovHintUi() {
        if (fovHintText == null) return;
        Se64ConfigStore.FovPreset fp = selectedFovPreset();
        Se64ConfigStore.AspectRatio ar = selectedAspectRatio();
        if (fp == Se64ConfigStore.FovPreset.AUTO) {
            double wf = Se64ConfigStore.computeAspectFov(ar, Se64ConfigStore.DEFAULT_WORLD_FOV_16_9);
            double ff = Se64ConfigStore.computeAspectFov(ar, Se64ConfigStore.DEFAULT_FIRST_PERSON_FOV_16_9);
            fovHintText.setText(getString(R.string.se64_fov_hint_auto, ar.id, wf, ff));
        } else {
            fovHintText.setText(getString(R.string.se64_fov_hint_preset, fp.worldFov, fp.firstPersonFov));
        }
    }

    private void updateRenderScaleUi(int pct) {
        Se64ConfigStore.AspectRatio ar = selectedAspectRatio();
        int w = Se64ConfigStore.scaleWidth(ar, pct);
        int h = Se64ConfigStore.scaleHeight(ar, pct);
        String baseWxh = ar.baseWidth + "\u00D7" + ar.baseHeight;
        if (renderScaleValueText != null) {
            renderScaleValueText.setText(pct >= 100
                    ? "100 %  \u00B7  " + baseWxh + tr(" Nativ (", " Native (") + ar.id + ")"
                    : pct + " %  \u00B7  " + w + "\u00D7" + h + " \u2192 " + baseWxh);
        }
        if (chip75 != null) {
            chip75.setText("75% (" + Se64ConfigStore.scaleHeight(ar, 75) + "p)");
            Se64SkyrimTheme.setChipActive(chip75, density, pct == 75);
        }
        if (chip80 != null) Se64SkyrimTheme.setChipActive(chip80, density, pct == 80);
        if (chip100 != null) Se64SkyrimTheme.setChipActive(chip100, density, pct >= 100);
        boolean isNative = pct >= 100;
        if (fsrSection != null) {
            fsrSection.setVisibility(isNative ? View.GONE : View.VISIBLE);
        }
        if (fsrSharpSeg != null && fsrToggle != null) {
            fsrSharpSeg.setEnabled(!isNative && fsrToggle.isChecked());
        }
    }

    private void updateTouchSectionVisibility(int modeIdx) {
        boolean off = modeIdx == Se64ConfigStore.TouchMode.OFF.ordinal();
        if (touchDetailsSection != null) {
            touchDetailsSection.setVisibility(off ? View.GONE : View.VISIBLE);
        }
    }

    /* ==================== Tab 2: Co-op & Multiplayer ==================== */

    private View buildCoopPage() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        /* Left Card: Server Invite & Player */
        LinearLayout left = makeCard();
        left.addView(makeSectionTitle(tr("Co-op Server beitreten", "Join Co-op Server")));
        left.addView(Se64SkyrimTheme.makeDivider(this, density, false));

        left.addView(makeFieldLabel("Server Invite-URI (se64coop://...)"));
        coopUriEdit = makeEditText("se64coop://host:27500/token?fp=<64-hex>&w=tamriel");
        coopUriEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        coopUriEdit.setMaxLines(2);
        coopUriEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (!suppressUiEvents) updateCoopValidationBanner();
            }
        });
        left.addView(coopUriEdit);

        LinearLayout uriBtns = new LinearLayout(this);
        uriBtns.setOrientation(LinearLayout.HORIZONTAL);
        Button pasteBtn = Se64SkyrimTheme.makeSecondaryButton(this, density, tr("Aus Zwischenablage", "Paste URI"));
        pasteBtn.setOnClickListener(v -> pasteClipboardIntoUri());
        Button clearBtn = Se64SkyrimTheme.makeSecondaryButton(this, density, tr("Leeren", "Clear"));
        clearBtn.setOnClickListener(v -> coopUriEdit.setText(""));
        uriBtns.addView(pasteBtn, btnMarginLeft(0));
        uriBtns.addView(clearBtn, btnMarginLeft(8));
        left.addView(uriBtns, topMargin(8));

        coopValidateText = new TextView(this);
        coopValidateText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.4f);
        coopValidateText.setPadding(dp(10), dp(7), dp(10), dp(7));
        left.addView(coopValidateText, topMargin(8));

        left.addView(makeFieldLabel(tr("Spielername (max. 24 Zeichen)", "Player Name (max. 24 chars)")), topMargin(8));
        coopNameEdit = makeEditText("Dovahkiin");
        coopNameEdit.setSingleLine(true);
        left.addView(coopNameEdit);

        coopActiveActorsToggle = new Se64SkyrimTheme.ToggleRow(this, density,
                tr("Mitspieler vollst\u00E4ndig synchronisieren", "Full Teammate Synchronization"),
                tr("Animationen, Ausr\u00FCstung & Aussehen live \u00FCbertragen", "Sync animations, gear & appearance"));
        left.addView(coopActiveActorsToggle, topMargin(8));

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        Button saveCoopBtn = Se64SkyrimTheme.makeSecondaryButton(this, density, tr("Speichern", "Save"));
        saveCoopBtn.setOnClickListener(v -> saveCoopOnly());
        Button joinCoopBtn = Se64SkyrimTheme.makePrimaryButton(this, density, tr("BEITRETEN & STARTEN", "JOIN & PLAY"));
        joinCoopBtn.setOnClickListener(v -> launchGameCoopExplicit());
        actionRow.addView(saveCoopBtn, btnMarginLeft(0));
        actionRow.addView(joinCoopBtn, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        ((LinearLayout.LayoutParams) joinCoopBtn.getLayoutParams()).leftMargin = dp(8);
        left.addView(actionRow, topMargin(10));

        row.addView(left, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.12f));

        /* Right Card: Saved Servers & Mod Parity */
        LinearLayout right = makeCard();
        right.addView(makeSectionTitle(tr("Gespeicherte Server & Mod-Parit\u00E4t", "Saved Servers & Mod Parity")));
        right.addView(Se64SkyrimTheme.makeDivider(this, density, false));

        recentServersBox = new LinearLayout(this);
        recentServersBox.setOrientation(LinearLayout.VERTICAL);
        right.addView(recentServersBox, topMargin(4));

        coopModParityText = new TextView(this);
        coopModParityText.setTextColor(COL_TEXT_MUTED);
        coopModParityText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f);
        coopModParityText.setLineSpacing(dp(2), 1f);
        coopModParityText.setBackground(Se64SkyrimTheme.insetBg(density, Se64SkyrimTheme.BORDER_DIM));
        coopModParityText.setPadding(dp(10), dp(9), dp(10), dp(9));
        right.addView(coopModParityText, topMargin(10));

        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.88f);
        rLp.leftMargin = dp(10);
        row.addView(right, rLp);

        scroll.addView(row);
        return scroll;
    }

    /* ==================== Tab 3: Vortex Mod Manager ==================== */

    private TextView modFeedback;

    private void modStatus(String msg, int color) {
        setStatus(msg, color);
        modFeedback.setTextColor(color);
        modFeedback.setText(msg);
        modFeedback.setVisibility(View.VISIBLE);
    }

    private View buildModsPage() {
        modFeedback = new TextView(this);
        modFeedback.setVisibility(View.GONE);
        modFeedback.setMaxLines(2);
        modFeedback.setEllipsize(TextUtils.TruncateAt.END);
        modFeedback.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        modTabController = new Se64VortexModTabController(this, runDir, new Se64VortexModTabController.HostCallbacks() {
            @Override public void onModsStateChanged() {
                if (!suppressUiEvents) refreshDashboardAndBadges();
            }
            @Override public void onStatus(String msg, int color) {
                modStatus(msg, color);
            }
            @Override public void onPickModFiles() {
                launchModPicker();
            }
            @Override public void onPickModFolder() {
                pickTreeFolder(REQUEST_MOD_FOLDER);
            }
            @Override public void onPickModpackFolder() {
                pickTreeFolder(REQUEST_MODPACK_FOLDER);
            }
            @Override public void onJumpToDataAeTab() {
                selectTab(4, true);
            }
            @Override public void onCopyCompatHash(String hash) {
                copyModHashToClipboard(hash);
            }
            @Override public InputStream openBundledCoopEsp() throws IOException {
                return getAssets().open("SE64Coop.esp");
            }
        });
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.addView(modFeedback);
        page.addView(modTabController.buildView(), new LinearLayout.LayoutParams(-1, 0, 1f));
        return page;
    }

    /* ==================== Tab 4: Game Data & Anniversary Edition ==================== */

    private View buildDataAePage() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        /* Left Card: In-App Game Data Builder */
        LinearLayout left = makeCard();
        left.addView(makeSectionTitle(getString(R.string.se64_builder)));
        left.addView(Se64SkyrimTheme.makeDivider(this, density, false));

        runtimeStatusText = new TextView(this);
        runtimeStatusText.setTextColor(COL_TEXT_PRIMARY);
        runtimeStatusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.3f);
        runtimeStatusText.setLineSpacing(dp(2), 1f);
        runtimeStatusText.setBackground(Se64SkyrimTheme.insetBg(density, Se64SkyrimTheme.BORDER_DIM));
        runtimeStatusText.setPadding(dp(10), dp(8), dp(10), dp(8));
        left.addView(runtimeStatusText, topMargin(4));

        LinearLayout gogRow = new LinearLayout(this);
        gogRow.setOrientation(LinearLayout.HORIZONTAL);
        gogRow.setGravity(Gravity.CENTER_VERTICAL);
        Button pickGogBtn = Se64SkyrimTheme.makeSecondaryButton(this, density, getString(R.string.se64_gog));
        pickGogBtn.setOnClickListener(v -> pickTreeFolder(REQUEST_GOG_TREE));
        gogRow.addView(pickGogBtn, btnMarginLeft(0));
        gogFolderLabel = new TextView(this);
        gogFolderLabel.setText(getString(R.string.se64_none));
        gogFolderLabel.setTextColor(COL_TEXT_MUTED);
        gogFolderLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
        gogFolderLabel.setPadding(dp(10), 0, 0, 0);
        gogRow.addView(gogFolderLabel, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        left.addView(gogRow, topMargin(8));

        LinearLayout steamRow = new LinearLayout(this);
        steamRow.setOrientation(LinearLayout.HORIZONTAL);
        steamRow.setGravity(Gravity.CENTER_VERTICAL);
        Button pickSteamBtn = Se64SkyrimTheme.makeSecondaryButton(this, density, getString(R.string.se64_steam));
        pickSteamBtn.setOnClickListener(v -> pickTreeFolder(REQUEST_STEAM_TREE));
        steamRow.addView(pickSteamBtn, btnMarginLeft(0));
        steamFolderLabel = new TextView(this);
        steamFolderLabel.setText(getString(R.string.se64_optional));
        steamFolderLabel.setTextColor(COL_TEXT_MUTED);
        steamFolderLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
        steamFolderLabel.setPadding(dp(10), 0, 0, 0);
        steamRow.addView(steamFolderLabel, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        left.addView(steamRow, topMargin(6));

        LinearLayout actRow = new LinearLayout(this);
        actRow.setOrientation(LinearLayout.HORIZONTAL);
        buildStartBtn = Se64SkyrimTheme.makePrimaryButton(this, density, getString(R.string.se64_build));
        buildStartBtn.setSingleLine(true);
        buildStartBtn.setPadding(dp(18), dp(7), dp(18), dp(7));
        buildStartBtn.setOnClickListener(v -> startInAppBuild());
        buildCancelBtn = Se64SkyrimTheme.makeSecondaryButton(this, density, getString(R.string.se64_cancel));
        buildCancelBtn.setSingleLine(true);
        buildCancelBtn.setPadding(dp(10), dp(7), dp(10), dp(7));
        buildCancelBtn.setEnabled(false);
        buildCancelBtn.setOnClickListener(v -> {
            buildCancelFlag.set(true);
            setStatus(getString(R.string.se64_cancelling), COL_WARN);
        });
        Button rescanBtn = Se64SkyrimTheme.makeSecondaryButton(this, density, getString(R.string.se64_rescan));
        rescanBtn.setSingleLine(true);
        rescanBtn.setPadding(dp(10), dp(7), dp(10), dp(7));
        rescanBtn.setOnClickListener(v -> {
            setStatus(tr("Pr\u00FCfe Spieldaten...", "Rescanning game data..."), COL_TEXT_GOLD);
            reloadHeavyStateAsync();
            inspectSavedSafFoldersAsync();
        });
        actRow.addView(buildStartBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.55f));
        LinearLayout.LayoutParams cBtnLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.95f);
        cBtnLp.leftMargin = dp(6);
        actRow.addView(buildCancelBtn, cBtnLp);
        LinearLayout.LayoutParams rBtnLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.78f);
        rBtnLp.leftMargin = dp(6);
        actRow.addView(rescanBtn, rBtnLp);
        left.addView(actRow, topMargin(10));

        LinearLayout utilRow = new LinearLayout(this);
        utilRow.setOrientation(LinearLayout.HORIZONTAL);
        Button copyLogBtn = Se64SkyrimTheme.makeSecondaryButton(this, density,
                getString(R.string.se64_copy));
        copyLogBtn.setSingleLine(true);
        copyLogBtn.setEllipsize(TextUtils.TruncateAt.END);
        copyLogBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        copyLogBtn.setOnClickListener(v -> copyRecentDriverLog());
        utilRow.addView(copyLogBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button exportLogBtn = Se64SkyrimTheme.makeSecondaryButton(this, density,
                getString(R.string.se64_export_log_btn));
        exportLogBtn.setSingleLine(true);
        exportLogBtn.setEllipsize(TextUtils.TruncateAt.END);
        exportLogBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        exportLogBtn.setOnClickListener(v -> launchExportLogPicker());
        LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f);
        eLp.leftMargin = dp(6);
        utilRow.addView(exportLogBtn, eLp);
        left.addView(utilRow, topMargin(6));

        if (isLazyJitBuild()) {
            Button clearJitBtn = Se64SkyrimTheme.makeSecondaryButton(this, density,
                    tr("JIT-Cache leeren", "Clear JIT Cache"));
            clearJitBtn.setSingleLine(true);
            clearJitBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
            clearJitBtn.setOnClickListener(v -> clearJitCache());
            left.addView(clearJitBtn, topMargin(6));
        }

        builderProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        builderProgressBar.setMax(100);
        builderProgressBar.setProgress(0);
        Se64SkyrimTheme.styleProgressBar(builderProgressBar, density);
        left.addView(builderProgressBar, topMargin(8));

        builderLogText = new TextView(this);
        builderLogText.setText(tr(
                "W\u00E4hle deinen GOG-Skyrim-SE-Ordner (und optional den Steam-AE-Ordner) zum Bauen in der App.",
                "Select your GOG Skyrim SE folder (and optionally Steam AE folder) to build in-app."));
        builderLogText.setTextColor(COL_TEXT_MUTED);
        builderLogText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
        left.addView(builderLogText, topMargin(5));

        row.addView(left, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.12f));

        /* Right Card: Anniversary Edition Toggle */
        LinearLayout right = makeCard();
        right.addView(makeSectionTitle("Anniversary Edition (Creation Club)"));
        right.addView(Se64SkyrimTheme.makeDivider(this, density, false));

        aeStatusBanner = new TextView(this);
        aeStatusBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f);
        aeStatusBanner.setPadding(dp(10), dp(9), dp(10), dp(9));
        right.addView(aeStatusBanner, topMargin(4));

        aeEnableToggle = new Se64SkyrimTheme.ToggleRow(this, density,
                tr("Anniversary Edition aktivieren", "Enable Anniversary Edition"),
                tr("Schaltet alle 70 Creation-Club-Inhalte atomar um", "Atomically toggles all 70 Creation Club packs"));
        aeEnableToggle.setOnToggleListener(c -> {
            if (!suppressUiEvents) onAeToggleRequested(c);
        });
        right.addView(aeEnableToggle, topMargin(10));

        TextView aeHint = new TextView(this);
        aeHint.setText(tr(
                "\u2022 Schaltet 70 AE-Plugins + BSAs (140 Dateien) sauber zwischen Game/Data/ und Game/AE-Disabled/ um.\n"
                        + "\u2022 Game/Skyrim.ccc und deine Spielst\u00E4nde (Saves/*.ess) bleiben immer unver\u00E4ndert.\n"
                        + "\u2022 Die 4 kostenlosen SE-Inhalte (Angeln, Heilige & Verf\u00FChrer, Kuriosit\u00E4ten, \u00DCberlebensmodus) bleiben stets aktiv.",
                "\u2022 Atomically switches 70 AE plugins + BSAs (140 files) between Game/Data/ and Game/AE-Disabled/.\n"
                        + "\u2022 Game/Skyrim.ccc and your saves (Saves/*.ess) are never modified.\n"
                        + "\u2022 The 4 free SE creations (Fishing, Saints & Seducers, Rare Curios, Survival Mode) always remain active."));
        aeHint.setTextColor(COL_TEXT_MUTED);
        aeHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
        aeHint.setLineSpacing(dp(3), 1f);
        right.addView(aeHint, topMargin(10));

        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.88f);
        rLp.leftMargin = dp(10);
        row.addView(right, rLp);

        scroll.addView(row);
        return scroll;
    }

    /* ==================== Async State Load, Bind & Auto-Save ==================== */

    private void bindFastConfigToUi() {
        /* Graphics & Options */
        qualitySeg.setSelectedIndex(gfxConfig.quality.ordinal(), false);
        qualityHintText.setText(gfxConfig.quality.summary(isDe()));
        if (aspectRatioSeg != null) {
            aspectRatioSeg.setSelectedIndex(gfxConfig.effectiveAspectRatio().ordinal(), false);
        }
        if (fovPresetSeg != null) {
            fovPresetSeg.setSelectedIndex(gfxConfig.effectiveFovPreset().ordinal(), false);
        }
        updateFovHintUi();

        int scalePct = gfxConfig.effectiveScalePct();
        renderScaleSeek.setProgress(Math.max(0, Math.min(10, (scalePct - 50) / 5)));
        boolean is1080 = scalePct >= 100;
        fsrToggle.setChecked(gfxConfig.fsrEnabled && !is1080);

        int sharpIdx = 1;
        for (int i = 0; i < SHARP_OPTIONS.length; i++) {
            if (SHARP_OPTIONS[i].equals(gfxConfig.fsrSharp)) { sharpIdx = i; break; }
        }
        fsrSharpSeg.setSelectedIndex(sharpIdx, false);
        updateRenderScaleUi(scalePct);

        colorGradeSeg.setSelectedIndex(Math.max(0, Math.min(3, gfxConfig.colorGrade)), false);

        int fpsIdx = 2; /* 60 FPS default */
        for (int i = 0; i < FPS_OPTIONS.length; i++) {
            if (FPS_OPTIONS[i] == gfxConfig.fpsCap) { fpsIdx = i; break; }
        }
        fpsCapSeg.setSelectedIndex(fpsIdx, false);
        hzSeg.setSelectedIndex(gfxConfig.displayHz == 60 ? 1 : 0, false);

        int tmIdx = uiConfig.touchMode.ordinal();
        touchModeSeg.setSelectedIndex(tmIdx, false);
        updateTouchSectionVisibility(tmIdx);

        int opIdx = 1;
        int bestDiff = Integer.MAX_VALUE;
        for (int i = 0; i < TOUCH_OPACITY_OPTIONS.length; i++) {
            int diff = Math.abs(TOUCH_OPACITY_OPTIONS[i] - uiConfig.touchOpacity);
            if (diff < bestDiff) { bestDiff = diff; opIdx = i; }
        }
        touchOpacitySeg.setSelectedIndex(opIdx, false);
        touchAdaptiveToggle.setChecked(uiConfig.touchContextAdaptive);

        int asIdx = 0;
        for (int i = 0; i < AUTOSAVE_OPTIONS.length; i++) {
            if (AUTOSAVE_OPTIONS[i] == uiConfig.timedAutosaveMin) { asIdx = i; break; }
        }
        timedAutosaveSeg.setSelectedIndex(asIdx, false);
        if (extraBtnCSpinner != null && uiConfig.extraButtonC != null) {
            extraBtnCSpinner.setSelection(uiConfig.extraButtonC.ordinal(), false);
        }
        if (extraBtnZSpinner != null && uiConfig.extraButtonZ != null) {
            extraBtnZSpinner.setSelection(uiConfig.extraButtonZ.ordinal(), false);
        }

        thermalStepdownToggle.setChecked(gfxConfig.thermalStepdown);
        perfBoostToggle.setChecked(gfxConfig.perfBoost);
        fix1pToggle.setChecked(gfxConfig.fix1pHands);
        shadowCadenceToggle.setChecked(gfxConfig.shadowCadence);
        engineFixesToggle.setChecked(gfxConfig.engFixes && gfxConfig.ctdFixes);

        dlgSubtitlesToggle.setChecked(gfxConfig.dialogueSubtitles);
        genSubtitlesToggle.setChecked(gfxConfig.generalSubtitles);

        /* Co-op */
        String fallbackUri = !coopConfig.inviteUri.isEmpty()
                ? coopConfig.inviteUri
                : (recentServers.isEmpty() ? "" : recentServers.get(0));
        coopUriEdit.setText(fallbackUri);
        String fallbackName = !coopConfig.displayName.isEmpty()
                ? coopConfig.displayName
                : getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString("player_name", "Dovahkiin");
        coopNameEdit.setText(fallbackName);
        coopActiveActorsToggle.setChecked(coopConfig.activeActors);
        updateCoopValidationBanner();
        renderRecentServers();

        /* Placeholder voice list until async scan completes */
        bindVoiceSpinner();
        refreshDashboardAndBadges();
    }

    /** Runs runtime, save-count, language/voice & Vortex mod scanning cleanly off the UI thread. */
    private void reloadHeavyStateAsync() {
        lastAsyncScanMs = System.currentTimeMillis();
        ioExecutor.execute(() -> {
            final Se64GameBuilder.RuntimeStatus rt = Se64GameBuilder.inspectRuntime(runDir);
            final int saves = Se64ConfigStore.countSaves(profileDir);
            final Se64SavePreview.LatestSave latest = Se64SavePreview.loadLatest(profileDir);
            final long jitBytes = measureJitCacheBytes();
            final List<String> voices = Se64ConfigStore.detectAvailableVoices(runDir);
            final Se64ConfigStore.LanguageState ls = Se64ConfigStore.readLanguageState(runDir, profileDir);
            final Se64ConfigStore.GraphicsConfig gc = Se64ConfigStore.readGraphics(runDir);
            final Se64ConfigStore.UiConfig uc = Se64ConfigStore.readUiConfig(runDir);
            final CoopSidecarManager.CoopConfig cc = CoopSidecarManager.readCoopConfig(runDir);

            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                suppressUiEvents = true;
                try {
                    runtimeStatus = rt;
                    savedGamesCount = saves;
                    latestSave = latest;
                    jitCacheBytes = jitBytes;
                    availableVoices = voices.isEmpty() ? java.util.Collections.singletonList("en") : voices;
                    langState = ls;
                    gfxConfig = gc;
                    uiConfig = uc;
                    coopConfig = cc;
                    loadRecentServers();

                    if (ambientBackdrop != null && latest != null && latest.ambientBlur != null) {
                        ambientBackdrop.setAmbientArtwork(latest.ambientBlur);
                    }
                    bindFastConfigToUi();
                    bindLanguageToUi();
                    renderDataAeState();
                    initialLoadComplete = true;
                    refreshDashboardAndBadges();
                    setStatus(rt.isLaunchReady()
                            ? tr("Bereit.", "Ready.")
                            : tr("Spieldaten unvollst\u00E4ndig (Spieldaten).", "Game data incomplete (Game Data)."),
                            rt.isLaunchReady() ? COL_OK : COL_WARN);
                } finally {
                    suppressUiEvents = false;
                }
                if (modTabController != null) {
                    modTabController.reloadFromDiskAsync(() -> {
                        if (!isFinishing() && !isDestroyed()) {
                            refreshDashboardAndBadges();
                        }
                    });
                }
            });
        });
    }

    private void bindVoiceSpinner() {
        List<String> voiceLabels = new ArrayList<>();
        for (String vc : availableVoices) voiceLabels.add(Se64ConfigStore.voiceDisplayName(vc));
        setSpinnerItems(voiceSpinner, voiceLabels);
    }

    private void bindLanguageToUi() {
        bindVoiceSpinner();
        Se64ConfigStore.LanguageSpec[] langs = Se64ConfigStore.LanguageSpec.values();
        int langIdx = 0;
        for (int i = 0; i < langs.length; i++) {
            if (langs[i] == langState.textLang) { langIdx = i; break; }
        }
        textLangSpinner.setSelection(langIdx);

        int voiceIdx = availableVoices.indexOf(langState.voiceCode);
        if (voiceIdx < 0) voiceIdx = 0;
        voiceSpinner.setSelection(voiceIdx);

        linkVoiceToText = langState.voiceCode.equals(langState.textLang.defaultVoice);
        linkVoiceToggle.setChecked(linkVoiceToText);
    }

    /** Debounced auto-save when any setting changes — eliminates clunky manual "Save" button. */
    private void scheduleAutoSave() {
        mainHandler.removeCallbacks(pendingAutoSave);
        mainHandler.postDelayed(pendingAutoSave, 260L);
    }

    private void flushAutoSaveAsync() {
        if (isFinishing() || isDestroyed()) return;
        final Se64ConfigStore.GraphicsConfig cfg = readUiGraphics();
        final Se64ConfigStore.UiConfig uCfg = readUiTouchConfig();
        final Se64ConfigStore.LanguageSpec lang = readUiLanguage();
        final String voice = readUiVoiceCode();
        final String pname = coopNameEdit != null ? coopNameEdit.getText().toString().trim() : "";

        ioExecutor.execute(() -> {
            try {
                Se64ConfigStore.applyGraphics(runDir, cfg, null);
                Se64ConfigStore.writeUiConfig(runDir, uCfg);
                Se64ConfigStore.syncAnniversaryPrefs(runDir, profileDir);
                Se64ConfigStore.syncAspectFovIni(runDir, profileDir, cfg);
                Se64ConfigStore.applyLanguage(runDir, profileDir, lang.iniValue, voice);
                if (!pname.isEmpty()) {
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString("player_name", pname).apply();
                }
                mainHandler.post(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        setStatus(tr("Gespeichert.", "Saved."), COL_OK);
                    }
                });
            } catch (Exception e) {
                Log.e(TAG, "auto-save failed", e);
                mainHandler.post(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        setStatus(tr("Speicherfehler: ", "Save failed: ") + e.getMessage(), COL_ERR);
                    }
                });
            }
        });
    }

    private Se64ConfigStore.GraphicsConfig readUiGraphics() {
        Se64ConfigStore.GraphicsConfig cfg = new Se64ConfigStore.GraphicsConfig();
        if (qualitySeg != null) {
            cfg.quality = Se64ConfigStore.QualityPreset.values()[qualitySeg.getSelectedIndex()];
        }
        cfg.aspectRatio = selectedAspectRatio();
        cfg.fovPreset = selectedFovPreset();
        int pct = renderScaleSeek != null ? (50 + renderScaleSeek.getProgress() * 5) : 100;
        cfg.renderScalePct = pct;
        cfg.resolution = Se64ConfigStore.ResolutionPreset.fromSize(
                Se64ConfigStore.scaleWidth(cfg.aspectRatio, pct),
                Se64ConfigStore.scaleHeight(cfg.aspectRatio, pct));
        cfg.fsrEnabled = fsrToggle != null && fsrToggle.isChecked() && pct < 100;
        if (fsrSharpSeg != null) {
            cfg.fsrSharp = SHARP_OPTIONS[fsrSharpSeg.getSelectedIndex()];
        }
        if (colorGradeSeg != null) {
            cfg.colorGrade = colorGradeSeg.getSelectedIndex();
        }
        if (fpsCapSeg != null) {
            cfg.fpsCap = FPS_OPTIONS[fpsCapSeg.getSelectedIndex()];
        }
        if (hzSeg != null) {
            cfg.displayHz = hzSeg.getSelectedIndex() == 1 ? 60 : 120;
        }
        cfg.thermalStepdown = thermalStepdownToggle == null || thermalStepdownToggle.isChecked();
        cfg.perfBoost = perfBoostToggle == null || perfBoostToggle.isChecked();
        cfg.fix1pHands = fix1pToggle == null || fix1pToggle.isChecked();
        cfg.shadowCadence = shadowCadenceToggle != null && shadowCadenceToggle.isChecked();
        boolean eng = engineFixesToggle == null || engineFixesToggle.isChecked();
        cfg.engFixes = eng;
        cfg.ctdFixes = eng;
        cfg.dialogueSubtitles = dlgSubtitlesToggle != null && dlgSubtitlesToggle.isChecked();
        cfg.generalSubtitles = genSubtitlesToggle != null && genSubtitlesToggle.isChecked();
        return cfg;
    }

    private Se64ConfigStore.LanguageSpec readUiLanguage() {
        if (textLangSpinner == null || textLangSpinner.getSelectedItemPosition() < 0) {
            return Se64ConfigStore.LanguageSpec.ENGLISH;
        }
        return Se64ConfigStore.LanguageSpec.values()[textLangSpinner.getSelectedItemPosition()];
    }

    private String readUiVoiceCode() {
        if (voiceSpinner != null) {
            int idx = voiceSpinner.getSelectedItemPosition();
            if (idx >= 0 && idx < availableVoices.size()) return availableVoices.get(idx);
        }
        return readUiLanguage().defaultVoice;
    }

    private Se64ConfigStore.UiConfig readUiTouchConfig() {
        Se64ConfigStore.UiConfig u = new Se64ConfigStore.UiConfig();
        if (uiConfig != null) {
            u.touchMode = uiConfig.touchMode;
            u.touchOpacity = uiConfig.touchOpacity;
            u.touchContextAdaptive = uiConfig.touchContextAdaptive;
            u.timedAutosaveMin = uiConfig.timedAutosaveMin;
        }
        if (touchModeSeg != null) {
            u.touchMode = Se64ConfigStore.TouchMode.values()[touchModeSeg.getSelectedIndex()];
        }
        if (touchOpacitySeg != null) {
            u.touchOpacity = TOUCH_OPACITY_OPTIONS[touchOpacitySeg.getSelectedIndex()];
        }
        u.touchContextAdaptive = touchAdaptiveToggle == null || touchAdaptiveToggle.isChecked();
        if (timedAutosaveSeg != null) {
            u.timedAutosaveMin = AUTOSAVE_OPTIONS[timedAutosaveSeg.getSelectedIndex()];
        }
        Se64ConfigStore.ExtraButtonAction[] exVals = Se64ConfigStore.ExtraButtonAction.values();
        if (extraBtnCSpinner != null) {
            int p = extraBtnCSpinner.getSelectedItemPosition();
            u.extraButtonC = (p >= 0 && p < exVals.length) ? exVals[p] : Se64ConfigStore.ExtraButtonAction.OFF;
        }
        if (extraBtnZSpinner != null) {
            int p = extraBtnZSpinner.getSelectedItemPosition();
            u.extraButtonZ = (p >= 0 && p < exVals.length) ? exVals[p] : Se64ConfigStore.ExtraButtonAction.OFF;
        }
        return u;
    }

    private boolean applyAllConfigToDisk(Boolean coOpActiveActorsOverride) {
        mainHandler.removeCallbacks(pendingAutoSave);
        try {
            Se64ConfigStore.GraphicsConfig cfg = readUiGraphics();
            Se64ConfigStore.UiConfig uCfg = readUiTouchConfig();
            Se64ConfigStore.LanguageSpec lang = readUiLanguage();
            String voice = readUiVoiceCode();

            Se64ConfigStore.applyGraphics(runDir, cfg, coOpActiveActorsOverride);
            Se64ConfigStore.writeUiConfig(runDir, uCfg);
            Se64ConfigStore.syncAnniversaryPrefs(runDir, profileDir);
            Se64ConfigStore.syncAspectFovIni(runDir, profileDir, cfg);
            Se64ConfigStore.applyLanguage(runDir, profileDir, lang.iniValue, voice);
            if (modTabController != null) {
                modTabController.saveCurrentOverlayState();
            }

            String pname = coopNameEdit.getText().toString().trim();
            if (!pname.isEmpty()) {
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString("player_name", pname).apply();
            }
            refreshDashboardAndBadges();
            return true;
        } catch (Exception e) {
            Log.e(TAG, "applyAllConfigToDisk failed", e);
            setStatus(tr("Fehler beim Speichern: ", "Save failed: ") + e.getMessage(), COL_ERR);
            return false;
        }
    }

    private long measureJitCacheBytes() {
        File dir = new File(getFilesDir(), "jit-cache");
        File[] list = dir.listFiles();
        if (list == null) return 0L;
        long total = 0L;
        for (File f : list) {
            if (f.isFile()) total += f.length();
        }
        return total;
    }

    private void startGameWithFlood(View origin) {
        triggerNavHaptic(origin);
        Runnable startNow = () -> {
            startActivity(new Intent(this, Se64Activity.class));
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
            /* Safety net: if the activity transition is suppressed or returns without
             * hitting onResume, never leave the launcher trapped behind a black overlay. */
            mainHandler.postDelayed(() -> {
                if (launchFlood != null && launchFlood.isBusy() && hasWindowFocus()) {
                    launchFlood.reset();
                }
            }, 1500L);
        };
        if (launchFlood != null) {
            if (focusGlide != null) focusGlide.setSuppressed(true);
            launchFlood.launchFrom(origin, startNow);
        } else {
            startNow.run();
        }
    }

    /* ==================== Launch Flows ==================== */

    private void launchGameSolo() {
        if (launchFlood != null && launchFlood.isBusy()) return;
        runtimeStatus = Se64GameBuilder.inspectRuntime(runDir);
        if (!runtimeStatus.isLaunchReady()) {
            selectTab(4, true);
            setStatus(tr("Bitte zuerst Spieldaten bauen/pr\u00FCfen.",
                    "Please build/verify game data first."), COL_WARN);
            return;
        }
        CoopSidecarManager.disableCoop(runDir);
        if (!applyAllConfigToDisk(null)) return;
        Runnable go = () -> startGameWithFlood(heroPlayBtn);
        if (modTabController != null) {
            modTabController.ensureReadyAndDeployForLaunch(go);
        } else {
            go.run();
        }
    }

    private void launchGameCoopFromAnywhere() {
        String uri = coopUriEdit.getText().toString().trim();
        if (uri.isEmpty() || CoopSidecarManager.validateInviteUri(uri) != null) {
            selectTab(2, true);
            setStatus(tr("Bitte eine g\u00FCltige Co-op Invite-URI einf\u00FCgen.",
                    "Please paste a valid Co-op Invite URI."), COL_WARN);
            return;
        }
        launchGameCoopExplicit();
    }

    private boolean saveCoopOnly() {
        String uri = coopUriEdit.getText().toString().trim();
        String err = CoopSidecarManager.validateInviteUri(uri);
        if (err != null) {
            updateCoopValidationBanner();
            setStatus(err, COL_ERR);
            return false;
        }
        try {
            boolean activeActors = coopActiveActorsToggle.isChecked();
            CoopSidecarManager.writeCoopConfig(
                    runDir, getFilesDir(), uri, coopNameEdit.getText().toString(), activeActors);
            if (modTabController != null) {
                modTabController.installAndEnableCoopEsp();
            } else {
                try (InputStream espIn = getAssets().open("SE64Coop.esp")) {
                    Se64ModManager.ensureCoopEspInstalled(espIn, runDir, true);
                } catch (IOException espErr) {
                    Log.w(TAG, "bundled SE64Coop.esp install warn: " + espErr.getMessage());
                }
            }
            rememberRecentServer(uri);
            renderRecentServers();
            applyAllConfigToDisk(activeActors);
            setStatus(tr("Co-op & SE64Coop.esp aktiv.", "Co-op & SE64Coop.esp active."), COL_OK);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "saveCoopOnly failed", e);
            setStatus(tr("Co-op Fehler: ", "Co-op error: ") + e.getMessage(), COL_ERR);
            return false;
        }
    }

    private void launchGameCoopExplicit() {
        runtimeStatus = Se64GameBuilder.inspectRuntime(runDir);
        if (!runtimeStatus.isLaunchReady()) {
            selectTab(4, true);
            setStatus(tr("Bitte zuerst Spieldaten bauen/pr\u00FCfen.",
                    "Please build/verify game data first."), COL_WARN);
            return;
        }
        if (!saveCoopOnly()) return;
        Runnable go = () -> startGameWithFlood(quickCoopBtn);
        if (modTabController != null) {
            modTabController.ensureReadyAndDeployForLaunch(go);
        } else {
            go.run();
        }
    }

    /* ==================== Navigation, Badges & Dashboard Binding ==================== */

    private void selectTab(int idx, boolean animate) {
        if (idx < 0 || idx >= 5) return;
        int prev = activeTab;
        boolean changed = (prev != idx);
        activeTab = idx;
        if (changed && animate) triggerNavHaptic(navItems[idx]);
        if (railGlide != null) railGlide.moveTo(navItems[idx], animate && changed);
        if (ambientBackdrop != null) ambientBackdrop.setTabMood(idx);
        if (consoleActionBar != null) consoleActionBar.update(controllerInputMode, idx);

        boolean reduced = Se64LauncherMotion.isReducedMotion(this);
        for (int i = 0; i < 5; i++) {
            boolean sel = (i == idx);
            navItems[i].setActive(sel);
            View page = tabPages[i];
            page.animate().cancel();
            if (sel) {
                page.setVisibility(View.VISIBLE);
                if (animate && changed && !reduced) {
                    float dir = idx > prev ? dp(14) : -dp(14);
                    page.setAlpha(0f);
                    page.setTranslationY(dir);
                    page.setScaleX(0.985f);
                    page.setScaleY(0.985f);
                    page.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                            .setDuration(210L)
                            .setInterpolator(new android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f))
                            .start();
                } else {
                    page.setAlpha(1f);
                    page.setTranslationY(0f);
                    page.setScaleX(1f);
                    page.setScaleY(1f);
                }
            } else {
                page.setVisibility(View.GONE);
                page.setAlpha(1f);
                page.setTranslationY(0f);
                page.setScaleX(1f);
                page.setScaleY(1f);
            }
        }
    }

    private void refreshDashboardAndBadges() {
        Se64ConfigStore.LanguageSpec lang = readUiLanguage();
        String voice = readUiVoiceCode();
        Se64ConfigStore.GraphicsConfig cfg = readUiGraphics();
        Se64ConfigStore.UiConfig uCfg = readUiTouchConfig();
        Se64GameBuilder.AeStatus ae = runtimeStatus != null ? runtimeStatus.ae : new Se64GameBuilder.AeStatus();

        boolean aeActive = ae.isInstalled() && ae.activePlugins > 0;
        if (railEditionText != null) {
            railEditionText.setText(aeActive ? "ANNIVERSARY EDITION" : "SPECIAL EDITION");
            railEditionText.setTextColor(aeActive ? COL_TEXT_GOLD : COL_TEXT_MUTED);
        }
        if (heroEditionTitle != null) {
            heroEditionTitle.setText(aeActive ? "SKYRIM ANNIVERSARY EDITION" : "SKYRIM SPECIAL EDITION");
            heroEditionTitle.setTextColor(aeActive ? COL_TEXT_GOLD : COL_TEXT_PRIMARY);
        }

        int activeModsCount = modTabController != null ? modTabController.getEnabledModCount() : 0;
        int activePluginsCount = modTabController != null ? modTabController.getEnabledPluginCount() : 0;
        boolean modsDirty = modTabController != null && modTabController.needsDeploy();
        String fullHash = modTabController != null ? modTabController.getCompatHash() : "vanilla";
        boolean coopEspOk = modTabController != null && modTabController.isCoopEspEnabled();
        boolean dataOk = !initialLoadComplete || (runtimeStatus != null && runtimeStatus.isLaunchReady());
        boolean de = isDe();

        /* Rail badges */
        if (navItems[3] != null) {
            if (modsDirty) {
                navItems[3].setBadge("!", COL_WARN, 0xFF2B2212);
            } else if (activeModsCount > 0) {
                navItems[3].setBadge(String.valueOf(activeModsCount), COL_TEXT_GOLD, 0xFF211C13);
            } else {
                navItems[3].setBadge(null, 0, 0);
            }
        }
        if (navItems[4] != null) {
            if (!dataOk) {
                navItems[4].setBadge("!", COL_WARN, 0xFF2B2212);
            } else {
                navItems[4].setBadge(null, 0, 0);
            }
        }
        if (quickStartBanner != null) {
            quickStartBanner.setVisibility(initialLoadComplete && !dataOk ? View.VISIBLE : View.GONE);
        }

        /* Hero subtitle */
        if (heroSubtitle != null) {
            Se64ConfigStore.AspectRatio ar = cfg.effectiveAspectRatio();
            String resTag = cfg.effectiveScalePct() >= 100
                    ? cfg.renderWidth() + "\u00D7" + cfg.renderHeight()
                            + (ar == Se64ConfigStore.AspectRatio.ASPECT_16_9
                                    ? getString(R.string.se64_ui_native)
                                    : " (" + ar.id + ")")
                    : cfg.renderWxh() + (cfg.fsrEnabled ? " FSR" : "");
            String fpsTag = cfg.fpsCap > 0 ? cfg.fpsCap + " FPS" : getString(R.string.se64_ui_uncapped);
            StringBuilder sub = new StringBuilder();
            sub.append(resTag).append("  \u00B7  ").append(fpsTag).append(" @ ").append(cfg.displayHz).append(" Hz");
            if (isLazyJitBuild()) {
                sub.append("  \u00B7  \u26A1 Lazy JIT");
            }
            if (activeModsCount > 0) {
                sub.append("  \u00B7  ").append(activeModsCount).append(" ").append(getString(R.string.se64_mods));
            }
            sub.append("  \u00B7  ").append(lang.defaultVoice.toUpperCase(Locale.ROOT))
                    .append('/').append(voice.toUpperCase(Locale.ROOT));
            heroSubtitle.setText(sub.toString());
        }

        /* 4 Stat Tiles */
        if (statGraphics != null) {
            Se64ConfigStore.AspectRatio ar = cfg.effectiveAspectRatio();
            String[] cgShort = Se64PerfCtlBridge.colorShortLabels(de);
            String arSuffix = ar == Se64ConfigStore.AspectRatio.ASPECT_16_9 ? "" : " " + ar.id;
            String gMain = cfg.effectiveScalePct() >= 100
                    ? cfg.renderHeight() + "p" + arSuffix + getString(R.string.se64_ui_native)
                    : cfg.renderHeight() + "p" + arSuffix + (cfg.fsrEnabled ? " FSR" : "");
            String gSub = getResources().getStringArray(R.array.se64_quality)[cfg.quality.ordinal()]
                    + (cfg.colorGrade > 0 ? " \u00B7 " + cgShort[cfg.colorGrade] : "");
            statGraphics.bind(gMain, gSub, COL_TEXT_PRIMARY);
        }
        if (statPerformance != null) {
            String pMain = (cfg.fpsCap > 0 ? cfg.fpsCap + " FPS" : getString(R.string.se64_ui_uncapped))
                    + " \u00B7 " + cfg.displayHz + " Hz";
            String pSub = uCfg.touchMode == Se64ConfigStore.TouchMode.OFF
                    ? tr("Gamepad", "Gamepad")
                    : (uCfg.touchMode == Se64ConfigStore.TouchMode.AUTO ? getString(R.string.se64_ui_pad) : getString(R.string.se64_ui_touch));
            statPerformance.bind(pMain, pSub, COL_TEXT_PRIMARY);
        }
        if (statMods != null) {
            String mMain = activeModsCount + " " + getString(R.string.se64_mods);
            String mSub = modsDirty
                    ? getString(R.string.se64_ui_pending)
                    : activePluginsCount + " " + getString(R.string.se64_ui_plugins);
            statMods.bind(mMain, mSub, modsDirty ? COL_WARN : (activeModsCount > 0 ? COL_TEXT_GOLD : COL_TEXT_PRIMARY));
        }
        if (statSaves != null) {
            String sMain = savedGamesCount + (savedGamesCount == 1
                    ? getString(R.string.se64_ui_save)
                    : getString(R.string.se64_ui_saves));
            String sSub;
            if (isLazyJitBuild() && jitCacheBytes >= 10_000_000L) {
                long mb = jitCacheBytes / 1_000_000L;
                sSub = (aeActive ? "AE 70/70 \u00B7 " : "") + "JIT " + mb + " MB";
            } else {
                sSub = aeActive ? "AE " + ae.activePlugins + "/70" : (dataOk ? "Special Edition" : tr("Setup offen", "Setup needed"));
            }
            statSaves.bind(sMain, sSub, dataOk ? COL_TEXT_PRIMARY : COL_WARN);
        }

        /* Latest Save Hero Preview Strip */
        if (heroSaveStrip != null) {
            if (latestSave != null) {
                heroSaveStrip.setVisibility(View.VISIBLE);
                if (heroSaveThumb != null && latestSave.thumbnail != null) {
                    heroSaveThumb.setImageBitmap(latestSave.thumbnail);
                }
                if (heroSavePrimary != null) {
                    heroSavePrimary.setText(getString(R.string.se64_ui_continue)
                            + latestSave.playerName + "  \u00B7  Lv. " + latestSave.level);
                }
                if (heroSaveMeta != null) {
                    StringBuilder m = new StringBuilder(latestSave.location);
                    if (!latestSave.raceFormatted.isEmpty()) m.append("  \u00B7  ").append(latestSave.raceFormatted);
                    if (!latestSave.playtimeFormatted.isEmpty()) m.append("  \u00B7  ").append(latestSave.playtimeFormatted);
                    heroSaveMeta.setText(m.toString());
                }
            } else {
                heroSaveStrip.setVisibility(View.GONE);
            }
        }

        /* Quick Co-op CTA */
        String uri = coopUriEdit != null ? coopUriEdit.getText().toString().trim() : "";
        CoopSidecarManager.ParsedInvite pi = CoopSidecarManager.parseInviteUri(uri);
        if (quickCoopBtn != null) {
            if (pi != null) {
                quickCoopBtn.setText(tr("CO-OP: ", "CO-OP: ") + pi.host);
            } else {
                quickCoopBtn.setText(tr("MEHRSPIELER", "MULTIPLAYER"));
            }
        }

        /* Co-op Mod Parity Card */
        String shortHash = fullHash.length() >= 12 ? fullHash.substring(0, 12) : fullHash;
        if (coopModParityText != null) {
            coopModParityText.setText(tr(
                    "Mod-Parit\u00E4t (Server + Clients):\n"
                            + "\u2022 Textur-/Sound-Replacer ohne Plugin sind lokal.\n"
                            + "\u2022 .esp/.esm/.esl Plugins m\u00FCssen in derselben Load-Order aktiv sein.\n"
                            + "Hash: " + shortHash + "  |  SE64Coop.esp: " + (coopEspOk ? "Aktiv" : "Inaktiv"),
                    "Mod Parity (Server + Clients):\n"
                            + "\u2022 Pure texture/sound replacers without plugins are local.\n"
                            + "\u2022 .esp/.esm/.esl plugins must match in identical load order.\n"
                            + "Hash: " + shortHash + "  |  SE64Coop.esp: " + (coopEspOk ? "Active" : "Inactive")));
        }
    }

    private void updateCoopValidationBanner() {
        String uri = coopUriEdit.getText().toString().trim();
        if (uri.isEmpty()) {
            coopValidateText.setText(tr("Invite-URI vom Co-op-Server hier einf\u00FCgen.",
                    "Paste the Invite URI from your Co-op server here."));
            coopValidateText.setTextColor(COL_TEXT_MUTED);
            coopValidateText.setBackground(Se64SkyrimTheme.insetBg(density, Se64SkyrimTheme.BORDER_DIM));
        } else {
            String err = CoopSidecarManager.validateInviteUri(uri);
            if (err == null) {
                CoopSidecarManager.ParsedInvite p = CoopSidecarManager.parseInviteUri(uri);
                String w = p.world.isEmpty() ? "tamriel" : p.world;
                coopValidateText.setText(tr("\u2713 G\u00FCltig \u2014 ", "\u2713 Valid \u2014 ") + p.host + ":" + p.port
                        + tr(" \u00B7 Welt: ", " \u00B7 World: ") + w + " \u00B7 TLS: " + p.fp.substring(0, 12) + "...");
                coopValidateText.setTextColor(COL_OK);
                coopValidateText.setBackground(Se64SkyrimTheme.panelBg(density, 0xFF12261A, COL_OK, false));
            } else {
                coopValidateText.setText("\u26A0 " + err);
                coopValidateText.setTextColor(COL_ERR);
                coopValidateText.setBackground(Se64SkyrimTheme.panelBg(density, 0xFF2B1417, COL_ERR, false));
            }
        }
        refreshDashboardAndBadges();
    }

    /* ==================== SAF Pickers, Builder & AE Toggle ==================== */

    private void launchModPicker() {
        try {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("*/*");
            pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(pick, REQUEST_MOD_FILES);
        } catch (Exception e) {
            modStatus(getString(R.string.se64_ui_picker, e.getMessage()), COL_ERR);
        }
    }

    private void pickTreeFolder(int requestCode) {
        try {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(pick, requestCode);
        } catch (Exception e) {
            String message = getString(R.string.se64_ui_picker, e.getMessage());
            if (requestCode == REQUEST_MOD_FOLDER || requestCode == REQUEST_MODPACK_FOLDER) modStatus(message, COL_ERR);
            else setStatus(message, COL_ERR);
        }
    }

    private void loadSavedTreeUris() {
        SharedPreferences sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String g = sp.getString(KEY_GOG_TREE_URI, "");
        String s = sp.getString(KEY_STEAM_TREE_URI, "");
        gogTreeUri = g.isEmpty() ? null : Uri.parse(g);
        steamTreeUri = s.isEmpty() ? null : Uri.parse(s);
    }

    private void inspectSavedSafFoldersAsync() {
        final Uri gUri = gogTreeUri;
        final Uri sUri = steamTreeUri;
        if (gUri == null && sUri == null) return;
        ioExecutor.execute(() -> {
            final Se64SafGameBuilder.FolderInspection gInfo =
                    gUri != null ? Se64SafGameBuilder.inspectSafFolder(this, gUri) : null;
            final Se64SafGameBuilder.FolderInspection sInfo =
                    sUri != null ? Se64SafGameBuilder.inspectSafFolder(this, sUri) : null;
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (gogFolderLabel != null) {
                    if (gInfo == null) {
                        gogFolderLabel.setText(getString(R.string.se64_none));
                        gogFolderLabel.setTextColor(COL_TEXT_MUTED);
                    } else {
                        gogFolderLabel.setText(gInfo.summary);
                        gogFolderLabel.setTextColor(gInfo.readable ? (gInfo.isGogExeSize ? COL_OK : COL_WARN) : COL_ERR);
                    }
                }
                if (steamFolderLabel != null) {
                    if (sInfo == null) {
                        steamFolderLabel.setText(getString(R.string.se64_optional));
                        steamFolderLabel.setTextColor(COL_TEXT_MUTED);
                    } else {
                        steamFolderLabel.setText(sInfo.summary);
                        steamFolderLabel.setTextColor(sInfo.readable ? (sInfo.aePluginCount > 0 ? COL_OK : COL_WARN) : COL_ERR);
                    }
                }
            });
        });
    }

    private boolean isLazyJitBuild() {
        String libDir = getApplicationInfo().nativeLibraryDir;
        if (libDir == null) return false;
        return new File(libDir, "libse64jit.so").isFile()
                && !new File(libDir, "libse64native.so").isFile();
    }

    private long jitCacheSizeBytes() {
        File dir = new File(getFilesDir(), "jit-cache");
        File[] files = dir.listFiles();
        if (files == null) return 0L;
        long total = 0L;
        for (File f : files) {
            if (f.isFile()) total += f.length();
        }
        return total;
    }

    private void clearJitCache() {
        File dir = new File(getFilesDir(), "jit-cache");
        File[] files = dir.listFiles();
        int deleted = 0;
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && f.delete()) deleted++;
            }
        }
        renderDataAeState();
        setStatus(tr("JIT-Cache geleert (" + deleted + " Dateien).",
                "JIT cache cleared (" + deleted + " files)."), COL_OK);
    }

    private String buildDiagnosticHeader(File runDir, List<File> stopdumps) {
        String verStr = "unknown";
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            long vc = android.os.Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            verStr = pi.versionName + " (vc" + vc + ")";
        } catch (Exception ignore) {}
        Se64VulkanDriverStore.ResolvedDriver vkRes = Se64VulkanDriverStore.resolveActive(this, runDir);
        String vkRuntime = Se64VulkanDriverStore.readActiveRuntimeStatus(runDir);
        String vkCfgLine = vkRes.mode
                + (vkRes.displayName != null && !vkRes.displayName.isEmpty() ? (" | " + vkRes.displayName) : "")
                + (vkRes.driverDir != null && !vkRes.driverDir.isEmpty() ? (" | " + vkRes.driverDir + vkRes.libraryName) : "");
        StringBuilder sb = new StringBuilder();
        sb.append("=== Skyrim SE64 Diagnostics ===\n");
        sb.append("APK: ").append(verStr).append(" | Engine: ")
                .append(isLazyJitBuild() ? "Lazy JIT" : "Expert AOT").append('\n');
        sb.append("Device: ").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL)
                .append(" (Android ").append(android.os.Build.VERSION.RELEASE)
                .append(", SDK ").append(android.os.Build.VERSION.SDK_INT).append(")\n");
        sb.append("Vulkan config: ").append(vkCfgLine).append('\n');
        if (!vkRuntime.isEmpty()) {
            sb.append("Vulkan runtime: ").append(vkRuntime).append('\n');
        }
        if (gfxConfig != null) {
            sb.append("Graphics: scale=").append(gfxConfig.effectiveScalePct()).append("%")
                    .append(" | quality=").append(gfxConfig.quality != null ? gfxConfig.quality.name() : "HIGH")
                    .append(" | fps=").append(gfxConfig.fpsCap).append('\n');
        }
        if (stopdumps != null && !stopdumps.isEmpty()) {
            sb.append("Stopdumps: ").append(stopdumps.size())
                    .append(" file(s) available (use Export Log (GitHub) to attach full JSONL)\n");
        }
        return sb.toString();
    }

    private void copyRecentDriverLog() {
        File runDir = new File(getObbDir(), "run");
        File logFile = new File(runDir, "logs/driver.log");
        if (!logFile.isFile() || logFile.length() == 0) {
            setStatus(getString(R.string.se64_export_log_empty), COL_WARN);
            return;
        }
        try {
            Se64LogExporter.FilteredLog fl = Se64LogExporter.readFilteredDriverLog(
                    logFile, Se64LogExporter.CLIPBOARD_WINDOW_BYTES);
            List<File> stopdumps = Se64LogExporter.findStopdumps(runDir, Se64LogExporter.MAX_STOPDUMPS);
            int start = Math.max(0, fl.lines.size() - 100);
            StringBuilder sb = new StringBuilder();
            sb.append(buildDiagnosticHeader(runDir, stopdumps));
            sb.append("=== driver.log tail ===\n");
            for (int i = start; i < fl.lines.size(); i++) {
                if (i > start) sb.append('\n');
                sb.append(fl.lines.get(i));
            }
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("SE64 driver.log tail", sb.toString()));
            }
            int count = fl.lines.size() - start;
            double kb = fl.totalFileBytes / 1024.0;
            setStatus(String.format(Locale.US,
                    tr("Letzte %d Log-Zeilen kopiert (%.0f KB gesamt).",
                            "Copied last %d log lines (%.0f KB total)."),
                    count, kb), COL_OK);
        } catch (IOException e) {
            Log.e(TAG, "copyRecentDriverLog failed", e);
            setStatus(tr("Log-Lesefehler: ", "Log read error: ") + e.getMessage(), COL_ERR);
        }
    }

    private void launchExportLogPicker() {
        File runDir = new File(getObbDir(), "run");
        if (!Se64LogExporter.hasExportableLogs(runDir)) {
            setStatus(getString(R.string.se64_export_log_empty), COL_WARN);
            return;
        }
        try {
            Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            create.addCategory(Intent.CATEGORY_OPENABLE);
            create.setType("application/zip");
            create.putExtra(Intent.EXTRA_TITLE, Se64LogExporter.suggestedZipFilename());
            startActivityForResult(create, REQUEST_EXPORT_LOG);
        } catch (Exception e) {
            setStatus(getString(R.string.se64_export_log_err, String.valueOf(e.getMessage())), COL_ERR);
        }
    }

    private void exportGitHubLogAsync(final Uri targetUri) {
        setStatus(getString(R.string.se64_export_log_working), COL_WARN);
        final File runDir = new File(getObbDir(), "run");
        new Thread(() -> {
            try {
                List<File> stopdumps = Se64LogExporter.findStopdumps(runDir, Se64LogExporter.MAX_STOPDUMPS);
                String header = buildDiagnosticHeader(runDir, stopdumps);
                Se64LogExporter.ExportStats stats;
                try (java.io.OutputStream out = getContentResolver().openOutputStream(targetUri, "w")) {
                    if (out == null) throw new IOException("Cannot open output stream");
                    stats = Se64LogExporter.writeGitHubLogZip(out, header, runDir);
                }
                final long kb = Math.max(1L, (stats.zipBytes + 1023L) / 1024L);
                final int sdCount = stats.stopdumpCount;
                runOnUiThread(() -> setStatus(
                        getString(R.string.se64_export_log_ok, kb, sdCount), COL_OK));
            } catch (Exception e) {
                Log.e(TAG, "exportGitHubLogAsync failed", e);
                final String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                runOnUiThread(() -> setStatus(
                        getString(R.string.se64_export_log_err, msg), COL_ERR));
            }
        }, "se64-log-export").start();
    }

    private void renderDataAeState() {
        Se64GameBuilder.RuntimeStatus rt = runtimeStatus != null ? runtimeStatus : new Se64GameBuilder.RuntimeStatus();
        Se64GameBuilder.AeStatus ae = rt.ae != null ? rt.ae : new Se64GameBuilder.AeStatus();
        if (runtimeStatusText != null) {
            String engineLine;
            if (isLazyJitBuild()) {
                double mb = jitCacheSizeBytes() / (1024.0 * 1024.0);
                engineLine = String.format(Locale.US,
                        "\u26A1 Engine: Lazy JIT (Cranelift ARM64 + 41 Clang -O2 Kernels) | Cache: %.1f MB\n", mb);
            } else {
                engineLine = "\u2699 Engine: Expert AOT (Full Clang -O2 Recompile)\n";
            }
            runtimeStatusText.setText(
                    engineLine
                            + (rt.hasGameImage ? "\u2713" : "\u2717") + " Game-image.bin (58.9 MB GOG 1.6.1179)\n"
                            + (rt.hasGameInput ? "\u2713" : "\u2717") + " Game-input.bin (48 B)\n"
                            + (rt.hasRedistD3dx ? "\u2713" : "\u2717") + " redist-d3dx9_42.image\n"
                            + (rt.hasRedistX3d ? "\u2713" : "\u2717") + " redist-x3daudio1_7.image\n"
                            + (rt.hasSourceIni ? "\u2713" : "\u2717") + " source-file.bin (1859 B)\n"
                            + (rt.skyrimCccValid ? "\u2713" : "\u2717") + " Game/Skyrim.ccc (2035 B)\n"
                            + (rt.hasCoreData ? "\u2713" : "\u2717") + " Game/Data/ (" + rt.coreEsmCount + tr("/5 Basis-ESMs, ", "/5 Base ESMs, ")
                            + rt.freeCcCount + "/5 Free-CC, " + rt.dataFileCount + tr(" Dateien)", " files)"));
        }
        boolean aeInstalled = ae.isInstalled();
        boolean aeOn = ae.isEnabled() && !ae.isMixed();
        if (aeStatusBanner != null) {
            if (!aeInstalled) {
                aeStatusBanner.setText(tr(
                        "Anniversary Edition: Nicht installiert (0/70)\nSteam-AE-Ordner links w\u00E4hlen zum Importieren.",
                        "Anniversary Edition: Not installed (0/70)\nSelect a Steam AE folder on the left to import."));
                aeStatusBanner.setTextColor(COL_TEXT_MUTED);
                aeStatusBanner.setBackground(Se64SkyrimTheme.insetBg(density, Se64SkyrimTheme.BORDER_DIM));
            } else if (ae.isMixed()) {
                aeStatusBanner.setText(tr("\u26A0 Gemischt: ", "\u26A0 Mixed: ") + ae.activePlugins + tr("/70 aktiv, ", "/70 active, ")
                        + ae.disabledPlugins + tr("/70 aus", "/70 off"));
                aeStatusBanner.setTextColor(COL_WARN);
                aeStatusBanner.setBackground(Se64SkyrimTheme.panelBg(density, 0xFF2B2314, COL_WARN, false));
            } else if (aeOn) {
                aeStatusBanner.setText(tr("\u2713 Anniversary Edition AKTIV \u2014 ", "\u2713 Anniversary Edition ACTIVE \u2014 ")
                        + ae.activePlugins + "/70 Plugins & " + ae.activeBsas + "/70 BSAs");
                aeStatusBanner.setTextColor(COL_OK);
                aeStatusBanner.setBackground(Se64SkyrimTheme.panelBg(density, 0xFF12261A, COL_OK, false));
            } else {
                aeStatusBanner.setText(tr("Anniversary Edition DEAKTIVIERT \u2014 ", "Anniversary Edition DISABLED \u2014 ")
                        + ae.disabledPlugins + "/70 in AE-Disabled/");
                aeStatusBanner.setTextColor(COL_WARN);
                aeStatusBanner.setBackground(Se64SkyrimTheme.panelBg(density, 0xFF242117, COL_WARN, false));
            }
        }
        boolean prevSup = suppressUiEvents;
        suppressUiEvents = true;
        try {
            if (aeEnableToggle != null) {
                aeEnableToggle.setEnabled(aeInstalled);
                aeEnableToggle.setChecked(aeInstalled && aeOn);
            }
            if (aeQuickToggle != null) {
                aeQuickToggle.setEnabled(aeInstalled);
                aeQuickToggle.setChecked(aeInstalled && aeOn);
            }
        } finally {
            suppressUiEvents = prevSup;
        }
    }

    private void onAeToggleRequested(boolean enable) {
        if (buildRunning) {
            setStatus(tr("Spieldaten-Build l\u00E4uft gerade.", "Game data build is running."), COL_WARN);
            renderDataAeState();
            return;
        }
        if (runtimeStatus == null || !runtimeStatus.ae.isInstalled()) {
            renderDataAeState();
            setStatus(tr("Keine AE-Inhalte installiert.", "No AE content installed."), COL_WARN);
            return;
        }
        setStatus(enable ? tr("Aktiviere AE...", "Enabling AE...") : tr("Deaktiviere AE...", "Disabling AE..."), COL_TEXT_GOLD);
        ioExecutor.execute(() -> {
            try {
                final Se64GameBuilder.AeToggleResult res = Se64GameBuilder.setAnniversaryEnabled(runDir, enable);
                Se64ConfigStore.syncAnniversaryPrefs(runDir, profileDir);
                final Se64GameBuilder.RuntimeStatus rt = Se64GameBuilder.inspectRuntime(runDir);
                final List<String> voices = Se64ConfigStore.detectAvailableVoices(runDir);
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    runtimeStatus = rt;
                    availableVoices = voices.isEmpty() ? java.util.Collections.singletonList("en") : voices;
                    renderDataAeState();
                    refreshDashboardAndBadges();
                    setStatus(enable
                            ? tr("AE aktiviert (" + res.movedFiles + " Dateien).", "AE enabled (" + res.movedFiles + " files).")
                            : tr("AE deaktiviert (" + res.movedFiles + " Dateien).", "AE disabled (" + res.movedFiles + " files)."),
                            COL_OK);
                    if (modTabController != null) modTabController.reloadFromDiskAsync(this::refreshDashboardAndBadges);
                });
            } catch (Exception e) {
                Log.e(TAG, "onAeToggleRequested failed", e);
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    renderDataAeState();
                    setStatus(tr("AE-Fehler: ", "AE error: ") + e.getMessage(), COL_ERR);
                });
            }
        });
    }

    private void startInAppBuild() {
        if (buildRunning) return;
        if (gogTreeUri == null && steamTreeUri == null) {
            setStatus(tr("Bitte zuerst einen GOG- oder Steam-AE-Ordner w\u00E4hlen.",
                    "Please select a GOG or Steam AE folder first."), COL_WARN);
            return;
        }
        buildRunning = true;
        buildCancelFlag.set(false);
        if (buildStartBtn != null) buildStartBtn.setEnabled(false);
        if (buildCancelBtn != null) buildCancelBtn.setEnabled(true);
        if (builderProgressBar != null) builderProgressBar.setProgress(0);
        final boolean desiredAe = !runtimeStatus.ae.isInstalled() || runtimeStatus.ae.isEnabled();
        final Uri gUri = gogTreeUri;
        final Uri sUri = steamTreeUri;

        new Thread(() -> {
            try {
                Se64GameBuilder.BuildSummary sum = Se64SafGameBuilder.buildFromSaf(
                        getApplicationContext(), gUri, sUri, runDir, desiredAe, buildCancelFlag,
                        (pct, line) -> mainHandler.post(() -> {
                            if (builderProgressBar != null) builderProgressBar.setProgress(pct);
                            if (builderLogText != null) builderLogText.setText(line);
                            setStatus(line, COL_TEXT_GOLD);
                        }));
                mainHandler.post(() -> {
                    buildRunning = false;
                    if (buildStartBtn != null) buildStartBtn.setEnabled(true);
                    if (buildCancelBtn != null) buildCancelBtn.setEnabled(false);
                    reloadHeavyStateAsync();
                    String doneMsg = String.format(Locale.US,
                            "Build OK: Basis +%d (skip %d) \u00B7 AE +%d (skip %d)%s",
                            sum.dataFilesCopied, sum.dataFilesSkipped,
                            sum.aeFilesImported, sum.aeFilesSkipped,
                            sum.usedSteamDataFallback ? " \u00B7 [Steam Data Fallback]" : "");
                    if (builderLogText != null) builderLogText.setText(doneMsg);
                    setStatus(doneMsg, COL_OK);
                });
            } catch (Exception e) {
                Log.e(TAG, "startInAppBuild failed", e);
                mainHandler.post(() -> {
                    buildRunning = false;
                    if (buildStartBtn != null) buildStartBtn.setEnabled(true);
                    if (buildCancelBtn != null) buildCancelBtn.setEnabled(false);
                    reloadHeavyStateAsync();
                    String err = tr("Build fehlgeschlagen: ", "Build failed: ") + e.getMessage();
                    if (builderLogText != null) builderLogText.setText(err);
                    setStatus(err, COL_ERR);
                });
            }
        }, "se64-builder").start();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_MOD_FILES || requestCode == REQUEST_MOD_FOLDER
                || requestCode == REQUEST_MODPACK_FOLDER) {
            if (resultCode != Activity.RESULT_OK) {
                modStatus(getString(R.string.se64_ui_cancelled), COL_TEXT_MUTED);
                return;
            }
            if (data == null || (requestCode != REQUEST_MOD_FILES && data.getData() == null)) {
                modStatus(getString(R.string.se64_ui_missing), COL_ERR);
                return;
            }
        }
        if (requestCode == REQUEST_VK_DRIVER) {
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
            importVulkanDriverAsync(data.getData());
            return;
        }
        if (requestCode == REQUEST_EXPORT_LOG) {
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
            exportGitHubLogAsync(data.getData());
            return;
        }
        if (requestCode == REQUEST_GOG_TREE || requestCode == REQUEST_STEAM_TREE) {
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
            Uri tree = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignore) {}
            if (requestCode == REQUEST_GOG_TREE) {
                gogTreeUri = tree;
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putString(KEY_GOG_TREE_URI, tree.toString()).apply();
            } else {
                steamTreeUri = tree;
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putString(KEY_STEAM_TREE_URI, tree.toString()).apply();
            }
            inspectSavedSafFoldersAsync();
            setStatus(tr("Ordner gew\u00E4hlt \u2014 tippe 'Bauen / Pr\u00FCfen'.",
                    "Folder selected \u2014 tap 'Build / Verify'."), COL_OK);
            return;
        }
        if (requestCode == REQUEST_MOD_FOLDER || requestCode == REQUEST_MODPACK_FOLDER) {
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
            Uri tree = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignore) {}
            if (modTabController != null) {
                if (requestCode == REQUEST_MODPACK_FOLDER) {
                    modTabController.importModpackFolder(tree);
                } else {
                    modTabController.importSafFolder(tree);
                }
            }
            return;
        }
        if (requestCode != REQUEST_MOD_FILES || resultCode != Activity.RESULT_OK || data == null) return;
        final List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        }
        if (uris.isEmpty() && data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) { modStatus(getString(R.string.se64_ui_missing), COL_ERR); return; }
        if (modTabController != null) {
            modTabController.importSafFiles(uris);
        }
    }

    /* ==================== Custom Vulkan Driver Management ==================== */

    private void launchVulkanDriverPicker() {
        try {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("*/*");
            pick.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/zip",
                    "application/x-zip-compressed",
                    "application/octet-stream",
                    "*/*"
            });
            startActivityForResult(pick, REQUEST_VK_DRIVER);
        } catch (Exception e) {
            setStatus(getString(R.string.se64_vk_picker_err, String.valueOf(e.getMessage())), COL_ERR);
        }
    }

    private void importVulkanDriverAsync(final Uri uri) {
        setStatus(getString(R.string.se64_vk_importing), COL_WARN);
        new Thread(() -> {
            try {
                final Se64VulkanDriverStore.DriverEntry imported =
                        Se64VulkanDriverStore.importFromUri(Se64LauncherActivity.this, runDir, uri);
                runOnUiThread(() -> {
                    refreshVulkanDriverUi();
                    setStatus(getString(R.string.se64_vk_import_ok,
                            imported.displayLabel(), imported.libraryName), COL_OK);
                });
            } catch (final Se64VulkanDriverStore.ImportException ie) {
                runOnUiThread(() -> {
                    String msg = (ie.stringResId == R.string.se64_vk_import_err_read)
                            ? getString(ie.stringResId, ie.detail != null ? ie.detail : "")
                            : getString(ie.stringResId);
                    setStatus(msg, COL_ERR);
                });
            }
        }, "se64-vk-import").start();
    }

    private void onVulkanDriverModeSelected(int idx) {
        if (vkDriverModeOrder == null || idx < 0 || idx >= vkDriverModeOrder.length) return;
        String chosen = vkDriverModeOrder[idx];
        Se64VulkanDriverStore.Selection sel = Se64VulkanDriverStore.readSelection(runDir);
        if (Se64VulkanDriverStore.MODE_CUSTOM.equals(chosen)) {
            List<Se64VulkanDriverStore.DriverEntry> installed = Se64VulkanDriverStore.listInstalled(this);
            if (installed.isEmpty()) {
                refreshVulkanDriverUi();
                launchVulkanDriverPicker();
                return;
            }
            if (sel.customId == null || sel.customId.isEmpty()
                    || Se64VulkanDriverStore.findInstalled(this, sel.customId) == null) {
                sel.customId = installed.get(0).id;
            }
        }
        sel.mode = chosen;
        try {
            Se64VulkanDriverStore.writeSelection(runDir, sel);
        } catch (IOException e) {
            setStatus(String.valueOf(e.getMessage()), COL_ERR);
        }
        refreshVulkanDriverUi();
    }

    private void showInstalledVulkanDriverChooser() {
        final List<Se64VulkanDriverStore.DriverEntry> installed = Se64VulkanDriverStore.listInstalled(this);
        if (installed.isEmpty()) {
            launchVulkanDriverPicker();
            return;
        }
        String[] labels = new String[installed.size()];
        for (int i = 0; i < installed.size(); i++) {
            labels[i] = installed.get(i).displayLabel() + " (" + installed.get(i).libraryName + ")";
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.se64_vk_picker_title)
                .setItems(labels, (d, which) -> {
                    if (which >= 0 && which < installed.size()) {
                        Se64VulkanDriverStore.Selection sel = Se64VulkanDriverStore.readSelection(runDir);
                        sel.mode = Se64VulkanDriverStore.MODE_CUSTOM;
                        sel.customId = installed.get(which).id;
                        try { Se64VulkanDriverStore.writeSelection(runDir, sel); } catch (IOException ignore) {}
                        refreshVulkanDriverUi();
                    }
                })
                .setNegativeButton(R.string.se64_vk_picker_cancel, null)
                .show();
    }

    private void resetOrRemoveVulkanDriver() {
        Se64VulkanDriverStore.Selection sel = Se64VulkanDriverStore.readSelection(runDir);
        boolean hadCustom = Se64VulkanDriverStore.MODE_CUSTOM.equals(sel.mode)
                && sel.customId != null && !sel.customId.isEmpty();
        if (hadCustom) {
            Se64VulkanDriverStore.removeDriver(this, runDir, sel.customId);
            setStatus(getString(R.string.se64_vk_removed), COL_OK);
        } else {
            sel.mode = Se64VulkanDriverStore.MODE_AUTO;
            try { Se64VulkanDriverStore.writeSelection(runDir, sel); } catch (IOException ignore) {}
            setStatus(getString(R.string.se64_vk_reset_done), COL_OK);
        }
        refreshVulkanDriverUi();
    }

    private void refreshVulkanDriverUi() {
        if (vkDriverSeg == null || vkDriverModeOrder == null) return;
        Se64VulkanDriverStore.Selection sel = Se64VulkanDriverStore.readSelection(runDir);
        List<Se64VulkanDriverStore.DriverEntry> installed = Se64VulkanDriverStore.listInstalled(this);
        Se64VulkanDriverStore.DriverEntry activeCustom = Se64VulkanDriverStore.findInstalled(this, sel.customId);
        if (activeCustom == null && !installed.isEmpty()) activeCustom = installed.get(0);

        int selIdx = 0;
        for (int i = 0; i < vkDriverModeOrder.length; i++) {
            if (vkDriverModeOrder[i].equals(sel.mode)) { selIdx = i; break; }
        }
        suppressUiEvents = true;
        try {
            vkDriverSeg.setSelectedIndex(selIdx, false);
        } finally {
            suppressUiEvents = false;
        }
        if (vkDriverSwitchBtn != null) {
            vkDriverSwitchBtn.setVisibility(installed.size() > 1 ? View.VISIBLE : View.GONE);
        }
        if (vkDriverStatusText != null) {
            if (Se64VulkanDriverStore.MODE_CUSTOM.equals(sel.mode)) {
                if (activeCustom != null) {
                    vkDriverStatusText.setText(getString(R.string.se64_vk_status_custom,
                            activeCustom.displayLabel(), activeCustom.libraryName));
                    vkDriverStatusText.setTextColor(COL_OK);
                } else {
                    vkDriverStatusText.setText(getString(R.string.se64_vk_status_custom_none));
                    vkDriverStatusText.setTextColor(COL_WARN);
                }
            } else if (Se64VulkanDriverStore.MODE_TURNIP.equals(sel.mode)) {
                vkDriverStatusText.setText(getString(R.string.se64_vk_status_turnip));
                vkDriverStatusText.setTextColor(COL_OK);
            } else if (Se64VulkanDriverStore.MODE_SYSTEM.equals(sel.mode)) {
                vkDriverStatusText.setText(getString(R.string.se64_vk_status_system));
                vkDriverStatusText.setTextColor(COL_TEXT_MUTED);
            } else {
                vkDriverStatusText.setText(getString(R.string.se64_vk_status_auto));
                vkDriverStatusText.setTextColor(COL_TEXT_MUTED);
            }
        }
    }

    /* ==================== Clipboard & Recent Servers ==================== */

    private void pasteClipboardIntoUri() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData clip = cm.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0) {
                    CharSequence cs = clip.getItemAt(0).coerceToText(this);
                    if (cs != null) coopUriEdit.setText(cs.toString().trim());
                }
            }
        } catch (Throwable ignore) {}
    }

    private void copyModHashToClipboard(String hash) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("SE64 Mod Hash", hash));
                setStatus(tr("Mod-Hash kopiert: ", "Mod hash copied: ") + hash, COL_OK);
            }
        } catch (Throwable ignore) {}
    }

    private void loadRecentServers() {
        recentServers.clear();
        for (String s : Se64ConfigStore.readRecentCoopServers(runDir)) {
            if (!recentServers.contains(s)) recentServers.add(s);
        }
        String raw = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_RECENT_SERVERS, "");
        for (String line : raw.split("\\n")) {
            String s = line.trim();
            if (!s.isEmpty() && !recentServers.contains(s) && recentServers.size() < 8) recentServers.add(s);
        }
    }

    private void rememberRecentServer(String uri) {
        recentServers.remove(uri);
        recentServers.add(0, uri);
        while (recentServers.size() > 8) recentServers.remove(recentServers.size() - 1);
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit().putString(KEY_RECENT_SERVERS, TextUtils.join("\n", recentServers)).apply();
        try {
            Se64ConfigStore.saveRecentCoopServers(runDir, recentServers);
        } catch (IOException ignore) {}
    }

    private void renderRecentServers() {
        recentServersBox.removeAllViews();
        if (recentServers.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText(tr("Noch keine gespeicherten Server.", "No saved servers yet."));
            tv.setTextColor(COL_TEXT_MUTED);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.4f);
            tv.setPadding(0, dp(4), 0, dp(4));
            recentServersBox.addView(tv);
            return;
        }
        for (int i = 0; i < recentServers.size(); i++) {
            final String uri = recentServers.get(i);
            CoopSidecarManager.ParsedInvite p = CoopSidecarManager.parseInviteUri(uri);
            String label = p != null
                    ? p.host + ":" + p.port + " (" + (p.world.isEmpty() ? "tamriel" : p.world) + ")"
                    : uri;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.topMargin = dp(5);

            Button pick = Se64SkyrimTheme.makeSecondaryButton(this, density, label);
            pick.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            pick.setSingleLine(true);
            pick.setEllipsize(TextUtils.TruncateAt.END);
            pick.setOnClickListener(v -> {
                coopUriEdit.setText(uri);
                setStatus(tr("Server geladen: ", "Server loaded: ") + label, COL_TEXT_GOLD);
            });
            row.addView(pick, new LinearLayout.LayoutParams(0, dp(38), 1f));

            Button del = Se64SkyrimTheme.makeDangerButton(this, density, "\u2715");
            del.setPadding(dp(8), dp(2), dp(8), dp(2));
            del.setMinimumWidth(dp(38));
            del.setMinWidth(dp(38));
            del.setOnClickListener(v -> {
                recentServers.remove(uri);
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit().putString(KEY_RECENT_SERVERS, TextUtils.join("\n", recentServers)).apply();
                try { Se64ConfigStore.saveRecentCoopServers(runDir, recentServers); } catch (IOException ignore) {}
                renderRecentServers();
            });
            row.addView(del, btnMarginLeft(6));
            recentServersBox.addView(row, lp);
        }
    }

    /* ==================== Styled Primitive Helpers ==================== */

    private void setStatus(String msg, int color) {
        if (railStatusText != null) {
            railStatusText.setText(msg);
            railStatusText.setTextColor(color == COL_OK ? COL_TEXT_MUTED : color);
        }
        if (statusDotView != null) {
            statusDotView.setBackground(Se64SkyrimTheme.panelBg(density, color, color, false));
        }
    }

    private LinearLayout makeCard() {
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setBackground(Se64SkyrimTheme.panelBg(density, COL_BG_CARD, Se64SkyrimTheme.BORDER_IRON, true));
        ll.setPadding(dp(15), dp(12), dp(15), dp(13));
        return ll;
    }

    private TextView makeSectionTitle(String text) {
        return Se64SkyrimTheme.makeSectionHeader(this, density, text);
    }

    private TextView makeFieldLabel(String text) {
        return Se64SkyrimTheme.makeFieldLabel(this, density, text);
    }

    private Spinner makeSpinner() {
        return Se64SkyrimTheme.makeSpinner(this, density);
    }

    private void setSpinnerItems(Spinner sp, final List<String> items) {
        Se64SkyrimTheme.setSpinnerItems(this, density, sp, items);
    }

    private EditText makeEditText(String hint) {
        return Se64SkyrimTheme.makeEditText(this, density, hint);
    }

    private LinearLayout.LayoutParams statLp(int leftDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        if (leftDp > 0) lp.leftMargin = dp(leftDp);
        return lp;
    }

    private LinearLayout.LayoutParams btnMarginLeft(int leftDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (leftDp > 0) lp.leftMargin = dp(leftDp);
        return lp;
    }

    private LinearLayout.LayoutParams topMargin(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topDp);
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * density);
    }
}

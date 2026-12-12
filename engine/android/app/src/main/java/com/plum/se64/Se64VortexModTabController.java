package com.plum.se64;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.StateSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full Vortex-style Mod Manager UI controller for {@link Se64LauncherActivity} Tab 3 ("Mods").
 * Supports Mods packages, Plugins (ESM/ESL/ESP) with LOOT topological Auto-Sort, per-file
 * conflict rules + cycle alerts, Warnings inspector, interactive FOMOD/BAIN wizard, and Profiles.
 * Pure {@code android.* + java.*}.
 */
public final class Se64VortexModTabController {
    private static final int COL_BG_CARD = Se64SkyrimTheme.BG_PANEL_SOLID;
    private static final int COL_BG_ITEM = Se64SkyrimTheme.BG_INSET;
    private static final int COL_BG_BTN = Se64SkyrimTheme.BG_BTN;
    private static final int COL_BG_GOLD = Se64SkyrimTheme.BG_PRIMARY;
    private static final int COL_BG_COOP = Se64SkyrimTheme.BG_PRIMARY;
    private static final int COL_BG_WARN = Se64SkyrimTheme.BG_WARN;
    private static final int COL_BG_ERR = Se64SkyrimTheme.BG_DANGER;
    private static final int COL_BORDER_SLATE = Se64SkyrimTheme.BORDER_IRON;
    private static final int COL_BORDER_GOLD = Se64SkyrimTheme.BORDER_GOLD;
    private static final int COL_TEXT_PRIMARY = Se64SkyrimTheme.TEXT_BRIGHT;
    private static final int COL_TEXT_MUTED = Se64SkyrimTheme.TEXT_MUTED;
    private static final int COL_TEXT_GOLD = Se64SkyrimTheme.TEXT_GOLD;
    private static final int COL_OK = Se64SkyrimTheme.STATUS_OK;
    private static final int COL_WARN = Se64SkyrimTheme.STATUS_WARN;
    private static final int COL_ERR = Se64SkyrimTheme.STATUS_ERR;

    public interface HostCallbacks {
        void onModsStateChanged();
        void onStatus(String msg, int color);
        void onPickModFiles();
        void onPickModFolder();
        void onPickModpackFolder();
        void onJumpToDataAeTab();
        void onCopyCompatHash(String hash);
        InputStream openBundledCoopEsp() throws IOException;
    }

    private final Activity activity;
    private String[] categoryLabels;
    private final File runDir;
    private final float density;
    private final HostCallbacks host;
    private final boolean de;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private String tr(String deText, String enText) {
        return de ? deText : enText;
    }

    private Se64VortexCatalog.VortexState state = new Se64VortexCatalog.VortexState();
    private Se64VortexCatalog.DeploymentPlan deployPlan = new Se64VortexCatalog.DeploymentPlan();
    private Se64VortexCatalog.PluginStateReport pluginReport = new Se64VortexCatalog.PluginStateReport();

    private int activeSubTab = 0; /* 0=Mods, 1=Plugins, 2=Konflikte, 3=Daten(VFS), 4=BodySlide, 5=FNIS, 6=Warnungen */
    private int modStatusFilter = 0; /* 0=Alle, 1=Aktiv, 2=Inaktiv, 3=Konflikte, 4=Plugins, 5=Nexus */
    private String searchQuery = "";
    private Se64VortexCatalog.ModCategory categoryFilter = Se64VortexCatalog.ModCategory.ALL;
    private boolean suppressUiEvents;
    private volatile boolean busy;
    private int catalogRevision;

    private boolean importAvailable() {
        if (initialLoadDone && !busy) return true;
        String reason = activity.getString(busy ? R.string.se64_ui_wait : R.string.se64_ui_loading);
        host.onStatus(reason, COL_WARN);
        android.widget.Toast.makeText(activity, reason, android.widget.Toast.LENGTH_LONG).show();
        return false;
    }

    private boolean beginImport() {
        if (!importAvailable()) return false;
        ++catalogRevision;
        busy = true;
        return true;
    }
    private volatile boolean initialLoadDone;
    private Runnable pendingLaunchAfterLoad;
    private final Set<String> activeBatchPlannedPlugins = new LinkedHashSet<>();

    /* Native embedded workspaces (BodySlide Studio, FNIS, MO2 Virtual Data/ VFS Explorer, Backup & INI) */
    private final Se64NativeToolsPanel nativeTools;
    private final Se64VfsDataBrowser vfsBrowser;

    /* Views */
    private Button deployBtn;
    private Spinner profileSpinner;
    private final Button[] subTabBtns = new Button[7];
    private EditText searchEdit;
    private Spinner categorySpinner;
    private TextView cycleBannerText;
    private TextView summaryBannerText;
    private LinearLayout listContainer;

    public Se64VortexModTabController(Activity activity, File runDir, HostCallbacks host) {
        this.activity = activity;
        this.runDir = runDir;
        this.density = activity.getResources().getDisplayMetrics().density;
        this.host = host;
        this.de = Se64I18n.isGerman(activity);
        this.vfsBrowser = new Se64VfsDataBrowser(activity, runDir, this.density, this.de);
        this.nativeTools = new Se64NativeToolsPanel(activity, runDir, this.density, this.de,
                new Se64NativeToolsPanel.Host() {
                    @Override public Se64VortexCatalog.VortexState getState() { return state; }
                    @Override public boolean isBusy() { return busy; }
                    @Override public void setBusy(boolean b) { busy = b; }
                    @Override public void onStatus(String msg, int color) { host.onStatus(msg, color); }
                    @Override public void onStateMutated() {
                        saveQuiet();
                        recomputePlansAndRender();
                    }
                    @Override public void onOpenNexusModId(int modId) { openNexusModId(modId); }
                });
    }

    public View buildView() {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(boxBg(COL_BG_CARD, COL_BORDER_SLATE, 8, 1));
        root.setPadding(dp(10), dp(8), dp(10), dp(8));

        /* Row 1: Streamlined Vortex Toolbar (★ Nexus Mods, + Import ▾, Deploy, Auto-Sort, Tools ▾, Profile) */
        LinearLayout topBar = new LinearLayout(activity);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);

        Button nexusBtn = makeButton("\u2605 Nexus Mods", COL_BG_GOLD, COL_BORDER_GOLD);
        nexusBtn.setTextColor(COL_TEXT_GOLD);
        nexusBtn.setPadding(dp(16), dp(4), dp(16), dp(4));
        nexusBtn.setOnClickListener(v -> openNexusModsDialog());

        Button importBtn = makeButton(activity.getString(R.string.se64_ui_import), COL_BG_BTN, COL_BORDER_GOLD);
        importBtn.setOnClickListener(v -> showImportMenu(v));

        deployBtn = makeButton(activity.getString(R.string.se64_ui_deploy), COL_BG_BTN, COL_BORDER_SLATE);
        deployBtn.setOnClickListener(v -> runDeployAsync(null));

        Button autoSortBtn = makeButton(activity.getString(R.string.se64_ui_sort), COL_BG_BTN, COL_BORDER_SLATE);
        autoSortBtn.setOnClickListener(v -> runAutoSort());

        Button toolsBtn = makeButton(activity.getString(R.string.se64_ui_tools), COL_BG_BTN, COL_BORDER_SLATE);
        toolsBtn.setOnClickListener(v -> showToolsMenu(v));

        profileSpinner = makeSpinner();
        profileSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (suppressUiEvents || pos < 0 || pos >= state.profiles.size()) return;
                String targetId = state.profiles.get(pos).id;
                if (!targetId.equals(state.activeProfileId)) {
                    runSwitchProfileAsync(targetId);
                }
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        topBar.addView(nexusBtn, wrapLp(0));
        topBar.addView(importBtn, wrapLp(6));
        topBar.addView(deployBtn, wrapLp(6));
        topBar.addView(autoSortBtn, wrapLp(6));
        topBar.addView(toolsBtn, wrapLp(6));
        LinearLayout.LayoutParams profSpLp = new LinearLayout.LayoutParams(
                dp(148), dp(36));
        profSpLp.leftMargin = dp(8);
        topBar.addView(profileSpinner, profSpLp);
        android.widget.HorizontalScrollView topBarScroll = new android.widget.HorizontalScrollView(activity);
        topBarScroll.setHorizontalScrollBarEnabled(false);
        topBarScroll.setHorizontalFadingEdgeEnabled(true);
        topBarScroll.setFadingEdgeLength(dp(18));
        topBarScroll.setFillViewport(true);
        topBarScroll.addView(topBar, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(topBarScroll);

        /* Row 2: Sub-tabs + Search + Category Filter + Co-op Shortcuts */
        LinearLayout filterRow = new LinearLayout(activity);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams frLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        frLp.topMargin = dp(6);

        String[] subNames = {
                activity.getString(R.string.se64_mods),
                activity.getString(R.string.se64_ui_plugins),
                activity.getString(R.string.se64_ui_conflicts),
                activity.getString(R.string.se64_ui_vfs),
                "BodySlide Studio",
                "FNIS",
                activity.getString(R.string.se64_ui_warnings)
        };
        for (int i = 0; i < subTabBtns.length; i++) {
            final int idx = i;
            Button sb = makeButton(subNames[i], COL_BG_BTN, COL_BORDER_SLATE);
            sb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f);
            sb.setPadding(dp(14), dp(4), dp(14), dp(4));
            sb.setMinimumHeight(dp(34));
            sb.setMinHeight(dp(34));
            sb.setOnClickListener(v -> selectSubTab(idx));
            filterRow.addView(sb, wrapLp(i == 0 ? 0 : 4));
            subTabBtns[i] = sb;
        }

        searchEdit = new EditText(activity);
        searchEdit.setHint(activity.getString(R.string.se64_ui_search));
        searchEdit.setHintTextColor(0xFF707C90);
        searchEdit.setTextColor(COL_TEXT_PRIMARY);
        searchEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        searchEdit.setSingleLine(true);
        searchEdit.setBackground(focusableBg(COL_BG_ITEM, COL_BORDER_SLATE, 6));
        searchEdit.setPadding(dp(8), dp(4), dp(8), dp(4));
        searchEdit.setMinimumHeight(dp(34));
        searchEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                searchQuery = s == null ? "" : s.toString().trim().toLowerCase(Locale.ROOT);
                renderActiveSubTab();
            }
        });
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, dp(36), 1f);
        sLp.leftMargin = dp(6);
        searchEdit.setMinimumWidth(dp(120));
        filterRow.addView(searchEdit, sLp);

        categorySpinner = makeSpinner();
        categorySpinner.setMinimumHeight(dp(36));
        categoryLabels = activity.getResources().getStringArray(R.array.se64_categories);
        List<String> catLabels = new ArrayList<>();
        for (Se64VortexCatalog.ModCategory c : Se64VortexCatalog.ModCategory.values()) {
            catLabels.add(categoryLabels[c.ordinal()]);
        }
        setSpinnerItems(categorySpinner, catLabels);
        categorySpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (suppressUiEvents || pos < 0) return;
                categoryFilter = Se64VortexCatalog.ModCategory.values()[pos];
                renderActiveSubTab();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        LinearLayout.LayoutParams catLp = new LinearLayout.LayoutParams(dp(128), dp(36));
        catLp.leftMargin = dp(6);
        filterRow.addView(categorySpinner, catLp);

        Button coopEspBtn = makeButton("Co-op ESP", COL_BG_COOP, 0xFF66C98C);
        coopEspBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f);
        coopEspBtn.setMinimumHeight(dp(36));
        coopEspBtn.setMinHeight(dp(36));
        coopEspBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
        coopEspBtn.setOnClickListener(v -> installAndEnableCoopEsp());
        filterRow.addView(coopEspBtn, wrapLp(4));

        Button hashBtn = makeButton("Hash", COL_BG_BTN, COL_BORDER_SLATE);
        hashBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f);
        hashBtn.setMinimumHeight(dp(36));
        hashBtn.setMinHeight(dp(36));
        hashBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
        hashBtn.setOnClickListener(v -> host.onCopyCompatHash(pluginReport.compatHash));
        filterRow.addView(hashBtn, wrapLp(4));

        android.widget.HorizontalScrollView filterScroll = new android.widget.HorizontalScrollView(activity);
        filterScroll.setHorizontalScrollBarEnabled(false);
        filterScroll.setHorizontalFadingEdgeEnabled(true);
        filterScroll.setFadingEdgeLength(dp(16));
        filterScroll.setFillViewport(true);
        filterScroll.addView(filterRow, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(filterScroll, frLp);

        /* Banners */
        cycleBannerText = new TextView(activity);
        cycleBannerText.setTextColor(COL_ERR);
        cycleBannerText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        cycleBannerText.setTypeface(Typeface.DEFAULT_BOLD);
        cycleBannerText.setBackground(boxBg(COL_BG_ERR, COL_ERR, 6, 1));
        cycleBannerText.setPadding(dp(8), dp(5), dp(8), dp(5));
        cycleBannerText.setVisibility(View.GONE);
        cycleBannerText.setOnClickListener(v -> selectSubTab(2));
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cbLp.topMargin = dp(6);
        root.addView(cycleBannerText, cbLp);

        summaryBannerText = new TextView(activity);
        summaryBannerText.setTextColor(COL_TEXT_MUTED);
        summaryBannerText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        summaryBannerText.setPadding(dp(2), dp(5), dp(2), dp(5));
        root.addView(summaryBannerText);

        /* Scrollable List */
        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        listContainer = new LinearLayout(activity);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        selectSubTab(0);
        return root;
    }

    /** Opens the integrated Nexus Mods Browser, Catalog & Direct Downloader. */
    public void openNexusModsDialog() {
        new Se64NexusModsDialog(activity, runDir, this::importDownloadedArchive).show();
    }

    /** Opens a specific Nexus Mods mod page/files directly inside the app. */
    public void openNexusModId(int modId) {
        if (modId <= 0) {
            openNexusModsDialog();
            return;
        }
        new Se64NexusModsDialog(activity, runDir, this::importDownloadedArchive).showModId(modId);
    }

    /** Handles an incoming {@code nxm://} Mod Manager Download link. */
    public void handleNxmUri(String nxmUri) {
        if (nxmUri == null || nxmUri.isEmpty()) return;
        new Se64NexusModsDialog(activity, runDir, this::importDownloadedArchive).showAndHandleNxm(nxmUri);
    }

    /** Feeds a locally downloaded archive (e.g., from Nexus Mods) straight into the FOMOD/Vortex pipeline. */
    public void importDownloadedArchive(final File archiveFile, final String displayName) {
        if (archiveFile == null || !archiveFile.isFile()) return;
        if (busy) {
            host.onStatus(tr("Bitte warten, anderer Mod-Vorgang l\u00E4uft noch.", "Please wait, another mod task is active."), COL_WARN);
            return;
        }
        busy = true;
        final String name = (displayName != null && !displayName.isEmpty()) ? displayName : archiveFile.getName();
        host.onStatus(tr("Installiere Nexus-Download: ", "Installing Nexus download: ") + name, COL_TEXT_GOLD);
        File tmpRoot = new File(runDir, "ModStaging/.tmp-nexus-" + System.currentTimeMillis());
        tmpRoot.mkdirs();
        PendingImportItem item = new PendingImportItem(name, archiveFile, false, null);
        item.deleteTempOnDone = true;
        List<PendingImportItem> queue = new ArrayList<>();
        queue.add(item);
        processImportQueue(queue, 0, tmpRoot, 0, false);
    }

    private void showImportMenu(View anchor) {
        if (!importAvailable()) return;
        String[] opts = {
                activity.getString(R.string.se64_ui_file),
                activity.getString(R.string.se64_ui_folder),
                activity.getString(R.string.se64_ui_batch)
        };
        new AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.se64_ui_menu))
                .setItems(opts, (d, which) -> {
                    host.onStatus(activity.getString(R.string.se64_ui_choose), COL_TEXT_GOLD);
                    if (which == 0) host.onPickModFiles();
                    else if (which == 1) host.onPickModFolder();
                    else if (which == 2) host.onPickModpackFolder();
                })
                .setNegativeButton(activity.getString(R.string.se64_cancel), null)
                .show();
    }

    private void showToolsMenu(View anchor) {
        String[] opts = {
                tr("\u2605 Nexus-Updates f\u00FCr installierte Mods pr\u00FCfen", "\u2605 Check Nexus Updates for Installed Mods"),
                tr("BodySlide & Outfit Studio \u00F6ffnen", "Open BodySlide & Outfit Studio"),
                tr("FNIS Behavior Generator \u00F6ffnen", "Open FNIS Behavior Generator"),
                "SKSE64 (Native Script Extender)",
                tr("Load-Order Backup & Wiederherstellung", "Load-Order Backup & Restore"),
                tr("INI-Editor (Skyrim.INI / SkyrimPrefs.ini)", "INI Editor (Skyrim.INI / SkyrimPrefs.ini)"),
                tr("Alle Mods aktivieren", "Enable All Mods"),
                tr("Alle Mods deaktivieren", "Disable All Mods"),
                tr("Profile verwalten...", "Manage Profiles..."),
                tr("Purge (Deployment leeren)", "Purge Deployed Files")
        };
        new AlertDialog.Builder(activity)
                .setTitle(tr("Mod-Werkzeuge", "Mod Tools"))
                .setItems(opts, (d, which) -> {
                    if (which == 0) checkNexusUpdatesAsync();
                    else if (which == 1) selectSubTab(4);
                    else if (which == 2) selectSubTab(5);
                    else if (which == 3) openSkseDialog();
                    else if (which == 4) vfsBrowser.showBackupRestoreDialog(this::reloadFromDisk, host);
                    else if (which == 5) vfsBrowser.showIniEditorDialog(host);
                    else if (which == 6) setAllModsEnabled(true);
                    else if (which == 7) setAllModsEnabled(false);
                    else if (which == 8) showProfileManagerDialog();
                    else if (which == 9) confirmPurge();
                })
                .setNegativeButton(tr("Schlie\u00DFen", "Close"), null)
                .show();
    }

    private void setAllModsEnabled(boolean enable) {
        Se64VortexCatalog.ModProfile prof = state.activeProfile();
        if (enable) {
            for (String id : state.modsById.keySet()) {
                if (!prof.enabledModIds.contains(id)) prof.enabledModIds.add(id);
            }
        } else {
            prof.enabledModIds.clear();
        }
        prof.needsDeploy = true;
        saveQuiet();
        recomputePlansAndRender();
        host.onStatus(enable
                ? tr("Alle Mods aktiviert (Deploy ausstehend).", "All mods enabled (Deploy pending).")
                : tr("Alle Mods deaktiviert (Deploy ausstehend).", "All mods disabled (Deploy pending)."),
                COL_TEXT_GOLD);
    }

    private void checkNexusUpdatesAsync() {
        final String apiKey = Se64NexusModsClient.loadApiKey(activity);
        if (apiKey.isEmpty()) {
            new AlertDialog.Builder(activity)
                    .setTitle(tr("Nexus API-Key ben\u00F6tigt", "Nexus API Key Needed"))
                    .setMessage(tr(
                            "F\u00FCr die automatische Update-Pr\u00FCfung wird dein kostenloser Nexus Personal API-Key ben\u00F6tigt.",
                            "Automatic update checks use your free Nexus Personal API Key."))
                    .setPositiveButton(tr("API-Key eintragen", "Open Nexus Hub"), (d, w) -> openNexusModsDialog())
                    .setNegativeButton(activity.getString(R.string.se64_cancel), null)
                    .show();
            return;
        }
        final List<Se64VortexCatalog.ManagedMod> tracked = new ArrayList<>();
        for (Se64VortexCatalog.ManagedMod m : state.modsById.values()) {
            if (m.nexusId != null && !m.nexusId.isEmpty()) tracked.add(m);
        }
        if (tracked.isEmpty()) {
            host.onStatus(tr("Keine Mods mit Nexus-ID gefunden.", "No mods with Nexus ID found."), COL_TEXT_MUTED);
            return;
        }
        host.onStatus(tr("Pr\u00FCfe ", "Checking ") + tracked.size() + tr(" Mods bei Nexus Mods...", " mods on Nexus Mods..."), COL_TEXT_GOLD);
        new Thread(() -> {
            final List<String> updateLines = new ArrayList<>();
            final List<Integer> updateIds = new ArrayList<>();
            int checked = 0;
            for (Se64VortexCatalog.ManagedMod m : tracked) {
                int id = Se64NexusModsClient.parseModId(m.nexusId);
                if (id <= 0) continue;
                try {
                    Se64NexusModsClient.ModCard latest = Se64NexusModsClient.fetchModInfo(apiKey, id);
                    checked++;
                    if (!latest.version.isEmpty() && !latest.version.equalsIgnoreCase(m.version)) {
                        updateLines.add(m.name + ":  v" + (m.version.isEmpty() ? "?" : m.version)
                                + "  \u2192  v" + latest.version + "  (#" + id + ")");
                        updateIds.add(id);
                    }
                } catch (Throwable ignored) {}
            }
            final int totalChecked = checked;
            mainHandler.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (updateLines.isEmpty()) {
                    host.onStatus(tr("\u2713 Alle ", "\u2713 All ") + totalChecked
                            + tr(" gepr\u00FCften Mods sind aktuell.", " checked mods are up to date."), COL_OK);
                    return;
                }
                host.onStatus(updateLines.size() + tr(" Mod-Update(s) auf Nexus verf\u00FCgbar.", " mod update(s) available on Nexus."), COL_TEXT_GOLD);
                new AlertDialog.Builder(activity)
                        .setTitle(tr("Nexus-Updates verf\u00FCgbar (", "Nexus Updates Available (") + updateLines.size() + ")")
                        .setItems(updateLines.toArray(new String[0]), (d, which) -> openNexusModId(updateIds.get(which)))
                        .setNegativeButton(tr("Schlie\u00DFen", "Close"), null)
                        .show();
            });
        }, "se64-nexus-updates").start();
    }

    public void reloadFromDisk() {
        state = Se64VortexCatalog.load(runDir);
        nativeTools.invalidateScans();
        initialLoadDone = true;
        recomputePlansAndRender();
    }

    /** Loads Vortex state, deployment plan, and plugin report off the UI thread for instant startup. */
    public void reloadFromDiskAsync(final Runnable onComplete) {
        // A picker can return while an earlier disk snapshot is still being computed.
        if (busy && initialLoadDone) return;
        final int revision = ++catalogRevision;
        new Thread(() -> {
            final Se64VortexCatalog.VortexState loadedState = Se64VortexCatalog.load(runDir);
            final Se64VortexCatalog.DeploymentPlan loadedPlan = Se64VortexCatalog.computeDeploymentPlan(loadedState);
            final Se64VortexCatalog.PluginStateReport loadedReport = Se64VortexCatalog.buildPluginReport(runDir, loadedState);
            mainHandler.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (revision != catalogRevision) return;
                state = loadedState;
                deployPlan = loadedPlan;
                pluginReport = loadedReport;
                initialLoadDone = true;
                bindHeaderAndBanners();
                renderActiveSubTab();
                host.onModsStateChanged();
                if (onComplete != null) onComplete.run();
                if (pendingLaunchAfterLoad != null) {
                    Runnable pending = pendingLaunchAfterLoad;
                    pendingLaunchAfterLoad = null;
                    ensureReadyAndDeployForLaunch(pending);
                }
            });
        }, "se64-mods-load").start();
    }

    private void recomputePlansAndRender() {
        deployPlan = Se64VortexCatalog.computeDeploymentPlan(state);
        pluginReport = Se64VortexCatalog.buildPluginReport(runDir, state);
        bindHeaderAndBanners();
        renderActiveSubTab();
        host.onModsStateChanged();
    }

    public int getEnabledPluginCount() {
        return pluginReport.enabledCount;
    }

    public int getEnabledModCount() {
        return state.activeProfile().enabledModIds.size();
    }

    public int getTotalWarningCount() {
        int c = pluginReport.warningCount + deployPlan.conflicts.size();
        c += countModWarnings();
        if (deployPlan.hasCycle) c++;
        return c;
    }

    public int getHardWarningCount() {
        int c = pluginReport.warningCount + countModWarnings();
        if (deployPlan.hasCycle || pluginReport.hasPluginRuleCycle) c++;
        return c;
    }

    public String getCompatHash() {
        return pluginReport.compatHash;
    }

    public boolean isCoopEspEnabled() {
        for (Se64VortexCatalog.PluginDiagnostic d : pluginReport.plugins) {
            if ("se64coop.esp".equalsIgnoreCase(d.filename) && d.enabled) return true;
        }
        return false;
    }

    public boolean needsDeploy() {
        return state.activeProfile().needsDeploy;
    }

    public void saveCurrentOverlayState() throws IOException {
        if (!initialLoadDone) return;
        Se64VortexCatalog.writeNativeOverlayFiles(runDir, state, state.manifest.size());
        Se64VortexCatalog.save(runDir, state);
    }

    public void installAndEnableCoopEsp() {
        if (!initialLoadDone) return;
        try (InputStream in = host.openBundledCoopEsp()) {
            Se64VortexCatalog.DeployResult dr =
                    Se64VortexCatalog.ensureCoopModStagedAndEnabled(runDir, state, in);
            recomputePlansAndRender();
            if (!dr.error.isEmpty()) {
                host.onStatus(dr.error, COL_ERR);
            } else {
                host.onStatus(tr("SE64Coop.esp verwaltet installiert & aktiviert.",
                        "SE64Coop.esp installed & enabled."), COL_OK);
            }
        } catch (IOException e) {
            host.onStatus(tr("SE64Coop.esp Fehler: ", "SE64Coop.esp error: ") + e.getMessage(), COL_ERR);
        }
    }

    /** Auto-deploys cleanly before starting the native game if staged changes are pending. */
    public void ensureReadyAndDeployForLaunch(final Runnable onReady) {
        if (!initialLoadDone) {
            pendingLaunchAfterLoad = onReady;
            host.onStatus(tr("Lade Mod-Liste, Spiel startet automatisch...",
                    "Loading mod list, launching automatically..."), COL_TEXT_GOLD);
            return;
        }
        if (busy) {
            host.onStatus(tr("Bitte warten, Mod-Vorgang l\u00E4uft gerade.",
                    "Please wait, mod operation in progress."), COL_WARN);
            return;
        }
        deployPlan = Se64VortexCatalog.computeDeploymentPlan(state);
        if (deployPlan.hasCycle) {
            selectSubTab(2);
            host.onStatus(tr("Start blockiert: ", "Launch blocked: ") + deployPlan.cycleDescription, COL_ERR);
            return;
        }
        pluginReport = Se64VortexCatalog.buildPluginReport(runDir, state);
        if (pluginReport.hasPluginRuleCycle) {
            selectSubTab(6);
            host.onStatus(tr("Start blockiert: ", "Launch blocked: ") + pluginReport.pluginCycleDescription, COL_ERR);
            return;
        }
        boolean hasWrongOrder = false;
        for (Se64VortexCatalog.PluginDiagnostic d : pluginReport.plugins) {
            if (d.enabled && d.status == Se64VortexCatalog.PluginDiagnostic.Status.WRONG_ORDER) {
                hasWrongOrder = true;
                break;
            }
        }
        if (hasWrongOrder) {
            try {
                pluginReport = Se64VortexCatalog.autoSortPlugins(runDir, state);
                saveQuiet();
            } catch (IOException e) {
                host.onStatus(tr("Auto-Sort Fehler: ", "Auto-Sort error: ") + e.getMessage(), COL_ERR);
                return;
            }
        }
        if (!state.activeProfile().needsDeploy && new File(runDir, "Mods").isDirectory()) {
            try {
                saveCurrentOverlayState();
            } catch (IOException e) {
                host.onStatus(tr("Mods speichern fehlgeschlagen: ", "Failed to save mods: ") + e.getMessage(), COL_ERR);
                return;
            }
            onReady.run();
            return;
        }
        runDeployAsync(onReady);
    }

    /* ==================== Import Entrypoints (ZIP/Files + SAF Folder + FOMOD) ==================== */

    public void importSafFiles(final List<Uri> uris) {
        if (uris == null || uris.isEmpty() || !beginImport()) return;
        host.onStatus(activity.getString(R.string.se64_ui_count, uris.size()), COL_TEXT_GOLD);
        new Thread(() -> {
            final File tmpDir = new File(runDir, "ModStaging/.tmp-import-" + System.currentTimeMillis());
            final AtomicBoolean cancel = new AtomicBoolean(false);
            try {
                tmpDir.mkdirs();
                final List<PendingImportItem> queue = new ArrayList<>();
                for (int i = 0; i < uris.size(); i++) {
                    Uri u = uris.get(i);
                    String name = Se64SafModImporter.queryDocumentDisplayName(activity, u);
                    File copy = new File(tmpDir, i + "_" + sanitizeTempName(name));
                    Se64SafModImporter.copySafUriToFile(activity, u, copy, cancel, (d, t, lbl) ->
                            mainHandler.post(() -> host.onStatus(name + ": " + lbl, COL_TEXT_GOLD)));
                    queue.add(new PendingImportItem(name, copy, false, null));
                }
                mainHandler.post(() -> processImportQueue(queue, 0, tmpDir, 0, false));
            } catch (Exception e) {
                deleteDirSafe(tmpDir);
                mainHandler.post(() -> {
                    busy = false;
                    host.onStatus(activity.getString(R.string.se64_ui_failed) + e.getMessage(), COL_ERR);
                });
            }
        }, "se64-vortex-import").start();
    }

    public void importSafFolder(final Uri treeUri) {
        if (treeUri == null || !beginImport()) return;
        host.onStatus(activity.getString(R.string.se64_ui_copying), COL_TEXT_GOLD);
        new Thread(() -> {
            final File tmpDir = new File(runDir, "ModStaging/.tmp-folder-" + System.currentTimeMillis());
            final File folderRoot = new File(tmpDir, "payload");
            final AtomicBoolean cancel = new AtomicBoolean(false);
            try {
                Se64SafModImporter.TreeCopyResult tcr = Se64SafModImporter.copySafTreeToTempDir(
                        activity, treeUri, folderRoot, cancel, (d, t, lbl) -> {
                            if (d % 20 == 1) {
                                mainHandler.post(() -> host.onStatus(
                                        tr("Ordner lesen (" + d + " Dateien): ", "Reading folder (" + d + " files): ") + lbl,
                                        COL_TEXT_GOLD));
                            }
                        });
                List<PendingImportItem> queue = Collections.singletonList(
                        new PendingImportItem(tcr.rootName, folderRoot, true, null));
                mainHandler.post(() -> processImportQueue(queue, 0, tmpDir, 0, false));
            } catch (Exception e) {
                deleteDirSafe(tmpDir);
                mainHandler.post(() -> {
                    busy = false;
                    host.onStatus(activity.getString(R.string.se64_ui_folder_failed) + e.getMessage(), COL_ERR);
                });
            }
        }, "se64-vortex-folder").start();
    }

    public void importModpackFolder(final Uri treeUri) {
        if (treeUri == null || !beginImport()) return;
        host.onStatus(activity.getString(R.string.se64_ui_pack), COL_TEXT_GOLD);
        new Thread(() -> {
            try {
                final List<Se64SafModImporter.SafArchiveRef> refs =
                        Se64SafModImporter.listArchiveFilesInSafTree(activity, treeUri);
                if (refs.isEmpty()) {
                    mainHandler.post(() -> {
                        busy = false;
                        host.onStatus(activity.getString(R.string.se64_ui_empty), COL_WARN);
                    });
                    return;
                }
                List<Se64ModpackAudit.ArchiveInput> inputs = new ArrayList<>(refs.size());
                for (int i = 0; i < refs.size(); i++) {
                    final Se64SafModImporter.SafArchiveRef ref = refs.get(i);
                    final int idx = i + 1;
                    if (idx % 10 == 1 || idx == refs.size()) {
                        mainHandler.post(() -> host.onStatus(
                                "Modpack-Check " + idx + "/" + refs.size() + ": " + ref.name, COL_TEXT_GOLD));
                    }
                    inputs.add(new Se64ModpackAudit.ArchiveInput(ref.name, ref.size, null,
                            () -> Se64SafModImporter.openSeekableByteSource(activity, ref.fileUri)));
                }
                final Se64ModpackAudit.AuditReport rep = Se64ModpackAudit.auditArchiveInputs(inputs, runDir);
                mainHandler.post(() -> showModpackPreflightDialog(refs, rep));
            } catch (Exception e) {
                mainHandler.post(() -> {
                    busy = false;
                    host.onStatus(tr("Modpack-Analyse fehlgeschlagen: ", "Modpack analysis failed: ") + e.getMessage(), COL_ERR);
                });
            }
        }, "se64-modpack-audit").start();
    }

    private void showModpackPreflightDialog(
            final List<Se64SafModImporter.SafArchiveRef> refs,
            final Se64ModpackAudit.AuditReport rep) {
        LinearLayout dlgRoot = new LinearLayout(activity);
        dlgRoot.setOrientation(LinearLayout.VERTICAL);
        dlgRoot.setBackgroundColor(COL_BG_CARD);
        dlgRoot.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView head = new TextView(activity);
        head.setText(String.format(Locale.US,
                tr("Modpack Pre-Flight (%d Archive, %.2f GiB)  \u2014  Bereit: %d \u00B7 Hinweis: %d \u00B7 Fehlt Master: %d \u00B7 Duplikat: %d \u00B7 RAR: %d \u00B7 SKSE/PC: %d",
                        "Modpack Pre-Flight (%d archives, %.2f GiB)  \u2014  Ready: %d \u00B7 Note: %d \u00B7 Missing Master: %d \u00B7 Duplicate: %d \u00B7 RAR: %d \u00B7 SKSE/PC: %d"),
                rep.items.size(), rep.totalArchiveBytes / (1024.0 * 1024.0 * 1024.0),
                rep.readyCount, rep.noteCount, rep.missingMasterCount,
                rep.duplicateOrConflictCount, rep.rarCount, rep.skseOrToolCount));
        head.setTextColor(COL_TEXT_GOLD);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        dlgRoot.addView(head);

        final CheckBox autoFomodCb = new CheckBox(activity);
        autoFomodCb.setText(tr("FOMOD/BAIN-Empfehlungen im Batch automatisch w\u00E4hlen (sonst Dialog pro Mod)",
                "Auto-select FOMOD/BAIN recommendations in batch (otherwise prompt per mod)"));
        autoFomodCb.setTextColor(COL_TEXT_PRIMARY);
        autoFomodCb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        autoFomodCb.setChecked(true);
        dlgRoot.addView(autoFomodCb);

        final boolean[] checked = new boolean[rep.items.size()];
        final CheckBox[] cbs = new CheckBox[rep.items.size()];
        for (int i = 0; i < rep.items.size(); i++) {
            checked[i] = rep.items.get(i).recommendedChecked;
        }

        ScrollView sv = new ScrollView(activity);
        LinearLayout listBox = new LinearLayout(activity);
        listBox.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < rep.items.size(); i++) {
            final int idx = i;
            final Se64ModpackAudit.AuditItem it = rep.items.get(i);
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            int rowCol = (it.verdict == Se64ModpackAudit.Verdict.INCOMPATIBLE_SKSE_OR_TOOL
                    || it.verdict == Se64ModpackAudit.Verdict.MISSING_MASTER)
                    ? COL_ERR
                    : (it.verdict == Se64ModpackAudit.Verdict.READY ? COL_OK : COL_WARN);
            row.setBackground(boxBg(COL_BG_ITEM, rowCol, 5, 1));
            row.setPadding(dp(6), dp(4), dp(6), dp(4));

            CheckBox cb = new CheckBox(activity);
            cb.setChecked(checked[i]);
            cb.setOnCheckedChangeListener((b, ch) -> checked[idx] = ch);
            cbs[i] = cb;
            row.addView(cb);

            LinearLayout col = new LinearLayout(activity);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView tv = new TextView(activity);
            tv.setText("[" + it.format + "] " + it.meta.displayName
                    + " (" + formatBytes(it.archiveBytes) + ")  \u2014  " + it.verdict.labelDe);
            tv.setTextColor(rowCol);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            col.addView(tv);

            TextView dv = new TextView(activity);
            dv.setText(it.reasonDe);
            dv.setTextColor(COL_TEXT_PRIMARY);
            dv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            col.addView(dv);

            row.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) rlp.topMargin = dp(4);
            listBox.addView(row, rlp);
        }
        sv.addView(listBox);
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        svLp.topMargin = dp(4);
        dlgRoot.addView(sv, svLp);

        LinearLayout btns = new LinearLayout(activity);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.END);
        Button selRecBtn = makeButton(tr("Nur SE64-kompatibel", "SE64-Compatible Only"), COL_BG_BTN, COL_BORDER_SLATE);
        selRecBtn.setOnClickListener(v -> {
            for (int i = 0; i < rep.items.size(); i++) {
                boolean r = rep.items.get(i).recommendedChecked;
                checked[i] = r;
                cbs[i].setChecked(r);
            }
        });
        Button cancelBtn = makeButton(activity.getString(R.string.se64_cancel), COL_BG_BTN, COL_BORDER_SLATE);
        Button goBtn = makeButton(tr("Auswahl importieren", "Import Selected"), COL_BG_GOLD, COL_BORDER_GOLD);
        btns.addView(selRecBtn, wrapLp(0));
        btns.addView(cancelBtn, wrapLp(6));
        btns.addView(goBtn, wrapLp(6));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(8);
        dlgRoot.addView(btns, blp);

        final android.app.Dialog dlg = new android.app.Dialog(activity);
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        dlg.setCancelable(false);
        dlgRoot.setBackground(boxBg(COL_BG_CARD, COL_BORDER_GOLD, 8, 1));
        dlg.setContentView(dlgRoot, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        cancelBtn.setOnClickListener(v -> {
            busy = false;
            dlg.dismiss();
            host.onStatus(tr("Modpack-Import abgebrochen.", "Modpack import cancelled."), COL_TEXT_MUTED);
        });
        goBtn.setOnClickListener(v -> {
            List<PendingImportItem> queue = new ArrayList<>();
            activeBatchPlannedPlugins.clear();
            for (int i = 0; i < rep.items.size(); i++) {
                if (!checked[i]) continue;
                Se64ModpackAudit.AuditItem ai = rep.items.get(i);
                for (String pl : ai.plugins) {
                    String plLow = pl.toLowerCase(Locale.ROOT);
                    if (ai.hasFomod && !isDefaultSelectedBatchPlugin(plLow)) continue;
                    activeBatchPlannedPlugins.add(plLow);
                }
                Se64SafModImporter.SafArchiveRef ref = refs.get(i);
                queue.add(new PendingImportItem(ref.name, null, false, ref.fileUri));
            }
            Collections.sort(queue, (a, b) -> {
                int ra = batchImportPriority(a.displayName);
                int rb = batchImportPriority(b.displayName);
                if (ra != rb) return Integer.compare(ra, rb);
                return a.displayName.compareToIgnoreCase(b.displayName);
            });
            boolean autoFomod = autoFomodCb.isChecked();
            dlg.dismiss();
            if (queue.isEmpty()) {
                activeBatchPlannedPlugins.clear();
                busy = false;
                host.onStatus(tr("Keine Archive ausgew\u00E4hlt.", "No archives selected."), COL_TEXT_MUTED);
                return;
            }
            File tmpRoot = new File(runDir, "ModStaging/.tmp-modpack-" + System.currentTimeMillis());
            tmpRoot.mkdirs();
            processImportQueue(queue, 0, tmpRoot, 0, autoFomod);
        });
        dlg.show();
        if (dlg.getWindow() != null) {
            android.util.DisplayMetrics dm = activity.getResources().getDisplayMetrics();
            dlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            dlg.getWindow().setLayout(
                    Math.round(dm.widthPixels * 0.94f),
                    Math.round(dm.heightPixels * 0.90f));
        }
    }

    private static boolean isDefaultSelectedBatchPlugin(String plLow) {
        if (plLow == null || plLow.isEmpty()) return false;
        if (plLow.equals("unofficial skyrim special edition patch.esp")
                || plLow.equals("alternate start - live another life.esp")
                || plLow.startsWith("lanterns of skyrim - all in one - main")) {
            return true;
        }
        if (plLow.contains("elfx") && (plLow.contains("exteriors") || plLow.contains("weathers")
                || plLow.contains("hardcore") || plLow.contains("enhancer"))) {
            return false;
        }
        return !plLow.contains("patch") && !plLow.contains(" - ");
    }

    private static int batchImportPriority(String name) {
        String low = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (low.contains("patch collection") || low.contains("jk's interiors patch")
                || low.contains("landscape and water fixes") || low.contains("slwf")) {
            return 3;
        }
        if ((low.contains("yuriana") && low.contains("holidays"))
                || low.contains("tawoba 6.1 unofficial tweaks") || low.contains("random tawoba")
                || low.contains("resqueeze") || low.contains("3ba") || low.contains("3bbb")
                || low.contains("fair skin") || low.contains("bijin") || low.contains("seranaholic")
                || low.contains("pan_npcs") || low.contains("pandorable") || low.contains("fsmp")
                || low.contains("faster hdt") || low.contains("sexy move")
                || low.contains("alternate start") || low.contains("better roads")) {
            return 2;
        }
        if (low.contains("unofficial skyrim special edition patch") || low.contains("ussep")
                || low.contains("rsse children") || low.contains("rskyrimchildren")
                || low.contains("lanterns of skyrim") || low.contains("skyui")
                || low.contains("address library") || low.contains("engine fixes")
                || low.contains("papyrus") || low.contains("jcontainers") || low.contains("mcm helper")
                || low.contains("racemenu") || low.contains("cbpc") || low.contains("uiextensions")
                || (low.contains("cbbe") && !low.contains("3ba"))
                || low.contains("xp32") || low.contains("xpmse")
                || (low.contains("fnis") && !low.contains("sexy move"))) {
            return 0;
        }
        return 1;
    }

    private static final class PendingImportItem {
        final String displayName;
        File tempSource;
        boolean isDirectory;
        boolean deleteTempOnDone;
        final Uri deferredSafUri;

        PendingImportItem(String displayName, File tempSource, boolean isDirectory, Uri deferredSafUri) {
            this.displayName = displayName;
            this.tempSource = tempSource;
            this.isDirectory = isDirectory;
            this.deferredSafUri = deferredSafUri;
        }
    }

    private void reportImportError(String name, Exception e) {
        if (e instanceof Se64SevenZipExtractor.MissingZipDirectoryException) {
            host.onStatus(activity.getString(R.string.se64_zip_incomplete, name), COL_ERR);
        } else {
            host.onStatus(activity.getString(R.string.se64_ui_failed) + name + ": " + e.getMessage(), COL_ERR);
        }
    }

    private void processImportQueue(
            final List<PendingImportItem> queue,
            final int index,
            final File tmpRoot,
            final int completedCount,
            final boolean autoApplyFomodDefaults) {
        if (index >= queue.size()) {
            activeBatchPlannedPlugins.clear();
            deleteDirSafe(tmpRoot);
            if (completedCount > 0) {
                Se64VortexCatalog.autoResolveModConflicts(state);
                saveQuiet();
                deployPlan = Se64VortexCatalog.computeDeploymentPlan(state);
                if (!deployPlan.hasCycle) {
                    busy = false;
                    runDeployAsync(true, () -> {
                        host.onStatus(activity.getString(R.string.se64_ui_sorted, completedCount), COL_OK);
                    });
                    return;
                }
            }
            busy = false;
            recomputePlansAndRender();
            if (completedCount > 0) host.onStatus(activity.getString(R.string.se64_ui_done, completedCount), COL_OK);
            return;
        }

        final PendingImportItem item = queue.get(index);
        if (item.tempSource == null && item.deferredSafUri != null) {
            host.onStatus(tr("Lese (", "Reading (") + (index + 1) + "/" + queue.size() + "): " + item.displayName, COL_TEXT_GOLD);
            new Thread(() -> {
                try {
                    File copy = new File(tmpRoot, "pack_" + index + "_" + sanitizeTempName(item.displayName));
                    Se64SafModImporter.copySafUriToFile(activity, item.deferredSafUri, copy,
                            new AtomicBoolean(false), null);
                    item.tempSource = copy;
                    item.deleteTempOnDone = true;
                    mainHandler.post(() -> processResolvedImportItem(
                            queue, index, item, tmpRoot, completedCount, autoApplyFomodDefaults));
                } catch (Exception e) {
                    mainHandler.post(() -> {
                        reportImportError(item.displayName, e);
                        processImportQueue(queue, index + 1, tmpRoot, completedCount, autoApplyFomodDefaults);
                    });
                }
            }, "se64-saf-fetch").start();
            return;
        }
        processResolvedImportItem(queue, index, item, tmpRoot, completedCount, autoApplyFomodDefaults);
    }

    private void processResolvedImportItem(
            final List<PendingImportItem> queue,
            final int index,
            final PendingImportItem item,
            final File tmpRoot,
            final int completedCount,
            final boolean autoApplyFomodDefaults) {
        final Runnable advanceSkip = () -> {
            if (item.deleteTempOnDone && item.tempSource != null) deleteDirSafe(item.tempSource);
            processImportQueue(queue, index + 1, tmpRoot, completedCount, autoApplyFomodDefaults);
        };
        final Runnable advanceDone = () -> {
            if (item.deleteTempOnDone && item.tempSource != null) deleteDirSafe(item.tempSource);
            processImportQueue(queue, index + 1, tmpRoot, completedCount + 1, autoApplyFomodDefaults);
        };

        String lower = item.displayName.toLowerCase(Locale.ROOT);
        if (!item.isDirectory && lower.endsWith(".rar")) {
            new Thread(() -> {
                try (Se64SevenZipExtractor.FileByteSource src = new Se64SevenZipExtractor.FileByteSource(item.tempSource)) {
                    Se64SevenZipExtractor.RarInspection rar = Se64SevenZipExtractor.inspectRar4(src);
                    if (rar.isRar4 && rar.allSupportedLz29 && !rar.entries.isEmpty()) {
                        mainHandler.post(() -> inspectArchiveAndPromptFomod(
                                index, item, tmpRoot, autoApplyFomodDefaults, advanceDone, advanceSkip));
                        return;
                    }
                    final int nEnt = rar.entries.size();
                    mainHandler.post(() -> new AlertDialog.Builder(activity)
                            .setTitle(tr("Nicht unterst\u00FCtztes RAR-Archiv", "Unsupported RAR Archive"))
                            .setMessage(de
                                    ? (item.displayName + " (" + nEnt
                                        + " Eintr\u00E4ge) nutzt RAR5/PPMd/Solid-Kompression.\nBitte einmal entpacken und \u00FCber '+ Ordner' (inkl. FOMOD) oder als '.zip' importieren.")
                                    : (item.displayName + " (" + nEnt
                                        + " entries) uses RAR5/PPMd/Solid compression.\nPlease extract once and import via '+ Folder' (incl. FOMOD) or as '.zip'."))
                            .setPositiveButton("OK", (d, w) -> advanceSkip.run())
                            .setOnCancelListener(d -> advanceSkip.run())
                            .show());
                } catch (Exception e) {
                    mainHandler.post(() -> {
                        reportImportError(item.displayName, e);
                        advanceSkip.run();
                    });
                }
            }, "se64-rar-check").start();
            return;
        }

        if (!item.isDirectory && !lower.endsWith(".zip") && !lower.endsWith(".7z")) {
            new Thread(() -> {
                try {
                    Se64VortexCatalog.stageSingleFile(runDir, state, item.tempSource, item.displayName);
                    mainHandler.post(() -> {
                        recomputePlansAndRender();
                        advanceDone.run();
                    });
                } catch (Exception e) {
                    mainHandler.post(() -> {
                        reportImportError(item.displayName, e);
                        advanceSkip.run();
                    });
                }
            }, "se64-stage-single").start();
            return;
        }

        inspectArchiveAndPromptFomod(index, item, tmpRoot, autoApplyFomodDefaults, advanceDone, advanceSkip);
    }

    private void inspectArchiveAndPromptFomod(
            final int index,
            final PendingImportItem item,
            final File tmpRoot,
            final boolean autoApplyFomodDefaults,
            final Runnable advanceDone,
            final Runnable advanceSkip) {
        final String lower = item.displayName.toLowerCase(Locale.ROOT);
        new Thread(() -> {
            try {
                Se64VortexCatalog.InspectArchiveResult insp;
                if (item.isDirectory) {
                    insp = Se64VortexCatalog.inspectExtractedDir(item.tempSource, item.displayName);
                } else if (lower.endsWith(".7z")) {
                    insp = Se64VortexCatalog.inspectSevenZipArchive(item.tempSource, item.displayName);
                } else if (lower.endsWith(".rar")) {
                    insp = Se64VortexCatalog.inspectRarArchive(item.tempSource, item.displayName);
                } else {
                    insp = Se64VortexCatalog.inspectZipArchive(item.tempSource, item.displayName);
                }

                /* For solid .7z where ModuleConfig.xml sits >32 MiB inside block, extract ONCE first! */
                boolean extractedOnceFromSolid7z = false;
                if (!item.isDirectory && lower.endsWith(".7z") && insp.fomodDeepInSolid) {
                    mainHandler.post(() -> host.onStatus(
                            tr("Entpacke Solid-7z einmalig: ", "Extracting solid 7z once: ") + item.displayName + "...", COL_TEXT_GOLD));
                    File solidUnpacked = new File(tmpRoot, "s7z_" + index);
                    try (Se64SevenZipExtractor.FileByteSource src =
                                 new Se64SevenZipExtractor.FileByteSource(item.tempSource)) {
                        Se64SevenZipExtractor.ArchiveIndex aidx = Se64SevenZipExtractor.inspectArchive(src);
                        Se64SevenZipExtractor.extractAll(src, aidx, solidUnpacked, null);
                    }
                    if (item.deleteTempOnDone && item.tempSource != null) item.tempSource.delete();
                    item.tempSource = solidUnpacked;
                    item.isDirectory = true;
                    item.deleteTempOnDone = true;
                    extractedOnceFromSolid7z = true;
                    insp = Se64VortexCatalog.inspectExtractedDir(solidUnpacked, item.displayName);
                }

                final Se64VortexCatalog.InspectArchiveResult finalInsp = insp;
                final boolean moveFiles = extractedOnceFromSolid7z;
                mainHandler.post(() -> {
                    if ((finalInsp.hasFomod || finalInsp.hasBain) && finalInsp.fomodConfig != null
                            && !finalInsp.fomodConfig.steps.isEmpty()) {
                        if (autoApplyFomodDefaults) {
                            List<Se64FomodParser.CopyOp> autoOps = computeDefaultFomodOps(
                                    finalInsp.fomodConfig, finalInsp.allEntries);
                            stageWithResolvedPlanAsync(item, finalInsp, autoOps, moveFiles, advanceDone, advanceSkip);
                        } else {
                            showFomodWizardDialog(finalInsp, item, new FomodWizardCallback() {
                                @Override public void onConfirmed(List<Se64FomodParser.CopyOp> ops) {
                                    stageWithResolvedPlanAsync(item, finalInsp, ops, moveFiles, advanceDone, advanceSkip);
                                }
                                @Override public void onCancelled() {
                                    advanceSkip.run();
                                }
                            });
                        }
                    } else {
                        stageWithResolvedPlanAsync(item, finalInsp, null, moveFiles, advanceDone, advanceSkip);
                    }
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    reportImportError(item.displayName, e);
                    advanceSkip.run();
                });
            }
        }, "se64-inspect-mod").start();
    }

    private List<Se64FomodParser.CopyOp> computeDefaultFomodOps(
            Se64FomodParser.FomodConfig cfg, List<String> allEntries) {
        return Se64FomodParser.buildAutoDefaultInstallPlan(
                cfg, allEntries, createLiveFileStateLookup());
    }

    private void stageWithResolvedPlanAsync(
            final PendingImportItem item,
            final Se64VortexCatalog.InspectArchiveResult insp,
            final List<Se64FomodParser.CopyOp> fomodPlanOrNull,
            final boolean moveFiles,
            final Runnable onDone,
            final Runnable onSkip) {
        host.onStatus("Stage " + insp.nexusMeta.displayName + "...", COL_TEXT_GOLD);
        new Thread(() -> {
            try {
                Se64FomodParser.FomodInfo info = insp.fomodConfig != null ? insp.fomodConfig.info : null;
                String low = item.displayName.toLowerCase(Locale.ROOT);
                if (item.isDirectory) {
                    Se64VortexCatalog.stageDirectoryTree(
                            runDir, state, item.tempSource, item.displayName, fomodPlanOrNull, info, moveFiles, null);
                } else if (low.endsWith(".7z")) {
                    Se64VortexCatalog.stageSevenZipArchive(
                            runDir, state, item.tempSource, item.displayName, fomodPlanOrNull, info, null);
                } else if (low.endsWith(".rar")) {
                    Se64VortexCatalog.stageRarArchive(
                            runDir, state, item.tempSource, item.displayName, fomodPlanOrNull, info, null);
                } else {
                    Se64VortexCatalog.stageZipArchive(
                            runDir, state, item.tempSource, item.displayName, fomodPlanOrNull, info, null);
                }
                mainHandler.post(() -> {
                    recomputePlansAndRender();
                    onDone.run();
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    reportImportError(item.displayName, e);
                    onSkip.run();
                });
            }
        }, "se64-stage-mod").start();
    }

    /* ==================== Interactive FOMOD / BAIN Wizard ==================== */

    private interface FomodWizardCallback {
        void onConfirmed(List<Se64FomodParser.CopyOp> ops);
        void onCancelled();
    }

    private Se64FomodParser.FileStateLookup createLiveFileStateLookup() {
        final File modsDir = new File(runDir, "Mods");
        final File dataDir = new File(new File(runDir, "Game"), "Data");
        final Set<String> ccc = Se64ModManager.readSkyrimCcc(runDir);
        final Set<String> activeLower = new LinkedHashSet<>(ccc);
        final Set<String> batchStagedLower = new LinkedHashSet<>();
        Se64VortexCatalog.ModProfile prof = state.activeProfile();
        for (Se64VortexCatalog.PluginPref p : prof.pluginOrder) {
            if (p.enabled) activeLower.add(p.filename.toLowerCase(Locale.ROOT));
        }
        for (String mid : prof.enabledModIds) {
            Se64VortexCatalog.ManagedMod mm = state.modsById.get(mid);
            if (mm == null) continue;
            for (String pl : mm.pluginFiles) {
                batchStagedLower.add(pl.toLowerCase(Locale.ROOT));
            }
            for (Se64VortexCatalog.StagedFile sf : mm.files) {
                batchStagedLower.add(sf.relPath.toLowerCase(Locale.ROOT));
            }
        }
        return new Se64FomodParser.FileStateLookup() {
            @Override public String getFileState(String filename) {
                if (filename == null || filename.isEmpty()) return "Missing";
                String low = filename.replace('\\', '/').toLowerCase(Locale.ROOT);
                if (activeLower.contains(low)) {
                    if (new File(modsDir, filename).isFile() || findInDirCI(dataDir, filename)
                            || findInDirCI(modsDir, filename)) {
                        return "Active";
                    }
                }
                if (activeBatchPlannedPlugins.contains(low) || batchStagedLower.contains(low)) {
                    return "Active";
                }
                if (findInDirCI(modsDir, filename) || findInDirCI(dataDir, filename)) {
                    return "Inactive";
                }
                return "Missing";
            }
        };
    }

    private static boolean findInDirCI(File dir, String name) {
        if (dir == null || !dir.isDirectory()) return false;
        if (new File(dir, name).exists()) return true;
        File[] list = dir.listFiles();
        if (list == null) return false;
        for (File f : list) {
            if (f.getName().equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    private void showFomodWizardDialog(
            final Se64VortexCatalog.InspectArchiveResult insp,
            final PendingImportItem item,
            final FomodWizardCallback callback) {
        final Se64FomodParser.FomodConfig cfg = insp.fomodConfig;
        final Se64FomodParser.FileStateLookup lookup = createLiveFileStateLookup();
        final List<List<Set<Integer>>> allSelections = new ArrayList<>();
        for (int s = 0; s < cfg.steps.size(); s++) {
            Map<String, String> flags = Se64FomodParser.collectFlagsUpToStep(cfg, s, allSelections, lookup);
            allSelections.add(Se64FomodParser.defaultSelectionsForStep(cfg.steps.get(s), flags, lookup));
        }

        final int[] curStepIdx = {firstVisibleStepFrom(cfg, 0, 1, allSelections, lookup)};
        if (curStepIdx[0] < 0) {
            List<Se64FomodParser.CopyOp> ops = Se64FomodParser.buildInstallPlan(
                    cfg, allSelections, insp.allEntries, lookup);
            callback.onConfirmed(ops);
            return;
        }

        android.util.DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        boolean wide = dm.widthPixels >= dp(520);

        LinearLayout dlgRoot = new LinearLayout(activity);
        dlgRoot.setOrientation(LinearLayout.VERTICAL);
        dlgRoot.setBackgroundColor(COL_BG_CARD);
        dlgRoot.setPadding(dp(12), dp(10), dp(12), dp(10));

        final TextView titleView = new TextView(activity);
        titleView.setTextColor(COL_TEXT_GOLD);
        titleView.setTypeface(Typeface.SERIF, Typeface.BOLD);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        dlgRoot.addView(titleView);

        final TextView errView = new TextView(activity);
        errView.setTextColor(COL_ERR);
        errView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        errView.setVisibility(View.GONE);
        dlgRoot.addView(errView);

        LinearLayout split = new LinearLayout(activity);
        split.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        final ScrollView optScroll = new ScrollView(activity);
        optScroll.setFillViewport(false);
        final LinearLayout optBox = new LinearLayout(activity);
        optBox.setOrientation(LinearLayout.VERTICAL);
        optScroll.addView(optBox);

        final TextView descBox = new TextView(activity);
        descBox.setTextColor(COL_TEXT_PRIMARY);
        descBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        descBox.setBackground(boxBg(COL_BG_ITEM, COL_BORDER_SLATE, 6, 1));
        descBox.setPadding(dp(8), dp(8), dp(8), dp(8));
        final ScrollView descScroll = new ScrollView(activity);
        descScroll.addView(descBox);

        if (wide) {
            split.addView(optScroll, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1.35f));
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 0.9f);
            dLp.leftMargin = dp(8);
            split.addView(descScroll, dLp);
        } else {
            split.addView(optScroll, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.45f));
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.55f);
            dLp.topMargin = dp(6);
            split.addView(descScroll, dLp);
        }

        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        spLp.topMargin = dp(6);
        dlgRoot.addView(split, spLp);

        View btnDivider = new View(activity);
        btnDivider.setBackgroundColor(COL_BORDER_SLATE);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        divLp.topMargin = dp(6);
        dlgRoot.addView(btnDivider, divLp);

        LinearLayout btnBar = new LinearLayout(activity);
        btnBar.setOrientation(LinearLayout.HORIZONTAL);
        btnBar.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        final Button cancelBtn = makeButton(activity.getString(R.string.se64_cancel), COL_BG_BTN, COL_BORDER_SLATE);
        final Button prevBtn = makeButton(tr("< Zur\u00FCck", "< Back"), COL_BG_BTN, COL_BORDER_SLATE);
        final Button nextBtn = makeButton(tr("Weiter >", "Next >"), COL_BG_GOLD, COL_BORDER_GOLD);
        cancelBtn.setMinimumWidth(dp(72));
        prevBtn.setMinimumWidth(dp(72));
        nextBtn.setMinimumWidth(dp(84));
        btnBar.addView(cancelBtn, wrapLp(0));
        btnBar.addView(prevBtn, wrapLp(6));
        btnBar.addView(nextBtn, wrapLp(6));
        LinearLayout.LayoutParams bbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bbLp.topMargin = dp(8);
        dlgRoot.addView(btnBar, bbLp);

        final android.app.Dialog dlg = new android.app.Dialog(activity);
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        dlg.setCancelable(false);
        dlgRoot.setBackground(boxBg(COL_BG_CARD, COL_BORDER_GOLD, 8, 1));
        dlg.setContentView(dlgRoot, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final Runnable renderStep = new Runnable() {
            @Override public void run() {
                int s = curStepIdx[0];
                Se64FomodParser.InstallStep step = cfg.steps.get(s);
                Map<String, String> flags = Se64FomodParser.collectFlagsUpToStep(
                        cfg, s, allSelections, lookup);
                List<Set<Integer>> stepSel = allSelections.get(s);

                int nextVis = firstVisibleStepFrom(cfg, s + 1, 1, allSelections, lookup);
                int prevVis = firstVisibleStepFrom(cfg, s - 1, -1, allSelections, lookup);
                prevBtn.setEnabled(prevVis >= 0);
                nextBtn.setText(nextVis >= 0 ? tr("Weiter >", "Next >") : tr("Installieren", "Install"));

                String kindTag = cfg.isBainSynthetic ? "[BAIN] " : "[FOMOD] ";
                titleView.setText(kindTag + insp.nexusMeta.displayName + " \u2014 " + step.name
                        + " (" + (s + 1) + "/" + cfg.steps.size() + ")");
                errView.setVisibility(View.GONE);
                descBox.setText(!cfg.info.description.isEmpty()
                        ? cfg.info.description
                        : tr("W\u00E4hle eine Option f\u00FCr Details.", "Select an option for details."));

                optBox.removeAllViews();
                optScroll.scrollTo(0, 0);
                descScroll.scrollTo(0, 0);
                for (int g = 0; g < step.groups.size(); g++) {
                    final int gIdx = g;
                    final Se64FomodParser.OptionGroup grp = step.groups.get(g);
                    final Set<Integer> chosen = stepSel.get(g);

                    TextView gh = new TextView(activity);
                    gh.setText(grp.name + "  (" + grp.type.label(de) + ")");
                    gh.setTextColor(COL_TEXT_GOLD);
                    gh.setTypeface(Typeface.DEFAULT_BOLD);
                    gh.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                    gh.setPadding(0, dp(g == 0 ? 0 : 8), 0, dp(3));
                    optBox.addView(gh);

                    boolean radioMode = grp.type == Se64FomodParser.GroupType.SELECT_EXACTLY_ONE
                            || grp.type == Se64FomodParser.GroupType.SELECT_AT_MOST_ONE;
                    if (radioMode) {
                        RadioGroup rg = new RadioGroup(activity);
                        rg.setOrientation(LinearLayout.VERTICAL);
                        if (grp.type == Se64FomodParser.GroupType.SELECT_AT_MOST_ONE) {
                            RadioButton noneRb = new RadioButton(activity);
                            noneRb.setText(tr("(Keine Option ausw\u00E4hlen)", "(Select no option)"));
                            noneRb.setTextColor(COL_TEXT_MUTED);
                            noneRb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                            noneRb.setChecked(chosen.isEmpty());
                            noneRb.setOnClickListener(v -> {
                                chosen.clear();
                                descBox.setText(tr("Keine Option aus dieser Gruppe gew\u00E4hlt.",
                                        "No option selected from this group."));
                            });
                            rg.addView(noneRb);
                        }
                        for (int p = 0; p < grp.plugins.size(); p++) {
                            final int pIdx = p;
                            final Se64FomodParser.PluginOption po = grp.plugins.get(p);
                            Se64FomodParser.PluginType pt = Se64FomodParser.resolvePluginType(po, flags, lookup);
                            RadioButton rb = new RadioButton(activity);
                            rb.setText(formatPluginLabel(po.name, pt, de));
                            rb.setTextColor(pt == Se64FomodParser.PluginType.NOT_USABLE ? 0xFF707C90 : COL_TEXT_PRIMARY);
                            rb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                            rb.setEnabled(pt != Se64FomodParser.PluginType.NOT_USABLE || chosen.contains(p));
                            rb.setChecked(chosen.contains(p));
                            rb.setOnClickListener(v -> {
                                chosen.clear();
                                chosen.add(pIdx);
                                descBox.setText(buildOptionDescText(po, pt, de));
                            });
                            rg.addView(rb);
                        }
                        optBox.addView(rg);
                    } else {
                        for (int p = 0; p < grp.plugins.size(); p++) {
                            final int pIdx = p;
                            final Se64FomodParser.PluginOption po = grp.plugins.get(p);
                            Se64FomodParser.PluginType pt = Se64FomodParser.resolvePluginType(po, flags, lookup);
                            CheckBox cb = new CheckBox(activity);
                            cb.setText(formatPluginLabel(po.name, pt, de));
                            cb.setTextColor(pt == Se64FomodParser.PluginType.NOT_USABLE ? 0xFF707C90 : COL_TEXT_PRIMARY);
                            cb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                            boolean lockedOn = grp.type == Se64FomodParser.GroupType.SELECT_ALL
                                    || pt == Se64FomodParser.PluginType.REQUIRED;
                            if (lockedOn && pt != Se64FomodParser.PluginType.NOT_USABLE) {
                                chosen.add(pIdx);
                            }
                            cb.setChecked(chosen.contains(pIdx));
                            cb.setEnabled(!lockedOn && pt != Se64FomodParser.PluginType.NOT_USABLE);
                            cb.setOnCheckedChangeListener((btn, isChecked) -> {
                                if (isChecked) chosen.add(pIdx);
                                else chosen.remove(pIdx);
                                descBox.setText(buildOptionDescText(po, pt, de));
                            });
                            optBox.addView(cb);
                        }
                    }
                }
            }
        };

        cancelBtn.setOnClickListener(v -> {
            dlg.dismiss();
            callback.onCancelled();
        });
        prevBtn.setOnClickListener(v -> {
            int p = firstVisibleStepFrom(cfg, curStepIdx[0] - 1, -1, allSelections, lookup);
            if (p >= 0) {
                curStepIdx[0] = p;
                renderStep.run();
            }
        });
        nextBtn.setOnClickListener(v -> {
            int s = curStepIdx[0];
            Map<String, String> flags = Se64FomodParser.collectFlagsUpToStep(
                    cfg, s, allSelections, lookup);
            String err = Se64FomodParser.validateStepSelections(
                    cfg.steps.get(s), allSelections.get(s), flags, lookup);
            if (err != null) {
                errView.setText("\u26A0 " + err);
                errView.setVisibility(View.VISIBLE);
                return;
            }
            /* Re-evaluate defaults on subsequent visible steps only if still unseen or invalid. */
            int nxt = firstVisibleStepFrom(cfg, s + 1, 1, allSelections, lookup);
            if (nxt >= 0) {
                curStepIdx[0] = nxt;
                renderStep.run();
            } else {
                List<Se64FomodParser.CopyOp> ops = Se64FomodParser.buildInstallPlan(
                        cfg, allSelections, insp.allEntries, lookup);
                dlg.dismiss();
                callback.onConfirmed(ops);
            }
        });

        renderStep.run();
        dlg.show();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            dlg.getWindow().setLayout(
                    Math.round(dm.widthPixels * 0.94f),
                    Math.round(dm.heightPixels * 0.90f));
        }
    }

    private static int firstVisibleStepFrom(
            Se64FomodParser.FomodConfig cfg, int start, int dir,
            List<List<Set<Integer>>> allSelections, Se64FomodParser.FileStateLookup lookup) {
        for (int i = start; i >= 0 && i < cfg.steps.size(); i += dir) {
            Map<String, String> flags = Se64FomodParser.collectFlagsUpToStep(cfg, i, allSelections, lookup);
            if (Se64FomodParser.isStepVisible(cfg.steps.get(i), flags, lookup)) return i;
        }
        return -1;
    }

    private static String formatPluginLabel(String name, Se64FomodParser.PluginType pt, boolean de) {
        if (pt == Se64FomodParser.PluginType.RECOMMENDED) return name + (de ? "  [Empfohlen]" : "  [Recommended]");
        if (pt == Se64FomodParser.PluginType.REQUIRED) return name + (de ? "  [Erforderlich]" : "  [Required]");
        if (pt == Se64FomodParser.PluginType.NOT_USABLE) return name + (de ? "  [Nicht nutzbar]" : "  [Not usable]");
        return name;
    }

    private static String buildOptionDescText(
            Se64FomodParser.PluginOption po, Se64FomodParser.PluginType pt, boolean de) {
        StringBuilder sb = new StringBuilder();
        sb.append(po.name).append(" (").append(pt.label(de)).append(")\n\n");
        if (!po.description.isEmpty()) sb.append(po.description).append("\n\n");
        sb.append(de ? "Dateien/Ordner: " : "Files/Folders: ").append(po.files.size());
        return sb.toString();
    }

    /* ==================== Sub-Tab Rendering ==================== */

    private void selectSubTab(int idx) {
        activeSubTab = idx;
        for (int i = 0; i < subTabBtns.length; i++) {
            boolean sel = (i == idx);
            subTabBtns[i].setBackground(focusableBg(
                    sel ? COL_BG_GOLD : COL_BG_BTN,
                    sel ? COL_BORDER_GOLD : COL_BORDER_SLATE,
                    6));
            if (i == 6 && getHardWarningCount() > 0) {
                subTabBtns[i].setTextColor(COL_ERR);
            } else {
                subTabBtns[i].setTextColor(sel ? COL_TEXT_GOLD : COL_TEXT_PRIMARY);
            }
        }
        searchEdit.setVisibility(idx <= 2 ? View.VISIBLE : View.GONE);
        categorySpinner.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        renderActiveSubTab();
    }

    private void bindHeaderAndBanners() {
        Se64VortexCatalog.ModProfile prof = state.activeProfile();
        boolean dirty = prof.needsDeploy;
        boolean hasCycle = deployPlan.hasCycle || pluginReport.hasPluginRuleCycle;

        if (hasCycle) {
            deployBtn.setText(tr("ZYKLUS!", "CYCLE!"));
            deployBtn.setBackground(focusableBg(COL_BG_ERR, COL_ERR, 6));
            deployBtn.setTextColor(COL_ERR);
        } else if (dirty) {
            deployBtn.setText(activity.getString(R.string.se64_ui_deploy) + " *");
            deployBtn.setBackground(focusableBg(COL_BG_GOLD, COL_BORDER_GOLD, 6));
            deployBtn.setTextColor(COL_TEXT_GOLD);
        } else {
            deployBtn.setText(activity.getString(R.string.se64_ui_deployed));
            deployBtn.setBackground(focusableBg(COL_BG_COOP, 0xFF66C98C, 6));
            deployBtn.setTextColor(COL_OK);
        }

        List<String> profLabels = new ArrayList<>();
        int selIdx = 0;
        for (int i = 0; i < state.profiles.size(); i++) {
            Se64VortexCatalog.ModProfile p = state.profiles.get(i);
            profLabels.add(activity.getString(R.string.se64_ui_profile) + p.name);
            if (p.id.equals(state.activeProfileId)) selIdx = i;
        }
        boolean prevSup = suppressUiEvents;
        suppressUiEvents = true;
        try {
            setSpinnerItems(profileSpinner, profLabels);
            profileSpinner.setSelection(selIdx);
        } finally {
            suppressUiEvents = prevSup;
        }

        int totalMods = state.modsById.size();
        int conflictCount = deployPlan.conflicts.size();
        int hardWarns = getHardWarningCount();

        subTabBtns[0].setText(activity.getString(R.string.se64_mods) + " (" + totalMods + ")");
        subTabBtns[1].setText(activity.getString(R.string.se64_ui_plugins) + " (" + pluginReport.enabledCount + "/" + Se64ModManager.MAX_PLUGINS + ")");
        subTabBtns[2].setText(activity.getString(R.string.se64_ui_conflicts) + " (" + conflictCount + ")");
        subTabBtns[3].setText(activity.getString(R.string.se64_ui_vfs));
        subTabBtns[4].setText("BodySlide Studio");
        subTabBtns[5].setText("FNIS");
        subTabBtns[6].setText(activity.getString(R.string.se64_ui_warnings) + " (" + hardWarns + ")");
        subTabBtns[6].setTextColor(hardWarns > 0 ? COL_ERR : (activeSubTab == 6 ? COL_TEXT_GOLD : COL_TEXT_PRIMARY));

        if (deployPlan.hasCycle) {
            cycleBannerText.setText("\u26A0 " + deployPlan.cycleDescription
                    + tr("  \u2014  Hier tippen zum L\u00F6sen", "  \u2014  Tap here to resolve"));
            cycleBannerText.setVisibility(View.VISIBLE);
        } else if (pluginReport.hasPluginRuleCycle) {
            cycleBannerText.setText("\u26A0 " + pluginReport.pluginCycleDescription);
            cycleBannerText.setVisibility(View.VISIBLE);
        } else {
            cycleBannerText.setVisibility(View.GONE);
        }

        String shortHash = pluginReport.compatHash.length() >= 12
                ? pluginReport.compatHash.substring(0, 12) : pluginReport.compatHash;
        summaryBannerText.setText(String.format(Locale.US,
                activity.getString(R.string.se64_ui_summary),
                prof.enabledModIds.size(), totalMods, state.manifest.size(),
                pluginReport.fullSlotCount, pluginReport.lightSlotCount,
                pluginReport.enabledCount, Se64ModManager.MAX_PLUGINS,
                shortHash,
                dirty ? " · " + activity.getString(R.string.se64_ui_pending) : ""));
        summaryBannerText.setTextColor(dirty ? COL_WARN : COL_TEXT_MUTED);
    }

    private void renderActiveSubTab() {
        listContainer.removeAllViews();
        if (activeSubTab == 0) renderModsView();
        else if (activeSubTab == 1) renderPluginsView();
        else if (activeSubTab == 2) renderConflictsView();
        else if (activeSubTab == 3) vfsBrowser.renderDataTreeTab(listContainer, state, deployPlan);
        else if (activeSubTab == 4) nativeTools.renderBodySlideTab(listContainer);
        else if (activeSubTab == 5) nativeTools.renderFnisTab(listContainer);
        else renderWarningsView();
    }

    /* ---------- Sub-Tab 0: Mods Packages ---------- */
    private void renderModsView() {
        if (state.modsById.isEmpty()) {
            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setBackground(boxBg(COL_BG_ITEM, COL_BORDER_GOLD, 8, 1));
            card.setPadding(dp(18), dp(18), dp(18), dp(18));

            TextView head = new TextView(activity);
            head.setText(tr("Noch keine Mods installiert", "No Mods Installed Yet"));
            head.setTextColor(COL_TEXT_GOLD);
            head.setTypeface(Typeface.SERIF, Typeface.BOLD);
            head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            card.addView(head);

            TextView body = new TextView(activity);
            body.setText(tr(
                    "Lade Mods direkt \u00FCber Nexus Mods herunter (mit automatischem FOMOD-Installer & Auto-Deploy) oder importiere lokale .zip/.7z/.rar-Archive.",
                    "Download mods directly from Nexus Mods (with automatic FOMOD wizard & auto-deploy) or import local .zip/.7z/.rar archives."));
            body.setTextColor(COL_TEXT_MUTED);
            body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            body.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            bLp.topMargin = dp(6);
            card.addView(body, bLp);

            LinearLayout ctas = new LinearLayout(activity);
            ctas.setOrientation(LinearLayout.HORIZONTAL);
            ctas.setGravity(Gravity.CENTER);
            Button nBtn = makeButton(tr("\u2605 Nexus Mods durchsuchen", "\u2605 Browse Nexus Mods"), COL_BG_GOLD, COL_BORDER_GOLD);
            nBtn.setTextColor(COL_TEXT_GOLD);
            nBtn.setOnClickListener(v -> openNexusModsDialog());
            Button lBtn = makeButton(tr("+ Lokales Archiv", "+ Local Archive"), COL_BG_BTN, COL_BORDER_SLATE);
            lBtn.setOnClickListener(v -> host.onPickModFiles());
            ctas.addView(nBtn, wrapLp(0));
            ctas.addView(lBtn, wrapLp(8));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            cLp.topMargin = dp(12);
            card.addView(ctas, cLp);

            addListRow(card, false);
            return;
        }
        final Se64VortexCatalog.ModProfile prof = state.activeProfile();
        List<Se64VortexCatalog.ManagedMod> ordered = new ArrayList<>();
        for (String id : prof.enabledModIds) {
            Se64VortexCatalog.ManagedMod m = state.modsById.get(id);
            if (m != null) ordered.add(m);
        }
        List<Se64VortexCatalog.ManagedMod> disabled = new ArrayList<>();
        for (Se64VortexCatalog.ManagedMod m : state.modsById.values()) {
            if (!prof.isModEnabled(m.id)) disabled.add(m);
        }
        Collections.sort(disabled, new Comparator<Se64VortexCatalog.ManagedMod>() {
            @Override public int compare(Se64VortexCatalog.ManagedMod a, Se64VortexCatalog.ManagedMod b) {
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        ordered.addAll(disabled);

        /* Precompute MO2-style conflict direction counts per mod (overwrites vs overwritten) */
        final Map<String, Integer> winsOver = new HashMap<>();
        final Map<String, Integer> losesTo = new HashMap<>();
        for (Se64VortexCatalog.ConflictPair cp : deployPlan.conflicts) {
            if (cp.winnerModId == null) continue;
            String winId = cp.winnerModId;
            String loseId = winId.equals(cp.modAId) ? cp.modBId : cp.modAId;
            Integer wc = winsOver.get(winId);
            winsOver.put(winId, wc == null ? 1 : wc + 1);
            Integer lc = losesTo.get(loseId);
            losesTo.put(loseId, lc == null ? 1 : lc + 1);
        }

        /* Quick MO2/Vortex Status Filter Chips */
        int cntAll = ordered.size();
        int cntActive = prof.enabledModIds.size();
        int cntInactive = Math.max(0, cntAll - cntActive);
        int cntConflict = 0;
        int cntPlugin = 0;
        int cntNexus = 0;
        for (Se64VortexCatalog.ManagedMod m : ordered) {
            Integer cc = deployPlan.conflictCountByMod.get(m.id);
            if (prof.isModEnabled(m.id) && cc != null && cc > 0) cntConflict++;
            if (!m.pluginFiles.isEmpty()) cntPlugin++;
            if (m.nexusId != null && !m.nexusId.isEmpty()) cntNexus++;
        }

        String[] chipLabels = {
                activity.getString(R.string.se64_ui_all) + " (" + cntAll + ")",
                activity.getString(R.string.se64_ui_active) + " (" + cntActive + ")",
                activity.getString(R.string.se64_ui_inactive) + " (" + cntInactive + ")",
                activity.getString(R.string.se64_ui_conflict_filter) + " (" + cntConflict + ")",
                activity.getString(R.string.se64_ui_plugins) + " (" + cntPlugin + ")",
                "Nexus (" + cntNexus + ")"
        };
        LinearLayout chipRow = new LinearLayout(activity);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < chipLabels.length; i++) {
            final int fIdx = i;
            boolean sel = (modStatusFilter == i);
            Button cbChip = makeButton(chipLabels[i],
                    sel ? COL_BG_GOLD : COL_BG_ITEM,
                    sel ? COL_BORDER_GOLD : COL_BORDER_SLATE);
            cbChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.6f);
            cbChip.setTextColor(sel ? COL_TEXT_GOLD : COL_TEXT_MUTED);
            cbChip.setPadding(dp(14), dp(2), dp(14), dp(2));
            cbChip.setMinimumHeight(dp(28));
            cbChip.setMinHeight(dp(28));
            cbChip.setOnClickListener(v -> {
                modStatusFilter = fIdx;
                renderActiveSubTab();
            });
            chipRow.addView(cbChip, wrapLp(i == 0 ? 0 : 5));
        }
        android.widget.HorizontalScrollView chipScroll = new android.widget.HorizontalScrollView(activity);
        chipScroll.setHorizontalScrollBarEnabled(false);
        chipScroll.addView(chipRow, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams chipWrapLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        chipWrapLp.bottomMargin = dp(6);
        listContainer.addView(chipScroll, chipWrapLp);

        int shown = 0;
        for (final Se64VortexCatalog.ManagedMod m : ordered) {
            if (categoryFilter != Se64VortexCatalog.ModCategory.ALL && m.category != categoryFilter) {
                continue;
            }
            if (!searchQuery.isEmpty() && !matchesSearch(m)) {
                continue;
            }
            final boolean enabled = prof.isModEnabled(m.id);
            final int prioIdx = prof.enabledModIds.indexOf(m.id);
            Integer cCountObj = deployPlan.conflictCountByMod.get(m.id);
            int confCount = cCountObj == null ? 0 : cCountObj;

            if (modStatusFilter == 1 && !enabled) continue;
            if (modStatusFilter == 2 && enabled) continue;
            if (modStatusFilter == 3 && (!enabled || confCount <= 0)) continue;
            if (modStatusFilter == 4 && m.pluginFiles.isEmpty()) continue;
            if (modStatusFilter == 5 && (m.nexusId == null || m.nexusId.isEmpty())) continue;

            int wCnt = winsOver.containsKey(m.id) ? winsOver.get(m.id) : 0;
            int lCnt = losesTo.containsKey(m.id) ? losesTo.get(m.id) : 0;

            final boolean hardWarn = hasActionableModWarning(m);
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            int border = hardWarn ? COL_WARN : (confCount > 0 && enabled ? COL_BORDER_GOLD : COL_BORDER_SLATE);
            row.setBackground(boxBg(COL_BG_ITEM, border, 6, 1));
            row.setPadding(dp(4), dp(5), dp(8), dp(5));

            View accentBar = new View(activity);
            int barCol = hardWarn ? COL_WARN : (enabled ? COL_BORDER_GOLD : 0xFF2B3240);
            accentBar.setBackgroundColor(barCol);
            LinearLayout.LayoutParams abLp = new LinearLayout.LayoutParams(dp(3), dp(34));
            abLp.rightMargin = dp(6);
            row.addView(accentBar, abLp);

            CheckBox cb = new CheckBox(activity);
            Se64SkyrimTheme.styleCheckBox(cb, density);
            cb.setChecked(enabled);
            cb.setOnCheckedChangeListener((b, ch) -> {
                if (ch) {
                    if (!prof.enabledModIds.contains(m.id)) prof.enabledModIds.add(m.id);
                } else {
                    prof.enabledModIds.remove(m.id);
                }
                prof.needsDeploy = true;
                saveQuiet();
                recomputePlansAndRender();
            });
            row.addView(cb);

            LinearLayout info = new LinearLayout(activity);
            info.setOrientation(LinearLayout.VERTICAL);

            TextView title = new TextView(activity);
            StringBuilder tSb = new StringBuilder();
            if (enabled) tSb.append('#').append(prioIdx + 1).append("  ");
            tSb.append(m.name);
            if (!m.version.isEmpty()) tSb.append("  v").append(m.version);
            title.setText(tSb.toString());
            title.setTextColor(enabled ? COL_TEXT_PRIMARY : COL_TEXT_MUTED);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            info.addView(title);

            TextView meta = new TextView(activity);
            StringBuilder mSb = new StringBuilder();
            mSb.append(categoryLabels[m.category.ordinal()])
               .append(" \u00B7 ").append(m.files.size()).append(activity.getString(R.string.se64_ui_files)).append(formatBytes(m.totalBytes)).append(")");
            if (m.fomodInstalled) mSb.append(" \u00B7 [FOMOD]");
            if (!m.pluginFiles.isEmpty()) mSb.append(" \u00B7 [").append(m.pluginFiles.size()).append(activity.getString(R.string.se64_ui_plugin));
            else if (m.bsaFiles.isEmpty() && m.hasAssets) mSb.append(" \u00B7 [Replacer]");
            if (!m.bsaFiles.isEmpty()) mSb.append(" \u00B7 [").append(m.bsaFiles.size()).append(" BSA]");
            if (!m.nexusId.isEmpty()) mSb.append(" \u00B7 Nexus #").append(m.nexusId);
            if (!m.skseDlls.isEmpty()) {
                boolean allNative = true;
                for (String d : m.skseDlls) {
                    if (!Se64ModpackAudit.isNativelySupportedSkseDll(d)) {
                        allNative = false;
                        break;
                    }
                }
                mSb.append(allNative ? " \u00B7 \u2139 SKSE64" : " \u00B7 \u26A0 SKSE-DLL");
            }
            if (m.hasWindowsExe) {
                String mLow = m.name.toLowerCase(Locale.ROOT);
                boolean knownTool = m.hasFnisList || m.isBodySlideSourceOnly
                        || mLow.contains("fnis") || mLow.contains("bodyslide");
                mSb.append(knownTool ? " \u00B7 \u2139 PC-Tool" : " \u00B7 \u26A0 PC-EXE");
            }
            if (m.isBodySlideSourceOnly) mSb.append(tr(" \u00B7 \u2139 BodySlide-Quelle", " \u00B7 \u2139 BodySlide Source"));
            if (m.hasCustomAnimations) mSb.append(" \u00B7 \u2139 FNIS/.hkx");
            if (!m.nonAsciiPaths.isEmpty()) mSb.append(tr(" \u00B7 \u26A0 Nicht-ASCII", " \u00B7 \u26A0 Non-ASCII"));
            meta.setText(mSb.toString());
            meta.setTextColor(hardWarn ? COL_WARN : (confCount > 0 && enabled ? COL_TEXT_GOLD : COL_TEXT_MUTED));
            meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
            info.addView(meta);
            row.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            /* MO2-style conflict direction badge (tappable -> jumps to Conflicts tab) */
            if (enabled && (wCnt > 0 || lCnt > 0)) {
                String badgeTxt;
                int badgeCol;
                if (wCnt > 0 && lCnt > 0) {
                    badgeTxt = "\u26A1 \u25B2+" + wCnt + " \u25BC-" + lCnt;
                    badgeCol = COL_TEXT_GOLD;
                } else if (wCnt > 0) {
                    badgeTxt = "\u25B2+" + wCnt;
                    badgeCol = COL_OK;
                } else {
                    badgeTxt = "\u25BC-" + lCnt;
                    badgeCol = COL_WARN;
                }
                Button confBadge = makeButton(badgeTxt, COL_BG_CARD, badgeCol);
                confBadge.setTextColor(badgeCol);
                confBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.4f);
                confBadge.setPadding(dp(7), dp(2), dp(7), dp(2));
                confBadge.setMinimumHeight(dp(30));
                confBadge.setMinHeight(dp(30));
                confBadge.setOnClickListener(v -> {
                    searchEdit.setText(m.name);
                    selectSubTab(2);
                });
                row.addView(confBadge, wrapLp(4));
            }

            if (enabled) {
                Button up = makeSmallIconBtn("\u25B2", prioIdx > 0);
                up.setOnClickListener(v -> {
                    Se64VortexCatalog.moveModPriority(prof, m.id, -1);
                    saveQuiet();
                    recomputePlansAndRender();
                });
                Button dn = makeSmallIconBtn("\u25BC", prioIdx >= 0 && prioIdx + 1 < prof.enabledModIds.size());
                dn.setOnClickListener(v -> {
                    Se64VortexCatalog.moveModPriority(prof, m.id, 1);
                    saveQuiet();
                    recomputePlansAndRender();
                });
                row.addView(up, wrapLp(4));
                row.addView(dn, wrapLp(4));
            }
            Button det = makeButton(activity.getString(R.string.se64_ui_details), COL_BG_BTN, COL_BORDER_SLATE);
            det.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            det.setMinimumHeight(dp(34));
            det.setMinHeight(dp(34));
            det.setPadding(dp(8), dp(2), dp(8), dp(2));
            det.setOnClickListener(v -> showModDetailDialog(m));
            row.addView(det, wrapLp(4));

            Button del = makeSmallIconBtn("\u2715", true);
            del.setTextColor(COL_ERR);
            del.setOnClickListener(v -> confirmUninstallMod(m));
            row.addView(del, wrapLp(4));

            addListRow(row, shown++ > 0);
        }
        if (shown == 0) {
            addEmptyHint(tr("Kein Mod passt zu Suche / Kategorie-Filter.",
                    "No mod matches the search / category filter."));
        }
    }

    /* ---------- Sub-Tab 1: Plugins (Load Order) ---------- */
    private void renderPluginsView() {
        if (pluginReport.plugins.isEmpty()) {
            addEmptyHint(tr(
                    "Keine deployed Plugins (.esp/.esm/.esl) im aktiven Profil. Importiere eine Mod oder tippe 'Deploy'.",
                    "No deployed plugins (.esp/.esm/.esl) in the active profile. Import a mod or tap 'Deploy'."));
            return;
        }
        final Se64VortexCatalog.ModProfile prof = state.activeProfile();
        int shown = 0;
        for (int i = 0; i < pluginReport.plugins.size(); i++) {
            final int idx = i;
            final Se64VortexCatalog.PluginDiagnostic d = pluginReport.plugins.get(i);
            final Se64VortexCatalog.PluginPref pref = prof.pluginOrder.get(i);
            if (!searchQuery.isEmpty()
                    && !d.filename.toLowerCase(Locale.ROOT).contains(searchQuery)
                    && !d.ownerModName.toLowerCase(Locale.ROOT).contains(searchQuery)) {
                continue;
            }

            boolean warn = d.enabled && d.status != Se64VortexCatalog.PluginDiagnostic.Status.OK;
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(boxBg(COL_BG_ITEM, warn ? COL_ERR : COL_BORDER_SLATE, 6, 1));
            row.setPadding(dp(8), dp(5), dp(8), dp(5));

            CheckBox cb = new CheckBox(activity);
            Se64SkyrimTheme.styleCheckBox(cb, density);
            cb.setChecked(d.enabled);
            cb.setOnCheckedChangeListener((b, ch) -> {
                pref.enabled = ch;
                try {
                    Se64VortexCatalog.writeNativeOverlayFiles(runDir, state, state.manifest.size());
                    Se64VortexCatalog.save(runDir, state);
                } catch (IOException ignore) {}
                recomputePlansAndRender();
            });
            row.addView(cb);

            LinearLayout info = new LinearLayout(activity);
            info.setOrientation(LinearLayout.VERTICAL);

            TextView title = new TextView(activity);
            String slotTag = !d.enabled ? "[--] "
                    : (d.header.isEsl && !d.header.isEsm
                            ? String.format(Locale.US, "[ESL #%d] ", d.slotIndex + 1)
                            : String.format(Locale.US, "[#%02d] ", d.slotIndex + 1));
            title.setText(slotTag + "[" + d.header.typeTag() + "] " + d.filename);
            title.setTextColor(d.enabled ? COL_TEXT_PRIMARY : COL_TEXT_MUTED);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f);
            info.addView(title);

            TextView meta = new TextView(activity);
            if (warn) {
                meta.setText("\u26A0 " + d.detail + tr("  \u00B7  Paket: ", "  \u00B7  Package: ") + d.ownerModName);
                meta.setTextColor(COL_ERR);
            } else {
                meta.setText(tr("Gruppe: ", "Group: ") + d.group.label(de)
                        + tr("  \u00B7  Paket: ", "  \u00B7  Package: ") + d.ownerModName
                        + "  \u00B7  Masters: " + d.header.masters.size()
                        + (d.header.masters.isEmpty() ? "" : " (" + TextUtils.join(", ", d.header.masters) + ")"));
                meta.setTextColor(COL_TEXT_MUTED);
            }
            meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
            info.addView(meta);
            row.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            Button grpBtn = makeButton(d.group.label(de), COL_BG_BTN, COL_BORDER_SLATE);
            grpBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            grpBtn.setMinimumHeight(dp(34));
            grpBtn.setMinHeight(dp(34));
            grpBtn.setPadding(dp(7), dp(2), dp(7), dp(2));
            grpBtn.setOnClickListener(v -> showPluginGroupDialog(pref));
            row.addView(grpBtn, wrapLp(4));

            Button up = makeSmallIconBtn("\u25B2", idx > 0);
            up.setOnClickListener(v -> {
                Se64VortexCatalog.movePluginPriority(prof, idx, -1);
                try {
                    Se64VortexCatalog.writeNativeOverlayFiles(runDir, state, state.manifest.size());
                    Se64VortexCatalog.save(runDir, state);
                } catch (IOException ignore) {}
                recomputePlansAndRender();
            });
            Button dn = makeSmallIconBtn("\u25BC", idx + 1 < prof.pluginOrder.size());
            dn.setOnClickListener(v -> {
                Se64VortexCatalog.movePluginPriority(prof, idx, 1);
                try {
                    Se64VortexCatalog.writeNativeOverlayFiles(runDir, state, state.manifest.size());
                    Se64VortexCatalog.save(runDir, state);
                } catch (IOException ignore) {}
                recomputePlansAndRender();
            });
            row.addView(up, wrapLp(4));
            row.addView(dn, wrapLp(4));
            addListRow(row, shown++ > 0);
        }
    }

    /* ---------- Sub-Tab 2: Konflikte & Regeln ---------- */
    private void renderConflictsView() {
        final Se64VortexCatalog.ModProfile prof = state.activeProfile();
        if (deployPlan.hasCycle) {
            LinearLayout cycCard = new LinearLayout(activity);
            cycCard.setOrientation(LinearLayout.VERTICAL);
            cycCard.setBackground(boxBg(COL_BG_ERR, COL_ERR, 6, 1));
            cycCard.setPadding(dp(10), dp(8), dp(10), dp(8));

            TextView ct = new TextView(activity);
            ct.setText("\u26A0 " + deployPlan.cycleDescription
                    + tr("\nL\u00F6sche eine der beteiligten Before/After-Regeln:",
                         "\nDelete one of the involved Before/After rules:"));
            ct.setTextColor(COL_ERR);
            ct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            cycCard.addView(ct);

            for (int i = 0; i < prof.modRules.size(); i++) {
                final Se64VortexCatalog.OrderRule r = prof.modRules.get(i);
                Se64VortexCatalog.ManagedMod ma = state.modsById.get(r.beforeId);
                Se64VortexCatalog.ManagedMod mb = state.modsById.get(r.afterId);
                LinearLayout rr = new LinearLayout(activity);
                rr.setOrientation(LinearLayout.HORIZONTAL);
                rr.setGravity(Gravity.CENTER_VERTICAL);
                TextView rt = new TextView(activity);
                rt.setText((ma != null ? ma.name : r.beforeId) + tr("  vor  ", "  before  ")
                        + (mb != null ? mb.name : r.afterId));
                rt.setTextColor(COL_TEXT_PRIMARY);
                rt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                rr.addView(rt, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                Button rmBtn = makeButton(tr("Regel l\u00F6schen", "Delete Rule"), COL_BG_BTN, COL_ERR);
                rmBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
                rmBtn.setOnClickListener(v -> {
                    prof.modRules.remove(r);
                    prof.needsDeploy = true;
                    saveQuiet();
                    recomputePlansAndRender();
                });
                rr.addView(rmBtn, wrapLp(6));
                cycCard.addView(rr);
            }
            addListRow(cycCard, false);
        }

        if (deployPlan.conflicts.isEmpty()) {
            addEmptyHint(tr("Keine Dateikonflikte zwischen aktiven Mods erkannt.",
                    "No file conflicts detected between active mods."));
            return;
        }

        LinearLayout actionRow = new LinearLayout(activity);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        actionRow.setBackground(boxBg(COL_BG_ITEM, COL_BORDER_GOLD, 6, 1));
        actionRow.setPadding(dp(10), dp(7), dp(10), dp(7));
        TextView actionInfo = new TextView(activity);
        actionInfo.setText(deployPlan.conflicts.size()
                + tr(" Konfliktpaar(e) \u2014 Ebenen automatisch regelbar.",
                     " conflict pair(s) \u2014 layers can be auto-resolved."));
        actionInfo.setTextColor(COL_TEXT_PRIMARY);
        actionInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        actionRow.addView(actionInfo, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button autoResolveBtn = makeButton(
                tr("Alle Konflikte automatisch l\u00F6sen", "Auto-Resolve All Conflicts"),
                COL_BG_GOLD, COL_BORDER_GOLD);
        autoResolveBtn.setOnClickListener(v -> {
            int changed = Se64VortexCatalog.autoResolveModConflicts(state);
            saveQuiet();
            recomputePlansAndRender();
            host.onStatus(changed > 0
                    ? (changed + tr(" Konflikt-Regel(n) automatisch gesetzt (Deploy ausstehend).",
                                    " conflict rule(s) auto-applied (deploy pending)."))
                    : tr("Alle Konflikte bereits optimal geregelt.", "All conflicts already optimally resolved."), COL_OK);
        });
        actionRow.addView(autoResolveBtn, wrapLp(6));
        addListRow(actionRow, deployPlan.hasCycle);

        int shown = 1;
        for (final Se64VortexCatalog.ConflictPair cp : deployPlan.conflicts) {
            final Se64VortexCatalog.ManagedMod mA = state.modsById.get(cp.modAId);
            final Se64VortexCatalog.ManagedMod mB = state.modsById.get(cp.modBId);
            final String nameA = mA != null ? mA.name : cp.modAId;
            final String nameB = mB != null ? mB.name : cp.modBId;
            if (!searchQuery.isEmpty()
                    && !nameA.toLowerCase(Locale.ROOT).contains(searchQuery)
                    && !nameB.toLowerCase(Locale.ROOT).contains(searchQuery)) {
                continue;
            }
            boolean aWins = cp.winnerModId.equals(cp.modAId);

            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(boxBg(COL_BG_ITEM, cp.hasExplicitRule ? COL_BORDER_GOLD : COL_BORDER_SLATE, 6, 1));
            row.setPadding(dp(8), dp(6), dp(8), dp(6));

            LinearLayout info = new LinearLayout(activity);
            info.setOrientation(LinearLayout.VERTICAL);
            TextView tv = new TextView(activity);
            tv.setText("\u26A1 " + nameA + "  vs.  " + nameB + "  (" + cp.files.size() + tr(" Datei(en))", " file(s))"));
            tv.setTextColor(COL_TEXT_PRIMARY);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            info.addView(tv);

            TextView mv = new TextView(activity);
            mv.setText(tr("Gewinner: ", "Winner: ") + (aWins ? nameA : nameB)
                    + (cp.hasExplicitRule
                            ? tr("  [Explizite Vortex-Regel]", "  [Explicit Vortex Rule]")
                            : tr("  [Priorit\u00E4tsreihenfolge]", "  [Priority Order]"))
                    + tr("  \u00B7  z.B. ", "  \u00B7  e.g. ") + cp.files.get(0));
            mv.setTextColor(COL_TEXT_GOLD);
            mv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            info.addView(mv);
            row.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            Button aWinBtn = makeButton(tr("A gewinnt", "A wins"), aWins ? COL_BG_GOLD : COL_BG_BTN,
                    aWins ? COL_BORDER_GOLD : COL_BORDER_SLATE);
            aWinBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            aWinBtn.setOnClickListener(v -> {
                Se64VortexCatalog.setModRule(prof, cp.modBId, cp.modAId);
                saveQuiet();
                recomputePlansAndRender();
            });
            Button bWinBtn = makeButton(tr("B gewinnt", "B wins"), !aWins ? COL_BG_GOLD : COL_BG_BTN,
                    !aWins ? COL_BORDER_GOLD : COL_BORDER_SLATE);
            bWinBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            bWinBtn.setOnClickListener(v -> {
                Se64VortexCatalog.setModRule(prof, cp.modAId, cp.modBId);
                saveQuiet();
                recomputePlansAndRender();
            });
            Button filesBtn = makeButton(tr("Dateien", "Files"), COL_BG_BTN, COL_BORDER_SLATE);
            filesBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            filesBtn.setOnClickListener(v -> showConflictFilesDialog(nameA, nameB, cp));

            row.addView(aWinBtn, wrapLp(4));
            row.addView(bWinBtn, wrapLp(4));
            row.addView(filesBtn, wrapLp(4));
            if (cp.hasExplicitRule) {
                Button clrBtn = makeSmallIconBtn("\u2715", true);
                clrBtn.setOnClickListener(v -> {
                    Se64VortexCatalog.removeModRuleBetween(prof, cp.modAId, cp.modBId);
                    saveQuiet();
                    recomputePlansAndRender();
                });
                row.addView(clrBtn, wrapLp(4));
            }
            addListRow(row, shown++ > 0 || deployPlan.hasCycle);
        }
    }

    /* ---------- Sub-Tab 3: Warnungen & SE64-Kompatibilitaet ---------- */
    private void renderWarningsView() {
        int count = 0;
        if (deployPlan.hasCycle) {
            addWarningCard(tr("\u26A0 Regel-Zyklus bei Mods", "\u26A0 Mod Rule Cycle"), deployPlan.cycleDescription, true,
                    tr("Konflikte \u00F6ffnen", "Open Conflicts"), () -> selectSubTab(2));
            count++;
        }
        if (pluginReport.hasPluginRuleCycle) {
            addWarningCard(tr("\u26A0 Regel-Zyklus bei Plugins", "\u26A0 Plugin Rule Cycle"), pluginReport.pluginCycleDescription, true,
                    null, null);
            count++;
        }
        if (pluginReport.exceeds255Limit) {
            addWarningCard(tr("\u26A0 Plugin-Limit \u00FCberschritten (", "\u26A0 Plugin limit exceeded (")
                            + pluginReport.fullSlotCount + "/" + Se64ModManager.MAX_FULL_PLUGINS
                            + " Full, " + pluginReport.enabledCount + "/" + Se64ModManager.MAX_PLUGINS + tr(" Gesamt)", " Total)"),
                    de
                            ? ("mods_overlay64.h unterst\u00FCtzt maximal " + Se64ModManager.MAX_FULL_PLUGINS
                                + " Full-Plugins (ESM+ESP) und " + Se64ModManager.MAX_PLUGINS + " Gesamt-Plugins inkl. ESL.")
                            : ("mods_overlay64.h supports up to " + Se64ModManager.MAX_FULL_PLUGINS
                                + " full plugins (ESM+ESP) and " + Se64ModManager.MAX_PLUGINS + " total plugins incl. ESL."),
                    true, tr("Plugins \u00F6ffnen", "Open Plugins"), () -> selectSubTab(1));
            count++;
        }
        for (Se64VortexCatalog.PluginDiagnostic d : pluginReport.plugins) {
            if (!d.enabled || d.status == Se64VortexCatalog.PluginDiagnostic.Status.OK) continue;
            if (d.status == Se64VortexCatalog.PluginDiagnostic.Status.MASTER_IN_AE_DISABLED) {
                addWarningCard(tr("\u26A0 AE-Master deaktiviert: ", "\u26A0 AE Master Disabled: ") + d.filename, d.detail, true,
                        tr("AE einschalten", "Enable AE"), host::onJumpToDataAeTab);
            } else if (d.status == Se64VortexCatalog.PluginDiagnostic.Status.WRONG_ORDER) {
                addWarningCard(tr("\u26A0 Ladereihenfolge: ", "\u26A0 Load Order: ") + d.filename, d.detail, true,
                        "Auto-Sort", this::runAutoSort);
            } else {
                addWarningCard(tr("\u26A0 Plugin-Problem: ", "\u26A0 Plugin Issue: ") + d.filename, d.detail, true,
                        tr("Plugins \u00F6ffnen", "Open Plugins"), () -> selectSubTab(1));
            }
            count++;
        }
        for (Se64VortexCatalog.ManagedMod m : state.modsById.values()) {
            if (!m.skseDlls.isEmpty()) {
                boolean allSupported = true;
                for (String d : m.skseDlls) {
                    if (!Se64ModpackAudit.isNativelySupportedSkseDll(d)) {
                        allSupported = false;
                        break;
                    }
                }
                if (allSupported) {
                    addWarningCard(tr("\u2139 SKSE64 nativ unterst\u00FCtzt: ", "\u2139 SKSE64 natively supported: ") + m.name,
                            de
                                    ? ("SE64 ARM64 ersetzt " + TextUtils.join(", ", m.skseDlls.subList(0, Math.min(4, m.skseDlls.size())))
                                        + " nativ (.dll wird \u00FCbersprungen). Im 'SKSE64'-Dialog .pex-Skripte erzeugen.")
                                    : ("SE64 ARM64 replaces " + TextUtils.join(", ", m.skseDlls.subList(0, Math.min(4, m.skseDlls.size())))
                                        + " natively (.dll skipped). Generate .pex scripts in the 'SKSE64' dialog."),
                            false, "SKSE64", this::openSkseDialog);
                } else {
                    addWarningCard(tr("\u26A0 SKSE64 Windows-DLL erkannt: ", "\u26A0 SKSE64 Windows DLL detected: ") + m.name,
                            tr("x86-64 SKSE-Plugins k\u00F6nnen auf SE64 ARM64 nicht nativ laufen: ",
                               "x86-64 SKSE plugins cannot run natively on SE64 ARM64: ")
                                    + TextUtils.join(", ", m.skseDlls.subList(0, Math.min(4, m.skseDlls.size()))),
                            false, null, null);
                }
                count++;
            }
            if (!m.nonAsciiPaths.isEmpty()) {
                addWarningCard(tr("\u26A0 Nicht-ASCII Dateiname: ", "\u26A0 Non-ASCII Filename: ") + m.name,
                        tr("directory64.h \u00FCberspringt Nicht-ASCII Pfade: ",
                           "directory64.h skips non-ASCII paths: ") + m.nonAsciiPaths.get(0),
                        false, null, null);
                count++;
            }
            if (m.hasWindowsExe) {
                String mLow = m.name.toLowerCase(Locale.ROOT);
                if (m.hasFnisList || mLow.contains("fnis")) {
                    addWarningCard(tr("\u2139 FNIS Windows-Tool: ", "\u2139 FNIS Windows Tool: ") + m.name,
                            tr("Windows .exe wird \u00FCbersprungen \u2014 Behavior-Dateien direkt im nativen 'FNIS'-Tab erzeugen.",
                               "Windows .exe skipped \u2014 generate behavior files directly in the native 'FNIS' tab."),
                            false, "FNIS", () -> selectSubTab(5));
                } else if (mLow.contains("bodyslide") || m.isBodySlideSourceOnly) {
                    addWarningCard(tr("\u2139 BodySlide Windows-Tool: ", "\u2139 BodySlide Windows Tool: ") + m.name,
                            tr("BodySlide.exe wird \u00FCbersprungen \u2014 Meshes direkt im nativen 'BodySlide Studio'-Tab erzeugen.",
                               "BodySlide.exe skipped \u2014 generate meshes directly in the native 'BodySlide Studio' tab."),
                            false, "BodySlide Studio", () -> selectSubTab(4));
                } else {
                    addWarningCard(tr("\u26A0 Windows PC-Programm (.exe): ", "\u26A0 Windows PC Executable (.exe): ") + m.name,
                            tr("Enth\u00E4lt Windows-Executables (z.B. BodySlide.exe / GenerateFNISforUsers.exe), die auf Android nicht direkt ausgef\u00FChrt werden.",
                               "Contains Windows executables (e.g. BodySlide.exe / GenerateFNISforUsers.exe) that cannot run directly on Android."),
                            false, null, null);
                }
                count++;
            }
            if (m.isBodySlideSourceOnly) {
                addWarningCard(tr("\u2139 BodySlide-Quelle: ", "\u2139 BodySlide Source: ") + m.name,
                        tr("Enth\u00E4lt CalienteTools/BodySlide-Rohdaten ohne fertige Meshes \u2014 direkt im 'BodySlide Studio'-Tab generierbar.",
                           "Contains CalienteTools/BodySlide source files without built meshes \u2014 build directly in the 'BodySlide Studio' tab."),
                        false, "BodySlide Studio", () -> selectSubTab(4));
                count++;
            }
            if (m.hasCustomAnimations) {
                addWarningCard(tr("\u2139 Eigene Animationen (.hkx): ", "\u2139 Custom Animations (.hkx): ") + m.name,
                        tr("Custom-.hkx Animationen \u2014 Behavior-Patch direkt im nativen 'FNIS'-Tab generierbar.",
                           "Custom .hkx animations \u2014 generate behavior patch directly in the native 'FNIS' tab."),
                        false, "FNIS", () -> selectSubTab(5));
                count++;
            }
            if (m.hasSkyUiWithoutSkse) {
                boolean skseReady = state.modsById.containsKey(Se64SksePexGenerator.GENERATED_MOD_ID);
                addWarningCard("\u2139 SkyUI + SE64-SKSE64: " + m.name,
                        skseReady
                                ? tr("SE64-SKSE64 Core (.pex) ist installiert \u2014 SkyUI/MCM l\u00E4uft nativ unter SE64.",
                                     "SE64-SKSE64 Core (.pex) is installed \u2014 SkyUI/MCM runs natively under SE64.")
                                : tr("F\u00FCr SkyUI/MCM im 'SKSE64'-Button die 20 .pex-Skripte (se64-skse-core) generieren.",
                                     "Generate the .pex scripts (se64-skse-core) via the 'SKSE64' button for SkyUI/MCM."),
                        false, "SKSE64", this::openSkseDialog);
                count++;
            }
            if (!m.invalidPlugins.isEmpty()) {
                addWarningCard(tr("\u26A0 Ung\u00FCltiger TES4-Header: ", "\u26A0 Invalid TES4 Header: ") + m.name,
                        TextUtils.join(", ", m.invalidPlugins), true, null, null);
                count++;
            }
        }
        if (count == 0) {
            addEmptyHint(tr("\u2713 Keine Warnungen \u2014 Load-Order, Master-Abh\u00E4ngigkeiten und Dateipfade sind sauber.",
                    "\u2713 No warnings \u2014 load order, master dependencies, and file paths are clean."));
        }
    }

    private void addWarningCard(String title, String detail, boolean severe,
                                String actionLabel, Runnable action) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(boxBg(severe ? COL_BG_ERR : COL_BG_WARN, severe ? COL_ERR : COL_WARN, 6, 1));
        card.setPadding(dp(10), dp(7), dp(10), dp(7));

        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(activity);
        t.setText(title);
        t.setTextColor(severe ? COL_ERR : COL_WARN);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        col.addView(t);

        TextView d = new TextView(activity);
        d.setText(detail);
        d.setTextColor(COL_TEXT_PRIMARY);
        d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        col.addView(d);
        card.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        if (actionLabel != null && action != null) {
            Button b = makeButton(actionLabel, COL_BG_BTN, severe ? COL_ERR : COL_WARN);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            b.setOnClickListener(v -> action.run());
            card.addView(b, wrapLp(8));
        }
        addListRow(card, listContainer.getChildCount() > 0);
    }

    /* ==================== Actions & Dialogs ==================== */

    private void runDeployAsync(final Runnable onSuccess) {
        runDeployAsync(false, onSuccess);
    }

    private void runDeployAsync(final boolean autoSortAfter, final Runnable onSuccess) {
        if (busy) return;
        busy = true;
        host.onStatus(tr("Deploye aktive Mods nach run/Mods/...", "Deploying active mods to run/Mods/..."), COL_TEXT_GOLD);
        new Thread(() -> {
            try {
                final Se64VortexCatalog.DeployResult dr =
                        Se64VortexCatalog.deployActiveProfile(runDir, state, null);
                if (dr.error.isEmpty() && autoSortAfter) {
                    Se64VortexCatalog.autoSortPlugins(runDir, state);
                }
                mainHandler.post(() -> {
                    busy = false;
                    nativeTools.invalidateScans();
                    recomputePlansAndRender();
                    if (!dr.error.isEmpty()) {
                        host.onStatus(dr.error, COL_ERR);
                        return;
                    }
                    host.onStatus(String.format(Locale.US,
                            tr("Deploy OK: +%d kopiert, %d unver\u00E4ndert, -%d entfernt (%d aktiv).",
                               "Deploy OK: +%d copied, %d unchanged, -%d removed (%d active)."),
                            dr.copiedFiles, dr.skippedUnchanged, dr.removedFiles, dr.activePlugins),
                            COL_OK);
                    if (onSuccess != null) onSuccess.run();
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    busy = false;
                    host.onStatus(tr("Deploy fehlgeschlagen: ", "Deploy failed: ") + e.getMessage(), COL_ERR);
                });
            }
        }, "se64-vortex-deploy").start();
    }

    private void confirmPurge() {
        new AlertDialog.Builder(activity)
                .setTitle(tr("Mods purgen?", "Purge Mods?"))
                .setMessage(tr(
                        "Entfernt alle deployed Dateien aus run/Mods/ (inkl. se64.plugins), beh\u00E4lt aber alle installierten Mods sicher in ModStaging/. Du kannst jederzeit wieder 'Deploy' tippen.",
                        "Removes all deployed files from run/Mods/ (incl. se64.plugins), while keeping all installed mods safely in ModStaging/. You can tap 'Deploy' again at any time."))
                .setPositiveButton("Purge", (d, w) -> {
                    try {
                        int n = Se64VortexCatalog.purgeDeployedMods(runDir, state);
                        nativeTools.invalidateScans();
                        recomputePlansAndRender();
                        host.onStatus(tr("Purge abgeschlossen (" + n + " Dateien aus Mods/ entfernt).",
                                "Purge completed (" + n + " files removed from Mods/)."), COL_WARN);
                    } catch (IOException e) {
                        host.onStatus(tr("Purge fehlgeschlagen: ", "Purge failed: ") + e.getMessage(), COL_ERR);
                    }
                })
                .setNegativeButton(activity.getString(R.string.se64_cancel), null)
                .show();
    }

    private void runAutoSort() {
        try {
            Se64VortexCatalog.PluginStateReport rep = Se64VortexCatalog.autoSortPlugins(runDir, state);
            if (rep.hasPluginRuleCycle) {
                host.onStatus(rep.pluginCycleDescription, COL_ERR);
                recomputePlansAndRender();
                return;
            }
            recomputePlansAndRender();
            host.onStatus(tr("LOOT Auto-Sort abgeschlossen (" + rep.enabledCount + " aktive Plugins).",
                    "LOOT Auto-Sort completed (" + rep.enabledCount + " active plugins)."), COL_OK);
        } catch (IOException e) {
            host.onStatus(tr("Auto-Sort Fehler: ", "Auto-Sort error: ") + e.getMessage(), COL_ERR);
        }
    }

    private void openBodySlideDialog() {
        if (busy) return;
        busy = true;
        host.onStatus(tr("Scanne BodySlide-Dateien in Mods/...", "Scanning BodySlide files in Mods/..."), COL_TEXT_GOLD);
        new Thread(() -> {
            final Se64BodySlideBuilder.WorkspaceScan scan = Se64BodySlideBuilder.scanWorkspace(runDir);
            mainHandler.post(() -> {
                busy = false;
                if (scan.sliderSets.isEmpty()) {
                    host.onStatus(tr("Keine BodySlide-Sets gefunden.", "No BodySlide sets found."), COL_WARN);
                    String msg = state.activeProfile().needsDeploy
                            ? tr("Noch keine CalienteTools/BodySlide-SliderSets unter run/Mods/ gefunden. Bitte zuerst BodySlide-Mods (CBBE, 3BA, TAWOBA, ReSqueeze, Random Tawoba) aktivieren und 'Deploy' dr\u00FCcken.",
                                 "No CalienteTools/BodySlide SliderSets found under run/Mods/ yet. Enable BodySlide mods (CBBE, 3BA, etc.) and tap 'Deploy' first.")
                            : tr("Keine CalienteTools/BodySlide-SliderSets unter run/Mods/ gefunden. Installiere zuerst z. B. CBBE, 3BA, TAWOBA, ReSqueeze oder Random Tawoba \u00FCber '+ Modpack'.",
                                 "No CalienteTools/BodySlide SliderSets found under run/Mods/. Install e.g. CBBE or 3BA via '+ Modpack' first.");
                    new AlertDialog.Builder(activity)
                            .setTitle("In-App BodySlide Builder")
                            .setMessage(msg)
                            .setPositiveButton("OK", null)
                            .show();
                    return;
                }
                host.onStatus(String.format(Locale.US,
                        tr("BodySlide bereit: %d Presets, %d SliderSets.", "BodySlide ready: %d presets, %d slider sets."),
                        scan.presets.size(), scan.sliderSets.size()), COL_OK);
                showBodySlideBuilderDialog(scan);
            });
        }, "se64-bodyslide-scan").start();
    }

    private void showBodySlideBuilderDialog(final Se64BodySlideBuilder.WorkspaceScan scan) {
        final int totalSets = scan.sliderSets.size();
        final boolean[] selected = new boolean[totalSets];
        List<Se64BodySlideBuilder.SliderSetDef> defaults =
                Se64BodySlideBuilder.pickDefaultNonDuplicateSets(scan.sliderSets);
        Set<Se64BodySlideBuilder.SliderSetDef> defaultRef =
                Collections.newSetFromMap(new java.util.IdentityHashMap<Se64BodySlideBuilder.SliderSetDef, Boolean>());
        defaultRef.addAll(defaults);
        for (int i = 0; i < totalSets; i++) {
            selected[i] = defaultRef.contains(scan.sliderSets.get(i));
        }

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COL_BG_CARD);
        root.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView title = new TextView(activity);
        title.setText(tr("In-App BodySlide Batch Builder (ohne Windows-PC)",
                "In-App BodySlide Batch Builder (no Windows PC)"));
        title.setTextColor(COL_TEXT_GOLD);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        root.addView(title);

        TextView sub = new TextView(activity);
        sub.setText(String.format(Locale.US,
                tr("%d Presets \u00B7 %d Gruppen \u00B7 %d SliderSets in Mods/CalienteTools",
                   "%d Presets \u00B7 %d Groups \u00B7 %d SliderSets in Mods/CalienteTools"),
                scan.presets.size(), scan.groupNames.size(), totalSets));
        sub.setTextColor(COL_TEXT_MUTED);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        root.addView(sub);

        LinearLayout presetRow = new LinearLayout(activity);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        prLp.topMargin = dp(8);
        TextView pLbl = new TextView(activity);
        pLbl.setText("Preset:");
        pLbl.setTextColor(COL_TEXT_PRIMARY);
        pLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        presetRow.addView(pLbl, wrapLp(0));

        Spinner presetSpinner = makeSpinner();
        List<String> presetNames = new ArrayList<>(scan.presets.size());
        int defPresetIdx = 0;
        for (int i = 0; i < scan.presets.size(); i++) {
            String pn = scan.presets.get(i).name;
            presetNames.add(pn);
            if ("CBBE Curvy".equalsIgnoreCase(pn)) defPresetIdx = i;
        }
        setSpinnerItems(presetSpinner, presetNames);
        presetSpinner.setSelection(defPresetIdx);
        LinearLayout.LayoutParams pSpLp = new LinearLayout.LayoutParams(0, dp(36), 1f);
        pSpLp.leftMargin = dp(8);
        presetRow.addView(presetSpinner, pSpLp);
        root.addView(presetRow, prLp);

        LinearLayout grpRow = new LinearLayout(activity);
        grpRow.setOrientation(LinearLayout.HORIZONTAL);
        grpRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams grLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        grLp.topMargin = dp(6);
        TextView gLbl = new TextView(activity);
        gLbl.setText(tr("Gruppe:", "Group:"));
        gLbl.setTextColor(COL_TEXT_PRIMARY);
        gLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        grpRow.addView(gLbl, wrapLp(0));

        Spinner grpSpinner = makeSpinner();
        final List<String> grpItems = new ArrayList<>();
        grpItems.add(tr("Alle Gruppen", "All Groups"));
        grpItems.addAll(scan.groupNames);
        setSpinnerItems(grpSpinner, grpItems);
        LinearLayout.LayoutParams gSpLp = new LinearLayout.LayoutParams(0, dp(36), 1f);
        gSpLp.leftMargin = dp(8);
        grpRow.addView(grpSpinner, gSpLp);
        root.addView(grpRow, grLp);

        final TextView countTxt = new TextView(activity);
        countTxt.setTextColor(COL_OK);
        countTxt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);

        final List<Integer> visibleIndices = new ArrayList<>();
        final LinearLayout listBox = new LinearLayout(activity);
        listBox.setOrientation(LinearLayout.VERTICAL);

        final Runnable updateCount = () -> {
            int cnt = 0;
            for (boolean b : selected) if (b) cnt++;
            countTxt.setText(String.format(Locale.US, tr("%d / %d Sets gew\u00E4hlt", "%d / %d sets selected"), cnt, totalSets));
        };

        final Runnable rebuildVisibleList = () -> {
            listBox.removeAllViews();
            visibleIndices.clear();
            int gp = grpSpinner.getSelectedItemPosition();
            String filterGrp = (gp > 0 && gp < grpItems.size()) ? grpItems.get(gp) : null;
            for (int i = 0; i < totalSets; i++) {
                final int idx = i;
                final Se64BodySlideBuilder.SliderSetDef ss = scan.sliderSets.get(i);
                if (filterGrp != null && !ss.groups.contains(filterGrp)) continue;
                visibleIndices.add(i);
                CheckBox cb = new CheckBox(activity);
                cb.setText(ss.name + "  \u2192  " + ss.outputFile + (ss.genWeights ? " (_0/_1)" : ""));
                cb.setTextColor(COL_TEXT_PRIMARY);
                cb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                cb.setChecked(selected[idx]);
                cb.setOnCheckedChangeListener((btn, isChk) -> {
                    selected[idx] = isChk;
                    updateCount.run();
                });
                listBox.addView(cb);
            }
            updateCount.run();
        };

        grpSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                rebuildVisibleList.run();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        LinearLayout quickRow = new LinearLayout(activity);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        quickRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        qrLp.topMargin = dp(6);
        Button qAll = makeButton(activity.getString(R.string.se64_ui_all), COL_BG_BTN, COL_BORDER_SLATE);
        qAll.setOnClickListener(v -> {
            for (int idx : visibleIndices) selected[idx] = true;
            rebuildVisibleList.run();
        });
        Button qDef = makeButton(tr("Standard", "Default"), COL_BG_BTN, COL_BORDER_SLATE);
        qDef.setOnClickListener(v -> {
            for (int idx : visibleIndices) selected[idx] = defaultRef.contains(scan.sliderSets.get(idx));
            rebuildVisibleList.run();
        });
        Button qNone = makeButton(tr("Keine", "None"), COL_BG_BTN, COL_BORDER_SLATE);
        qNone.setOnClickListener(v -> {
            for (int idx : visibleIndices) selected[idx] = false;
            rebuildVisibleList.run();
        });
        quickRow.addView(qAll, wrapLp(0));
        quickRow.addView(qDef, wrapLp(4));
        quickRow.addView(qNone, wrapLp(4));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        cLp.leftMargin = dp(8);
        quickRow.addView(countTxt, cLp);
        root.addView(quickRow, qrLp);

        CheckBox normCb = new CheckBox(activity);
        normCb.setText(tr("Normalen & Tangenten neu berechnen (empfohlen)",
                "Recalculate normals & tangents (recommended)"));
        normCb.setTextColor(COL_TEXT_PRIMARY);
        normCb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        normCb.setChecked(true);
        root.addView(normCb);

        ScrollView sc = new ScrollView(activity);
        sc.setBackground(boxBg(COL_BG_ITEM, COL_BORDER_SLATE, 6, 1));
        sc.setPadding(dp(6), dp(4), dp(6), dp(4));
        sc.addView(listBox);
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(220));
        scLp.topMargin = dp(6);
        root.addView(sc, scLp);

        rebuildVisibleList.run();

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.END);
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        brLp.topMargin = dp(8);
        Button cancelBtn = makeButton(activity.getString(R.string.se64_cancel), COL_BG_BTN, COL_BORDER_SLATE);
        Button buildBtn = makeButton("BodySlide Build", COL_BG_COOP, 0xFF66C98C);
        btnRow.addView(cancelBtn, wrapLp(0));
        btnRow.addView(buildBtn, wrapLp(6));
        root.addView(btnRow, brLp);

        AlertDialog dlg = new AlertDialog.Builder(activity).setView(root).create();
        cancelBtn.setOnClickListener(v -> dlg.dismiss());
        buildBtn.setOnClickListener(v -> {
            List<Se64BodySlideBuilder.SliderSetDef> chosen = new ArrayList<>();
            for (int i = 0; i < totalSets; i++) {
                if (selected[i]) chosen.add(scan.sliderSets.get(i));
            }
            if (chosen.isEmpty()) {
                host.onStatus(tr("Keine SliderSets zum Bauen ausgew\u00E4hlt.", "No SliderSets selected to build."), COL_WARN);
                return;
            }
            int pp = presetSpinner.getSelectedItemPosition();
            Se64BodySlideBuilder.SliderPreset chosenPreset = (pp >= 0 && pp < scan.presets.size())
                    ? scan.presets.get(pp) : scan.presets.get(0);
            Se64BodySlideBuilder.BuildOptions opts = new Se64BodySlideBuilder.BuildOptions();
            opts.preset = chosenPreset;
            opts.selectedSets.addAll(chosen);
            opts.recalcNormals = normCb.isChecked();
            opts.progressCb = (done, tot, label) -> mainHandler.post(() ->
                    host.onStatus(String.format(Locale.US,
                            "BodySlide %d/%d: %s...", done + 1, tot, label), COL_TEXT_GOLD));
            dlg.dismiss();
            busy = true;
            new Thread(() -> {
                try {
                    final Se64BodySlideBuilder.BuildResult bres =
                            Se64BodySlideBuilder.buildIntoManagedMod(runDir, state, scan, opts);
                    mainHandler.post(() -> {
                        busy = false;
                        recomputePlansAndRender();
                        if (!bres.error.isEmpty()) {
                            host.onStatus(tr("BodySlide Fehler: ", "BodySlide error: ") + bres.error, COL_ERR);
                            return;
                        }
                        host.onStatus(String.format(Locale.US,
                                "BodySlide OK (%s): %d Sets \u2192 %d NIFs (%d Shapes, %d Zaps) deployed!",
                                chosenPreset.name, bres.setsBuilt, bres.nifFilesWritten,
                                bres.shapesMorphed, bres.shapesZapped), COL_OK);
                    });
                } catch (Exception e) {
                    mainHandler.post(() -> {
                        busy = false;
                        recomputePlansAndRender();
                        host.onStatus(tr("BodySlide Fehler: ", "BodySlide error: ") + e.getMessage(), COL_ERR);
                    });
                }
            }, "se64-bodyslide-build").start();
        });
        dlg.show();
    }

    private void openFnisDialog() {
        if (busy) return;
        busy = true;
        host.onStatus(tr("Scanne FNIS-Animationen & Skelette...", "Scanning FNIS animations & skeletons..."), COL_TEXT_GOLD);
        new Thread(() -> {
            final Se64FnisGenerator.WorkspaceScan scan = Se64FnisGenerator.scanWorkspace(runDir, state);
            mainHandler.post(() -> {
                busy = false;
                if (scan.fnisMods.isEmpty() && scan.aaMods.isEmpty()) {
                    host.onStatus(tr("Keine FNIS-Listen (FNIS_*_List.txt) gefunden.",
                            "No FNIS lists (FNIS_*_List.txt) found."), COL_WARN);
                    new AlertDialog.Builder(activity)
                            .setTitle("In-App FNIS Behavior Generator")
                            .setMessage(tr(
                                    "Keine aktivierten FNIS-Mods gefunden. Bitte zuerst FNIS-Mods (z. B. FNIS Behavior SE, XP32/XPMSE) importieren und aktivieren.",
                                    "No enabled FNIS mods found. Please import and enable FNIS mods (e.g. FNIS Behavior SE, XP32/XPMSE) first."))
                            .setPositiveButton("OK", null)
                            .show();
                    return;
                }
                host.onStatus(String.format(Locale.US,
                        tr("FNIS bereit: %d Mods, %d Custom-Anims, %d AA-Sets, Skelett=%d Bones.",
                           "FNIS ready: %d mods, %d custom anims, %d AA sets, skeleton=%d bones."),
                        scan.fnisMods.size(), scan.totalCustomAnimations, scan.totalAaAnimations,
                        scan.detectedBoneCount), COL_OK);
                showFnisGeneratorDialog(scan);
            });
        }, "se64-fnis-scan").start();
    }

    private void showFnisGeneratorDialog(final Se64FnisGenerator.WorkspaceScan scan) {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COL_BG_CARD);
        root.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView title = new TextView(activity);
        title.setText(tr("In-App FNIS Behavior Generator (ohne Windows-PC)",
                "In-App FNIS Behavior Generator (no Windows PC)"));
        title.setTextColor(COL_TEXT_GOLD);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        root.addView(title);

        TextView sub = new TextView(activity);
        sub.setText(String.format(Locale.US,
                tr("%d FNIS-Mods \u00B7 %d Custom-Animationen \u00B7 %d Alternate-Sets \u00B7 Skelett: %d Bones%s",
                   "%d FNIS mods \u00B7 %d custom animations \u00B7 %d alternate sets \u00B7 skeleton: %d bones%s"),
                scan.fnisMods.size(), scan.totalCustomAnimations, scan.totalAaAnimations,
                scan.detectedBoneCount,
                scan.hasFnisBase ? "" : (scan.hasBsaFallback
                        ? tr(" (BSA-Basis)", " (BSA base)")
                        : tr(" (Basis fehlt!)", " (base missing!)"))));
        sub.setTextColor(COL_TEXT_MUTED);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        root.addView(sub);

        StringBuilder listSb = new StringBuilder();
        for (Se64FnisGenerator.FnisModDef fm : scan.fnisMods) {
            listSb.append("\u2022 ").append(fm.modName);
            if (!fm.version.isEmpty()) listSb.append(" (").append(fm.version).append(")");
            listSb.append(": ").append(fm.entries.size()).append(" Anims");
            if (fm.aaMod != null && !fm.aaMod.groupCounts.isEmpty()) {
                listSb.append(", ").append(fm.aaMod.groupCounts.size()).append(tr(" AA-Gruppen", " AA groups"));
            }
            if (fm.le32ClipCount > 0) {
                listSb.append(" [").append(fm.le32ClipCount).append(" LE-HKX]");
            }
            listSb.append("\n");
        }
        TextView modsTv = new TextView(activity);
        modsTv.setText(listSb.toString().trim());
        modsTv.setTextColor(COL_TEXT_PRIMARY);
        modsTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        ScrollView sv = new ScrollView(activity);
        sv.setBackground(boxBg(COL_BG_ITEM, COL_BORDER_SLATE, 6, 1));
        sv.setPadding(dp(8), dp(6), dp(8), dp(6));
        sv.addView(modsTv);
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(130));
        svLp.topMargin = dp(8);
        root.addView(sv, svLp);

        CheckBox skelCb = new CheckBox(activity);
        skelCb.setText(de
                ? ("SKELETON Arm Fix (XPMSE/TBBP-Knochen auf " + Math.max(99, scan.detectedBoneCount) + " erweitern)")
                : ("SKELETON Arm Fix (expand XPMSE/TBBP bones to " + Math.max(99, scan.detectedBoneCount) + ")"));
        skelCb.setTextColor(COL_TEXT_PRIMARY);
        skelCb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        skelCb.setChecked(scan.detectedBoneCount > 99);
        root.addView(skelCb);

        CheckBox aaCb = new CheckBox(activity);
        aaCb.setText("Alternate Animations (XPMSE AA-Behaviors + FNIS_aa2.pex)");
        aaCb.setTextColor(COL_TEXT_PRIMARY);
        aaCb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        aaCb.setChecked(!scan.aaMods.isEmpty());
        root.addView(aaCb);

        CheckBox mdCb = new CheckBox(activity);
        mdCb.setText(tr("Motion Data (-md Root-Motion in animationdatasinglefile.txt)",
                "Motion Data (-md root motion in animationdatasinglefile.txt)"));
        mdCb.setTextColor(COL_TEXT_PRIMARY);
        mdCb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mdCb.setChecked(true);
        root.addView(mdCb);

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.END);
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        brLp.topMargin = dp(8);
        Button cancelBtn = makeButton(activity.getString(R.string.se64_cancel), COL_BG_BTN, COL_BORDER_SLATE);
        Button runBtn = makeButton(tr("FNIS Generieren", "Generate FNIS"), COL_BG_COOP, 0xFF66C98C);
        btnRow.addView(cancelBtn, wrapLp(0));
        btnRow.addView(runBtn, wrapLp(6));
        root.addView(btnRow, brLp);

        AlertDialog dlg = new AlertDialog.Builder(activity).setView(root).create();
        cancelBtn.setOnClickListener(v -> dlg.dismiss());
        runBtn.setOnClickListener(v -> {
            Se64FnisGenerator.GenerateOptions opts = new Se64FnisGenerator.GenerateOptions();
            opts.skeletonArmFix = skelCb.isChecked();
            opts.enableAlternateAnims = aaCb.isChecked();
            opts.includeMotionData = mdCb.isChecked();
            opts.progressCb = (done, tot, label) -> mainHandler.post(() ->
                    host.onStatus(String.format(Locale.US, "FNIS %d/%d: %s", done + 1, tot, label), COL_TEXT_GOLD));
            dlg.dismiss();
            busy = true;
            new Thread(() -> {
                final Se64FnisGenerator.GenerateResult fres =
                        Se64FnisGenerator.generateIntoManagedMod(runDir, state, scan, opts);
                mainHandler.post(() -> {
                    busy = false;
                    nativeTools.invalidateScans();
                    recomputePlansAndRender();
                    if (!fres.error.isEmpty()) {
                        host.onStatus(tr("FNIS Fehler: ", "FNIS error: ") + fres.error, COL_ERR);
                        return;
                    }
                    host.onStatus(String.format(Locale.US,
                            tr("FNIS OK: %d Anims, %d Behaviors, %d Furn-Gruppen, %d OFA, %d -md, Skelett=%d Bones deployed!",
                               "FNIS OK: %d anims, %d behaviors, %d furn groups, %d OFA, %d -md, skeleton=%d bones deployed!"),
                            fres.animationsRegistered, fres.behaviorsWritten, fres.furnitureGroupCount,
                            fres.offsetArmCount, fres.motionEntriesWritten, fres.skeletonBonesApplied), COL_OK);
                });
            }, "se64-fnis-gen").start();
        });
        dlg.show();
    }

    private void openSkseDialog() {
        if (busy) return;
        final Se64ConfigStore.GraphicsConfig cfg = Se64ConfigStore.readGraphics(runDir);
        final File miscBsa = new File(runDir, "Game/Data/Skyrim - Misc.bsa");
        final File storageDir = new File(runDir, "SKSE/Plugins/StorageUtilData");
        final Se64VortexCatalog.ManagedMod existingCore = state.modsById.get(Se64SksePexGenerator.GENERATED_MOD_ID);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF14181F);
        root.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView titleTv = new TextView(activity);
        titleTv.setText("SE64-SKSE64 Native Runtime & .pex Generator");
        titleTv.setTextColor(COL_TEXT_GOLD);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        root.addView(titleTv);

        TextView infoTv = new TextView(activity);
        infoTv.setText(String.format(Locale.US,
                tr("Erzeugt 11 erweiterte Vanilla-.pex (aus Skyrim - Misc.bsa) + 44 Clean-Room SKSE/Plugin-.pex "
                        + "(u. a. SKSE, UI, ConsoleUtil, PapyrusUtil, JContainers, MCM, AddItemMenuSE, "
                        + "CharGen, NiOverride, MuDynamicNormalMap, DynamicHDT, ColorForm, NetImmerse, UCPapyrus, po3_Tweaks, "
                        + "FEC_Utility, PO3_SKSEFunctions, PO3_Events_*) "
                        + "als Managed Mod '%s'.\n\n"
                        + "Status:\n"
                        + "\u2022 Skyrim - Misc.bsa: %s\n"
                        + "\u2022 se64-skse-core: %s\n"
                        + "\u2022 StorageUtilData / JCUser / CharGen / MCM: %s\n"
                        + "\u2022 Native Plugins: SkyUI/MCM, OAR (3.2.1) + PAI + AnimQueueFix, FSMP/HDT-SMP (4.1.1 / DynamicHDT), "
                        + "MPF (1.2.0 / Physiques), Compass Navigation Overhaul (2.2.0), Awww (2.0), "
                        + "RaceMenu (skee64: NiOverride/CharGen/High Heels/XP32), CBPC (1.7.3), Mu Dynamic NormalMap (2.1.13), "
                        + "DBVO 2, SKSE Menu Framework (3.23 + imGui Icons), Prisma UI (1.5.1 WebView) + Physique Wheel, "
                        + "Address Library v2, Engine Fixes TOML, Skyrim Priority, Media Keys Fix, CrashLogger, "
                        + "MCM Helper (1.6.3), JContainers SE (v4.3.2), AddItemMenuSE (1.14), Papyrus Extender (6.5.2), "
                        + "FEC (6.1.3), po3_Tweaks (1.18.0), Ultimate Combat SE (3.5), ConsoleUtil (v4), PapyrusUtil/JsonUtil (v46), "
                        + "MfgFix, Fuz Ro D'Oh",
                   "Generates 11 extended vanilla .pex (from Skyrim - Misc.bsa) + 44 clean-room SKSE/plugin .pex "
                        + "(incl. SKSE, UI, ConsoleUtil, PapyrusUtil, JContainers, MCM, AddItemMenuSE, "
                        + "CharGen, NiOverride, MuDynamicNormalMap, DynamicHDT, ColorForm, NetImmerse, UCPapyrus, po3_Tweaks, "
                        + "FEC_Utility, PO3_SKSEFunctions, PO3_Events_*) "
                        + "as managed mod '%s'.\n\n"
                        + "Status:\n"
                        + "\u2022 Skyrim - Misc.bsa: %s\n"
                        + "\u2022 se64-skse-core: %s\n"
                        + "\u2022 StorageUtilData / JCUser / CharGen / MCM: %s\n"
                        + "\u2022 Native Plugins: SkyUI/MCM, OAR (3.2.1) + PAI + AnimQueueFix, FSMP/HDT-SMP (4.1.1 / DynamicHDT), "
                        + "MPF (1.2.0 / Physiques), Compass Navigation Overhaul (2.2.0), Awww (2.0), "
                        + "RaceMenu (skee64: NiOverride/CharGen/High Heels/XP32), CBPC (1.7.3), Mu Dynamic NormalMap (2.1.13), "
                        + "DBVO 2, SKSE Menu Framework (3.23 + imGui Icons), Prisma UI (1.5.1 WebView) + Physique Wheel, "
                        + "Address Library v2, Engine Fixes TOML, Skyrim Priority, Media Keys Fix, CrashLogger, "
                        + "MCM Helper (1.6.3), JContainers SE (v4.3.2), AddItemMenuSE (1.14), Papyrus Extender (6.5.2), "
                        + "FEC (6.1.3), po3_Tweaks (1.18.0), Ultimate Combat SE (3.5), ConsoleUtil (v4), PapyrusUtil/JsonUtil (v46), "
                        + "MfgFix, Fuz Ro D'Oh"),
                Se64SksePexGenerator.GENERATED_MOD_ID,
                miscBsa.isFile() ? tr("gefunden", "found") : tr("FEHLT unter Game/Data/", "MISSING in Game/Data/"),
                existingCore != null
                        ? existingCore.files.size() + tr(" Dateien aktiv", " files active")
                        : tr("noch nicht generiert", "not generated yet"),
                storageDir.isDirectory() ? tr("bereit", "ready") : tr("wird angelegt", "will be created")));
        infoTv.setTextColor(COL_TEXT_MUTED);
        infoTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        infoLp.topMargin = dp(8);
        root.addView(infoTv, infoLp);

        CheckBox skseCb = new CheckBox(activity);
        skseCb.setText(tr("SE64_SKSE=1 (Native SKSE64-Runtime beim Start aktivieren)",
                "SE64_SKSE=1 (Enable native SKSE64 runtime at startup)"));
        skseCb.setTextColor(COL_TEXT_PRIMARY);
        skseCb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        skseCb.setChecked(cfg.skse);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cbLp.topMargin = dp(10);
        root.addView(skseCb, cbLp);

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.END);
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        brLp.topMargin = dp(12);
        Button cancelBtn = makeButton(tr("Schlie\u00DFen", "Close"), COL_BG_BTN, COL_BORDER_SLATE);
        Button saveToggleBtn = makeButton(tr("Speichern", "Save"), COL_BG_BTN, COL_BORDER_GOLD);
        Button genBtn = makeButton(tr("SKSE64 .pex Generieren", "Generate SKSE64 .pex"), COL_BG_COOP, 0xFF66C98C);
        btnRow.addView(cancelBtn, wrapLp(0));
        btnRow.addView(saveToggleBtn, wrapLp(6));
        btnRow.addView(genBtn, wrapLp(6));
        root.addView(btnRow, brLp);

        AlertDialog dlg = new AlertDialog.Builder(activity).setView(root).create();
        cancelBtn.setOnClickListener(v -> dlg.dismiss());
        saveToggleBtn.setOnClickListener(v -> {
            cfg.skse = skseCb.isChecked();
            try {
                Se64ConfigStore.applyGraphics(runDir, cfg, null);
                dlg.dismiss();
                host.onStatus("SE64_SKSE=" + (cfg.skse ? "1" : "0") + tr(" in se64.env gespeichert.", " saved to se64.env."), COL_OK);
            } catch (IOException ioe) {
                host.onStatus(tr("Fehler beim Speichern von SE64_SKSE: ", "Failed to save SE64_SKSE: ") + ioe.getMessage(), COL_ERR);
            }
        });
        genBtn.setOnClickListener(v -> {
            cfg.skse = skseCb.isChecked();
            try {
                Se64ConfigStore.applyGraphics(runDir, cfg, null);
            } catch (IOException ioe) {
                host.onStatus(tr("Warnung se64.env: ", "Warning se64.env: ") + ioe.getMessage(), COL_WARN);
            }
            dlg.dismiss();
            busy = true;
            host.onStatus(tr("Generiere SE64-SKSE64 .pex-Skripte...", "Generating SE64-SKSE64 .pex scripts..."), COL_TEXT_GOLD);
            new Thread(() -> {
                final Se64SksePexGenerator.GenerateResult sres = Se64SksePexGenerator.generateIntoManagedMod(
                        runDir, state,
                        (done, tot, label) -> mainHandler.post(() ->
                                host.onStatus(String.format(Locale.US, "SKSE64 %d/%d: %s", done + 1, tot, label), COL_TEXT_GOLD)));
                mainHandler.post(() -> {
                    busy = false;
                    nativeTools.invalidateScans();
                    recomputePlansAndRender();
                    if (!sres.error.isEmpty()) {
                        host.onStatus(tr("SKSE64 Fehler: ", "SKSE64 error: ") + sres.error, COL_ERR);
                        return;
                    }
                    host.onStatus(String.format(Locale.US,
                            tr("SKSE64 OK: %d .pex (%d Vanilla erweitert + %d SKSE-Core, %d Native-Fns, SE64_SKSE=%s) deployed!",
                               "SKSE64 OK: %d .pex (%d vanilla extended + %d SKSE-Core, %d native fns, SE64_SKSE=%s) deployed!"),
                            sres.scriptsWritten, sres.vanillaExtendedCount, sres.skseGeneratedCount,
                            sres.nativeFunctionsDeclared, cfg.skse ? "1" : "0"), COL_OK);
                });
            }, "se64-skse-gen").start();
        });
        dlg.show();
    }

    private void runSwitchProfileAsync(final String targetId) {
        if (busy) {
            bindHeaderAndBanners();
            return;
        }
        busy = true;
        host.onStatus(tr("Wechsle Mod-Profil & deploye...", "Switching mod profile & deploying..."), COL_TEXT_GOLD);
        new Thread(() -> {
            try {
                final Se64VortexCatalog.DeployResult dr =
                        Se64VortexCatalog.switchProfile(runDir, state, targetId, null);
                mainHandler.post(() -> {
                    busy = false;
                    nativeTools.invalidateScans();
                    recomputePlansAndRender();
                    if (!dr.error.isEmpty()) {
                        host.onStatus(dr.error, COL_ERR);
                    } else {
                        host.onStatus(tr("Profil gewechselt -> ", "Switched profile -> ") + state.activeProfile().name
                                + " (" + dr.totalDeployedFiles + tr(" Dateien).", " files)."), COL_OK);
                    }
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    busy = false;
                    nativeTools.invalidateScans();
                    recomputePlansAndRender();
                    host.onStatus(tr("Profilwechsel fehlgeschlagen: ", "Profile switch failed: ") + e.getMessage(), COL_ERR);
                });
            }
        }, "se64-profile-switch").start();
    }

    private void showPluginGroupDialog(final Se64VortexCatalog.PluginPref pref) {
        final Se64VortexCatalog.PluginGroup[] groups = Se64VortexCatalog.PluginGroup.values();
        String[] labels = new String[groups.length];
        for (int i = 0; i < groups.length; i++) labels[i] = groups[i].label(de);
        new AlertDialog.Builder(activity)
                .setTitle(tr("LOOT-Gruppe f\u00FCr ", "LOOT Group for ") + pref.filename)
                .setSingleChoiceItems(labels, pref.group.ordinal(), (d, which) -> {
                    pref.group = groups[which];
                    saveQuiet();
                    recomputePlansAndRender();
                    d.dismiss();
                })
                .setNegativeButton(activity.getString(R.string.se64_cancel), null)
                .show();
    }

    private void showConflictFilesDialog(
            String nameA, String nameB, Se64VortexCatalog.ConflictPair cp) {
        StringBuilder sb = new StringBuilder();
        String winnerName = cp.winnerModId.equals(cp.modAId) ? nameA : nameB;
        sb.append(tr("Gewinner: ", "Winner: ")).append(winnerName).append("\n\n");
        int max = Math.min(80, cp.files.size());
        for (int i = 0; i < max; i++) {
            sb.append("\u2022 ").append(cp.files.get(i)).append('\n');
        }
        if (cp.files.size() > max) {
            sb.append(tr("\n... und ", "\n... and ")).append(cp.files.size() - max)
              .append(tr(" weitere Dateien.", " more files."));
        }
        new AlertDialog.Builder(activity)
                .setTitle(nameA + " vs. " + nameB)
                .setMessage(sb.toString())
                .setPositiveButton("OK", null)
                .show();
    }

    private void showModDetailDialog(final Se64VortexCatalog.ManagedMod m) {
        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(10), dp(14), dp(6));

        final EditText nameEd = makeDialogEdit(m.name, tr("Mod-Name", "Mod Name"));
        final EditText verEd = makeDialogEdit(m.version, "Version");
        final EditText notesEd = makeDialogEdit(m.notes, tr("Notizen", "Notes"));

        final Spinner catSp = makeSpinner();
        final Se64VortexCatalog.ModCategory[] cats = Se64VortexCatalog.ModCategory.values();
        List<String> catNames = new ArrayList<>();
        for (Se64VortexCatalog.ModCategory c : cats) catNames.add(c.label(de));
        setSpinnerItems(catSp, catNames);
        catSp.setSelection(m.category.ordinal());

        StringBuilder filesPreview = new StringBuilder();
        filesPreview.append("ID: ").append(m.id)
                .append(tr("  |  Quelle: ", "  |  Source: ")).append(m.sourceArchive)
                .append(tr("\nDateien (", "\nFiles (")).append(m.files.size()).append(", ")
                .append(formatBytes(m.totalBytes)).append("):\n");
        int maxF = Math.min(40, m.files.size());
        for (int i = 0; i < maxF; i++) {
            filesPreview.append("  \u2022 ").append(m.files.get(i).relPath).append('\n');
        }
        if (m.files.size() > maxF) {
            filesPreview.append("  ... +").append(m.files.size() - maxF).append(tr(" weitere\n", " more\n"));
        }
        TextView infoTv = new TextView(activity);
        infoTv.setText(filesPreview.toString());
        infoTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        infoTv.setPadding(0, dp(8), 0, 0);

        ScrollView sv = new ScrollView(activity);
        LinearLayout inner = new LinearLayout(activity);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.addView(nameEd);
        inner.addView(verEd);
        inner.addView(catSp);
        inner.addView(notesEd);
        inner.addView(infoTv);
        sv.addView(inner);
        col.addView(sv);

        AlertDialog.Builder b = new AlertDialog.Builder(activity)
                .setTitle(m.name)
                .setView(col)
                .setPositiveButton(tr("Speichern", "Save"), (d, w) -> {
                    String n = nameEd.getText().toString().trim();
                    if (!n.isEmpty()) m.name = n;
                    m.version = verEd.getText().toString().trim();
                    m.notes = notesEd.getText().toString().trim();
                    m.category = cats[catSp.getSelectedItemPosition()];
                    saveQuiet();
                    recomputePlansAndRender();
                })
                .setNegativeButton(tr("Schlie\u00DFen", "Close"), null);

        if (!m.nexusId.isEmpty()) {
            final int parsedId = Se64NexusModsClient.parseModId(m.nexusId);
            b.setNeutralButton("\u2605 Nexus #" + m.nexusId, (d, w) -> {
                if (parsedId > 0) {
                    openNexusModId(parsedId);
                } else {
                    openNexusModsDialog();
                }
            });
        }
        b.show();
    }

    private void showProfileManagerDialog() {
        final Se64VortexCatalog.ModProfile cur = state.activeProfile();
        String[] actions = {
            tr("Neues leeres Profil erstellen...", "Create new empty profile..."),
            tr("Aktives Profil duplizieren...", "Duplicate active profile..."),
            tr("Aktives Profil umbenennen...", "Rename active profile..."),
            tr("Aktives Profil l\u00F6schen", "Delete active profile")
        };
        new AlertDialog.Builder(activity)
                .setTitle(tr("Profile verwalten (Aktiv: ", "Manage Profiles (Active: ") + cur.name + ")")
                .setItems(actions, (d, which) -> {
                    if (which == 0 || which == 1) {
                        promptProfileName(which == 1
                                        ? (cur.name + tr(" Kopie", " Copy"))
                                        : tr("Neues Profil", "New Profile"),
                                which == 0
                                        ? tr("Neues leeres Profil", "New Empty Profile")
                                        : tr("Profil duplizieren", "Duplicate Profile"),
                                newName -> {
                                    Se64VortexCatalog.ModProfile np =
                                            Se64VortexCatalog.createProfile(state, newName, which == 1);
                                    runSwitchProfileAsync(np.id);
                                });
                    } else if (which == 2) {
                        promptProfileName(cur.name, tr("Profil umbenennen", "Rename Profile"), newName -> {
                            Se64VortexCatalog.renameProfile(state, cur.id, newName);
                            saveQuiet();
                            bindHeaderAndBanners();
                        });
                    } else if (which == 3) {
                        try {
                            Se64VortexCatalog.DeployResult dr =
                                    Se64VortexCatalog.deleteProfile(runDir, state, cur.id, null);
                            recomputePlansAndRender();
                            host.onStatus(dr.error.isEmpty() ? tr("Profil gel\u00F6scht.", "Profile deleted.") : dr.error,
                                    dr.error.isEmpty() ? COL_OK : COL_WARN);
                        } catch (IOException e) {
                            host.onStatus(tr("Fehler: ", "Error: ") + e.getMessage(), COL_ERR);
                        }
                    }
                })
                .show();
    }

    private interface NameCb {
        void onName(String name);
    }

    private void promptProfileName(String prefill, String title, final NameCb cb) {
        final EditText ed = new EditText(activity);
        ed.setText(prefill);
        ed.setSingleLine(true);
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(ed)
                .setPositiveButton("OK", (d, w) -> {
                    String s = ed.getText().toString().trim();
                    if (!s.isEmpty()) cb.onName(s);
                })
                .setNegativeButton(activity.getString(R.string.se64_cancel), null)
                .show();
    }

    private void confirmUninstallMod(final Se64VortexCatalog.ManagedMod m) {
        new AlertDialog.Builder(activity)
                .setTitle(tr("Mod deinstallieren?", "Uninstall Mod?"))
                .setMessage(de
                        ? ("\"" + m.name + "\" (" + m.files.size()
                            + " Dateien) aus Staging & Mods/ entfernen? Konflikt-Dateien niedrigerer Mods werden automatisch wiederhergestellt.")
                        : ("Remove \"" + m.name + "\" (" + m.files.size()
                            + " files) from Staging & Mods/? Conflicting files from lower-priority mods will be restored automatically."))
                .setPositiveButton(tr("Deinstallieren", "Uninstall"), (d, w) -> {
                    try {
                        Se64VortexCatalog.uninstallMod(runDir, state, m.id);
                        nativeTools.invalidateScans();
                        recomputePlansAndRender();
                        host.onStatus(m.name + tr(" deinstalliert.", " uninstalled."), COL_OK);
                    } catch (IOException e) {
                        host.onStatus(tr("Deinstallieren fehlgeschlagen: ", "Uninstall failed: ") + e.getMessage(), COL_ERR);
                    }
                })
                .setNegativeButton(activity.getString(R.string.se64_cancel), null)
                .show();
    }

    /* ==================== Helpers ==================== */

    private boolean matchesSearch(Se64VortexCatalog.ManagedMod m) {
        if (m.name.toLowerCase(Locale.ROOT).contains(searchQuery)) return true;
        if (m.category.label(de).toLowerCase(Locale.ROOT).contains(searchQuery)) return true;
        if (!m.nexusId.isEmpty() && m.nexusId.contains(searchQuery)) return true;
        for (String p : m.pluginFiles) {
            if (p.toLowerCase(Locale.ROOT).contains(searchQuery)) return true;
        }
        return false;
    }

    private static boolean hasActionableModWarning(Se64VortexCatalog.ManagedMod m) {
        if (m == null) return false;
        if (!m.invalidPlugins.isEmpty() || !m.nonAsciiPaths.isEmpty()) return true;
        for (String d : m.skseDlls) {
            if (!Se64ModpackAudit.isNativelySupportedSkseDll(d)) return true;
        }
        if (m.hasWindowsExe) {
            String mLow = m.name.toLowerCase(Locale.ROOT);
            boolean knownTool = m.hasFnisList || m.isBodySlideSourceOnly
                    || mLow.contains("fnis") || mLow.contains("bodyslide");
            if (!knownTool) return true;
        }
        return false;
    }

    private int countModWarnings() {
        int n = 0;
        for (Se64VortexCatalog.ManagedMod m : state.modsById.values()) {
            if (hasActionableModWarning(m)) n++;
        }
        return n;
    }

    private void saveQuiet() {
        try { Se64VortexCatalog.save(runDir, state); } catch (IOException ignore) {}
    }

    private void addEmptyHint(String msg) {
        TextView tv = new TextView(activity);
        tv.setText(msg);
        tv.setTextColor(COL_TEXT_MUTED);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setPadding(dp(10), dp(14), dp(10), dp(14));
        listContainer.addView(tv);
    }

    private void addListRow(View v, boolean topGap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (topGap) lp.topMargin = dp(5);
        listContainer.addView(v, lp);
    }

    private static String formatBytes(long b) {
        if (b >= 1024L * 1024L) return String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0));
        return Math.max(1L, b / 1024L) + " KB";
    }

    private static String sanitizeTempName(String n) {
        return n.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private static void deleteDirSafe(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] list = f.listFiles();
            if (list != null) {
                for (File c : list) deleteDirSafe(c);
            }
        }
        f.delete();
    }

    private EditText makeDialogEdit(String val, String hint) {
        EditText ed = new EditText(activity);
        ed.setText(val);
        ed.setHint(hint);
        ed.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        return ed;
    }

    private Spinner makeSpinner() {
        Spinner sp = new Spinner(activity);
        sp.setBackground(focusableBg(COL_BG_ITEM, COL_BORDER_SLATE, 6));
        sp.setPadding(dp(8), dp(2), dp(8), dp(2));
        sp.setMinimumHeight(dp(36));
        sp.setFocusable(true);
        return sp;
    }

    private void setSpinnerItems(Spinner sp, List<String> items) {
        ArrayAdapter<String> ad = new ArrayAdapter<String>(activity, android.R.layout.simple_spinner_item, items) {
            @Override public View getView(int pos, View convert, ViewGroup parent) {
                TextView tv = (TextView) super.getView(pos, convert, parent);
                tv.setTextColor(COL_TEXT_PRIMARY);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                tv.setSingleLine(true);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                return tv;
            }
            @Override public View getDropDownView(int pos, View convert, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(pos, convert, parent);
                tv.setTextColor(COL_TEXT_PRIMARY);
                tv.setBackgroundColor(COL_BG_CARD);
                tv.setPadding(dp(12), dp(10), dp(12), dp(10));
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                return tv;
            }
        };
        sp.setAdapter(ad);
    }

    private Button makeButton(String label, int fill, int border) {
        Button b = new Button(activity);
        b.setText(label);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setTextColor(COL_TEXT_PRIMARY);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        b.setBackground(focusableBg(fill, border, 6));
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        b.setMinimumHeight(dp(35));
        b.setMinHeight(dp(35));
        b.setFocusable(true);
        return b;
    }

    private Button makeSmallIconBtn(String sym, boolean enabled) {
        Button b = new Button(activity);
        b.setText(sym);
        b.setAllCaps(false);
        b.setEnabled(enabled);
        b.setTextColor(enabled ? COL_TEXT_PRIMARY : 0xFF556070);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        b.setBackground(focusableBg(COL_BG_BTN, COL_BORDER_SLATE, 6));
        b.setPadding(dp(6), dp(2), dp(6), dp(2));
        b.setMinimumWidth(dp(34));
        b.setMinWidth(dp(34));
        b.setMinimumHeight(dp(34));
        b.setMinHeight(dp(34));
        b.setFocusable(enabled);
        return b;
    }

    private LinearLayout.LayoutParams wrapLp(int leftDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (leftDp > 0) lp.leftMargin = dp(leftDp);
        return lp;
    }

    private android.graphics.drawable.Drawable boxBg(int fill, int border, int radiusDp, int strokeDp) {
        return Se64SkyrimTheme.panelBg(density, fill, border, radiusDp >= 8);
    }

    private android.graphics.drawable.Drawable focusableBg(int fill, int border, int radiusDp) {
        if (fill == 0 && border == 0) {
            return Se64SkyrimTheme.buttonBg(density, 0x00000000, 0x28C5A45A, 0x00000000, COL_BORDER_GOLD, false);
        }
        return Se64SkyrimTheme.buttonBg(density, fill,
                fill == COL_BG_GOLD ? Se64SkyrimTheme.BG_PRIMARY_HI : Se64SkyrimTheme.BG_BTN_PRESS,
                border, COL_BORDER_GOLD, fill == COL_BG_GOLD);
    }

    private int dp(int v) {
        return Math.round(v * density);
    }
}

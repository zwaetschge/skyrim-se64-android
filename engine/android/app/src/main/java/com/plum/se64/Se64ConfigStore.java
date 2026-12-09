package com.plum.se64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java configuration store for the SE64 Startup Launcher & Options Menu
 * (zero {@code android.*} dependencies so every contract runs directly on HOST JDK).
 *
 * <p>Manages:
 * <ul>
 *   <li>Exact {@code 1859}-byte {@code source-file.default}, {@code source-file.bin}, and
 *       profile {@code Skyrim.INI} language + voiceover patching ({@code sLanguage} +
 *       {@code Skyrim - Voices_<cc>0.bsa}).</li>
 *   <li>Strict 7-bit ASCII CRLF {@code se64.prefs.ini} quality presets, matching render resolution
 *       ({@code iSize W}/{@code iSize H}), and subtitle flags.</li>
 *   <li>Atomic {@code se64.env} updates preserving unrelated keys, matching {@code SE64_RENDER_RES}
 *       with {@code se64.prefs.ini}, and omitting {@code SE64_PRESENT_FPS_CAP} when uncapped.</li>
 *   <li>Run-dir switches ({@code se64.dseqd0}, {@code se64.shadowcadence}).</li>
 * </ul>
 */
public final class Se64ConfigStore {
    public static final int SOURCE_FILE_BYTES = 1859;

    private static final Pattern LANG_LINE_RE =
            Pattern.compile("^sLanguage=([A-Za-z]+) *\\r$", Pattern.MULTILINE | Pattern.UNIX_LINES);
    private static final Pattern VOICE_BSA_RE =
            Pattern.compile("(?i)Skyrim - Voices_([a-z]{2})0\\.bsa");
    private static final Pattern CC_PLUGIN_RE =
            Pattern.compile("(?i)^cc[a-z]{3}sse\\d{3}[-_].+\\.(esm|esl)$");
    private static final Set<String> FREE_SE_CC_LOWER = new LinkedHashSet<>();
    static {
        FREE_SE_CC_LOWER.add("ccbgssse001-fish.esm");
        FREE_SE_CC_LOWER.add("ccbgssse025-advdsgs.esm");
        FREE_SE_CC_LOWER.add("ccbgssse037-curios.esl");
        FREE_SE_CC_LOWER.add("ccqdrsse001-survivalmode.esl");
    }

    private Se64ConfigStore() {}

    public enum LanguageSpec {
        GERMAN("GERMAN", "Deutsch", "de"),
        ENGLISH("ENGLISH", "English", "en"),
        FRENCH("FRENCH", "Fran\u00E7ais", "fr"),
        SPANISH("SPANISH", "Espa\u00F1ol", "es"),
        ITALIAN("ITALIAN", "Italiano", "it"),
        POLISH("POLISH", "Polski", "pl"),
        RUSSIAN("RUSSIAN", "Russisch", "ru");

        public final String iniValue;
        public final String label;
        public final String defaultVoice;

        LanguageSpec(String iniValue, String label, String defaultVoice) {
            this.iniValue = iniValue;
            this.label = label;
            this.defaultVoice = defaultVoice;
        }

        public static LanguageSpec fromIni(String v) {
            if (v != null) {
                String u = v.trim().toUpperCase(Locale.ROOT);
                for (LanguageSpec l : values()) {
                    if (l.iniValue.equals(u)) return l;
                }
            }
            return ENGLISH;
        }
    }

    public enum QualityPreset {
        LOW("low", "Niedrig", "1024px Schatten, kurze Sichtweite, FXAA, max. Akku",
                "Low", "1024px shadows, short draw distance, FXAA, max battery"),
        MEDIUM("medium", "Mittel", "2048px Schatten, TAA, Decals, mittlere Sichtweite",
                "Medium", "2048px shadows, TAA, decals, medium draw distance"),
        HIGH_COOL("high_cool", "Hoch (Cool - 1080p 60 FPS)", "2048px Schatten (3000u), TAA, SAO, Wasserreflexionen - 1080p 60 FPS",
                "High (Cool - 1080p 60 FPS)", "2048px shadows (3000u), TAA, SAO, water reflections - 1080p 60 FPS"),
        HIGH("high", "Hoch", "Original High: volle 8000u Schatten, 4 Fokus-Splits, IBLF",
                "High", "Original High: full 8000u shadows, 4 cascade splits, IBLF"),
        ULTRA("ultra", "Ultra", "4096px Schatten, 64-Bit HDR-Targets, maximale Sichtweite",
                "Ultra", "4096px shadows, 64-bit HDR targets, maximum draw distance");

        public final String id;
        public final String label;
        public final String summary;
        public final String labelEn;
        public final String summaryEn;

        QualityPreset(String id, String label, String summary, String labelEn, String summaryEn) {
            this.id = id;
            this.label = label;
            this.summary = summary;
            this.labelEn = labelEn;
            this.summaryEn = summaryEn;
        }

        public String label(boolean de) { return de ? label : labelEn; }
        public String summary(boolean de) { return de ? summary : summaryEn; }

        public static QualityPreset fromId(String id) {
            if (id != null) {
                for (QualityPreset q : values()) {
                    if (q.id.equals(id)) return q;
                }
            }
            return HIGH_COOL;
        }
    }

    public enum AspectRatio {
        ASPECT_16_9("16:9", 1920, 1080, "16:9", "16:9"),
        ASPECT_16_10("16:10", 1600, 1000, "16:10", "16:10"),
        ASPECT_4_3("4:3", 1440, 1080, "4:3 (Fold)", "4:3 (Fold)");

        public final String id;
        public final int baseWidth;
        public final int baseHeight;
        public final String label;
        public final String labelEn;

        AspectRatio(String id, int baseWidth, int baseHeight, String label, String labelEn) {
            this.id = id;
            this.baseWidth = baseWidth;
            this.baseHeight = baseHeight;
            this.label = label;
            this.labelEn = labelEn;
        }

        public String label(boolean de) { return de ? label : labelEn; }
        public String baseWxh() { return baseWidth + "x" + baseHeight; }

        public static AspectRatio fromSize(int w, int h) {
            if (w <= 0 || h <= 0) return ASPECT_16_9;
            float r = (float) w / (float) h;
            if (r < 1.47f) return ASPECT_4_3;
            if (r < 1.69f) return ASPECT_16_10;
            return ASPECT_16_9;
        }
    }

    public enum FovPreset {
        AUTO("auto", "Auto", "Auto", 0.0, 0.0),
        FOV_62_71("62_71", "62/71", "62/71", 62.0, 71.0),
        FOV_75_80("75_80", "75/80", "75/80", 75.0, 80.0),
        FOV_85_90("85_90", "85/90", "85/90", 85.0, 90.0),
        FOV_95("95_95", "95\u00B0", "95\u00B0", 95.0, 95.0);

        public final String id;
        public final String label;
        public final String labelEn;
        public final double worldFov;
        public final double firstPersonFov;

        FovPreset(String id, String label, String labelEn, double worldFov, double firstPersonFov) {
            this.id = id;
            this.label = label;
            this.labelEn = labelEn;
            this.worldFov = worldFov;
            this.firstPersonFov = firstPersonFov;
        }

        public String label(boolean de) { return de ? label : labelEn; }

        public static FovPreset fromId(String id) {
            if (id != null) {
                String k = id.trim().toLowerCase(Locale.ROOT);
                for (FovPreset p : values()) {
                    if (p.id.equals(k)) return p;
                }
            }
            return AUTO;
        }
    }

    /** Optional remapping targets for extra handheld buttons (e.g. Retroid M1=BUTTON_C, M2=BUTTON_Z). */
    public enum ExtraButtonAction {
        OFF("off", "Aus", "Off", 0),
        QUICKSAVE("f5", "F5 Quicksave", "F5 Quick Save", 135),
        QUICKLOAD("f9", "F9 Quickload", "F9 Quick Load", 139),
        FAVORITES("q", "Q Favoriten", "Q Favorites", 45),
        WAIT("t", "T Warten", "T Wait", 48),
        SHOUT("z", "Z Schrei", "Z Shout", 54),
        SPRINT("lalt", "L-Alt Sprint / Dodge", "L-Alt Sprint / Dodge", 57),
        LSHIFT("lshift", "L-Shift (Mod-Taste)", "L-Shift (Mod Key)", 59),
        POV("f", "F Kamera", "F Toggle POV", 34),
        AUTORUN("c", "C Auto-Lauf", "C Auto-Run", 31),
        KEY_1("1", "Taste 1 (Favorit 1)", "Key 1 (Hotkey 1)", 8),
        KEY_2("2", "Taste 2 (Favorit 2)", "Key 2 (Hotkey 2)", 9),
        KEY_3("3", "Taste 3 (Favorit 3)", "Key 3 (Hotkey 3)", 10),
        KEY_4("4", "Taste 4 (Favorit 4)", "Key 4 (Hotkey 4)", 11);

        public final String id;
        public final String label;
        public final String labelEn;
        /** Android KeyEvent.KEYCODE_* value injected into SDLActivity.onNativeKeyDown/Up (0 = disabled). */
        public final int androidKeyCode;

        ExtraButtonAction(String id, String label, String labelEn, int androidKeyCode) {
            this.id = id;
            this.label = label;
            this.labelEn = labelEn;
            this.androidKeyCode = androidKeyCode;
        }

        public String label(boolean de) { return de ? label : labelEn; }

        public static ExtraButtonAction fromId(String id) {
            if (id != null) {
                String k = id.trim().toLowerCase(Locale.ROOT);
                for (ExtraButtonAction a : values()) {
                    if (a.id.equals(k)) return a;
                }
            }
            return OFF;
        }
    }

    public enum ResolutionPreset {
        RES_720P(1280, 720, "1280x720 (HD, max. Performance)"),
        RES_810P(1440, 810, "1440x810 (75% + FSR 1.0)"),
        RES_864P(1536, 864, "1536x864 (80% + FSR 1.0)"),
        RES_1080P(1920, 1080, "1920x1080 (Full HD Nativ - Empfohlen)"),
        RES_1000P_16_10(1600, 1000, "1600x1000 (16:10 Nativ)"),
        RES_1080P_4_3(1440, 1080, "1440x1080 (4:3 Z Fold Nativ)");

        public final int width;
        public final int height;
        public final String label;

        ResolutionPreset(int width, int height, String label) {
            this.width = width;
            this.height = height;
            this.label = label;
        }

        public String wxh() {
            return width + "x" + height;
        }

        public static ResolutionPreset fromSize(int w, int h) {
            for (ResolutionPreset r : values()) {
                if (r.width == w && r.height == h) return r;
            }
            AspectRatio ar = AspectRatio.fromSize(w, h);
            if (ar == AspectRatio.ASPECT_4_3) return RES_1080P_4_3;
            if (ar == AspectRatio.ASPECT_16_10) return RES_1000P_16_10;
            if (w <= 1280) return RES_720P;
            if (w <= 1440) return RES_810P;
            if (w < 1920) return RES_864P;
            return RES_1080P;
        }
    }

    public static final class LanguageState {
        public LanguageSpec textLang = LanguageSpec.ENGLISH;
        public String voiceCode = "en";
        public boolean iniFound;
    }

    public static final class GraphicsConfig {
        public QualityPreset quality = QualityPreset.HIGH_COOL;
        public AspectRatio aspectRatio = AspectRatio.ASPECT_16_9;
        public FovPreset fovPreset = FovPreset.AUTO;
        public ResolutionPreset resolution = ResolutionPreset.RES_1080P;
        /** Fine-grained render scale percent: 50..100 in 5% steps (default 100 = native for chosen aspect ratio). */
        public int renderScalePct = 100;
        public boolean fsrEnabled = false;
        public String fsrSharp = "0.2";
        /** Zero-FPS-cost Cinematic Color Grading: 0=Off, 1=Natural, 2=Cinematic, 3=Vivid. */
        public int colorGrade = 0;
        public int fpsCap = 60; /* 30, 40, 60, or 0 (uncapped) */
        public int displayHz = 120;
        public boolean thermalStepdown = true;
        public boolean perfBoost = true;
        public boolean fix1pHands = true;
        public boolean shadowCadence = false;
        public boolean engFixes = true;
        public boolean ctdFixes = true;
        public boolean skse = true;
        public boolean dialogueSubtitles = false;
        public boolean generalSubtitles = false;

        public AspectRatio effectiveAspectRatio() {
            return aspectRatio != null ? aspectRatio : AspectRatio.ASPECT_16_9;
        }

        public FovPreset effectiveFovPreset() {
            return fovPreset != null ? fovPreset : FovPreset.AUTO;
        }

        public int effectiveScalePct() {
            int p = renderScalePct;
            if (p < 50 || p > 100) {
                if (resolution == ResolutionPreset.RES_1080P
                        || resolution == ResolutionPreset.RES_1000P_16_10
                        || resolution == ResolutionPreset.RES_1080P_4_3) return 100;
                if (resolution == ResolutionPreset.RES_864P) return 80;
                if (resolution == ResolutionPreset.RES_810P) return 75;
                return 65;
            }
            return ((p + 2) / 5) * 5;
        }

        public int renderWidth() {
            return scaleWidth(effectiveAspectRatio(), effectiveScalePct());
        }

        public int renderHeight() {
            return scaleHeight(effectiveAspectRatio(), effectiveScalePct());
        }

        public String renderWxh() {
            return renderWidth() + "x" + renderHeight();
        }

        public String outputWxh() {
            return effectiveAspectRatio().baseWxh();
        }
    }

    /** 16:9 render width for scale percentage (50..100 in 5% steps, even/16-friendly). */
    public static int scaleWidth(int pct) {
        return scaleWidth(AspectRatio.ASPECT_16_9, pct);
    }

    /** Aspect-aware render width for scale percentage (50..100 in 5% steps, 8/16-aligned). */
    public static int scaleWidth(AspectRatio ar, int pct) {
        int clamped = Math.max(50, Math.min(100, ((pct + 2) / 5) * 5));
        AspectRatio a = ar != null ? ar : AspectRatio.ASPECT_16_9;
        if (a == AspectRatio.ASPECT_4_3) {
            switch (clamped) {
                case 50: return 720;
                case 55: return 792;
                case 60: return 864;
                case 65: return 936;
                case 70: return 1008;
                case 75: return 1080;
                case 80: return 1152;
                case 85: return 1224;
                case 90: return 1296;
                case 95: return 1368;
                default: return 1440;
            }
        }
        if (a == AspectRatio.ASPECT_16_10) {
            switch (clamped) {
                case 50: return 800;
                case 55: return 880;
                case 60: return 960;
                case 65: return 1040;
                case 70: return 1120;
                case 75: return 1200;
                case 80: return 1280;
                case 85: return 1360;
                case 90: return 1440;
                case 95: return 1520;
                default: return 1600;
            }
        }
        switch (clamped) {
            case 50: return 960;
            case 55: return 1056;
            case 60: return 1152;
            case 65: return 1248;
            case 70: return 1344;
            case 75: return 1440;
            case 80: return 1536;
            case 85: return 1632;
            case 90: return 1728;
            case 95: return 1824;
            default: return 1920;
        }
    }

    /** 16:9 render height for scale percentage (50..100 in 5% steps, even). */
    public static int scaleHeight(int pct) {
        return scaleHeight(AspectRatio.ASPECT_16_9, pct);
    }

    /** Aspect-aware render height for scale percentage (50..100 in 5% steps, even). */
    public static int scaleHeight(AspectRatio ar, int pct) {
        int clamped = Math.max(50, Math.min(100, ((pct + 2) / 5) * 5));
        AspectRatio a = ar != null ? ar : AspectRatio.ASPECT_16_9;
        if (a == AspectRatio.ASPECT_16_10) {
            switch (clamped) {
                case 50: return 500;
                case 55: return 550;
                case 60: return 600;
                case 65: return 650;
                case 70: return 700;
                case 75: return 750;
                case 80: return 800;
                case 85: return 850;
                case 90: return 900;
                case 95: return 950;
                default: return 1000;
            }
        }
        switch (clamped) {
            case 50: return 540;
            case 55: return 594;
            case 60: return 648;
            case 65: return 702;
            case 70: return 756;
            case 75: return 810;
            case 80: return 864;
            case 85: return 918;
            case 90: return 972;
            case 95: return 1026;
            default: return 1080;
        }
    }

    public static int scalePctFromWidth(int w) {
        return scalePctFromWidth(AspectRatio.ASPECT_16_9, w);
    }

    public static int scalePctFromWidth(AspectRatio ar, int w) {
        if (w <= 0) return 80;
        float baseW = ar != null ? (float) ar.baseWidth : 1920f;
        int pct = Math.round((w * 100f) / baseW);
        pct = ((pct + 2) / 5) * 5;
        return Math.max(50, Math.min(100, pct));
    }

    public enum TouchMode {
        AUTO("auto", "Automatisch (aus bei Gamepad)", "Auto (hide with gamepad)"),
        ON("on", "Immer an", "Always on"),
        OFF("off", "Aus", "Off");

        public final String id;
        public final String label;
        public final String labelEn;

        TouchMode(String id, String label, String labelEn) {
            this.id = id;
            this.label = label;
            this.labelEn = labelEn;
        }

        public String label(boolean de) { return de ? label : labelEn; }

        public static TouchMode fromId(String id) {
            if (id != null) {
                String k = id.trim().toLowerCase(Locale.ROOT);
                for (TouchMode m : values()) {
                    if (m.id.equals(k)) return m;
                }
            }
            return AUTO;
        }
    }

    public enum VoiceMode {
        OFF("off", "Aus", "Off"),
        VAD("vad", "Sprachaktiviert", "Voice Activated"),
        PTT("ptt", "Push-to-Talk", "Push-to-Talk");

        public final String id;
        public final String label;
        public final String labelEn;

        VoiceMode(String id, String label, String labelEn) {
            this.id = id;
            this.label = label;
            this.labelEn = labelEn;
        }

        public String label(boolean de) { return de ? label : labelEn; }

        public static VoiceMode fromId(String id) {
            if (id != null) {
                String k = id.trim().toLowerCase(Locale.ROOT);
                for (VoiceMode m : values()) {
                    if (m.id.equals(k)) return m;
                }
            }
            return VAD;
        }
    }

    public static final class UiConfig {
        public TouchMode touchMode = TouchMode.AUTO;
        public int touchOpacity = 55; /* 25..95 percent */
        public boolean touchContextAdaptive = true;
        public boolean menuHandleAutoHide = true;
        /** Wave 25: Native Skyrim HUD notifications, crosshair names & MessageBoxMenu instead of floating Android pills. */
        public boolean coopNativeUiMode = true;
        public VoiceMode voiceMode = VoiceMode.VAD;
        public int voiceVadThreshold = 18; /* 5..80 percent */
        public int voiceMasterVolume = 100; /* 0..150 percent */
        /** Timed in-world Quicksave interval in minutes (0=Off, 3, 5, 10, 15). */
        public int timedAutosaveMin = 0;
        /** Extra handheld button remaps (M1 = KEYCODE_BUTTON_C, M2 = KEYCODE_BUTTON_Z). */
        public ExtraButtonAction extraButtonC = ExtraButtonAction.OFF;
        public ExtraButtonAction extraButtonZ = ExtraButtonAction.OFF;
    }

    public static final String UI_CONFIG_FILE = "se64.ui.conf";
    public static final String COOP_RECENT_FILE = "se64.coop.recent";

    public static UiConfig readUiConfig(File runDir) {
        UiConfig cfg = new UiConfig();
        if (runDir == null) return cfg;
        Map<String, String> m = readEnvMap(new File(runDir, UI_CONFIG_FILE));
        if (m.containsKey("touch_mode")) {
            cfg.touchMode = TouchMode.fromId(m.get("touch_mode"));
        }
        if (m.containsKey("touch_opacity")) {
            try {
                int v = Integer.parseInt(m.get("touch_opacity").trim());
                cfg.touchOpacity = Math.max(25, Math.min(95, v));
            } catch (NumberFormatException ignore) {}
        }
        if (m.containsKey("touch_adaptive")) {
            cfg.touchContextAdaptive = !"0".equals(m.get("touch_adaptive").trim());
        }
        if (m.containsKey("menu_handle_autohide")) {
            cfg.menuHandleAutoHide = !"0".equals(m.get("menu_handle_autohide").trim());
        }
        if (m.containsKey("coop_native_ui")) {
            cfg.coopNativeUiMode = !"0".equals(m.get("coop_native_ui").trim());
        }
        if (m.containsKey("voice_mode")) {
            cfg.voiceMode = VoiceMode.fromId(m.get("voice_mode"));
        }
        if (m.containsKey("voice_vad_threshold")) {
            try {
                int v = Integer.parseInt(m.get("voice_vad_threshold").trim());
                cfg.voiceVadThreshold = Math.max(5, Math.min(80, v));
            } catch (NumberFormatException ignore) {}
        }
        if (m.containsKey("voice_master_volume")) {
            try {
                int v = Integer.parseInt(m.get("voice_master_volume").trim());
                cfg.voiceMasterVolume = Math.max(0, Math.min(150, v));
            } catch (NumberFormatException ignore) {}
        }
        if (m.containsKey("timed_autosave_min")) {
            try {
                int v = Integer.parseInt(m.get("timed_autosave_min").trim());
                if (v == 0 || v == 3 || v == 5 || v == 10 || v == 15) cfg.timedAutosaveMin = v;
            } catch (NumberFormatException ignore) {}
        }
        if (m.containsKey("extra_btn_c")) {
            cfg.extraButtonC = ExtraButtonAction.fromId(m.get("extra_btn_c"));
        }
        if (m.containsKey("extra_btn_z")) {
            cfg.extraButtonZ = ExtraButtonAction.fromId(m.get("extra_btn_z"));
        }
        return cfg;
    }

    public static void writeUiConfig(File runDir, UiConfig cfg) throws IOException {
        if (runDir == null) throw new IOException("runDir null");
        if (!runDir.isDirectory() && !runDir.mkdirs()) {
            throw new IOException("Kann runDir nicht erstellen: " + runDir);
        }
        TouchMode mode = (cfg != null && cfg.touchMode != null) ? cfg.touchMode : TouchMode.AUTO;
        int op = cfg != null ? Math.max(25, Math.min(95, cfg.touchOpacity)) : 55;
        boolean adaptive = cfg == null || cfg.touchContextAdaptive;
        boolean autoHide = cfg == null || cfg.menuHandleAutoHide;
        boolean coopNativeUi = cfg == null || cfg.coopNativeUiMode;
        VoiceMode vmode = (cfg != null && cfg.voiceMode != null) ? cfg.voiceMode : VoiceMode.VAD;
        int vad = cfg != null ? Math.max(5, Math.min(80, cfg.voiceVadThreshold)) : 18;
        int vol = cfg != null ? Math.max(0, Math.min(150, cfg.voiceMasterVolume)) : 100;
        int autosave = (cfg != null && (cfg.timedAutosaveMin == 3 || cfg.timedAutosaveMin == 5
                || cfg.timedAutosaveMin == 10 || cfg.timedAutosaveMin == 15)) ? cfg.timedAutosaveMin : 0;
        ExtraButtonAction btnC = (cfg != null && cfg.extraButtonC != null) ? cfg.extraButtonC : ExtraButtonAction.OFF;
        ExtraButtonAction btnZ = (cfg != null && cfg.extraButtonZ != null) ? cfg.extraButtonZ : ExtraButtonAction.OFF;
        String txt = "touch_mode=" + mode.id + "\n"
                + "touch_opacity=" + op + "\n"
                + "touch_adaptive=" + (adaptive ? "1" : "0") + "\n"
                + "menu_handle_autohide=" + (autoHide ? "1" : "0") + "\n"
                + "coop_native_ui=" + (coopNativeUi ? "1" : "0") + "\n"
                + "voice_mode=" + vmode.id + "\n"
                + "voice_vad_threshold=" + vad + "\n"
                + "voice_master_volume=" + vol + "\n"
                + "timed_autosave_min=" + autosave + "\n"
                + "extra_btn_c=" + btnC.id + "\n"
                + "extra_btn_z=" + btnZ.id + "\n";
        atomicWrite(new File(runDir, UI_CONFIG_FILE), txt.getBytes(StandardCharsets.US_ASCII));
    }

    public static List<String> readRecentCoopServers(File runDir) {
        List<String> out = new ArrayList<>();
        if (runDir == null) return out;
        String raw = readAsciiIfExists(new File(runDir, COOP_RECENT_FILE), 16384);
        if (raw == null) return out;
        for (String line : raw.split("\\r?\\n")) {
            String s = line.trim();
            if (!s.isEmpty() && !out.contains(s)) {
                out.add(s);
                if (out.size() >= 8) break;
            }
        }
        return out;
    }

    public static void saveRecentCoopServers(File runDir, List<String> uris) throws IOException {
        if (runDir == null) return;
        if (!runDir.isDirectory() && !runDir.mkdirs()) return;
        StringBuilder sb = new StringBuilder();
        int n = 0;
        if (uris != null) {
            for (String u : uris) {
                if (u == null) continue;
                String t = u.trim();
                if (t.isEmpty()) continue;
                sb.append(t).append('\n');
                if (++n >= 8) break;
            }
        }
        atomicWrite(new File(runDir, COOP_RECENT_FILE), sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    public static void rememberRecentCoopServer(File runDir, String uri) {
        if (runDir == null || uri == null) return;
        String t = uri.trim();
        if (t.isEmpty()) return;
        List<String> list = readRecentCoopServers(runDir);
        list.remove(t);
        list.add(0, t);
        while (list.size() > 8) list.remove(list.size() - 1);
        try {
            saveRecentCoopServers(runDir, list);
        } catch (IOException ignore) {}
    }

    /* ==================== Language & Voiceover (Exact 1859 Bytes) ==================== */

    /** Scans {@code <runDir>/Game/Data/} for {@code Skyrim - Voices_<cc>0.bsa} files. */
    public static List<String> detectAvailableVoices(File runDir) {
        Set<String> found = new LinkedHashSet<>();
        if (runDir != null) {
            File dataDir = new File(new File(runDir, "Game"), "Data");
            File[] files = dataDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (!f.isFile()) continue;
                    Matcher m = VOICE_BSA_RE.matcher(f.getName());
                    if (m.matches()) {
                        found.add(m.group(1).toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        List<String> ordered = new ArrayList<>();
        if (found.remove("de")) ordered.add("de");
        if (found.remove("en")) ordered.add("en");
        List<String> rest = new ArrayList<>(found);
        Collections.sort(rest);
        ordered.addAll(rest);
        if (ordered.isEmpty()) ordered.add("en");
        return ordered;
    }

    public static String voiceDisplayName(String code2) {
        String c = code2 == null ? "en" : code2.trim().toLowerCase(Locale.ROOT);
        switch (c) {
            case "de": return "Deutsch (Voices_de0)";
            case "en": return "English (Voices_en0)";
            case "fr": return "Fran\u00E7ais (Voices_fr0)";
            case "es": return "Espa\u00F1ol (Voices_es0)";
            case "it": return "Italiano (Voices_it0)";
            case "pl": return "Polski (Voices_pl0)";
            case "ru": return "Russisch (Voices_ru0)";
            case "ja": return "Japanisch (Voices_ja0)";
            default: return c.toUpperCase(Locale.ROOT) + " (Voices_" + c + "0)";
        }
    }

    public static LanguageState readLanguageState(File runDir, File profileDir) {
        LanguageState st = new LanguageState();
        byte[] raw = readFirstExistingIni(runDir, profileDir);
        if (raw == null) return st;
        st.iniFound = true;
        String txt = new String(raw, StandardCharsets.US_ASCII);
        Matcher lm = LANG_LINE_RE.matcher(txt);
        if (lm.find()) {
            st.textLang = LanguageSpec.fromIni(lm.group(1));
        }
        Matcher vm = VOICE_BSA_RE.matcher(txt);
        if (vm.find()) {
            st.voiceCode = vm.group(1).toLowerCase(Locale.ROOT);
        }
        return st;
    }

    /**
     * Patches a canonical 1859-byte GOG {@code Skyrim.INI} / {@code Skyrim_Default.ini} to any
     * supported Latin text language + 2-letter voice BSA code while preserving exact {@code 1859}
     * bytes, CRLF line endings, pure 7-bit ASCII, and idempotency across repeated switches.
     */
    public static byte[] patchSkyrimIniBytes(byte[] orig, String textLangUpper, String voiceCode2) {
        if (orig == null || orig.length != SOURCE_FILE_BYTES) {
            throw new IllegalArgumentException(
                    "source INI must be exact " + SOURCE_FILE_BYTES + " bytes, got "
                            + (orig == null ? 0 : orig.length));
        }
        assertStrictAsciiCrlf(orig, "Skyrim.INI");

        LanguageSpec spec = LanguageSpec.fromIni(textLangUpper);
        String lang = spec.iniValue;
        String voice = (voiceCode2 == null ? "" : voiceCode2.trim().toLowerCase(Locale.ROOT));
        if (!voice.matches("[a-z]{2}")) {
            throw new IllegalArgumentException("Invalid 2-letter voice code: " + voiceCode2);
        }

        String s = new String(orig, StandardCharsets.US_ASCII);
        /* Undo any prior 1-byte comment spacer placed between [General] and [Display]. */
        s = s.replace("\r\n;\r\n[Display]\r\n", "\r\n\r\n[Display]\r\n");

        Matcher lm = LANG_LINE_RE.matcher(s);
        if (!lm.find()) {
            throw new IllegalStateException("sLanguage= line missing in Skyrim.INI");
        }
        StringBuffer sbLang = new StringBuffer();
        lm.appendReplacement(sbLang, "sLanguage=" + lang + "\r");
        lm.appendTail(sbLang);
        s = sbLang.toString();

        Matcher vm = VOICE_BSA_RE.matcher(s);
        if (!vm.find()) {
            throw new IllegalStateException("Skyrim - Voices_XX0.bsa missing in Skyrim.INI");
        }
        s = vm.replaceFirst("Skyrim - Voices_" + voice + "0.bsa");

        if (s.length() == SOURCE_FILE_BYTES - 1) {
            int dispIdx = s.indexOf("\r\n\r\n[Display]\r\n");
            if (dispIdx < 0) {
                throw new IllegalStateException("Cannot pad 1858-byte INI: spacer before [Display] missing");
            }
            s = s.substring(0, dispIdx) + "\r\n;\r\n[Display]\r\n"
                    + s.substring(dispIdx + "\r\n\r\n[Display]\r\n".length());
        }

        byte[] out = s.getBytes(StandardCharsets.US_ASCII);
        if (out.length != SOURCE_FILE_BYTES) {
            throw new IllegalStateException("Patched INI byte length drift: " + out.length + " != " + SOURCE_FILE_BYTES);
        }
        assertStrictAsciiCrlf(out, "Patched Skyrim.INI");
        return out;
    }

    /**
     * Applies language + voiceover to {@code runDir/source-file.default}, {@code runDir/source-file.bin},
     * and the active profile's {@code Skyrim.INI} (returns {@code false} if no 1859-byte seed exists yet).
     */
    public static boolean applyLanguage(File runDir, File profileDir, String textLangUpper, String voiceCode2)
            throws IOException {
        if (runDir == null) return false;
        byte[] seed = readFirstExistingIni(runDir, profileDir);
        if (seed == null || seed.length != SOURCE_FILE_BYTES) {
            return false;
        }
        File origBackup = new File(runDir, "source-file.orig");
        if (!origBackup.isFile()) {
            atomicWrite(origBackup, seed);
        }
        byte[] patched = patchSkyrimIniBytes(seed, textLangUpper, voiceCode2);
        atomicWrite(new File(runDir, "source-file.default"), patched);
        atomicWrite(new File(runDir, "source-file.bin"), patched);
        if (profileDir != null) {
            File profileIni = new File(profileDir, "Documents/My Games/Skyrim Special Edition GOG/Skyrim.INI");
            if (profileIni.isFile() || profileIni.getParentFile().isDirectory()) {
                atomicWrite(profileIni, patched);
            }
        }
        return true;
    }

    private static byte[] readFirstExistingIni(File runDir, File profileDir) {
        List<File> candidates = new ArrayList<>();
        if (profileDir != null) {
            candidates.add(new File(profileDir, "Documents/My Games/Skyrim Special Edition GOG/Skyrim.INI"));
        }
        if (runDir != null) {
            candidates.add(new File(runDir, "source-file.default"));
            candidates.add(new File(runDir, "source-file.bin"));
            candidates.add(new File(runDir, "source-file.orig"));
        }
        for (File f : candidates) {
            if (f != null && f.isFile() && f.length() == SOURCE_FILE_BYTES) {
                try {
                    byte[] data = readBounded(f, SOURCE_FILE_BYTES + 1);
                    if (data.length == SOURCE_FILE_BYTES) return data;
                } catch (IOException ignore) {}
            }
        }
        return null;
    }

    /* ==================== Graphics, Quality, Resolution, FSR, FPS ==================== */

    public static GraphicsConfig readGraphics(File runDir) {
        GraphicsConfig cfg = new GraphicsConfig();
        if (runDir == null) return cfg;

        String prefsTxt = readAsciiIfExists(new File(runDir, "se64.prefs.ini"), 65536);
        int prefsW = 1920, prefsH = 1080;
        if (prefsTxt != null) {
            String wv = readIniValue(prefsTxt, "Display", "iSize W");
            String hv = readIniValue(prefsTxt, "Display", "iSize H");
            if (wv != null && hv != null) {
                try {
                    prefsW = Integer.parseInt(wv.trim());
                    prefsH = Integer.parseInt(hv.trim());
                } catch (NumberFormatException ignore) {}
            }
            cfg.quality = detectQualityPreset(prefsTxt);
            cfg.dialogueSubtitles = "1".equals(readIniValue(prefsTxt, "Interface", "bDialogueSubtitles"));
            cfg.generalSubtitles = "1".equals(readIniValue(prefsTxt, "Interface", "bGeneralSubtitles"));
        }

        Map<String, String> env = readEnvMap(new File(runDir, "se64.env"));
        String renderRes = env.get("SE64_RENDER_RES");
        if (renderRes != null && renderRes.indexOf('x') > 0) {
            String[] p = renderRes.split("x", 2);
            try {
                prefsW = Integer.parseInt(p[0]);
                prefsH = Integer.parseInt(p[1]);
            } catch (NumberFormatException ignore) {}
        }
        cfg.aspectRatio = AspectRatio.fromSize(prefsW, prefsH);
        cfg.fovPreset = FovPreset.fromId(env.get("SE64_FOV_PRESET"));
        cfg.resolution = ResolutionPreset.fromSize(prefsW, prefsH);
        cfg.renderScalePct = scalePctFromWidth(cfg.aspectRatio, prefsW);

        if (env.containsKey("SE64_PRESENT_AHB_FSR")) {
            cfg.fsrEnabled = !"0".equals(env.get("SE64_PRESENT_AHB_FSR"));
        } else {
            cfg.fsrEnabled = cfg.renderScalePct < 100;
        }
        String sharp = env.get("SE64_PRESENT_AHB_FSR_SHARP");
        if (sharp != null && !sharp.isEmpty()) cfg.fsrSharp = sharp;

        String cg = env.get("SE64_COLOR_GRADE");
        if (cg != null && !cg.isEmpty()) {
            try { cfg.colorGrade = Math.max(0, Math.min(3, Integer.parseInt(cg.trim()))); }
            catch (NumberFormatException ignore) {}
        }

        String cap = env.get("SE64_PRESENT_FPS_CAP");
        if (cap == null || cap.isEmpty()) {
            cfg.fpsCap = env.isEmpty() ? 40 : 0;
        } else {
            try { cfg.fpsCap = Integer.parseInt(cap); } catch (NumberFormatException ignore) {}
        }

        String hz = env.get("SE64_DISPLAY_HZ");
        if (hz != null) {
            try { cfg.displayHz = Integer.parseInt(hz); } catch (NumberFormatException ignore) {}
        }
        cfg.thermalStepdown = !"0".equals(env.get("SE64_THERMAL_STEPDOWN"));
        cfg.perfBoost = !"0".equals(env.get("SE64_PERF_ADPF")) && !"0".equals(env.get("SE64_PERF_AFFINITY"));
        cfg.engFixes = !"0".equals(env.get("SE64_ENGFIXES"));
        cfg.ctdFixes = !"0".equals(env.get("SE64_CTDFIXES"));
        cfg.skse = !"0".equals(env.get("SE64_SKSE"));
        cfg.fix1pHands = !new File(runDir, "se64.env").exists() || new File(runDir, "se64.dseqd0").isFile();
        cfg.shadowCadence = isShadowCadenceFileEnabled(runDir);
        return cfg;
    }

    private static boolean isShadowCadenceFileEnabled(File runDir) {
        File sc = new File(runDir, "se64.shadowcadence");
        if (!sc.isFile()) return false;
        String raw = readAsciiIfExists(sc, 256);
        if (raw == null) return false;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return true;
        return !(s.equals("0") || s.startsWith("0 ") || s.startsWith("0\t")
                || s.equals("off") || s.startsWith("off ") || s.startsWith("off\t")
                || s.equals("false") || s.startsWith("false ") || s.startsWith("false\t"));
    }

    public static void applyGraphics(File runDir, GraphicsConfig cfg, Boolean coOpActiveActorsOverride)
            throws IOException {
        if (runDir == null) throw new IOException("runDir null");
        if (!runDir.isDirectory() && !runDir.mkdirs()) {
            throw new IOException("Kann runDir nicht erstellen: " + runDir);
        }

        String basePrefs = readAsciiIfExists(new File(runDir, "se64.prefs.ini"), 65536);
        if (basePrefs == null || basePrefs.trim().isEmpty()) {
            basePrefs = DEFAULT_PREFS_INI;
        }
        String updatedPrefs = buildPrefsIni(basePrefs, cfg, isAnniversaryContentActive(runDir));
        byte[] prefsBytes = updatedPrefs.getBytes(StandardCharsets.US_ASCII);
        assertStrictAsciiCrlf(prefsBytes, "se64.prefs.ini");
        atomicWrite(new File(runDir, "se64.prefs.ini"), prefsBytes);

        String baseEnv = readAsciiIfExists(new File(runDir, "se64.env"), 65536);
        if (baseEnv == null || baseEnv.trim().isEmpty()) {
            baseEnv = DEFAULT_ENV;
        }
        String updatedEnv = buildEnvFile(baseEnv, cfg, coOpActiveActorsOverride);
        atomicWrite(new File(runDir, "se64.env"), updatedEnv.getBytes(StandardCharsets.US_ASCII));

        File dseqd0 = new File(runDir, "se64.dseqd0");
        if (cfg.fix1pHands) {
            atomicWrite(dseqd0, "1\n".getBytes(StandardCharsets.US_ASCII));
            new File(runDir, "se64.dseqzfill").delete();
            new File(runDir, "se64.dseqge1p").delete();
        } else if (dseqd0.exists()) {
            dseqd0.delete();
        }

        File sc = new File(runDir, "se64.shadowcadence");
        if (cfg.shadowCadence) {
            atomicWrite(sc, "2 focus\n".getBytes(StandardCharsets.US_ASCII));
        } else if (sc.exists()) {
            if (!sc.delete()) {
                atomicWrite(sc, "0\n".getBytes(StandardCharsets.US_ASCII));
            }
        }
    }

    public static QualityPreset detectQualityPreset(String prefsTxt) {
        if (prefsTxt == null) return QualityPreset.HIGH_COOL;
        String hdr64 = readIniValue(prefsTxt, "Display", "bUse64bitsHDRRenderTarget");
        String lodGrid = readIniValue(prefsTxt, "General", "uLargeRefLODGridSize");
        String shRes = readIniValue(prefsTxt, "Display", "iShadowMapResolution");
        String shDist = readIniValue(prefsTxt, "Display", "fShadowDistance");
        String iblf = readIniValue(prefsTxt, "Display", "bIBLFEnable");
        String taa = readIniValue(prefsTxt, "Display", "bUseTAA");
        String decals = readIniValue(prefsTxt, "Decals", "bDecals");

        if ("1".equals(hdr64) || "4096".equals(shRes) || "11".equals(lodGrid)) return QualityPreset.ULTRA;
        if ("1024".equals(shRes) || "5".equals(lodGrid) || "0".equals(decals)) return QualityPreset.LOW;
        if ("7".equals(lodGrid) || ("3000".equals(shDist) && "1".equals(iblf))) return QualityPreset.MEDIUM;
        if (("3000".equals(shDist) || "5500".equals(shDist)) && "0".equals(iblf)) return QualityPreset.HIGH_COOL;
        if ("8000".equals(shDist) || "1".equals(iblf)) return QualityPreset.HIGH;
        return QualityPreset.HIGH_COOL;
    }

    /**
     * Returns {@code true} when at least one paid Anniversary Edition Creation Club plugin
     * (excluding the 4 free SE creations) is active in {@code runDir/Game/Data/}.
     */
    public static boolean isAnniversaryContentActive(File runDir) {
        if (runDir == null) return false;
        File dataDir = new File(new File(runDir, "Game"), "Data");
        File[] files = dataDir.listFiles();
        if (files == null) return false;
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            String lower = name.toLowerCase(Locale.ROOT);
            if (FREE_SE_CC_LOWER.contains(lower)) continue;
            if (CC_PLUGIN_RE.matcher(name).matches()) return true;
        }
        return false;
    }

    /**
     * Synchronizes {@code [General] bUpsellOwned} and {@code bFreebiesSeen} in {@code se64.prefs.ini}
     * (and existing profile {@code SkyrimPrefs.ini}) with whether Anniversary Edition upgrade content
     * is active in {@code runDir/Game/Data/}.
     *
     * <p>In GOG Skyrim SE 1.6.1179.0, {@code bUpsellOwned:General} ({@code 0x142012ed0}) switches the
     * Main Menu to the gold Anniversary Edition dragon logo ({@code MistMenu} {@code 0x1409912d0}
     * DefaultObject {@code 0x16c}) and hides the "Available Now: Skyrim Anniversary Upgrade!" banner
     * ({@code 0x1406015b0}).
     */
    public static final double DEFAULT_WORLD_FOV_16_9 = 75.0;
    public static final double DEFAULT_FIRST_PERSON_FOV_16_9 = 80.0;

    /**
     * Computes horizontal FOV for non-16:9 aspect ratios (e.g. 4:3, 16:10) that preserves
     * the same vertical view angle as Skyrim SE's 16:9 default.
     */
    public static double computeAspectFov(AspectRatio ar, double base16x9Fov) {
        if (ar == null || ar == AspectRatio.ASPECT_16_9) return base16x9Fov;
        double aspect = (double) ar.baseWidth / (double) ar.baseHeight;
        double rad = 2.0 * Math.atan(Math.tan(Math.toRadians(base16x9Fov) * 0.5) * aspect / (16.0 / 9.0));
        return Math.round(Math.toDegrees(rad) * 10.0) / 10.0;
    }

    public static final String CUSTOM_INI_FILE = "se64.custom.ini";

    /**
     * Synchronizes aspect-aware or user-selected FOV ({@code fDefaultWorldFOV},
     * {@code fDefault1stPersonFOV}, {@code fDefaultFOV}) into {@code run/se64.custom.ini},
     * which the native INI layer overlays onto {@code Skyrim.INI} and {@code SkyrimCustom.ini}
     * without being overwritten by Skyrim's 1859-byte {@code CopyFileA("source-file.bin", "Skyrim.INI")}.
     *
     * <p>In {@link FovPreset#AUTO} mode, manual user edits to {@code run/se64.custom.ini}
     * are preserved across ALL aspect ratios (4:3, 16:10, and 16:9).
     */
    public static void syncAspectFovIni(File runDir, File profileDir, GraphicsConfig cfg) throws IOException {
        if (runDir == null || cfg == null) return;
        AspectRatio ar = cfg.effectiveAspectRatio();
        FovPreset preset = cfg.effectiveFovPreset();
        File customIni = new File(runDir, CUSTOM_INI_FILE);
        File marker = new File(runDir, "se64.autofov");
        String prevMarker = readAsciiIfExists(marker, 256);
        boolean hadAutoFov = prevMarker != null && !prevMarker.trim().isEmpty();
        String prevWorld = null;
        if (hadAutoFov) {
            String[] parts = prevMarker.trim().split("\\|");
            if (parts.length >= 2) prevWorld = parts[1].trim();
        }

        String existingCustom = readAsciiIfExists(customIni, 131072);
        String curWorld = existingCustom != null ? readIniValue(existingCustom, "Display", "fDefaultWorldFOV") : null;

        if (preset == FovPreset.AUTO) {
            /* Respect manual user overrides in se64.custom.ini across ALL aspect ratios (4:3, 16:10, 16:9). */
            if (curWorld != null && (!hadAutoFov || (prevWorld != null && !curWorld.equals(prevWorld)))) {
                return;
            }
            if (ar == AspectRatio.ASPECT_16_9) {
                if (hadAutoFov) {
                    if (existingCustom != null && isAutoFovOnlyCustomIni(existingCustom)) {
                        customIni.delete();
                    } else if (existingCustom != null) {
                        Map<String, String> patches = new LinkedHashMap<>();
                        patches.put("Display:fDefaultWorldFOV", String.format(Locale.US, "%.4f", DEFAULT_WORLD_FOV_16_9));
                        patches.put("Display:fDefault1stPersonFOV", String.format(Locale.US, "%.4f", DEFAULT_FIRST_PERSON_FOV_16_9));
                        patches.put("General:fDefaultFOV", String.format(Locale.US, "%.4f", DEFAULT_WORLD_FOV_16_9));
                        byte[] bytes = patchIniSections(existingCustom, patches).getBytes(StandardCharsets.US_ASCII);
                        assertStrictAsciiCrlf(bytes, CUSTOM_INI_FILE);
                        atomicWrite(customIni, bytes);
                    }
                    if (marker.exists()) marker.delete();
                }
                return;
            }
        }

        double worldFov = preset == FovPreset.AUTO
                ? computeAspectFov(ar, DEFAULT_WORLD_FOV_16_9)
                : preset.worldFov;
        double fpFov = preset == FovPreset.AUTO
                ? computeAspectFov(ar, DEFAULT_FIRST_PERSON_FOV_16_9)
                : preset.firstPersonFov;
        String worldStr = String.format(Locale.US, "%.4f", worldFov);
        String fpStr = String.format(Locale.US, "%.4f", fpFov);

        String base = (existingCustom != null && !existingCustom.trim().isEmpty())
                ? existingCustom
                : "[Display]\r\n[General]\r\n";
        Map<String, String> patches = new LinkedHashMap<>();
        patches.put("Display:fDefaultWorldFOV", worldStr);
        patches.put("Display:fDefault1stPersonFOV", fpStr);
        patches.put("General:fDefaultFOV", worldStr);
        String updated = patchIniSections(base, patches);
        byte[] bytes = updated.getBytes(StandardCharsets.US_ASCII);
        assertStrictAsciiCrlf(bytes, CUSTOM_INI_FILE);
        atomicWrite(customIni, bytes);

        String rec = (preset == FovPreset.AUTO ? ar.id : ("preset:" + preset.id)) + "|" + worldStr + "|" + fpStr + "\n";
        atomicWrite(marker, rec.getBytes(StandardCharsets.US_ASCII));
    }

    private static boolean isAutoFovOnlyCustomIni(String txt) {
        if (txt == null) return true;
        for (String raw : txt.split("\\r?\\n")) {
            String t = raw.trim();
            if (t.isEmpty() || t.startsWith(";") || t.startsWith("[")) continue;
            int eq = t.indexOf('=');
            if (eq <= 0) return false;
            String k = t.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            if (!k.equals("fdefaultworldfov") && !k.equals("fdefault1stpersonfov") && !k.equals("fdefaultfov")) {
                return false;
            }
        }
        return true;
    }

    public static boolean syncAnniversaryPrefs(File runDir, File profileDir) throws IOException {
        boolean aeActive = isAnniversaryContentActive(runDir);
        String want = aeActive ? "1" : "0";
        if (runDir != null) {
            File prefsFile = new File(runDir, "se64.prefs.ini");
            if (prefsFile.isFile() || aeActive) {
                syncUpsellFlagsInIniFile(prefsFile, want, true);
            }
        }
        if (profileDir != null) {
            File profilePrefs = new File(profileDir, "Documents/My Games/Skyrim Special Edition GOG/SkyrimPrefs.ini");
            if (profilePrefs.isFile()) {
                syncUpsellFlagsInIniFile(profilePrefs, want, false);
            }
        }
        return aeActive;
    }

    private static void syncUpsellFlagsInIniFile(File iniFile, String want, boolean createFromDefault)
            throws IOException {
        String existing = readAsciiIfExists(iniFile, 65536);
        if (existing == null || existing.trim().isEmpty()) {
            if (!createFromDefault) return;
            existing = DEFAULT_PREFS_INI;
        }
        String curUpsell = readIniValue(existing, "General", "bUpsellOwned");
        String curFreebies = readIniValue(existing, "General", "bFreebiesSeen");
        if (want.equals(curUpsell) && want.equals(curFreebies) && iniFile.isFile()) {
            return;
        }
        Map<String, String> patches = new LinkedHashMap<>();
        patches.put("General:bUpsellOwned", want);
        patches.put("General:bFreebiesSeen", want);
        String updated = patchIniSections(existing, patches);
        byte[] bytes = updated.getBytes(StandardCharsets.US_ASCII);
        assertStrictAsciiCrlf(bytes, iniFile.getName());
        atomicWrite(iniFile, bytes);
    }

    static String buildPrefsIni(String basePrefs, GraphicsConfig cfg) {
        return buildPrefsIni(basePrefs, cfg, false);
    }

    static String buildPrefsIni(String basePrefs, GraphicsConfig cfg, boolean anniversaryActive) {
        Map<String, String> patches = new LinkedHashMap<>();
        patches.put("General:bUpsellOwned", anniversaryActive ? "1" : "0");
        patches.put("General:bFreebiesSeen", anniversaryActive ? "1" : "0");
        switch (cfg.quality) {
            case LOW:
                patches.put("General:uLargeRefLODGridSize", "5");
                patches.put("Display:iShadowMapResolution", "1024");
                patches.put("Display:iNumFocusShadow", "1");
                patches.put("Display:fShadowDistance", "3000");
                patches.put("Display:bVolumetricLightingEnable", "0");
                patches.put("Display:iVolumetricLightingQuality", "0");
                patches.put("Display:bScreenSpaceReflectionEnabled", "0");
                patches.put("Display:bSAOEnable", "1");
                patches.put("Display:bUsePrecipitationOcclusion", "0");
                patches.put("Display:bEnableImprovedSnow", "0");
                patches.put("Display:bEnableProjecteUVDiffuseNormals", "0");
                patches.put("Display:bToggleSparkles", "0");
                patches.put("Display:bIBLFEnable", "0");
                patches.put("Display:bUse64bitsHDRRenderTarget", "0");
                patches.put("Display:fMeshLODLevel1FadeDist", "4000");
                patches.put("Display:fMeshLODLevel2FadeDist", "1600");
                patches.put("Display:bUseTAA", "0");
                patches.put("Display:bFXAAEnabled", "1");
                patches.put("Display:iMaxDecalsPerFrame", "0");
                patches.put("Display:iMaxSkinDecalsPerFrame", "0");
                patches.put("Decals:bDecals", "0");
                patches.put("Decals:bSkinnedDecals", "0");
                patches.put("Decals:uMaxDecals", "0");
                patches.put("Decals:uMaxSkinDecals", "0");
                patches.put("Decals:iMaxDecalsPerFrame", "0");
                patches.put("Decals:iMaxSkinDecalsPerFrame", "0");
                patches.put("Imagespace:bDoDepthOfField", "1");
                patches.put("Imagespace:bLensFlare", "0");
                patches.put("LOD:fLODFadeOutMultObjects", "5");
                patches.put("LOD:fLODFadeOutMultActors", "5");
                patches.put("LOD:fLODFadeOutMultItems", "1.5");
                patches.put("Grass:fGrassStartFadeDistance", "1000");
                patches.put("TerrainManager:fTreeLoadDistance", "12500");
                patches.put("TerrainManager:fBlockLevel0Distance", "15000");
                patches.put("TerrainManager:fBlockLevel1Distance", "25000");
                patches.put("TerrainManager:fBlockMaximumDistance", "100000");
                patches.put("TerrainManager:fSplitDistanceMult", "0.5");
                break;
            case MEDIUM:
                patches.put("General:uLargeRefLODGridSize", "7");
                patches.put("Display:iShadowMapResolution", "2048");
                patches.put("Display:iNumFocusShadow", "2");
                patches.put("Display:fShadowDistance", "3000");
                patches.put("Display:bVolumetricLightingEnable", "1");
                patches.put("Display:iVolumetricLightingQuality", "1");
                patches.put("Display:bScreenSpaceReflectionEnabled", "1");
                patches.put("Display:bSAOEnable", "1");
                patches.put("Display:bUsePrecipitationOcclusion", "1");
                patches.put("Display:bEnableImprovedSnow", "1");
                patches.put("Display:bEnableProjecteUVDiffuseNormals", "1");
                patches.put("Display:bToggleSparkles", "1");
                patches.put("Display:bIBLFEnable", "1");
                patches.put("Display:bUse64bitsHDRRenderTarget", "0");
                patches.put("Display:fMeshLODLevel1FadeDist", "6000");
                patches.put("Display:fMeshLODLevel2FadeDist", "3000");
                patches.put("Display:bUseTAA", "1");
                patches.put("Display:bFXAAEnabled", "0");
                patches.put("Display:iMaxDecalsPerFrame", "10");
                patches.put("Display:iMaxSkinDecalsPerFrame", "3");
                patches.put("Decals:bDecals", "1");
                patches.put("Decals:bSkinnedDecals", "1");
                patches.put("Decals:uMaxDecals", "100");
                patches.put("Decals:uMaxSkinDecals", "35");
                patches.put("Decals:iMaxDecalsPerFrame", "10");
                patches.put("Decals:iMaxSkinDecalsPerFrame", "3");
                patches.put("Imagespace:bDoDepthOfField", "1");
                patches.put("Imagespace:bLensFlare", "1");
                patches.put("LOD:fLODFadeOutMultObjects", "7");
                patches.put("LOD:fLODFadeOutMultActors", "7");
                patches.put("LOD:fLODFadeOutMultItems", "3");
                patches.put("Grass:fGrassStartFadeDistance", "2300");
                patches.put("TerrainManager:fTreeLoadDistance", "75000");
                patches.put("TerrainManager:fBlockLevel0Distance", "20000");
                patches.put("TerrainManager:fBlockLevel1Distance", "32000");
                patches.put("TerrainManager:fBlockMaximumDistance", "100000");
                patches.put("TerrainManager:fSplitDistanceMult", "1.1");
                break;
            case HIGH_COOL:
                patches.put("General:uLargeRefLODGridSize", "9");
                patches.put("Display:iShadowMapResolution", "2048");
                patches.put("Display:iNumFocusShadow", "2");
                patches.put("Display:fShadowDistance", "3000");
                patches.put("Display:bVolumetricLightingEnable", "0");
                patches.put("Display:iVolumetricLightingQuality", "0");
                patches.put("Display:bScreenSpaceReflectionEnabled", "0");
                patches.put("Display:iReflectionResolutionDivider", "4");
                patches.put("Display:bSAOEnable", "1");
                patches.put("Display:bUsePrecipitationOcclusion", "1");
                patches.put("Display:bEnableImprovedSnow", "1");
                patches.put("Display:bEnableProjecteUVDiffuseNormals", "1");
                patches.put("Display:bToggleSparkles", "1");
                patches.put("Display:bIBLFEnable", "0");
                patches.put("Display:bUse64bitsHDRRenderTarget", "0");
                patches.put("Display:fMeshLODLevel1FadeDist", "999999");
                patches.put("Display:fMeshLODLevel2FadeDist", "999999");
                patches.put("Display:bUseTAA", "1");
                patches.put("Display:bFXAAEnabled", "0");
                patches.put("Display:iMaxDecalsPerFrame", "50");
                patches.put("Display:iMaxSkinDecalsPerFrame", "25");
                patches.put("Decals:bDecals", "1");
                patches.put("Decals:bSkinnedDecals", "1");
                patches.put("Decals:uMaxDecals", "250");
                patches.put("Decals:uMaxSkinDecals", "100");
                patches.put("Decals:iMaxDecalsPerFrame", "50");
                patches.put("Decals:iMaxSkinDecalsPerFrame", "25");
                patches.put("Imagespace:bDoDepthOfField", "1");
                patches.put("Imagespace:bLensFlare", "0");
                patches.put("LOD:fLODFadeOutMultObjects", "7");
                patches.put("LOD:fLODFadeOutMultActors", "9");
                patches.put("LOD:fLODFadeOutMultItems", "6");
                patches.put("Grass:fGrassStartFadeDistance", "5000");
                patches.put("TerrainManager:fTreeLoadDistance", "75000");
                patches.put("TerrainManager:fBlockLevel0Distance", "35000");
                patches.put("TerrainManager:fBlockLevel1Distance", "70000");
                patches.put("TerrainManager:fBlockMaximumDistance", "250000");
                patches.put("TerrainManager:fSplitDistanceMult", "1.5");
                break;
            case HIGH:
                patches.put("General:uLargeRefLODGridSize", "9");
                patches.put("Display:iShadowMapResolution", "2048");
                patches.put("Display:iNumFocusShadow", "4");
                patches.put("Display:fShadowDistance", "8000");
                patches.put("Display:bVolumetricLightingEnable", "1");
                patches.put("Display:iVolumetricLightingQuality", "1");
                patches.put("Display:bScreenSpaceReflectionEnabled", "1");
                patches.put("Display:bSAOEnable", "1");
                patches.put("Display:bUsePrecipitationOcclusion", "1");
                patches.put("Display:bEnableImprovedSnow", "1");
                patches.put("Display:bEnableProjecteUVDiffuseNormals", "1");
                patches.put("Display:bToggleSparkles", "1");
                patches.put("Display:bIBLFEnable", "1");
                patches.put("Display:bUse64bitsHDRRenderTarget", "0");
                patches.put("Display:fMeshLODLevel1FadeDist", "999999");
                patches.put("Display:fMeshLODLevel2FadeDist", "999999");
                patches.put("Display:bUseTAA", "1");
                patches.put("Display:bFXAAEnabled", "0");
                patches.put("Display:iMaxDecalsPerFrame", "100");
                patches.put("Display:iMaxSkinDecalsPerFrame", "25");
                patches.put("Decals:bDecals", "1");
                patches.put("Decals:bSkinnedDecals", "1");
                patches.put("Decals:uMaxDecals", "1000");
                patches.put("Decals:uMaxSkinDecals", "100");
                patches.put("Decals:iMaxDecalsPerFrame", "100");
                patches.put("Decals:iMaxSkinDecalsPerFrame", "25");
                patches.put("Imagespace:bDoDepthOfField", "1");
                patches.put("Imagespace:bLensFlare", "1");
                patches.put("LOD:fLODFadeOutMultObjects", "9");
                patches.put("LOD:fLODFadeOutMultActors", "9");
                patches.put("LOD:fLODFadeOutMultItems", "6");
                patches.put("Grass:fGrassStartFadeDistance", "7000");
                patches.put("TerrainManager:fTreeLoadDistance", "75000");
                patches.put("TerrainManager:fBlockLevel0Distance", "35000");
                patches.put("TerrainManager:fBlockLevel1Distance", "70000");
                patches.put("TerrainManager:fBlockMaximumDistance", "250000");
                patches.put("TerrainManager:fSplitDistanceMult", "1.5");
                break;
            case ULTRA:
                patches.put("General:uLargeRefLODGridSize", "11");
                patches.put("Display:iShadowMapResolution", "4096");
                patches.put("Display:iNumFocusShadow", "4");
                patches.put("Display:fShadowDistance", "10000");
                patches.put("Display:bVolumetricLightingEnable", "1");
                patches.put("Display:iVolumetricLightingQuality", "2");
                patches.put("Display:bScreenSpaceReflectionEnabled", "1");
                patches.put("Display:bSAOEnable", "1");
                patches.put("Display:bUsePrecipitationOcclusion", "1");
                patches.put("Display:bEnableImprovedSnow", "1");
                patches.put("Display:bEnableProjecteUVDiffuseNormals", "1");
                patches.put("Display:bToggleSparkles", "1");
                patches.put("Display:bIBLFEnable", "1");
                patches.put("Display:bUse64bitsHDRRenderTarget", "1");
                patches.put("Display:fMeshLODLevel1FadeDist", "999999");
                patches.put("Display:fMeshLODLevel2FadeDist", "999999");
                patches.put("Display:bUseTAA", "1");
                patches.put("Display:bFXAAEnabled", "0");
                patches.put("Display:iMaxDecalsPerFrame", "100");
                patches.put("Display:iMaxSkinDecalsPerFrame", "25");
                patches.put("Decals:bDecals", "1");
                patches.put("Decals:bSkinnedDecals", "1");
                patches.put("Decals:uMaxDecals", "1000");
                patches.put("Decals:uMaxSkinDecals", "100");
                patches.put("Decals:iMaxDecalsPerFrame", "100");
                patches.put("Decals:iMaxSkinDecalsPerFrame", "25");
                patches.put("Imagespace:bDoDepthOfField", "1");
                patches.put("Imagespace:bLensFlare", "1");
                patches.put("LOD:fLODFadeOutMultObjects", "30");
                patches.put("LOD:fLODFadeOutMultActors", "15");
                patches.put("LOD:fLODFadeOutMultItems", "15");
                patches.put("Grass:fGrassStartFadeDistance", "7000");
                patches.put("TerrainManager:fTreeLoadDistance", "75000");
                patches.put("TerrainManager:fBlockLevel0Distance", "60000");
                patches.put("TerrainManager:fBlockLevel1Distance", "90000");
                patches.put("TerrainManager:fBlockMaximumDistance", "250000");
                patches.put("TerrainManager:fSplitDistanceMult", "1.5");
                break;
        }
        patches.put("Display:iSize W", Integer.toString(cfg.renderWidth()));
        patches.put("Display:iSize H", Integer.toString(cfg.renderHeight()));
        patches.put("Interface:bDialogueSubtitles", cfg.dialogueSubtitles ? "1" : "0");
        patches.put("Interface:bGeneralSubtitles", cfg.generalSubtitles ? "1" : "0");

        return patchIniSections(basePrefs, patches);
    }

    static String patchIniSections(String baseIni, Map<String, String> secKeyToVal) {
        Map<String, String> lowerMap = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : secKeyToVal.entrySet()) {
            lowerMap.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        }
        Map<String, String> origCaseKey = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : secKeyToVal.entrySet()) {
            origCaseKey.put(e.getKey().toLowerCase(Locale.ROOT), e.getKey());
        }

        StringBuilder out = new StringBuilder(baseIni.length() + 256);
        String currentSection = "";
        for (String rawLine : baseIni.split("\\r?\\n", -1)) {
            String trimmed = rawLine.trim();
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                currentSection = trimmed.substring(1, trimmed.length() - 1).trim();
                out.append(trimmed).append("\r\n");
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (!trimmed.isEmpty() && !trimmed.startsWith(";") && !trimmed.startsWith("#") && eq > 0) {
                String k = trimmed.substring(0, eq).trim();
                String lookup = (currentSection + ":" + k).toLowerCase(Locale.ROOT);
                String rep = lowerMap.remove(lookup);
                if (rep != null) {
                    out.append(k).append('=').append(rep).append("\r\n");
                    continue;
                }
            }
            if (!rawLine.isEmpty()) {
                out.append(rawLine).append("\r\n");
            } else {
                out.append("\r\n");
            }
        }

        if (!lowerMap.isEmpty()) {
            Map<String, List<String>> extrasBySec = new LinkedHashMap<>();
            for (Map.Entry<String, String> rem : lowerMap.entrySet()) {
                String orig = origCaseKey.get(rem.getKey());
                int col = orig.indexOf(':');
                String sec = orig.substring(0, col);
                String key = orig.substring(col + 1);
                List<String> list = extrasBySec.get(sec);
                if (list == null) {
                    list = new ArrayList<>();
                    extrasBySec.put(sec, list);
                }
                list.add(key + "=" + rem.getValue());
            }
            for (Map.Entry<String, List<String>> s : extrasBySec.entrySet()) {
                out.append("\r\n[").append(s.getKey()).append("]\r\n");
                for (String kv : s.getValue()) {
                    out.append(kv).append("\r\n");
                }
            }
        }
        String res = out.toString();
        while (res.endsWith("\r\n\r\n\r\n")) {
            res = res.substring(0, res.length() - 2);
        }
        return res;
    }

    static String buildEnvFile(String baseEnv, GraphicsConfig cfg, Boolean coOpActiveActorsOverride) {
        Map<String, String> managed = new LinkedHashMap<>();
        managed.put("SE64_PREFS_PROFILE", "default");
        managed.put("SE64_DISPLAY_HZ", Integer.toString(cfg.displayHz == 60 ? 60 : 120));

        if (cfg.fpsCap > 0) {
            managed.put("SE64_PRESENT_FPS_CAP", Integer.toString(cfg.fpsCap));
        } else {
            managed.put("SE64_PRESENT_FPS_CAP", null); /* Uncapped MUST omit key! */
        }

        int scalePct = cfg.effectiveScalePct();
        AspectRatio ar = cfg.effectiveAspectRatio();
        if (scalePct >= 100 && ar == AspectRatio.ASPECT_16_9) {
            managed.put("SE64_RENDER_RES", null);
            managed.put("SE64_PRESENT_AHB_OUT_SIZE", null);
            managed.put("SE64_PRESENT_AHB_FSR", null);
            managed.put("SE64_PRESENT_AHB_FSR_SHARP", null);
        } else if (scalePct >= 100) {
            managed.put("SE64_RENDER_RES", cfg.renderWxh());
            managed.put("SE64_PRESENT_AHB_OUT_SIZE", null);
            managed.put("SE64_PRESENT_AHB_FSR", null);
            managed.put("SE64_PRESENT_AHB_FSR_SHARP", null);
        } else {
            managed.put("SE64_RENDER_RES", cfg.renderWxh());
            managed.put("SE64_PRESENT_AHB_OUT_SIZE", cfg.outputWxh());
            managed.put("SE64_PRESENT_AHB_FSR", cfg.fsrEnabled ? "1" : "0");
            managed.put("SE64_PRESENT_AHB_FSR_SHARP", cfg.fsrEnabled ? normalizeSharp(cfg.fsrSharp) : null);
        }

        managed.put("SE64_COLOR_GRADE", Integer.toString(Math.max(0, Math.min(3, cfg.colorGrade))));
        FovPreset fp = cfg.effectiveFovPreset();
        managed.put("SE64_FOV_PRESET", fp == FovPreset.AUTO ? null : fp.id);
        managed.put("SE64_THERMAL_STEPDOWN", cfg.thermalStepdown ? "1" : "0");
        managed.put("SE64_PERF_ADPF", cfg.perfBoost ? "1" : "0");
        managed.put("SE64_PERF_AFFINITY", cfg.perfBoost ? "1" : "0");
        managed.put("SE64_ENGFIXES", cfg.engFixes ? "1" : "0");
        managed.put("SE64_MNFIX", cfg.engFixes ? "2" : "0");
        managed.put("SE64_CTDFIXES", cfg.ctdFixes ? "1" : "0");
        managed.put("SE64_SKSE", cfg.skse ? "1" : "0");
        if (coOpActiveActorsOverride != null) {
            managed.put("SE64_COOP_ACTIVE_ACTORS", coOpActiveActorsOverride ? "1" : "0");
        }

        List<String> outLines = new ArrayList<>();
        Set<String> writtenKeys = new LinkedHashSet<>();

        for (String rawLine : baseEnv.split("\\r?\\n")) {
            String t = rawLine.trim();
            if (t.isEmpty() || t.startsWith("#")) {
                outLines.add(t);
                continue;
            }
            int eq = t.indexOf('=');
            if (eq <= 0) continue;
            String k = t.substring(0, eq).trim();
            if (writtenKeys.contains(k)) continue;

            if (managed.containsKey(k)) {
                String val = managed.get(k);
                writtenKeys.add(k);
                if (val != null) {
                    outLines.add(k + "=" + val);
                }
            } else {
                String v = t.substring(eq + 1).trim();
                writtenKeys.add(k);
                outLines.add(k + "=" + v);
            }
        }

        for (Map.Entry<String, String> e : managed.entrySet()) {
            if (e.getValue() != null && !writtenKeys.contains(e.getKey())) {
                outLines.add(e.getKey() + "=" + e.getValue());
                writtenKeys.add(e.getKey());
            }
        }

        StringBuilder sb = new StringBuilder();
        for (String l : outLines) {
            sb.append(l).append('\n');
        }
        return sb.toString();
    }

    private static String normalizeSharp(String raw) {
        if ("0".equals(raw) || "0.0".equals(raw)) return "0.0";
        if ("0.5".equals(raw)) return "0.5";
        if ("0.8".equals(raw)) return "0.8";
        return "0.2";
    }

    public static Map<String, String> readEnvMap(File envFile) {
        Map<String, String> map = new LinkedHashMap<>();
        String txt = readAsciiIfExists(envFile, 65536);
        if (txt == null) return map;
        for (String rawLine : txt.split("\\r?\\n")) {
            String t = rawLine.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            int eq = t.indexOf('=');
            if (eq > 0) {
                map.put(t.substring(0, eq).trim(), t.substring(eq + 1).trim());
            }
        }
        return map;
    }

    static String readIniValue(String iniTxt, String section, String key) {
        String curSec = "";
        String targetSec = section.toLowerCase(Locale.ROOT);
        String targetKey = key.toLowerCase(Locale.ROOT);
        for (String rawLine : iniTxt.split("\\r?\\n")) {
            String t = rawLine.trim();
            if (t.startsWith("[") && t.endsWith("]")) {
                curSec = t.substring(1, t.length() - 1).trim().toLowerCase(Locale.ROOT);
                continue;
            }
            if (!curSec.equals(targetSec) || t.isEmpty() || t.startsWith(";") || t.startsWith("#")) continue;
            int eq = t.indexOf('=');
            if (eq > 0 && t.substring(0, eq).trim().toLowerCase(Locale.ROOT).equals(targetKey)) {
                return t.substring(eq + 1).trim();
            }
        }
        return null;
    }

    /* ==================== Diagnostics / Data Checks / Atomic I/O ==================== */

    public static int countSaves(File profileDir) {
        if (profileDir == null) return 0;
        int total = 0;
        for (String ed : new String[]{"Skyrim Special Edition GOG", "Skyrim Special Edition"}) {
            File dir = new File(profileDir, "Documents/My Games/" + ed + "/Saves");
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && f.getName().toLowerCase(Locale.ROOT).endsWith(".ess")) {
                        total++;
                    }
                }
            }
        }
        return total;
    }

    public static boolean isGameDataReady(File runDir) {
        if (runDir == null) return false;
        File dataDir = new File(new File(runDir, "Game"), "Data");
        File[] files = dataDir.listFiles();
        return files != null && files.length > 0
                && new File(runDir, "Game-image.bin").isFile()
                && new File(runDir, "Game-input.bin").isFile();
    }

    public static byte[] readBounded(File f, int maxBytes) throws IOException {
        if (f == null || !f.isFile()) throw new IOException("Missing file: " + f);
        long len = f.length();
        if (len > maxBytes) throw new IOException("File too large: " + f);
        byte[] buf = new byte[(int) len];
        try (FileInputStream in = new FileInputStream(f)) {
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off != buf.length) throw new IOException("Short read on " + f);
        }
        return buf;
    }

    public static void atomicWrite(File dest, byte[] data) throws IOException {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create dir: " + parent);
        }
        File part = new File(parent, dest.getName() + ".part");
        try (FileOutputStream out = new FileOutputStream(part)) {
            out.write(data);
            out.getFD().sync();
        } catch (IOException e) {
            part.delete();
            throw e;
        }
        if (part.length() != data.length) {
            part.delete();
            throw new IOException("Size mismatch writing " + dest);
        }
        if (!part.renameTo(dest)) {
            if (dest.exists()) dest.delete();
            if (!part.renameTo(dest)) {
                part.delete();
                throw new IOException("Atomic rename failed for " + dest);
            }
        }
    }

    static String readAsciiIfExists(File f, int maxBytes) {
        if (f == null || !f.isFile()) return null;
        try {
            return new String(readBounded(f, maxBytes), StandardCharsets.US_ASCII);
        } catch (IOException e) {
            return null;
        }
    }

    static void assertStrictAsciiCrlf(byte[] data, String label) {
        for (int i = 0; i < data.length; i++) {
            int b = data[i] & 0xFF;
            if (b == '\n') {
                if (i == 0 || data[i - 1] != '\r') {
                    throw new IllegalStateException(label + " has bare LF at byte " + i);
                }
            } else if (b != '\r' && b != '\t' && (b < 0x20 || b > 0x7E)) {
                throw new IllegalStateException(label + " has non-ASCII byte 0x" + Integer.toHexString(b) + " at " + i);
            }
        }
    }

    private static final String DEFAULT_PREFS_INI =
            "[Display]\r\n"
                    + "fShadowDistance=3000\r\n"
                    + "iNumFocusShadow=2\r\n"
                    + "iNumSplits=2\r\n"
                    + "fInteriorShadowDistance=3000.0000\r\n"
                    + "ffocusShadowMapDoubleEveryXUnit=450.0000\r\n"
                    + "iShadowMapResolution=2048\r\n"
                    + "fDynamicDOFBlurMultiplier=0.8000\r\n"
                    + "fProjectedUVNormalDetailTilingScale=1.2000\r\n"
                    + "fProjectedUVDiffuseNormalTilingScale=0.5000\r\n"
                    + "bEnableProjecteUVDiffuseNormals=1\r\n"
                    + "bUseTAA=1\r\n"
                    + "bIndEnable=0\r\n"
                    + "bSAO_CS_Enable=0\r\n"
                    + "bToggleSparkles=1\r\n"
                    + "bSAOEnable=1\r\n"
                    + "bScreenSpaceReflectionEnabled=0\r\n"
                    + "bIBLFEnable=0\r\n"
                    + "uBookRatio=2\r\n"
                    + "bForceCreateTarget=0\r\n"
                    + "iReflectionResolutionDivider=4\r\n"
                    + "bUse64bitsHDRRenderTarget=0\r\n"
                    + "iSaveGameScreenShotHeighWSt=192\r\n"
                    + "iSaveGameScreenShotWidthWS=320\r\n"
                    + "iSaveGameScreenShotHeight=192\r\n"
                    + "iSaveGameScreenShotWidth=256\r\n"
                    + "iShadowMaskQuarter=4\r\n"
                    + "bVolumetricLightingEnable=0\r\n"
                    + "iVolumetricLightingQuality=0\r\n"
                    + "bEnableImprovedSnow=1\r\n"
                    + "fLightLODStartFade=3500.0000\r\n"
                    + "bFXAAEnabled=0\r\n"
                    + "fLeafAnimDampenDistEnd=4600.0000\r\n"
                    + "fLeafAnimDampenDistStart=3600.0000\r\n"
                    + "fTreesMidLODSwitchDist=9999999.0000\r\n"
                    + "fMeshLODFadePercentDefault=1.2000\r\n"
                    + "fMeshLODFadeBoundDefault=256.0000\r\n"
                    + "fMeshLODLevel2FadeTreeDistance=2048.0000\r\n"
                    + "fMeshLODLevel1FadeTreeDistance=2844.0000\r\n"
                    + "fMeshLODLevel2FadeDist=999999\r\n"
                    + "fMeshLODLevel1FadeDist=999999\r\n"
                    + "iVSyncPresentInterval=1\r\n"
                    + "fGamma=1.0000\r\n"
                    + "bBorderless=0\r\n"
                    + "bFull Screen=0\r\n"
                    + "iSize H=1080\r\n"
                    + "iSize W=1920\r\n"
                    + "iScreenShotIndex=0\r\n"
                    + "bTreesReceiveShadows=1\r\n"
                    + "bUsePrecipitationOcclusion=1\r\n"
                    + "bDrawLandShadows=0\r\n"
                    + "iMaxSkinDecalsPerFrame=25\r\n"
                    + "iMaxDecalsPerFrame=50\r\n"
                    + "\r\n"
                    + "[Imagespace]\r\n"
                    + "bDoDepthOfField=1\r\n"
                    + "bLensFlare=0\r\n"
                    + "\r\n"
                    + "[General]\r\n"
                    + "fLightingOutputColourClampPostSpec=1.0000\r\n"
                    + "fLightingOutputColourClampPostEnv=1.0000\r\n"
                    + "fLightingOutputColourClampPostLit=1.0000\r\n"
                    + "bFreebiesSeen=0\r\n"
                    + "bUpsellOwned=0\r\n"
                    + "uiMarketplaceUpdatedHash=4294967295\r\n"
                    + "iStoryManagerLoggingEvent=-1\r\n"
                    + "bEnableStoryManagerLogging=0\r\n"
                    + "uLargeRefLODGridSize=9\r\n"
                    + "\r\n"
                    + "[MAIN]\r\n"
                    + "fSkyCellRefFadeDistance=150000.0000\r\n"
                    + "bGamepadEnable=1\r\n"
                    + "bCrosshairEnabled=1\r\n"
                    + "fHUDOpacity=1.0000\r\n"
                    + "bSaveOnPause=0\r\n"
                    + "bSaveOnTravel=1\r\n"
                    + "bSaveOnWait=1\r\n"
                    + "bSaveOnRest=1\r\n"
                    + "\r\n"
                    + "[Bethesda.net]\r\n"
                    + "uPersistentUuidData3=3316409958\r\n"
                    + "uPersistentUuidData2=2519623470\r\n"
                    + "uPersistentUuidData1=2311275080\r\n"
                    + "uPersistentUuidData0=3318995734\r\n"
                    + "uCreationsResolvedEnvironment=0\r\n"
                    + "\r\n"
                    + "[Interface]\r\n"
                    + "fMouseCursorSpeed=1.0000\r\n"
                    + "bDialogueSubtitles=0\r\n"
                    + "bGeneralSubtitles=0\r\n"
                    + "bShowCompass=1\r\n"
                    + "\r\n"
                    + "[GamePlay]\r\n"
                    + "bShowFloatingQuestMarkers=1\r\n"
                    + "bShowQuestMarkers=1\r\n"
                    + "iDifficulty=2\r\n"
                    + "bCheckForMissingContentOnStartup=1\r\n"
                    + "\r\n"
                    + "[Controls]\r\n"
                    + "fMouseHeadingSensitivity=0.0125\r\n"
                    + "fGamepadHeadingSensitivity=0.6667\r\n"
                    + "bAlwaysRunByDefault=1\r\n"
                    + "bInvertYValues=0\r\n"
                    + "bGamePadRumble=1\r\n"
                    + "bUseKinect=0\r\n"
                    + "\r\n"
                    + "[Particles]\r\n"
                    + "iMaxDesired=750\r\n"
                    + "\r\n"
                    + "[SaveGame]\r\n"
                    + "fAutosaveEveryXMins=15.0000\r\n"
                    + "\r\n"
                    + "[AudioMenu]\r\n"
                    + "fAudioMasterVolume=1.0000\r\n"
                    + "fVal7=1.0000\r\n"
                    + "uID7=0\r\n"
                    + "fVal6=1.0000\r\n"
                    + "uID6=0\r\n"
                    + "fVal5=1.0000\r\n"
                    + "uID5=0\r\n"
                    + "fVal4=1.0000\r\n"
                    + "uID4=0\r\n"
                    + "fVal3=0.5000\r\n"
                    + "uID3=466532\r\n"
                    + "fVal2=0.8000\r\n"
                    + "uID2=554685\r\n"
                    + "fVal1=0.8000\r\n"
                    + "uID1=1007612\r\n"
                    + "fVal0=1.0000\r\n"
                    + "uID0=94881\r\n"
                    + "\r\n"
                    + "[CreationsMenu]\r\n"
                    + "bMusicOn=1\r\n"
                    + "\r\n"
                    + "[Clouds]\r\n"
                    + "fCloudLevel2Distance=262144.0000\r\n"
                    + "fCloudLevel1Distance=32768.0000\r\n"
                    + "fCloudLevel0Distance=16384.0000\r\n"
                    + "fCloudNearFadeDistance=9000.0000\r\n"
                    + "\r\n"
                    + "[Water]\r\n"
                    + "bUseWaterDisplacements=1\r\n"
                    + "bUseWaterRefractions=1\r\n"
                    + "bUseWaterReflections=1\r\n"
                    + "bUseWaterDepth=1\r\n"
                    + "\r\n"
                    + "[TerrainManager]\r\n"
                    + "fTreeLoadDistance=75000\r\n"
                    + "fBlockMaximumDistance=250000\r\n"
                    + "fBlockLevel1Distance=70000\r\n"
                    + "fBlockLevel0Distance=35000\r\n"
                    + "fSplitDistanceMult=1.5\r\n"
                    + "bShowLODInEditor=1\r\n"
                    + "\r\n"
                    + "[ NavMesh]\r\n"
                    + "fObstacleAlpha=0.5000\r\n"
                    + "fCoverSideHighAlpha=0.8000\r\n"
                    + "fCoverSideLowAlpha=0.6500\r\n"
                    + "fEdgeFullAlpha=1.0000\r\n"
                    + "fEdgeHighAlpha=0.7500\r\n"
                    + "fEdgeLowAlpha=0.5000\r\n"
                    + "fTriangleFullAlpha=0.7000\r\n"
                    + "fTriangleHighAlpha=0.3500\r\n"
                    + "fTriangleLowAlpha=0.2000\r\n"
                    + "fLedgeBoxHalfHeight=25.0000\r\n"
                    + "fEdgeDistFromVert=10.0000\r\n"
                    + "fEdgeThickness=10.0000\r\n"
                    + "fPointSize=2.5000\r\n"
                    + "\r\n"
                    + "[Trees]\r\n"
                    + "bRenderSkinnedTrees=1\r\n"
                    + "uiMaxSkinnedTreesToRender=40\r\n"
                    + "\r\n"
                    + "[Grass]\r\n"
                    + "fGrassStartFadeDistance=5000\r\n"
                    + "fGrassMaxStartFadeDistance=7000.0000\r\n"
                    + "fGrassMinStartFadeDistance=0.0000\r\n"
                    + "\r\n"
                    + "[Decals]\r\n"
                    + "bSkinnedDecals=1\r\n"
                    + "bDecals=1\r\n"
                    + "uMaxSkinDecals=100\r\n"
                    + "uMaxDecals=250\r\n"
                    + "iMaxDecalsPerFrame=50\r\n"
                    + "iMaxSkinDecalsPerFrame=25\r\n"
                    + "\r\n"
                    + "[LOD]\r\n"
                    + "fLODFadeOutMultSkyCell=1.0000\r\n"
                    + "fLODFadeOutMultObjects=7\r\n"
                    + "fLODFadeOutMultItems=6\r\n"
                    + "fLODFadeOutMultActors=9\r\n";

    private static final String DEFAULT_ENV =
            "# SE64 launcher defaults\n"
                    + "SE64_BODY_DIAGNOSTIC=0\n"
                    + "SE64_DISPATCH_TRACE=0\n"
                    + "SE64_SYNC_TRACE=0\n"
                    + "SE64_CONTENTION=0\n"
                    + "SE64_AUDIO_PACING_DIAG=0\n"
                    + "SE64_CARTPOSE_DIAG=0\n"
                    + "SE64_BLOCK_OBSERVER_GUARD=0\n"
                    + "SE64_STOP_ARGS=0\n"
                    + "SE64_STOPDUMP=0\n"
                    + "SE64_QUIET_LOG=1\n"
                    + "SE64_QUIET_XAUDIO=1\n"
                    + "SE64_LIVECTL=1\n"
                    + "SE64_MANAGED_IDENTITY=1\n"
                    + "SE64_PREFS_PROFILE=default\n"
                    + "SE64_ANDROID_AUDIO=aaudio\n"
                    + "SE64_AUDIO_CALLBACK_MODE=thread\n"
                    + "SE64_TURN_POLICY=main-first\n"
                    + "SE64_TURN_PRIORITY=0\n"
                    + "SE64_TURN_QUANTUM=262144\n"
                    + "SE64_D3D11_MMAP_UPLOADS=1\n"
                    + "SE64_FAST_FILE_READS=1\n"
                    + "SE64_PAPYRUS_BUDGET_MS=50\n"
                    + "SE64_PAPYRUS_POSTLOAD_MS=2000\n"
                    + "SE64_SLEEP0_BACKOFF=1\n"
                    + "SE64_STT_BACKOFF=1\n"
                    + "SE64_SYNC_WAKE_ONE=1\n"
                    + "SE64_TURN_PREEMPT_FIRST=1\n"
                    + "SE64_DISPATCH_FAST=1\n"
                    + "SE64_FAST_THUNKS=1\n"
                    + "SE64_PRESENT_AHB=1\n"
                    + "SE64_PRESENT_AHB_PREROT=1\n"
                    + "SE64_AUDIO_TARGET_QUANTA=6\n"
                    + "SE64_AUDIO_REFILL=1\n"
                    + "SE64_AAUDIO_BUFFER_BURSTS=max\n"
                    + "SE64_DISPLAY_HZ=120\n"
                    + "SE64_PRESENT_FPS_CAP=60\n"
                    + "SE64_PRESENT_AHB_ASYNC_FENCE=1\n"
                    + "SE64_DXVK_RELAXED_BARRIERS=1\n"
                    + "SE64_DXVK_MAX_FRAME_LATENCY=1\n"
                    + "SE64_DXVK_FLUSH_US=8000\n"
                    + "SE64_DXVK_COMPILER_THREADS=2\n"
                    + "SE64_ENGFIXES=1\n"
                    + "SE64_MNFIX=2\n"
                    + "SE64_CTDFIXES=1\n"
                    + "SE64_SKSE=1\n";
}

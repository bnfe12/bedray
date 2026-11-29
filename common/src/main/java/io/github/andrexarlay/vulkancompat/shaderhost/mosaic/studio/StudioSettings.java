package io.github.andrexarlay.vulkancompat.shaderhost.mosaic.studio;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Mosaic Studio preferences: theme, accent, scale and canvas look. Stored as JSON in
 * {@code ~/.bedray/mosaic-studio.json}; unknown or broken values fall back to defaults.
 */
public final class StudioSettings {

    /** Color sets; every surface of the studio reads from the active one. */
    public enum Theme {
        DARK("Dark", 0x0E1116, 0x171C25, 0x1C2230, 0x2B3344, 0xE8ECF4, 0x8B93A8, 0x5D6478, 0x1A1F2A, 0x11151C, 0x16202C, false),
        MIDNIGHT("Midnight blue", 0x0A0F1E, 0x111A2E, 0x16213A, 0x24345A, 0xE6EEFF, 0x8C9CC2, 0x5A6890, 0x13203A, 0x0C1426, 0x142240, false),
        GRAPHITE("Graphite", 0x161616, 0x1F1F1F, 0x262626, 0x383838, 0xEDEDED, 0x9A9A9A, 0x666666, 0x232323, 0x141414, 0x1E1E1E, false),
        LIGHT("Light", 0xEEF1F6, 0xFFFFFF, 0xF4F6FA, 0xCCD3DF, 0x1E2430, 0x5B6476, 0x8A93A6, 0xFFFFFF, 0xFAFBFD, 0xDDE3EC, true),
        OLED("OLED black", 0x000000, 0x000000, 0x050505, 0x1C1C1C, 0xE6E6E6, 0x8A8A8A, 0x555555, 0x0A0A0A, 0x000000, 0x0B0B0B, false),
        CONTRAST("High contrast", 0x000000, 0x0A0A0A, 0x111111, 0x7A7A7A, 0xFFFFFF, 0xD0D0D0, 0xA0A0A0, 0x050505, 0x000000, 0x202020, false);

        public final String label;
        public final int bg, panel, panel2, edge, text, muted, faint, node, code, grid;
        public final boolean light;

        Theme(String label, int bg, int panel, int panel2, int edge, int text, int muted, int faint, int node, int code, int grid,
              boolean light) {
            this.label = label;
            this.bg = bg;
            this.panel = panel;
            this.panel2 = panel2;
            this.edge = edge;
            this.text = text;
            this.muted = muted;
            this.faint = faint;
            this.node = node;
            this.code = code;
            this.grid = grid;
            this.light = light;
        }

        @Override public String toString() { return label; }
    }

    /** Accent colors for selection, focus and highlights. */
    public enum Accent {
        BLUE("Blue", 0x9CC4FF), VIOLET("Violet", 0xB59CFF), TEAL("Teal", 0x6FD2C0), AMBER("Amber", 0xFFC266), PINK("Pink", 0xFF8FC8),
        GREEN("Green", 0x8FE07A);

        public final String label;
        public final int rgb;

        Accent(String label, int rgb) {
            this.label = label;
            this.rgb = rgb;
        }

        @Override public String toString() { return label; }
    }

    public enum WireStyle {
        CURVED("Curved"), STRAIGHT("Straight"), STEPPED("Right angles");

        public final String label;

        WireStyle(String label) { this.label = label; }

        @Override public String toString() { return label; }
    }

    public enum GridStyle {
        LINES("Lines"), DOTS("Dots"), NONE("None");

        public final String label;

        GridStyle(String label) { this.label = label; }

        @Override public String toString() { return label; }
    }

    public Theme theme = Theme.DARK;
    public Accent accent = Accent.BLUE;
    public int fontPercent = 100;        // 80..160
    public WireStyle wires = WireStyle.CURVED;
    public float wireWidth = 2.2f;       // 1..5
    public int nodeWidth = 170;          // 130..260
    public GridStyle grid = GridStyle.LINES;
    public int gridStep = 24;            // 8..64
    public boolean snap = false;
    public boolean portNames = true;
    public boolean liveByDefault = true;
    public boolean animateWires = false;

    // ---------------------------------------------------------------- input
    public enum WheelMode {
        ZOOM("Mouse wheel zooms (mouse)"), PAN("Two-finger scroll pans, pinch zooms (touchpad)");

        public final String label;

        WheelMode(String label) { this.label = label; }

        @Override public String toString() { return label; }
    }

    /** Where Slang node code is compiled: inside the game (optional compiler add-on) or here, shipping SPIR-V. */
    public enum SlangCompiler {
        STUDIO("Studio compiles, the game loads SPIR-V"), IN_GAME("The game compiles (needs the Slang add-on)");

        public final String label;

        SlangCompiler(String label) { this.label = label; }

        @Override public String toString() { return label; }
    }

    public WheelMode wheel = WheelMode.ZOOM;
    public int zoomSpeed = 12;           // percent per wheel step, 3..40
    public boolean invertWheel = false;
    public boolean altDragPans = true;   // touchpads without a middle button
    public boolean rightDragPans = true;
    public boolean keyboardHints = true; // focus ring around the keyboard node, key names in tooltips
    public SlangCompiler slangCompiler = SlangCompiler.STUDIO;

    /** What Studio's preview compiles graphs as: Slang (Vulkan, what the game runs) or the legacy GLSL path. */
    public enum PreviewShaders {
        SLANG("Slang (Vulkan, like the game)"), GLSL_LEGACY("GLSL (legacy mode)");

        public final String label;

        PreviewShaders(String label) { this.label = label; }

        @Override public String toString() { return label; }
    }

    public PreviewShaders previewShaders = PreviewShaders.SLANG;

    /** The studio's language (en, ru, zh, es) and what it translates, like Blender's Translation preferences. */
    public String language = "en";
    public boolean translateInterface = true, translateTooltips = true, translateNodes = true, translateMessages = true;
    /** Action id -> key strokes (Swing syntax, e.g. "ctrl shift Z"); missing actions keep their defaults. */
    public java.util.Map<String, java.util.List<String>> keys = new java.util.LinkedHashMap<>();
    /** Command that starts Minecraft with Bedray (for example a Prism Launcher --launch call); empty = ask. */
    public String gameCommand = "";
    /** Play: the last choice (shader pack, world or server). */
    public String launchShaderPack = "", launchWorld = "", launchServer = "";
    /** The resource pack the studio saves materials into (inside the game folder's resourcepacks). */
    public String materialPack = "Mosaic Materials";

    String materialPackName() { return materialPack == null || materialPack.isBlank() ? "Mosaic Materials" : materialPack.trim(); }
    /** Title-bar buttons: AUTO draws traffic lights on macOS and the Mosaic set elsewhere. */
    public enum WindowButtons {
        AUTO("Match the system"), MOSAIC("Mosaic (right)"), MAC("Traffic lights (left)");
        public final String label;
        WindowButtons(String l) { label = l; }
        @Override public String toString() { return label; }
    }
    public WindowButtons windowButtons = WindowButtons.AUTO;
    /** slangc to use; empty finds it (BEDRAY_SLANGC, PATH, ~/.bedray/slang, SLANG_DIR). */
    public String slangcPath = "";
    /** Developer notes under nodes (Bedray's own comments on its functions, your notes). */
    public boolean showNotes = true;
    /** Palette libraries the user switched off (categories: Effects, Rendering, Shading, My nodes...). */
    public java.util.Set<String> hiddenLibraries = new java.util.LinkedHashSet<>();
    /** Palette / add-menu groups the user collapsed. */
    public java.util.Set<String> collapsed = new java.util.LinkedHashSet<>();
    /** Version of the default layouts: a saved layout older than {@link #LAYOUT_VERSION} is replaced once by the new default. */
    public static final int LAYOUT_VERSION = 3;
    public int layoutVersion = 0;
    /** Saved window layout (see Dock), or null for the default. */
    public String layout;
    /** Layout of the Materials workspace (the Shaders workspace uses {@link #layout}). */
    public String materialLayout;
    /** Layout of the Renderer workspace. */
    public String rendererLayout;
    /** Minecraft folder with Bedray (resourcepacks/ for materials); empty: found from the shader pack path. */
    public String gameDir = "";
    /** A client jar to take vanilla textures from; empty: found in launcher and build caches. */
    public String vanillaJar = "";
    /** Preview resolution (the G-buffer and every pass of the graph run at this size). */
    public int previewWidth = 640, previewHeight = 360;
    /** The preview renders at the panel's own size and shape (times previewScale) instead of previewWidth x previewHeight. */
    public boolean previewFit = true;
    /** Fit panel: percent of the panel's pixels the world and the graph run at (lower = faster on a laptop). */
    public int previewScale = 60;
    /** Fit panel: the longest side never goes over this many pixels. */
    public int previewMaxSide = 1920;
    /** Look of the preview world (PreviewWorld.LOOK keys); missing keys use their defaults. */
    public java.util.Map<String, double[]> previewLook = new java.util.LinkedHashMap<>();
    // ---------------------------------------------------------------- editor
    /** A node with more inputs than this shows only the wired, required and changed ones (Ctrl+H shows all). */
    public int compactInputs = 6;          // 2..24
    /** Overview of the whole graph in the corner of the canvas (click or drag in it to move the view). */
    public boolean minimap = true;
    /** Pause after the last edit before the graph is compiled and saved (ms). */
    public int compileDelayMs = 350;       // 100..3000
    /** Fit the view to the graph when a graph or template is opened. */
    public boolean fitOnOpen = true;
    /** Hints and second lines (what a Scene row does, how to use a panel); off keeps the studio quiet - tooltips still tell. */
    public boolean showHints = false;
    /** Hover lifts, fades, page transitions and the Peek windows ease in; off: everything instant. */
    public boolean animations = true;
    /** Area header buttons (split, maximize, pop out, close) only on the area under the pointer. */
    public boolean hoverAreaButtons = true;
    /** Status bar and preview footer in full (node counts, folding, GPU per pass) or short. */
    public boolean detailedStatus = false;
    /** Most recent files (File > Open recent, command palette). */
    public java.util.List<String> recentFiles = new java.util.ArrayList<>();
    /** Commands used last in the command palette (shown first). */
    public java.util.List<String> paletteRecent = new java.util.ArrayList<>();

    // ---------------------------------------------------------------- preview
    /** Preview frames per second at most (the GPU may give fewer). */
    public int previewFps = 12;            // 2..120
    /** Most of the GPU's time the preview may take (percent): it waits at least as long as a heavy frame took, so the studio stays smooth. */
    public int previewGpuShare = 40;       // 10..100
    /** When the studio window is not the active one, the preview draws one frame every {@link #previewBackgroundMs}. */
    public boolean previewIdleInBackground = true;
    public int previewBackgroundMs = 2000;   // 250..30000
    /** Seconds without a change (camera, graph, look) after which the preview slows to {@link #previewIdleFps} (0: never). */
    public int previewIdleSeconds = 8;       // 0..300
    public int previewIdleFps = 2;           // 1..30
    /** Shortest pause between two preview frames (ms). */
    public int previewMinPauseMs = 5;        // 0..1000
    /** Compare > Difference: how many times the difference is brightened. */
    public double previewDiffGain = 4;       // 1..64
    /** View > Clipping: a channel at or above this (0..255) is clipped white, all channels at or below the low one are crushed black. */
    public int previewClipHigh = 250, previewClipLow = 5;
    /** View > False colour: the brightness shown as white (1 = the brightest pixel value). */
    public double previewFalseColourMax = 1.0; // 0.05..1
    /** Minimap size in pixels at most. */
    public int minimapWidth = 170, minimapHeight = 110;
    /** Length of File > Open recent and of the command palette's history. */
    public int recentMax = 12, paletteRecentMax = 16;
    /** Degrees the preview camera turns per pixel of mouse drag. */
    public double previewLookSpeed = 0.3;  // 0.05..2
    /** Blocks the preview camera moves per key press (Ctrl: x3). */
    public double previewFlySpeed = 0.6;   // 0.1..8
    /** Blocks per wheel step. */
    public double previewWheelSpeed = 1.5; // 0.1..16
    public boolean previewInvertY = false;
    /** Bilinear filtering when the preview image is scaled to the view; off shows exact pixels. */
    public boolean previewSmooth = true;
    /** Day cycle while the preview plays: Minecraft ticks per second (0 = time stands still, 20 = the game's speed). */
    public int previewDaySpeed = 0;        // 0..2400
    /** The line under the preview with the device, size and GPU time of every pass. */
    public boolean previewInfo = true;
    /** The preview world: "" the game's capture (else the built-in landscape), "builtin", "game", or the folder of a save. */
    public String previewWorld = "";
    /** Columns per side of the far land read from a save around the camera (0: none). */
    public int previewFarSize = 384;      // 0..1024
    /** Biome the preview tints grass and leaves for (the game's temperature and downfall; plains 0.8 / 0.4). */
    public double previewBiomeTemperature = 0.8, previewBiomeDownfall = 0.4;
    /** Saved preview cameras: name -> x, y, z, yaw, pitch, time of day (0 noon). Keys 1..9 recall them. */
    public java.util.Map<String, double[]> previewViews = new java.util.LinkedHashMap<>();

    /** Heap of the Studio process the game starts (J), in MB: the game runs beside it. */
    /** Interface scale of every window in percent (0: the system's own scale); applies next start. */
    public int uiScale = 0;
    public int studioMemoryMb = 1024;     // 384..8192

    /** The start screen (projects) when Studio starts without a file. */
    public boolean showStartScreen = true;
    /** Where new projects go when the game folder is unknown (empty: ~/.bedray/projects). */
    public String projectsDir = "";
    /** Author written into new projects' cards. */
    public String projectAuthor = "";

    /** Last files of each workspace. */
    public String lastShader = "", lastMaterial = "";
    /** What an AI agent may do through the mosaic command (Settings > Agent). Off until the user turns it on. */
    public static final class Agent {
        public boolean enabled = false;
        public boolean editGraphs = true;
        public boolean editMaterials = true;
        public boolean editDesign = false;
        public boolean compile = true;
    }

    public Agent agent = new Agent();

    /** Document tabs of the last session ("SHADERS|path", "MATERIALS|path"). */
    public java.util.List<String> openTabs = new java.util.ArrayList<>();

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static Path file() {
        String custom = System.getProperty("mosaic.settings"); // a separate settings file (tests, portable installs)
        if (custom != null && !custom.isBlank()) return Path.of(custom);
        return Path.of(System.getProperty("user.home"), ".bedray", "mosaic-studio.json");
    }

    /** When this process last wrote the settings file: a newer file came from outside (the mosaic command). */
    static volatile long ownWrite = -1;

    public static StudioSettings load() {
        try {
            Path f = file();
            if (!Files.isRegularFile(f)) return new StudioSettings();
            StudioSettings s = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), StudioSettings.class);
            return s == null ? new StudioSettings() : s.sanitized();
        } catch (Exception e) {
            return new StudioSettings();
        }
    }

    public void save() {
        try {
            Path f = file();
            Files.createDirectories(f.getParent());
            Files.writeString(f, GSON.toJson(sanitized()), StandardCharsets.UTF_8);
            ownWrite = Files.getLastModifiedTime(f).toMillis();
        } catch (Exception ignored) {
            // settings are a convenience; failing to save must not break editing
        }
    }

    public StudioSettings sanitized() {
        if (theme == null) theme = Theme.DARK;
        if (accent == null) accent = Accent.BLUE;
        if (wires == null) wires = WireStyle.CURVED;
        if (grid == null) grid = GridStyle.LINES;
        fontPercent = Math.clamp(fontPercent, 80, 160);
        wireWidth = Math.clamp(wireWidth, 1f, 5f);
        nodeWidth = Math.clamp(nodeWidth, 130, 260);
        gridStep = Math.clamp(gridStep, 8, 64);
        if (wheel == null) wheel = WheelMode.ZOOM;
        if (slangCompiler == null) slangCompiler = SlangCompiler.STUDIO;
        if (previewShaders == null) previewShaders = PreviewShaders.SLANG;
        if (language == null || language.isBlank()) language = "en";
        if (openTabs == null) openTabs = new java.util.ArrayList<>();
        if (agent == null) agent = new Agent();
        zoomSpeed = Math.clamp(zoomSpeed, 3, 40);
        if (keys == null) keys = new java.util.LinkedHashMap<>();
        if (hiddenLibraries == null) hiddenLibraries = new java.util.LinkedHashSet<>();
        if (collapsed == null) collapsed = new java.util.LinkedHashSet<>();
        previewWidth = Math.clamp(previewWidth, 160, 3840);
        previewScale = Math.clamp(previewScale, 20, 200);
        previewMaxSide = Math.clamp(previewMaxSide, 320, 3840);
        previewHeight = Math.clamp(previewHeight, 90, 2160);
        if (previewLook == null) previewLook = new java.util.LinkedHashMap<>();
        if (layoutVersion < LAYOUT_VERSION) { // 2: the Preview in the default layout; 3: the Scene (outliner) beside the nodes
            layout = null;
            layoutVersion = LAYOUT_VERSION;
        }
        compactInputs = Math.clamp(compactInputs, 2, 24);
        compileDelayMs = Math.clamp(compileDelayMs, 100, 3000);
        if (recentFiles == null) recentFiles = new java.util.ArrayList<>();
        if (paletteRecent == null) paletteRecent = new java.util.ArrayList<>();
        previewFps = Math.clamp(previewFps, 2, 120);
        previewGpuShare = Math.clamp(previewGpuShare, 10, 100);
        previewBackgroundMs = Math.clamp(previewBackgroundMs, 250, 30000);
        previewMinPauseMs = Math.clamp(previewMinPauseMs, 0, 1000);
        previewIdleSeconds = Math.clamp(previewIdleSeconds, 0, 300);
        previewIdleFps = Math.clamp(previewIdleFps, 1, 30);
        previewDiffGain = Math.clamp(previewDiffGain, 1.0, 64.0);
        previewClipHigh = Math.clamp(previewClipHigh, 1, 255);
        previewClipLow = Math.clamp(previewClipLow, 0, 254);
        previewFalseColourMax = Math.clamp(previewFalseColourMax, 0.05, 1.0);
        minimapWidth = Math.clamp(minimapWidth, 80, 600);
        minimapHeight = Math.clamp(minimapHeight, 50, 400);
        recentMax = Math.clamp(recentMax, 1, 50);
        paletteRecentMax = Math.clamp(paletteRecentMax, 0, 100);
        previewLookSpeed = Math.clamp(previewLookSpeed, 0.05, 2.0);
        previewFlySpeed = Math.clamp(previewFlySpeed, 0.1, 8.0);
        previewWheelSpeed = Math.clamp(previewWheelSpeed, 0.1, 16.0);
        previewDaySpeed = Math.clamp(previewDaySpeed, 0, 2400);
        if (previewViews == null) previewViews = new java.util.LinkedHashMap<>();
        if (previewWorld == null) previewWorld = "";
        if (projectsDir == null) projectsDir = "";
        studioMemoryMb = Math.clamp(studioMemoryMb, 384, 8192);
        if (uiScale != 0) uiScale = Math.clamp(uiScale, 75, 200);
        if (projectAuthor == null) projectAuthor = "";
        previewFarSize = Math.clamp(previewFarSize, 0, 1024);
        previewBiomeTemperature = Math.clamp(previewBiomeTemperature, -1.0, 2.0);
        previewBiomeDownfall = Math.clamp(previewBiomeDownfall, 0.0, 1.0);
        return this;
    }

    /** Puts a file first in the recent list (at most {@link #recentMax}). */
    public void remember(java.nio.file.Path p) {
        if (p == null) return;
        String s = p.toAbsolutePath().normalize().toString();
        recentFiles.remove(s);
        recentFiles.add(0, s);
        while (recentFiles.size() > recentMax) recentFiles.remove(recentFiles.size() - 1);
    }

    public StudioSettings copy() { return GSON.fromJson(GSON.toJson(this), StudioSettings.class).sanitized(); }

    @Override public String toString() { return GSON.toJson(this).toLowerCase(Locale.ROOT); }
}

package io.github.andrexarlay.vulkancompat.shaderhost.mosaic.studio;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.github.andrexarlay.vulkancompat.shaderhost.mosaic.studio.StudioUi.*;

/**
 * Play: start the game with the shader pack, the resource packs (materials) and the world you pick. Writes the choice into
 * the game folder (config/bedray-mosaic.properties for the shader pack, options.txt for resource packs and full screen,
 * a backup of options.txt first) and starts the launcher of the instance (Freesm, Prism: --launch, --world, --server) or
 * the command from Settings > Game. The studio and the start screen both open it.
 */
final class LaunchDialog {

    private LaunchDialog() {}

    /** Opens the dialog; {@code preferredPack} is preselected (the open project). Returns true when the game was started. */
    static boolean open(Component owner, Path gameDir, String preferredPack, java.util.function.Consumer<String> say) {
        StudioSettings s = StudioUi.settings;
        if (gameDir == null || !Files.isDirectory(gameDir)) {
            StudioChooser fc = new StudioChooser(s.gameDir);
            fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            fc.setDialogTitle("The game folder (the one with shaderpacks and resourcepacks)");
            if (fc.showOpenDialog(owner) != JFileChooser.APPROVE_OPTION) return false;
            gameDir = fc.getSelectedFile().toPath();
            s.gameDir = gameDir.toString();
            s.save();
        }
        Path gd = gameDir;
        Window w = owner == null ? null : owner instanceof Window ww ? ww : SwingUtilities.getWindowAncestor(owner);
        JDialog d = new JDialog(w, "Play", Dialog.ModalityType.APPLICATION_MODAL);
        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(BG);
        d.setContentPane(root);

        JPanel form = new Track(); // follows the window's width: long paths and commands are cut, never scrolled sideways
        form.setLayout(new BoxLayout(form, BoxLayout.Y_AXIS));
        form.setOpaque(false);
        form.setBorder(new EmptyBorder(18, 22, 10, 22));
        JLabel title = label("Play", TEXT);
        title.setFont(UI_B.deriveFont(UI_B.getSize2D() + 8));
        title.setAlignmentX(0);
        form.add(title);
        JLabel where = label(instanceName(gd) == null ? gd.toString() : "Instance " + instanceName(gd), FAINT);
        where.setToolTipText(gd.toString());
        where.setFont(UI_S);
        where.setAlignmentX(0);
        form.add(where);
        form.add(Box.createVerticalStrut(14));

        // shader pack
        List<String> packs = new ArrayList<>(List.of("None (the game's own picture)"));
        Map<String, Boolean> mosaic = new LinkedHashMap<>();
        for (Path p : list(gd.resolve("shaderpacks"))) {
            String n = p.getFileName().toString();
            packs.add(n);
            mosaic.put(n, Files.isRegularFile(p.resolve("shaders/bedray/mosaic.json")) || Files.isRegularFile(p.resolve("shaders/bedray/rt.comp")));
        }
        JComboBox<String> pack = new JComboBox<>(packs.toArray(new String[0]));
        pack.setRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean sel, boolean f) {
                JLabel c = (JLabel) super.getListCellRendererComponent(l, v, i, sel, f);
                if (Boolean.TRUE.equals(mosaic.get(String.valueOf(v)))) c.setText(v + "   (Mosaic)");
                return c;
            }
        });
        String current = preferredPack != null ? preferredPack : s.launchShaderPack;
        if (current != null && packs.contains(current)) pack.setSelectedItem(current);
        section(form, "Shader pack", "What renders the world: a Mosaic project or any pack Bedray runs");
        row(form, pack);

        // resource packs (materials)
        Path options = gd.resolve("options.txt");
        List<String> enabled = enabledPacks(options);
        JPanel checks = new JPanel(new GridLayout(0, 2, 6, 2));
        checks.setOpaque(false);
        Map<String, JCheckBox> boxes = new LinkedHashMap<>();
        for (Path p : list(gd.resolve("resourcepacks"))) {
            String n = p.getFileName().toString();
            JCheckBox cb = new JCheckBox(n, enabled.contains("file/" + n));
            cb.setOpaque(false);
            cb.setForeground(TEXT);
            cb.setFont(UI_S);
            if (n.equals(s.materialPackName())) cb.setText(n + "   (materials)");
            boxes.put(n, cb);
            checks.add(cb);
        }
        section(form, "Resource packs", "Materials and textures; the ones ticked are on, in this order after the game's own");
        if (boxes.isEmpty()) {
            JLabel none = label("No resource packs in this game folder yet (materials you save make one)", FAINT);
            none.setFont(UI_S);
            row(form, none);
        } else row(form, checks);

        // world, server, screen
        List<String> worlds = new ArrayList<>(List.of("Title screen"));
        List<Path> saves = list(gd.resolve("saves"));
        saves.sort((a, b) -> Long.compare(ProjectInfo.mtime(b), ProjectInfo.mtime(a)));
        for (Path p : saves) if (Files.isDirectory(p)) worlds.add(p.getFileName().toString());
        JComboBox<String> world = new JComboBox<>(worlds.toArray(new String[0]));
        if (s.launchWorld != null && worlds.contains(s.launchWorld)) world.setSelectedItem(s.launchWorld);
        JTextField server = field(s.launchServer == null ? "" : s.launchServer);
        server.setToolTipText("A server address to join instead of a world (empty: none)");
        section(form, "Start in", "A world opens right away (newest first); or a server; or the title screen");
        JPanel ws = new JPanel(new GridLayout(1, 2, 8, 0));
        ws.setOpaque(false);
        ws.add(world);
        ws.add(server);
        row(form, ws);
        JCheckBox full = new JCheckBox("Full screen", fullscreen(options));
        full.setOpaque(false);
        full.setForeground(TEXT);
        full.setAlignmentX(0);
        form.add(Box.createVerticalStrut(6));
        form.add(full);

        // how it starts
        String auto = launcherCommand(gd);
        JTextField cmd = field(s.gameCommand != null && !s.gameCommand.isBlank() ? s.gameCommand : auto == null ? "" : auto);
        cmd.setToolTipText("The command that starts the game; --world / --server are added for Freesm and Prism");
        section(form, "Command", auto != null ? "Found the launcher of this instance" : "No launcher found for this folder: the command that starts the game");
        row(form, cmd);
        String forced = forcedPack(gd);
        JCheckBox unforce = new JCheckBox("The instance's JVM arguments force " + forced + ": use this choice instead (removes -Dbedray.customrt)", true);
        unforce.setOpaque(false);
        unforce.setForeground(WARN);
        unforce.setFont(UI_S);
        unforce.setAlignmentX(0);
        if (forced != null) form.add(unforce);

        JScrollPane sp = scroll(form);
        sp.setBorder(null);
        sp.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        root.add(sp, BorderLayout.CENTER);
        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 8));
        bottom.setBackground(PANEL2);
        boolean[] started = {false};
        JButton cancel = button("Cancel", null, d::dispose);
        JButton play = button("Play", "Write the choice into the game folder and start the game", () -> {
            try {
                String chosen = pack.getSelectedIndex() <= 0 ? "" : (String) pack.getSelectedItem();
                Path cfg = gd.resolve("config/bedray-mosaic.properties");
                Files.createDirectories(cfg.getParent());
                Files.writeString(cfg, "# Written by Mosaic Studio (Play): the shader pack Bedray runs when no -Dbedray.customrt is given\nshaderPack=" + chosen + "\n",
                    StandardCharsets.UTF_8);
                List<String> on = new ArrayList<>();
                for (var e : boxes.entrySet()) if (e.getValue().isSelected()) on.add(e.getKey());
                writeOptions(options, on, full.isSelected());
                if (forced != null && unforce.isSelected()) unforce(gd);
                s.launchShaderPack = chosen;
                s.launchWorld = world.getSelectedIndex() <= 0 ? "" : (String) world.getSelectedItem();
                s.launchServer = server.getText().trim();
                if (!cmd.getText().trim().equals(auto == null ? "" : auto)) s.gameCommand = cmd.getText().trim();
                s.save();
                String line = cmd.getText().trim();
                if (line.isEmpty()) {
                    JOptionPane.showMessageDialog(d, "No command to start the game: set it in the Command field.");
                    return;
                }
                boolean prismLike = line.toLowerCase(Locale.ROOT).contains("--launch");
                if (prismLike && !s.launchServer.isEmpty()) line += " --server \"" + s.launchServer + "\"";
                else if (prismLike && !s.launchWorld.isEmpty()) line += " --world \"" + s.launchWorld + "\"";
                boolean win = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
                ProcessBuilder pb = win ? new ProcessBuilder("cmd", "/c", line) : new ProcessBuilder("sh", "-c", line);
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                pb.start();
                if (say != null) say.accept("Starting the game: " + (chosen.isEmpty() ? "no shader pack" : chosen) + (on.isEmpty() ? "" : ", " + on.size() + " resource pack(s)")
                    + (s.launchWorld.isEmpty() ? "" : ", world " + s.launchWorld));
                started[0] = true;
                d.dispose();
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(d, "Could not start: " + ex.getMessage());
            }
        });
        play.setBackground(SELECT.darker());
        play.setForeground(Color.WHITE);
        bottom.add(cancel);
        bottom.add(play);
        root.add(bottom, BorderLayout.SOUTH);
        d.getRootPane().setDefaultButton(play);
        Rectangle scr = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        d.setSize(Math.min(640, scr.width - 40), Math.min(640, scr.height - 40));
        d.setLocationRelativeTo(w);
        d.setVisible(true);
        return started[0];
    }

    /** A column that is as wide as its scroll pane. */
    private static final class Track extends JPanel implements Scrollable {
        @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
        @Override public int getScrollableUnitIncrement(Rectangle r, int o, int dir) { return 24; }
        @Override public int getScrollableBlockIncrement(Rectangle r, int o, int dir) { return r.height; }
        @Override public boolean getScrollableTracksViewportWidth() { return true; }
        @Override public boolean getScrollableTracksViewportHeight() { return false; }
    }

    private static void section(JPanel form, String title, String help) {
        form.add(Box.createVerticalStrut(12));
        JLabel t = label(title, TEXT);
        t.setFont(UI_B);
        t.setAlignmentX(0);
        form.add(t);
        JLabel h = label(help, FAINT);
        h.setFont(UI_S);
        h.setAlignmentX(0);
        form.add(h);
        form.add(Box.createVerticalStrut(5));
    }

    private static void row(JPanel form, JComponent c) {
        c.setAlignmentX(0);
        c.setMaximumSize(new Dimension(Integer.MAX_VALUE, c.getPreferredSize().height));
        c.setPreferredSize(new Dimension(100, c.getPreferredSize().height)); // the column's width decides, not the content
        form.add(c);
    }

    private static List<Path> list(Path dir) {
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) return out;
        try (var st = Files.list(dir)) {
            for (Path p : (Iterable<Path>) st::iterator) {
                String n = p.getFileName().toString();
                if (n.startsWith(".")) continue;
                if (Files.isDirectory(p) || n.toLowerCase(Locale.ROOT).endsWith(".zip")) out.add(p);
            }
        } catch (Exception ignored) {
            // unreadable: an empty list
        }
        out.sort((a, b) -> a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString()));
        return out;
    }

    /** The resourcePacks list of options.txt (as written: "vanilla", "file/<name>"...). */
    static List<String> enabledPacks(Path options) {
        List<String> out = new ArrayList<>();
        try {
            for (String l : Files.readAllLines(options, StandardCharsets.UTF_8))
                if (l.startsWith("resourcePacks:")) {
                    var arr = com.google.gson.JsonParser.parseString(l.substring("resourcePacks:".length())).getAsJsonArray();
                    for (var e : arr) out.add(e.getAsString());
                }
        } catch (Exception ignored) {
            // no options yet
        }
        return out;
    }

    private static boolean fullscreen(Path options) {
        try {
            return Files.readAllLines(options, StandardCharsets.UTF_8).stream().anyMatch(l -> l.trim().equals("fullscreen:true"));
        } catch (Exception e) {
            return false;
        }
    }

    /** Rewrites resourcePacks (the game's own entries kept first, then the chosen files in their order) and fullscreen. */
    private static void writeOptions(Path options, List<String> files, boolean full) throws java.io.IOException {
        List<String> lines = Files.exists(options) ? new ArrayList<>(Files.readAllLines(options, StandardCharsets.UTF_8)) : new ArrayList<>();
        Path backup = options.resolveSibling("options.txt.mosaic-backup");
        if (Files.exists(options) && !Files.exists(backup)) Files.copy(options, backup);
        List<String> old = enabledPacks(options);
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        for (String o : old) if (!o.startsWith("file/")) arr.add(o);
        for (String o : old) if (o.startsWith("file/") && files.contains(o.substring(5))) arr.add(o); // the order they had
        for (String f : files) if (!old.contains("file/" + f)) arr.add("file/" + f);
        if (arr.isEmpty() || !old.contains("vanilla") && arr.size() == files.size()) arr.add(new com.google.gson.JsonPrimitive("vanilla"));
        boolean rp = false, fs = false;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).startsWith("resourcePacks:")) { lines.set(i, "resourcePacks:" + arr); rp = true; }
            if (lines.get(i).startsWith("fullscreen:")) { lines.set(i, "fullscreen:" + full); fs = true; }
        }
        if (!rp) lines.add("resourcePacks:" + arr);
        if (!fs) lines.add("fullscreen:" + full);
        Files.write(options, lines, StandardCharsets.UTF_8);
    }

    /** The instance folder name when the game folder is <launcher>/instances/<name>/minecraft (or .minecraft). */
    static String instanceName(Path gameDir) {
        Path inst = gameDir.getParent();
        if (inst == null || inst.getParent() == null || inst.getParent().getFileName() == null) return null;
        return inst.getParent().getFileName().toString().equals("instances") ? inst.getFileName().toString() : null;
    }

    /** "<launcher.exe>" --launch "<instance>" for a Freesm / Prism / PolyMC / MultiMC instance, or null. */
    static String launcherCommand(Path gameDir) {
        String id = instanceName(gameDir);
        if (id == null) return null;
        String root = gameDir.getParent().getParent().getParent().getFileName().toString();
        String local = System.getenv("LOCALAPPDATA"), pf = System.getenv("ProgramFiles");
        String[][] known = {{"FreesmLauncher", "freesmlauncher.exe"}, {"PrismLauncher", "prismlauncher.exe"}, {"PolyMC", "polymc.exe"}, {"MultiMC", "MultiMC.exe"}};
        for (String[] k : known) {
            if (!root.equalsIgnoreCase(k[0]) && !root.toLowerCase(Locale.ROOT).contains(k[0].toLowerCase(Locale.ROOT).replace("launcher", ""))) continue;
            for (String base : new String[] {local == null ? null : local + "/Programs/" + k[0], pf == null ? null : pf + "/" + k[0],
                gameDir.getParent().getParent().getParent().toString()}) {
                if (base == null) continue;
                Path exe = Path.of(base, k[1]);
                if (Files.isRegularFile(exe)) return "\"" + exe + "\" --launch \"" + id + "\"";
            }
        }
        return null;
    }

    /** The pack an instance forces with -Dbedray.customrt in its instance.cfg, or null. */
    static String forcedPack(Path gameDir) {
        Path cfg = gameDir.getParent() == null ? null : gameDir.getParent().resolve("instance.cfg");
        if (cfg == null || !Files.isRegularFile(cfg)) return null;
        try {
            for (String l : Files.readAllLines(cfg, StandardCharsets.UTF_8)) {
                var m = java.util.regex.Pattern.compile("-Dbedray\\.customrt=([^\\s\"]+)").matcher(l);
                if (l.startsWith("JvmArgs") && m.find()) return m.group(1);
            }
        } catch (Exception ignored) {
            // unreadable
        }
        return null;
    }

    private static void unforce(Path gameDir) throws java.io.IOException {
        Path cfg = gameDir.getParent().resolve("instance.cfg");
        List<String> lines = new ArrayList<>(Files.readAllLines(cfg, StandardCharsets.UTF_8));
        Path backup = cfg.resolveSibling("instance.cfg.mosaic-backup");
        if (!Files.exists(backup)) Files.copy(cfg, backup);
        for (int i = 0; i < lines.size(); i++)
            if (lines.get(i).startsWith("JvmArgs")) lines.set(i, lines.get(i).replaceAll("\\s*-Dbedray\\.customrt=[^\\s\"]+", "").replace("=\" ", "=\""));
        Files.write(cfg, lines, StandardCharsets.UTF_8);
    }
}

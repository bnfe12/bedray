package io.github.andrexarlay.vulkancompat.shaderhost.mosaic.studio;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.swing.*;
import java.awt.*;
import java.awt.event.AWTEventListener;
import java.awt.event.ContainerEvent;
import java.awt.event.WindowEvent;
import java.beans.PropertyChangeListener;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Mosaic Studio in other languages, like Blender's Translation preferences: a language and what it affects - the
 * interface (labels, buttons, menus), tooltips, node names (nodes, categories, templates) and messages (status lines,
 * problems). Dictionaries are assets/bedray/mosaic/i18n/<code>.json, English text to translation; a text without an
 * entry stays English. Swing components are translated where they appear (a window-wide hook), painted texts call
 * {@link #ui}, {@link #tip}, {@link #node} or {@link #msg} themselves.
 */
final class I18n {

    private I18n() {}

    enum Lang {
        EN("en", "English"), RU("ru", "Русский"), ZH("zh", "简体中文"), ES("es", "Español");

        final String code, label;

        Lang(String code, String label) {
            this.code = code;
            this.label = label;
        }

        @Override public String toString() { return label; }
    }

    private static volatile Map<String, String> dict = Map.of();
    /** UPPER-CASE headings (the code upper-cases them before they show): the same entries, keyed in upper case. */
    private static volatile Map<String, String> upper = Map.of();
    private static volatile Set<String> nodeNames = Set.of();
    private static volatile Lang current = Lang.EN;
    private static final String ORIGINAL = "mosaic.i18n.text", ORIGINAL_TIP = "mosaic.i18n.tip", HOOKED = "mosaic.i18n.hooked";

    static Lang lang() { return current; }

    private static StudioSettings s() { return StudioUi.settings; }

    /** Loads the dictionary of the settings' language (English: none). */
    static synchronized void load() {
        StudioSettings st = s();
        Lang l = Lang.EN;
        if (st != null && st.language != null) for (Lang x : Lang.values()) if (x.code.equals(st.language)) l = x;
        current = l;
        Map<String, String> d = new HashMap<>();
        if (l != Lang.EN) {
            try (InputStream in = I18n.class.getResourceAsStream("/assets/bedray/mosaic/i18n/" + l.code + ".json")) {
                if (in != null) {
                    JsonObject o = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                    for (var e : o.entrySet()) if (e.getValue().isJsonPrimitive()) d.put(e.getKey(), e.getValue().getAsString());
                }
            } catch (Exception ignored) {
                // no dictionary: English
            }
        }
        dict = d;
        Map<String, String> u = new HashMap<>();
        for (var e : d.entrySet()) u.putIfAbsent(e.getKey().toUpperCase(java.util.Locale.ROOT), e.getValue().toUpperCase(java.util.Locale.ROOT));
        upper = u;
        Set<String> names = new HashSet<>();
        try {
            for (var e : io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicCatalog.all()) {
                names.add(e.label());
                names.add(e.category().label);
            }
            for (var f : io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicEffects.all()) {
                names.add(f.label());
                names.add(f.category());
            }
            for (var t : io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicTemplates.all()) names.add(t.name());
        } catch (RuntimeException | LinkageError ignored) {
            // the libraries load later
        }
        nodeNames = names;
    }

    /** The font face that shows this language (Segoe UI has no Chinese). */
    static String fontFace(String wanted) {
        if (current != Lang.ZH) return wanted;
        for (String f : new String[] {"Microsoft YaHei UI", "Microsoft YaHei", "Noto Sans CJK SC", "PingFang SC"})
            if (new Font(f, Font.PLAIN, 12).canDisplay('中') && new Font(f, Font.PLAIN, 12).getFamily().equals(f)) return f;
        return Font.DIALOG; // the logical font falls back to a font with the glyphs
    }

    private static String lookup(String s) {
        if (s == null || s.isEmpty() || dict.isEmpty()) return s;
        String t = dict.get(s);
        if (t != null) return t;
        String trimmed = s.strip();
        if (!trimmed.equals(s)) {
            t = dict.get(trimmed);
            if (t != null) return s.substring(0, s.indexOf(trimmed)) + t + s.substring(s.indexOf(trimmed) + trimmed.length());
        }
        for (String end : new String[] {"...", ":", "  >", " >"})
            if (s.endsWith(end) && s.length() > end.length()) {
                t = dict.get(s.substring(0, s.length() - end.length()));
                if (t != null) return t + end;
            }
        if (s.startsWith("<html>")) return html(s);
        if (s.length() > 2 && s.equals(s.toUpperCase(java.util.Locale.ROOT))) {
            t = upper.get(s);
            if (t != null) return t;
        }
        return s;
    }

    /** HTML text: every run of text between tags is looked up on its own. */
    private static String html(String s) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        boolean any = false;
        while (i < s.length()) {
            int lt = s.indexOf('<', i);
            if (lt < 0) lt = s.length();
            String run = s.substring(i, lt);
            String tr = run.isBlank() ? run : dict.get(run.strip());
            if (tr != null && !run.isBlank()) {
                any = true;
                out.append(run, 0, run.indexOf(run.strip())).append(tr).append(run.substring(run.indexOf(run.strip()) + run.strip().length()));
            } else out.append(run);
            int gt = lt < s.length() ? s.indexOf('>', lt) : -1;
            if (gt < 0) {
                out.append(s.substring(lt));
                break;
            }
            out.append(s, lt, gt + 1);
            i = gt + 1;
        }
        return any ? out.toString() : s;
    }

    private static boolean on(java.util.function.Predicate<StudioSettings> what) {
        StudioSettings st = s();
        return current != Lang.EN && st != null && what.test(st);
    }

    /** Interface text (labels, buttons, menus, panel titles); node names follow the node-name switch. */
    static String ui(String s) {
        if (s != null && nodeNames.contains(s)) return node(s);
        return on(st -> st.translateInterface) ? lookup(s) : s;
    }

    static String tip(String s) { return on(st -> st.translateTooltips) ? lookup(s) : s; }

    static String node(String s) { return on(st -> st.translateNodes) ? lookup(s) : s; }

    static String msg(String s) { return on(st -> st.translateMessages) ? lookup(s) : s; }

    // ---------------------------------------------------------------- Swing hook

    private static boolean installed;

    /** Translates every window's components as they appear and whenever their text changes. */
    static void install() {
        load();
        if (installed) return;
        installed = true;
        Toolkit.getDefaultToolkit().addAWTEventListener((AWTEventListener) e -> {
            if (e instanceof ContainerEvent ce && ce.getID() == ContainerEvent.COMPONENT_ADDED) translateTree(ce.getChild());
            else if (e instanceof WindowEvent we && we.getID() == WindowEvent.WINDOW_OPENED) translateTree(we.getWindow());
        }, AWTEvent.CONTAINER_EVENT_MASK | AWTEvent.WINDOW_EVENT_MASK);
        for (Window w : Window.getWindows()) translateTree(w);
    }

    /** After a language or switch change: every open window again, from the English it remembered. */
    static void refreshAll() {
        load();
        for (Window w : Window.getWindows()) {
            translateTree(w);
            w.repaint();
        }
    }

    static void translateTree(Component c) {
        if (c == null) return;
        if (c instanceof JComponent j) hook(j);
        if (c instanceof Container ct) for (Component ch : ct.getComponents()) translateTree(ch);
        if (c instanceof JMenu m) for (Component ch : m.getMenuComponents()) translateTree(ch);
    }

    private static final PropertyChangeListener WATCH = ev -> {
        JComponent j = (JComponent) ev.getSource();
        if (Boolean.TRUE.equals(j.getClientProperty("mosaic.i18n.busy"))) return;
        if ("text".equals(ev.getPropertyName())) {
            j.putClientProperty(ORIGINAL, ev.getNewValue());
            apply(j);
        } else if ("ToolTipText".equals(ev.getPropertyName())) {
            j.putClientProperty(ORIGINAL_TIP, ev.getNewValue());
            apply(j);
        }
    };

    private static void hook(JComponent j) {
        boolean text = j instanceof JLabel || j instanceof AbstractButton;
        if (j.getClientProperty(HOOKED) == null) {
            j.putClientProperty(HOOKED, Boolean.TRUE);
            if (text) j.putClientProperty(ORIGINAL, textOf(j));
            j.putClientProperty(ORIGINAL_TIP, j.getToolTipText());
            j.addPropertyChangeListener("text", WATCH);
            j.addPropertyChangeListener("ToolTipText", WATCH);
            if (j instanceof JTabbedPane tp) {
                String[] titles = new String[tp.getTabCount()];
                for (int i = 0; i < titles.length; i++) titles[i] = tp.getTitleAt(i);
                j.putClientProperty("mosaic.i18n.tabs", titles);
            }
        }
        apply(j);
    }

    private static String textOf(JComponent j) {
        return j instanceof JLabel l ? l.getText() : j instanceof AbstractButton b ? b.getText() : null;
    }

    private static void apply(JComponent j) {
        j.putClientProperty("mosaic.i18n.busy", Boolean.TRUE);
        try {
            Object o = j.getClientProperty(ORIGINAL);
            if (o instanceof String s) {
                String t = ui(s);
                if (j instanceof JLabel l && !t.equals(l.getText())) l.setText(t);
                else if (j instanceof AbstractButton b && !t.equals(b.getText())) b.setText(t);
            }
            Object tip = j.getClientProperty(ORIGINAL_TIP);
            if (tip instanceof String s) {
                String t = tip(s);
                if (!t.equals(j.getToolTipText())) j.setToolTipText(t);
            }
            if (j instanceof JTabbedPane tp && j.getClientProperty("mosaic.i18n.tabs") instanceof String[] titles)
                for (int i = 0; i < Math.min(titles.length, tp.getTabCount()); i++) tp.setTitleAt(i, ui(titles[i]));
        } finally {
            j.putClientProperty("mosaic.i18n.busy", null);
        }
    }
}

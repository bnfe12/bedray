package io.github.andrexarlay.vulkancompat.shaderhost.mosaic.studio;

import javax.swing.*;
import javax.swing.text.*;
import java.awt.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.github.andrexarlay.vulkancompat.shaderhost.mosaic.studio.StudioUi.*;

/**
 * A code view with Slang highlighting: keywords, types, built-in functions, Mosaic's helpers (mosaic*), numbers,
 * strings, comments and line numbers. No wrapping; tabs four spaces wide. Used for node code and the Code panel.
 */
final class CodeArea extends JTextPane {

    private static final Pattern TOKENS = Pattern.compile(
        "(?<comment>//[^\\n]*|/\\*[\\s\\S]*?\\*/)"
            + "|(?<line>(?m)^ {0,3}\\d+  )"
            + "|(?<string>\"[^\"\\n]*\")"
            + "|(?<attr>\\[\\[[^\\]]*\\]\\]|\\[(?:numthreads|shader)[^\\]]*\\])"
            + "|(?<number>\\b\\d+\\.?\\d*(?:[eE][-+]?\\d+)?[uUfFhH]?\\b|\\.\\d+(?:[eE][-+]?\\d+)?\\b)"
            + "|(?<keyword>\\b(?:if|else|for|while|do|return|break|continue|discard|switch|case|default|struct|static|const|in|out|inout|uniform"
            + "|layout|import|module|extern|let|var|true|false|typedef|interface|extension|this|__generic|groupshared)\\b)"
            + "|(?<type>\\b(?:void|bool[234]?|int[234]?|uint[234]?|half[234]?|float[234]?|double|float[234]x[234]|vec[234]|ivec[234]|uvec[234]"
            + "|mat[234]|Sampler2D|Texture2D|RWTexture2D|StructuredBuffer|RWStructuredBuffer|ConstantBuffer|SamplerState"
            + "|RaytracingAccelerationStructure|BedrayFrame)\\b)"
            + "|(?<helper>\\bmosaic[A-Z][A-Za-z0-9_]*\\b|\\bmosaic_fn_[A-Za-z0-9_]+\\b|\\bglslMod\\b)"
            + "|(?<builtin>\\b(?:abs|acos|all|any|asin|atan2?|ceil|clamp|cos|cross|ddx|ddy|degrees|distance|dot|exp2?|faceforward|floor"
            + "|fmod|frac|fract|length|lerp|mix|log2?|max|min|mul|normalize|pow|radians|reflect|refract|round|rsqrt|saturate|sign|sin"
            + "|smoothstep|sqrt|step|tan|trunc|asfloat|asint|asuint|transpose|determinant|SampleLevel|Sample|GetDimensions|texture|textureLod)\\b)");

    private final javax.swing.Timer later = new javax.swing.Timer(160, e -> highlight());
    private boolean painting;

    CodeArea(String text) {
        setFont(MONO);
        setBackground(CODE_BG);
        setForeground(TEXT);
        setCaretColor(TEXT);
        setBorder(new javax.swing.border.EmptyBorder(6, 8, 6, 8));
        later.setRepeats(false);
        setText(text == null ? "" : text);
        tabs();
        highlight();
        getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e) { if (!painting) later.restart(); }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { if (!painting) later.restart(); }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { }
        });
    }

    /** Long lines scroll sideways instead of wrapping. */
    @Override public boolean getScrollableTracksViewportWidth() {
        Container p = getParent();
        return p == null || getUI().getPreferredSize(this).width <= p.getWidth();
    }

    private void tabs() {
        int w = getFontMetrics(getFont()).charWidth(' ') * 4;
        TabStop[] stops = new TabStop[40];
        for (int i = 0; i < stops.length; i++) stops[i] = new TabStop((i + 1) * w);
        SimpleAttributeSet a = new SimpleAttributeSet();
        StyleConstants.setTabSet(a, new TabSet(stops));
        getStyledDocument().setParagraphAttributes(0, getDocument().getLength(), a, false);
    }

    private static SimpleAttributeSet style(Color c, boolean bold, boolean italic) {
        SimpleAttributeSet s = new SimpleAttributeSet();
        StyleConstants.setForeground(s, c);
        StyleConstants.setBold(s, bold);
        StyleConstants.setItalic(s, italic);
        return s;
    }

    /** Colours from the theme: accent-tinted keywords, warm numbers, green comments, faint line numbers. */
    void highlight() {
        StyledDocument doc = getStyledDocument();
        String text;
        try {
            text = doc.getText(0, doc.getLength());
        } catch (BadLocationException e) {
            return;
        }
        painting = true;
        try {
            doc.setCharacterAttributes(0, text.length(), style(TEXT, false, false), true);
            if (text.length() > 400_000) return; // a huge generated shader stays plain
            SimpleAttributeSet keyword = style(StudioWidgets.mix(SELECT, TEXT, 0.35), true, false);
            SimpleAttributeSet type = style(new Color(0x56B6C2), false, false);
            SimpleAttributeSet builtin = style(new Color(0x7FA7E8), false, false);
            SimpleAttributeSet helper = style(new Color(0xC69CEB), false, false);
            SimpleAttributeSet number = style(new Color(0xE0A062), false, false);
            SimpleAttributeSet comment = style(new Color(0x6F9F6A), false, true);
            SimpleAttributeSet string = style(new Color(0xC3D88A), false, false);
            SimpleAttributeSet line = style(FAINT, false, false);
            SimpleAttributeSet attr = style(MUTED, false, false);
            Matcher m = TOKENS.matcher(text);
            while (m.find()) {
                SimpleAttributeSet s = m.group("comment") != null ? comment : m.group("line") != null ? line : m.group("string") != null ? string
                    : m.group("attr") != null ? attr : m.group("number") != null ? number : m.group("keyword") != null ? keyword
                    : m.group("type") != null ? type : m.group("helper") != null ? helper : builtin;
                doc.setCharacterAttributes(m.start(), m.end() - m.start(), s, true);
            }
        } finally {
            painting = false;
        }
    }
}

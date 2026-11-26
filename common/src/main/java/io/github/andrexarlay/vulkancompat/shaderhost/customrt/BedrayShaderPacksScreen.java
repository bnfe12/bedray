package io.github.andrexarlay.vulkancompat.shaderhost.customrt;

import com.mojang.blaze3d.Blaze3D;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** A small pack picker, independent of the graph editor. */
public final class BedrayShaderPacksScreen extends Screen {
    private static final int LIST_TOP = 48;
    private static final int ROW_HEIGHT = 22;

    private final Screen parent;
    private final Path gameDir;
    private CompletableFuture<List<String>> scan;
    private List<String> packs = List.of();
    private String selected = "";
    private Component notice = Component.empty();
    private int page;
    private int pageCount;
    private int left;
    private int panelWidth;

    public BedrayShaderPacksScreen(Screen parent, Path gameDir) {
        super(Component.translatable("bedray.packs.title"));
        this.parent = parent;
        this.gameDir = gameDir;
        try {
            selected = BedrayShaderPacks.read(gameDir);
        } catch (IOException | IllegalArgumentException e) {
            notice = Component.translatable("bedray.packs.read_error", e.getMessage());
        }
        refresh();
    }

    @Override
    protected void init() {
        rebuild();
    }

    private void refresh() {
        scan = CompletableFuture.supplyAsync(() -> {
            try {
                return BedrayShaderPacks.list(gameDir);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        });
    }

    @Override
    public void tick() {
        if (scan == null || !scan.isDone()) return;
        try {
            packs = scan.join();
        } catch (CompletionException e) {
            notice = Component.translatable("bedray.packs.read_error", e.getCause().getMessage());
        } finally {
            scan = null;
        }
        rebuild();
    }

    private void rebuild() {
        clearWidgets();
        panelWidth = Math.min(360, width - 16);
        left = (width - panelWidth) / 2;
        int rows = Math.max(1, (height - LIST_TOP - 76) / ROW_HEIGHT);
        int lastPage = Math.max(0, (packs.size() - 1) / rows);
        pageCount = lastPage + 1;
        page = Math.min(page, lastPage);
        boolean editable = !CustomRtStage.selectionOverridden();
        addChoice("", 24, editable);
        int start = page * rows;
        for (int i = start; i < Math.min(packs.size(), start + rows); i++) {
            addChoice(packs.get(i), LIST_TOP + (i - start) * ROW_HEIGHT, editable);
        }
        if (pageCount > 1) {
            int navY = height - 57;
            button(Component.literal("<"), left, navY, 30, () -> { page--; rebuild(); }).active = page > 0;
            button(Component.literal(">"), left + 34, navY, 30, () -> { page++; rebuild(); }).active = page < lastPage;
        }
        int footer = height - 26;
        int column = (panelWidth - 8) / 3;
        button(Component.translatable("bedray.packs.folder"), left, footer, column, this::openFolder);
        button(Component.translatable("bedray.packs.refresh"), left + column + 4, footer, column, () -> {
            notice = Component.empty();
            refresh();
            rebuild();
        }).active = scan == null;
        button(Component.translatable("gui.done"), left + 2 * (column + 4), footer, column, this::onClose);
    }

    private void addChoice(String name, int y, boolean editable) {
        Component label = name.isEmpty() ? Component.translatable("options.off") : Component.literal(name);
        String prefix = name.equals(selected) ? "● " : "";
        String text = font.plainSubstrByWidth(prefix + label.getString(), panelWidth - 12);
        Button choice = button(Component.literal(text), left, y, panelWidth, () -> choose(name));
        choice.setTooltip(Tooltip.create(label));
        choice.active = editable;
    }

    private Button button(Component label, int x, int y, int width, Runnable action) {
        Component text = font.width(label) > width - 8
            ? Component.literal(font.plainSubstrByWidth(label.getString(), width - 8)) : label;
        Button button = addRenderableWidget(Button.builder(text, ignored -> action.run()).bounds(x, y, width, 20).build());
        if (text != label) button.setTooltip(Tooltip.create(label));
        return button;
    }

    private void choose(String name) {
        try {
            CustomRtStage.select(gameDir, name);
            selected = name;
            notice = Component.translatable("bedray.packs.saved");
        } catch (IOException | IllegalArgumentException e) {
            notice = Component.translatable("bedray.packs.save_error", e.getMessage());
        }
        rebuild();
    }

    private void openFolder() {
        Path directory = BedrayShaderPacks.directory(gameDir);
        try {
            Files.createDirectories(directory);
            Blaze3D.openPath(directory);
        } catch (IOException e) {
            notice = Component.translatable("bedray.packs.read_error", e.getMessage());
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        graphics.text(font, title, left, 10, 0xFFFFFFFF);
        if (packs.isEmpty()) {
            Component text = Component.translatable(scan == null ? "bedray.packs.empty" : "bedray.packs.scanning");
            graphics.text(font, font.plainSubstrByWidth(text.getString(), panelWidth), left, LIST_TOP + 4, 0xFFD0D0D0);
        }
        if (pageCount > 1) graphics.text(font, (page + 1) + " / " + pageCount, left + 74, height - 51, 0xFFD0D0D0);
        CustomRtStage.Status status = CustomRtStage.status();
        Component result = CustomRtStage.selectionOverridden()
            ? Component.translatable("bedray.packs.override", status.pack())
            : status.pack().equals(selected) && status.state() != CustomRtStage.State.ACTIVE
                ? Component.literal(status.detail()) : notice;
        graphics.text(font, font.plainSubstrByWidth(result.getString(), panelWidth), left, height - 35, 0xFFD0D0D0);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }
}

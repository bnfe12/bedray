package io.github.andrexarlay.vulkancompat.autotest;

import com.mojang.blaze3d.platform.InputConstants;
import io.github.andrexarlay.vulkanbridge.autotest.AutotestContext;
import io.github.andrexarlay.vulkanbridge.autotest.AutotestScenario;
import io.github.andrexarlay.vulkancompat.shaderhost.customrt.BedrayShaderPacksScreen;
import io.github.andrexarlay.vulkancompat.shaderhost.customrt.CustomRtStage;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

/** Exercises pack selection and unloading through the same screen a player uses. Starts with packs Off. */
public final class BedrayShaderPacksScenario implements AutotestScenario {
    @Override
    public String name() {
        return "bedray_shader_packs";
    }

    @Override
    public void run(AutotestContext ctx) {
        String pack = System.getProperty("vkbridge.autotest.bedrayPack", "bedray-color-grade");
        if (!check(ctx, CustomRtStage.State.DISABLED, "none")) return;
        ctx.minecraft().gui.hud.getChat().clearMessages(false);
        ctx.waitFrames(60, () -> ctx.shot("01_off.png", () ->
            choose(ctx, pack, () -> {
                if (!check(ctx, CustomRtStage.State.ACTIVE, pack)) return;
                ctx.shot("03_pack.png", () -> choose(ctx, Component.translatable("options.off").getString(), () -> {
                    if (check(ctx, CustomRtStage.State.DISABLED, "none")) ctx.shot("04_off_again.png", ctx::finish);
                }, false));
            }, true)));
    }

    private void choose(AutotestContext ctx, String label, Runnable next, boolean screenshot) {
        var mc = ctx.minecraft();
        var screen = new BedrayShaderPacksScreen(null, mc.gameDirectory.toPath());
        mc.gui.setScreen(screen);
        ctx.waitFrames(40, () -> {
            Runnable press = () -> {
                for (var child : screen.children()) {
                    if (child instanceof Button button && button.active && button.getMessage().getString().equals(label)) {
                        button.onPress(new KeyEvent(InputConstants.KEY_RETURN, 0, 0));
                        screen.onClose();
                        ctx.waitFrames(60, next);
                        return;
                    }
                }
                ctx.fail("Bedray pack picker button not found: " + label, null);
            };
            if (screenshot) ctx.shot("02_picker.png", press);
            else press.run();
        });
    }

    private boolean check(AutotestContext ctx, CustomRtStage.State expected, String pack) {
        var status = CustomRtStage.status();
        ctx.log("scenario", name(), "state", status.state().name(), "pack", status.pack(),
            "dispatches", Long.toString(status.dispatches()), "detail", status.detail());
        if (expected == status.state() && pack.equals(status.pack())
            && (expected != CustomRtStage.State.ACTIVE || status.dispatches() > 0)) return true;
        ctx.fail("Expected " + pack + " " + expected + ", got " + status, null);
        return false;
    }
}

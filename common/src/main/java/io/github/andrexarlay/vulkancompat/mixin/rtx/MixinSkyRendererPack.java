package io.github.andrexarlay.vulkancompat.mixin.rtx;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.commands.RenderPass;
import io.github.andrexarlay.vulkancompat.shaderhost.iris.IrisCelestialCapture;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.world.level.MoonPhase;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SkyRenderer.class)
public abstract class MixinSkyRendererPack {
    @Shadow @Final private TextureAtlas celestialsAtlas;

    @Inject(method = "renderSun", at = @At("HEAD"))
    private void bedray$captureSun(RenderPass pass, float brightness, PoseStack pose, CallbackInfo ci) {
        IrisCelestialCapture.captureSun(celestialsAtlas, pose.last().pose(), brightness);
    }

    @Inject(method = "renderMoon", at = @At("HEAD"))
    private void bedray$captureMoon(RenderPass pass, MoonPhase phase, float brightness, PoseStack pose, CallbackInfo ci) {
        IrisCelestialCapture.captureMoon(celestialsAtlas, pose.last().pose(), brightness, phase);
    }
}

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
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

@Mixin(SkyRenderer.class)
public abstract class MixinSkyRendererPack {
    @Shadow @Final private TextureAtlas celestialsAtlas;
    @Unique private float[] bedray$starPositions;

    @ModifyArg(method = "buildStars", at = @At(value = "INVOKE", target =
        "Lcom/mojang/renderpearl/api/device/GpuDevice;createBuffer(Ljava/util/function/Supplier;ILjava/nio/ByteBuffer;)"
            + "Lcom/mojang/renderpearl/api/buffers/GpuBuffer;"), index = 2)
    private ByteBuffer bedray$captureStarPositions(ByteBuffer vertexData) {
        var floats = vertexData.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer();
        if (floats.remaining() % 12 == 0) {
            bedray$starPositions = new float[floats.remaining()];
            floats.get(bedray$starPositions);
        }
        return vertexData;
    }

    @Inject(method = "renderSun", at = @At("HEAD"))
    private void bedray$captureSun(RenderPass pass, float brightness, PoseStack pose, CallbackInfo ci) {
        IrisCelestialCapture.captureSun(celestialsAtlas, pose.last().pose(), brightness);
    }

    @Inject(method = "renderMoon", at = @At("HEAD"))
    private void bedray$captureMoon(RenderPass pass, MoonPhase phase, float brightness, PoseStack pose, CallbackInfo ci) {
        IrisCelestialCapture.captureMoon(celestialsAtlas, pose.last().pose(), brightness, phase);
    }

    @Inject(method = "renderStars", at = @At("HEAD"))
    private void bedray$captureStars(RenderPass pass, float brightness, PoseStack pose, CallbackInfo ci) {
        IrisCelestialCapture.captureStars(bedray$starPositions, pose.last().pose(), brightness);
    }
}

package io.github.andrexarlay.vulkancompat.mixin.sodium;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import io.github.andrexarlay.vulkancompat.shaderhost.iris.IrisSodiumTerrain;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = DefaultChunkRenderer.class, remap = false)
public abstract class MixinDefaultChunkRenderer {
    @Inject(method = "render", at = @At("HEAD"), require = 0)
    private void bedray$collectVisibleTerrain(ChunkRenderMatrices matrices, ChunkRenderListIterable lists,
                                               TerrainRenderPass pass, CameraTransform camera, FogParameters fog,
                                               boolean indexed, RenderPass renderPass, GpuSampler sampler,
                                               GpuBufferSlice projection, GpuBuffer fogBuffer, OitStage oitStage,
                                               CallbackInfo ci) {
        IrisSodiumTerrain.collect(lists, pass);
    }
}

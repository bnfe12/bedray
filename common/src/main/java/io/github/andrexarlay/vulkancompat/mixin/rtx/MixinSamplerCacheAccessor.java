package io.github.andrexarlay.vulkancompat.mixin.rtx;

import com.mojang.blaze3d.systems.SamplerCache;
import com.mojang.renderpearl.api.textures.GpuSampler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SamplerCache.class)
public interface MixinSamplerCacheAccessor {
    @Accessor("samplers")
    GpuSampler[] bedray$samplers();
}

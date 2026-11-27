package io.github.andrexarlay.vulkancompat.mixin.rt;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ItemStackRenderState.LayerRenderState.class)
public interface MixinItemLayerSubmitInvoker {
    @Invoker("submit")
    void bedray$submit(PoseStack pose, SubmitNodeCollector collector, int light, int overlay, int color);
}

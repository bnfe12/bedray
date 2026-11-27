package io.github.andrexarlay.vulkancompat.mixin.rt;

import com.mojang.blaze3d.vertex.PoseStack;
import io.github.andrexarlay.vulkancompat.rt.entity.CapturedItemState;
import io.github.andrexarlay.vulkancompat.rt.entity.EntityCaptureManager;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ItemStackRenderState.class)
public class MixinItemStackRenderState implements CapturedItemState {
    @Unique private Identifier bedray$itemKey;

    @Override
    public void bedray$setItemKey(Identifier itemKey) {
        bedray$itemKey = itemKey;
    }

    @Inject(method = "clear", at = @At("HEAD"))
    private void bedray$clearItemKey(CallbackInfo ci) {
        bedray$itemKey = null;
    }

    @Redirect(method = "submit", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/item/ItemStackRenderState$LayerRenderState;submit(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;III)V"))
    private void bedray$submitLayer(ItemStackRenderState.LayerRenderState layer, PoseStack pose,
                                     SubmitNodeCollector collector, int light, int overlay, int color) {
        var capture = EntityCaptureManager.getInstance();
        var previous = capture.swapRenderedItem(bedray$itemKey);
        try {
            ((MixinItemLayerSubmitInvoker) layer).bedray$submit(pose, collector, light, overlay, color);
        } finally {
            capture.swapRenderedItem(previous);
        }
    }
}

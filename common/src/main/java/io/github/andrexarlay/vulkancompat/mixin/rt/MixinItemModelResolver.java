package io.github.andrexarlay.vulkancompat.mixin.rt;

import io.github.andrexarlay.vulkancompat.rt.entity.CapturedItemState;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.ItemOwner;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ItemModelResolver.class)
public class MixinItemModelResolver {
    @Inject(method = "updateForTopItem", at = @At("RETURN"))
    private void bedray$captureItemKey(ItemStackRenderState state, ItemStack stack, ItemDisplayContext display,
                                       Level level, ItemOwner owner, int seed, CallbackInfo ci) {
        ((CapturedItemState) state).bedray$setItemKey(stack.isEmpty() ? null : BuiltInRegistries.ITEM.getKey(stack.getItem()));
    }
}

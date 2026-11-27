package io.github.andrexarlay.vulkancompat.rt.entity;

import net.minecraft.resources.Identifier;

/** Item registry key carried from extraction into the captured world draw. */
public interface CapturedItemState {
    void bedray$setItemKey(Identifier itemKey);
}

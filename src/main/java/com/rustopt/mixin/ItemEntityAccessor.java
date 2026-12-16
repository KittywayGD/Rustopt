package com.rustopt.mixin;

import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ItemEntity.class)
public interface ItemEntityAccessor {
    @Invoker("isMergable")
    boolean rustopt$isMergable();

    @Invoker("tryToMerge")
    void rustopt$tryToMerge(ItemEntity other);
}

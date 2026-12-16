package com.rustopt.mixin;

import com.rustopt.sim.ItemXpMergeOffloader;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Skips vanilla's O(N^2) {@code ItemEntity#mergeWithNeighbours()} when already processed
 * by Rust's O(N) spatial merge pass during the current {@code ServerLevel} tick.
 */
@Mixin(ItemEntity.class)
public abstract class ItemEntityMixin {
    @Inject(method = "mergeWithNeighbours", at = @At("HEAD"), cancellable = true)
    private void rustopt$skipVanillaItemMerge(CallbackInfo ci) {
        if (ItemXpMergeOffloader.isItemHandledByRust((ItemEntity) (Object) this)) {
            ci.cancel();
        }
    }
}

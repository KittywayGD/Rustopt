package com.rustopt.mixin.compat.nr;

import com.rustopt.compat.nr.NuclearRadiationOffloader;
import igentuman.nr.radiation.simulation.inventory.InventoryRadCache;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates redundant O(N^2) {@code computeHash} + {@code Stream} allocations inside
 * {@link InventoryRadCache#rescan(LivingEntity, long)} when the same entity is queried
 * multiple times during the same server tick.
 */
@Mixin(value = InventoryRadCache.class, remap = false)
public abstract class InventoryRadCacheMixin {
    @Unique
    private long rustopt$lastCheckedTick = Long.MIN_VALUE;

    @Inject(method = "rescan", at = @At("HEAD"), cancellable = true)
    private void rustopt$deduplicateSameTickRescan(LivingEntity entity, long gameTime, CallbackInfo ci) {
        if (!NuclearRadiationOffloader.isActive()) {
            return;
        }
        if (this.rustopt$lastCheckedTick == gameTime) {
            NuclearRadiationOffloader.recordSkippedDuplicateRescan();
            ci.cancel();
            return;
        }
        this.rustopt$lastCheckedTick = gameTime;
    }

    @Inject(method = "markDirty", at = @At("HEAD"))
    private void rustopt$invalidateCheckedTick(CallbackInfo ci) {
        this.rustopt$lastCheckedTick = Long.MIN_VALUE;
    }
}

package com.rustopt.mixin;

import com.rustopt.sim.ItemXpMergeOffloader;
import net.minecraft.world.entity.ExperienceOrb;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Skips vanilla's O(N^2) {@code ExperienceOrb#scanForEntities()} when already processed
 * by Rust's O(N) spatial merge pass during the current {@code ServerLevel} tick.
 */
@Mixin(ExperienceOrb.class)
public abstract class ExperienceOrbMixin {
    @Inject(method = "scanForEntities", at = @At("HEAD"), cancellable = true)
    private void rustopt$skipVanillaXpMerge(CallbackInfo ci) {
        if (ItemXpMergeOffloader.isOrbHandledByRust((ExperienceOrb) (Object) this)) {
            ci.cancel();
        }
    }
}

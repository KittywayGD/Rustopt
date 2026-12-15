package com.rustopt.mixin.compat.nr;

import com.rustopt.compat.nr.NuclearRadiationOffloader;
import igentuman.nr.events.EntityExposureEvents;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Brackets {@link EntityExposureEvents#onLevelTick(LevelTickEvent.Post)} with a single O(N)
 * source snapshot and Rust SIMD/Rayon proximity pass.
 */
@Mixin(value = EntityExposureEvents.class, remap = false)
public abstract class EntityExposureEventsMixin {
    @Inject(method = "onLevelTick", at = @At("HEAD"))
    private void rustopt$beforeRadiationTick(LevelTickEvent.Post event, CallbackInfo ci) {
        if (event.getLevel() instanceof ServerLevel serverLevel) {
            NuclearRadiationOffloader.beginRadiationTick(serverLevel);
        }
    }

    @Inject(method = "onLevelTick", at = @At("RETURN"))
    private void rustopt$afterRadiationTick(LevelTickEvent.Post event, CallbackInfo ci) {
        NuclearRadiationOffloader.endRadiationTick();
    }
}

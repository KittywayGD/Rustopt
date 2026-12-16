package com.rustopt.mixin;

import com.rustopt.sim.AiThrottleOffloader;
import net.minecraft.world.entity.Mob;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Skips {@link Mob#serverAiStep()} on throttled distant idle mobs computed by Rust SIMD,
 * while keeping physics, gravity, hurt timers, and nearby/protected mobs at full 20 Hz.
 */
@Mixin(Mob.class)
public abstract class MobMixin {
    @Inject(method = "serverAiStep", at = @At("HEAD"), cancellable = true)
    private void rustopt$throttleDistantMobAi(CallbackInfo ci) {
        if (AiThrottleOffloader.shouldSkipAi((Mob) (Object) this)) {
            ci.cancel();
        }
    }
}

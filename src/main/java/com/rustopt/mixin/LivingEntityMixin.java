package com.rustopt.mixin;

import com.rustopt.sim.EntityBatchOffloader;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Bypasses vanilla's O(N^2) {@link LivingEntity#pushEntities()} loop when the entity's
 * broadphase collisions and repulsion impulses were already computed and applied by Rust
 * during the current {@code ServerLevel} tick.
 */
@Mixin(LivingEntity.class)
public abstract class LivingEntityMixin {
    @Inject(method = "pushEntities", at = @At("HEAD"), cancellable = true)
    private void rustopt$skipVanillaPushEntities(CallbackInfo ci) {
        if (EntityBatchOffloader.isHandledByRust((LivingEntity) (Object) this)) {
            ci.cancel();
        }
    }
}

package com.rustopt.mixin.compat.nr;

import com.rustopt.compat.nr.NuclearRadiationOffloader;
import igentuman.nr.api.RadiationQuality;
import igentuman.nr.api.shielding.ArmorProtectionRegistry;
import igentuman.nr.radiation.simulation.entity.EntityDoseProcessor;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Replaces the O(N^2) {@code getEntitiesOfClass} + {@code rescan} scan in
 * {@code EntityDoseProcessor#computeNearbyEntities} with O(1) lookup into the
 * precomputed Rust SIMD/Rayon proximity pairs.
 */
@Mixin(value = EntityDoseProcessor.class, remap = false)
public abstract class EntityDoseProcessorMixin {
    @Shadow
    @Final
    private static RadiationQuality DEFAULT_Q;

    @Unique
    private static final double[] rustopt$doseScratch = new double[2];

    @Inject(method = "computeNearbyEntities", at = @At("HEAD"), cancellable = true)
    private static void rustopt$usePrecomputedNearbyDose(
            ServerLevel level,
            LivingEntity entity,
            double gyPerBqSec,
            double dtSeconds,
            ArmorProtectionRegistry.Protection protection,
            long gameTime,
            CallbackInfoReturnable<EntityDoseProcessor.Dose> cir
    ) {
        if (NuclearRadiationOffloader.computeNearbyDose(
                level,
                entity,
                gyPerBqSec,
                dtSeconds,
                protection,
                gameTime,
                DEFAULT_Q,
                rustopt$doseScratch
        )) {
            cir.setReturnValue(new EntityDoseProcessor.Dose(rustopt$doseScratch[0], rustopt$doseScratch[1]));
        }
    }
}

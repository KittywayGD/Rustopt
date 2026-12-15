package com.rustopt.mixin.compat.nr;

import com.rustopt.compat.nr.NuclearRadiationOffloader;
import igentuman.nr.radiation.simulation.entity.MutationProcessor;
import igentuman.nr.radiation.storage.EntityRadiationData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Short-circuits {@link MutationProcessor#tryMutate} in O(1) when an entity's radiation
 * levels are strictly below the minimum required threshold of all loaded mutation recipes.
 */
@Mixin(value = MutationProcessor.class, remap = false)
public abstract class MutationProcessorMixin {
    @Inject(method = "tryMutate", at = @At("HEAD"), cancellable = true)
    private static void rustopt$skipImpossibleMutation(
            ServerLevel level,
            LivingEntity entity,
            EntityRadiationData data,
            CallbackInfo ci
    ) {
        if (NuclearRadiationOffloader.canSkipMutationCheck(level, data)) {
            ci.cancel();
        }
    }
}

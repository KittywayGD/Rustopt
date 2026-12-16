package com.rustopt.mixin.client;

import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Zero-overhead accessor to read protected particle coordinates without reflection.
 */
@Mixin(Particle.class)
public interface ParticleAccessor {
    @Accessor("x")
    double rustopt$getX();

    @Accessor("y")
    double rustopt$getY();

    @Accessor("z")
    double rustopt$getZ();
}

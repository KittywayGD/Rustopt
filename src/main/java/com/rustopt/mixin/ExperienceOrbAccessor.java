package com.rustopt.mixin;

import net.minecraft.world.entity.ExperienceOrb;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ExperienceOrb.class)
public interface ExperienceOrbAccessor {
    @Invoker("canMerge")
    boolean rustopt$canMerge(ExperienceOrb other);

    @Invoker("merge")
    void rustopt$merge(ExperienceOrb other);
}

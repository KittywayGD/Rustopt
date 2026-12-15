package igentuman.nr.radiation.simulation.entity;

import net.minecraft.world.entity.LivingEntity;

public final class EntityIgnoreFilter {
    public static boolean shouldSkip(LivingEntity entity) {
        return false;
    }
}

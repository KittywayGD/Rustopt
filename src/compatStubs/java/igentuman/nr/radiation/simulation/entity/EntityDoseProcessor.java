package igentuman.nr.radiation.simulation.entity;

import igentuman.nr.api.RadiationQuality;
import igentuman.nr.api.shielding.ArmorProtectionRegistry;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;

public final class EntityDoseProcessor {
    private static final RadiationQuality DEFAULT_Q = RadiationQuality.DEFAULT;

    public record Dose(double sv, double svAmbient) {}

    private static Dose computeNearbyEntities(
            ServerLevel level,
            LivingEntity entity,
            double gyPerBqSec,
            double dtSeconds,
            ArmorProtectionRegistry.Protection protection,
            long gameTime
    ) {
        return new Dose(0.0, 0.0);
    }
}

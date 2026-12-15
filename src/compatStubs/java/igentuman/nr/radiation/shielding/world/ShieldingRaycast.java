package igentuman.nr.radiation.shielding.world;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;

public final class ShieldingRaycast {
    public static AttenuationResult cast(ServerLevel level, Vec3 from, Vec3 to) {
        return AttenuationResult.UNATTENUATED;
    }
}

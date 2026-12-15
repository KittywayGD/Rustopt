package igentuman.nr.config;

import net.neoforged.neoforge.common.ModConfigSpec;

public final class RadiationConfig {
    public static ModConfigSpec.IntValue MAX_SOURCE_RADIUS_M;
    public static ModConfigSpec.IntValue ENTITY_SIM_INTERVAL_TICKS;
    public static ModConfigSpec.BooleanValue STAGGER_ENTITIES;

    public static boolean masterEnabled() { return false; }
    public static boolean inventoryRadiationEnabled() { return false; }
}

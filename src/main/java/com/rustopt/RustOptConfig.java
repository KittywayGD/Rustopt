package com.rustopt;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * NeoForge Common configuration for RustOpt.
 */
public final class RustOptConfig {
    public static final ModConfigSpec SPEC;

    public static final ModConfigSpec.BooleanValue ENABLED;
    public static final ModConfigSpec.IntValue MIN_ENTITIES_THRESHOLD;
    public static final ModConfigSpec.IntValue RAYON_THREADS;
    public static final ModConfigSpec.DoubleValue SPATIAL_CELL_SIZE;
    public static final ModConfigSpec.DoubleValue PUSH_STRENGTH;
    public static final ModConfigSpec.DoubleValue VELOCITY_DAMPING;
    public static final ModConfigSpec.DoubleValue MAX_IMPULSE;
    public static final ModConfigSpec.BooleanValue ENABLE_CRAMMING_DAMAGE;
    public static final ModConfigSpec.BooleanValue ENABLE_NUCLEAR_RADIATION_ACCEL;
    public static final ModConfigSpec.BooleanValue ENABLE_AE2_ACCEL;
    public static final ModConfigSpec.IntValue AE2_CACHE_REFRESH_INTERVAL;

    /**
     * Runtime toggle controlled via {@code /rustopt toggle} for live in-game A/B benchmarking
     * without rewriting the config file.
     */
    private static volatile boolean runtimeEnabled = true;

    static {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();

        builder.comment("RustOpt native simulation offloading settings").push("general");

        ENABLED = builder
                .comment("Master switch enabling Rust-accelerated entity broadphase and repulsion.")
                .define("enabled", true);

        MIN_ENTITIES_THRESHOLD = builder
                .comment("Minimum number of eligible entities in a ServerLevel required to offload to Rust.",
                        "Below this threshold, vanilla Entity#pushEntities runs directly to avoid snapshot overhead.")
                .defineInRange("minEntitiesThreshold", 256, 16, 100_000);

        RAYON_THREADS = builder
                .comment("Number of worker threads in the Rust Rayon pool.",
                        "Set to 0 to automatically use (available_cores - 1), leaving one core for the server thread.")
                .defineInRange("rayonThreads", 0, 0, 64);

        builder.pop().comment("Spatial hash grid and physics kernel parameters").push("physics");

        SPATIAL_CELL_SIZE = builder
                .comment("Minimum 3D spatial hash cell size in blocks (auto-expands for larger mobs up to 6.0).")
                .defineInRange("spatialCellSize", 2.0, 1.0, 8.0);

        PUSH_STRENGTH = builder
                .comment("Vanilla single-pass entity push factor (Minecraft default: 0.05).")
                .defineInRange("pushStrength", 0.05, 0.0, 0.5);

        VELOCITY_DAMPING = builder
                .comment("Optional SIMD velocity damping applied to non-player batched mobs (0.0 disables).")
                .defineInRange("velocityDamping", 0.0, 0.0, 0.25);

        MAX_IMPULSE = builder
                .comment("Per-tick maximum horizontal repulsion impulse (blocks/tick) to prevent tunneling in mob pits.")
                .defineInRange("maxImpulse", 1.5, 0.1, 5.0);

        ENABLE_CRAMMING_DAMAGE = builder
                .comment("Apply vanilla maxEntityCramming damage during the Apply phase when offloaded.")
                .define("enableCrammingDamage", true);

        builder.pop().comment("Optional mod compatibility accelerators (inactive unless the mod is installed)").push("compat");

        ENABLE_NUCLEAR_RADIATION_ACCEL = builder
                .comment("Accelerate Nuclear Radiation (nuclear_radiation) nearby-entity proximity scanning, inventory rescan deduplication, and mutation checks using Rust SIMD + Rayon when installed.")
                .define("enableNuclearRadiationAccel", true);

        ENABLE_AE2_ACCEL = builder
                .comment("Accelerate Applied Energistics 2 (ae2) StorageService cache diffing using O(W) watched-key diffing and Rust SIMD + Rayon off-heap diffing when installed.")
                .define("enableAe2Accel", true);

        AE2_CACHE_REFRESH_INTERVAL = builder
                .comment("Optional tick interval between automatic AE2 StorageService background cache refreshes (1 = vanilla every tick, 2-5 recommended only for mega-bases with heavy external Storage Bus arrays).")
                .defineInRange("ae2CacheRefreshIntervalTicks", 1, 1, 20);

        builder.pop();
        SPEC = builder.build();
    }

    private RustOptConfig() {
    }

    public static boolean isOffloadingActive() {
        return runtimeEnabled && SPEC.isLoaded() && ENABLED.get();
    }

    public static boolean isNuclearRadiationAccelActive() {
        return isOffloadingActive() && ENABLE_NUCLEAR_RADIATION_ACCEL.get();
    }

    public static boolean isAe2AccelActive() {
        return isOffloadingActive() && ENABLE_AE2_ACCEL.get();
    }

    public static boolean toggleRuntimeEnabled() {
        runtimeEnabled = !runtimeEnabled;
        return runtimeEnabled;
    }

    public static boolean isRuntimeEnabled() {
        return runtimeEnabled;
    }
}

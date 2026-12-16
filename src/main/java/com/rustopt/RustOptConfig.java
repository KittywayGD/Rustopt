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

    // Client-side FPS render culling settings (ignored on dedicated servers)
    public static final ModConfigSpec.BooleanValue ENABLE_CLIENT_RENDER_ACCEL;
    public static final ModConfigSpec.BooleanValue CLIENT_ENTITY_CULLING;
    public static final ModConfigSpec.DoubleValue CLIENT_ENTITY_MAX_DIST;
    public static final ModConfigSpec.DoubleValue CLIENT_SHADOW_MAX_DIST;
    public static final ModConfigSpec.DoubleValue CLIENT_MIN_ANGULAR_SIZE;
    public static final ModConfigSpec.DoubleValue CLIENT_CLOSE_PROTECT_DIST;
    public static final ModConfigSpec.IntValue CLIENT_MAX_ENTITIES_PER_CELL;
    public static final ModConfigSpec.BooleanValue CLIENT_BLOCK_ENTITY_CULLING;
    public static final ModConfigSpec.DoubleValue CLIENT_BLOCK_ENTITY_MAX_DIST;
    public static final ModConfigSpec.BooleanValue CLIENT_PARTICLE_CULLING;
    public static final ModConfigSpec.DoubleValue CLIENT_PARTICLE_MAX_DIST;
    public static final ModConfigSpec.IntValue CLIENT_MAX_PARTICLES_PER_FRAME;
    public static final ModConfigSpec.BooleanValue CLIENT_HUD_DEFAULT_ENABLED;
    public static final ModConfigSpec.ConfigValue<String> CLIENT_HUD_POSITION;

    // Directional chunk loading & solo pacing settings
    public static final ModConfigSpec.BooleanValue ENABLE_CHUNK_PRIORITIZER;
    public static final ModConfigSpec.IntValue CHUNK_SOLO_MAX_PER_TICK;
    public static final ModConfigSpec.DoubleValue CHUNK_LOOK_BIAS;
    public static final ModConfigSpec.DoubleValue CHUNK_IMMEDIATE_RADIUS;

    // Distance-based Mob AI throttling settings
    public static final ModConfigSpec.BooleanValue ENABLE_AI_THROTTLE;
    public static final ModConfigSpec.DoubleValue AI_NEAR_DIST;
    public static final ModConfigSpec.DoubleValue AI_FAR_DIST;
    public static final ModConfigSpec.IntValue AI_MID_INTERVAL;
    public static final ModConfigSpec.IntValue AI_FAR_INTERVAL;

    // Spatial O(N) ItemEntity & ExperienceOrb merging settings
    public static final ModConfigSpec.BooleanValue ENABLE_ITEM_MERGE;
    public static final ModConfigSpec.IntValue ITEM_MERGE_MIN_COUNT;
    public static final ModConfigSpec.DoubleValue ITEM_MERGE_RADIUS;
    public static final ModConfigSpec.DoubleValue XP_MERGE_RADIUS;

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

        builder.pop().comment("Client-side Rust SIMD render culling settings (FPS optimization; ignored on dedicated servers)").push("clientRender");

        ENABLE_CLIENT_RENDER_ACCEL = builder
                .comment("Master switch for client-side Rust SIMD entity, BlockEntity, shadow, and particle culling.")
                .define("enableClientRenderAccel", true);

        CLIENT_ENTITY_CULLING = builder
                .comment("Enable parallel Rust SIMD frustum, angular-size, and crowd-density culling for entities.")
                .define("entityCulling", true);

        CLIENT_ENTITY_MAX_DIST = builder
                .comment("Maximum render distance (blocks) for non-protected entities (players, bosses, and named mobs are always rendered).")
                .defineInRange("entityMaxDistance", 96.0, 24.0, 256.0);

        CLIENT_SHADOW_MAX_DIST = builder
                .comment("Maximum distance (blocks) at which circular entity ground shadows are rendered.")
                .defineInRange("shadowMaxDistance", 16.0, 0.0, 64.0);

        CLIENT_MIN_ANGULAR_SIZE = builder
                .comment("Minimum projected angular size (radius / distance) for distant entities (0.0 disables angular culling).")
                .defineInRange("minAngularSize", 0.008, 0.0, 0.05);

        CLIENT_CLOSE_PROTECT_DIST = builder
                .comment("Radius around the camera (blocks) where entities and BlockEntities are never angular- or density-culled.")
                .defineInRange("closeProtectDistance", 8.0, 2.0, 32.0);

        CLIENT_MAX_ENTITIES_PER_CELL = builder
                .comment("Maximum visible non-protected entities per 2x2x2 block cell (keeps the closest to camera; 0 disables crowd density culling).")
                .defineInRange("maxEntitiesPerCell", 20, 0, 256);

        CLIENT_BLOCK_ENTITY_CULLING = builder
                .comment("Enable main-camera distance and frustum culling for non-offscreen BlockEntities (beacons/portals are always kept).")
                .define("blockEntityCulling", true);

        CLIENT_BLOCK_ENTITY_MAX_DIST = builder
                .comment("Maximum render distance (blocks) for non-offscreen BlockEntities.")
                .defineInRange("blockEntityMaxDistance", 64.0, 16.0, 256.0);

        CLIENT_PARTICLE_CULLING = builder
                .comment("Enable main-camera distance, frustum, and per-frame budget culling for quad particles.")
                .define("particleCulling", true);

        CLIENT_PARTICLE_MAX_DIST = builder
                .comment("Maximum render distance (blocks) for quad particles.")
                .defineInRange("particleMaxDistance", 48.0, 8.0, 128.0);

        CLIENT_MAX_PARTICLES_PER_FRAME = builder
                .comment("Maximum quad particles rendered per frame (0 = unlimited).")
                .defineInRange("maxParticlesPerFrame", 1500, 0, 16384);

        CLIENT_HUD_DEFAULT_ENABLED = builder
                .comment("Show the compact live FPS/MSPT HUD automatically on game launch (toggle anytime with /rustopt hud).")
                .define("hudEnabledByDefault", false);

        CLIENT_HUD_POSITION = builder
                .comment("Default corner for the live HUD: TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, or BOTTOM_RIGHT.")
                .define("hudPosition", "TOP_LEFT");

        builder.pop().comment("Rust directional chunk loading prioritization & singleplayer burst pacing").push("chunkLoading");

        ENABLE_CHUNK_PRIORITIZER = builder
                .comment("Enable Rust SIMD directional chunk send prioritization (loads chunks in front of your camera first) and singleplayer burst pacing.")
                .define("enableChunkPrioritizer", true);

        CHUNK_SOLO_MAX_PER_TICK = builder
                .comment("Maximum chunks sent per tick in singleplayer (prevents huge frame freezes when raising Render Distance or flying; 0 = unlimited vanilla burst).")
                .defineInRange("soloMaxChunksPerTick", 16, 0, 256);

        CHUNK_LOOK_BIAS = builder
                .comment("Directional priority penalty for chunks behind the player (0.0 = isotropic spiral, 1.5 = strong forward priority).")
                .defineInRange("directionalLookBias", 1.5, 0.0, 4.0);

        CHUNK_IMMEDIATE_RADIUS = builder
                .comment("Radius (in chunks) around the player that always loads immediately without pacing.")
                .defineInRange("immediateChunkRadius", 3.0, 1.0, 8.0);

        builder.pop().comment("Distance-based Mob AI throttling (Rust SIMD)").push("aiThrottle");

        ENABLE_AI_THROTTLE = builder
                .comment("Throttle serverAiStep() on distant idle mobs using Rust SIMD distance evaluation (nearby, combat, hurt, boss, named, tamed, and trading mobs always stay at 20 Hz).")
                .define("enableAiThrottle", true);

        AI_NEAR_DIST = builder
                .comment("Distance (blocks) from the nearest player below which mobs always run at full 20 Hz.")
                .defineInRange("nearDistance", 32.0, 8.0, 128.0);

        AI_FAR_DIST = builder
                .comment("Distance (blocks) from the nearest player above which mobs step down to farInterval.")
                .defineInRange("farDistance", 64.0, 16.0, 256.0);

        AI_MID_INTERVAL = builder
                .comment("AI tick interval for mobs between nearDistance and farDistance (2 = 10 Hz).")
                .defineInRange("midIntervalTicks", 2, 1, 10);

        AI_FAR_INTERVAL = builder
                .comment("AI tick interval for distant idle mobs beyond farDistance (4 = 5 Hz).")
                .defineInRange("farIntervalTicks", 4, 1, 20);

        builder.pop().comment("O(N) spatial merging for ItemEntity and ExperienceOrb (Rust SpatialGrid)").push("itemMerge");

        ENABLE_ITEM_MERGE = builder
                .comment("Replace O(N^2) vanilla item/XP orb neighbor scans with Rust O(N) spatial merging when many drops exist.")
                .define("enableItemXpMerge", true);

        ITEM_MERGE_MIN_COUNT = builder
                .comment("Minimum number of ground items or XP orbs in a ServerLevel required to trigger Rust spatial merging.")
                .defineInRange("minEntityCount", 16, 4, 1024);

        ITEM_MERGE_RADIUS = builder
                .comment("3D merge radius (blocks) for compatible ItemEntity stacks (vanilla is 0.5; 1.5 cleans up mob farms smoothly).")
                .defineInRange("itemMergeRadius", 1.5, 0.5, 4.0);

        XP_MERGE_RADIUS = builder
                .comment("3D merge radius (blocks) for compatible ExperienceOrbs.")
                .defineInRange("xpMergeRadius", 1.5, 0.5, 4.0);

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

    public static boolean isClientRenderAccelActive() {
        return isOffloadingActive() && ENABLE_CLIENT_RENDER_ACCEL.get();
    }

    public static boolean isChunkLoadingAccelActive() {
        return isOffloadingActive() && ENABLE_CHUNK_PRIORITIZER.get();
    }

    public static boolean isAiThrottleActive() {
        return isOffloadingActive() && ENABLE_AI_THROTTLE.get();
    }

    public static boolean isItemMergeActive() {
        return isOffloadingActive() && ENABLE_ITEM_MERGE.get();
    }

    public static boolean toggleRuntimeEnabled() {
        runtimeEnabled = !runtimeEnabled;
        return runtimeEnabled;
    }

    public static boolean isRuntimeEnabled() {
        return runtimeEnabled;
    }
}

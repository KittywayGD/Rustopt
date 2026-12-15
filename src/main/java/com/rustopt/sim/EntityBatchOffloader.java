package com.rustopt.sim;

import com.rustopt.RustOptConfig;
import com.rustopt.RustOptMod;
import com.rustopt.nativebridge.AlignedNativeBuffer;
import com.rustopt.nativebridge.NativeBridge;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Team;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;

/**
 * Coordinates the thread-safe 3-phase {@code Snapshot -> Compute -> Apply} entity simulation
 * pipeline on the server tick thread.
 *
 * <p>Rust never touches Minecraft objects or invokes JVM callbacks from its Rayon workers.
 * All Minecraft state reads (Snapshot) and mutations (Apply) occur exclusively on the main
 * server thread, exchanging data solely through 64-byte-aligned off-heap SoA DirectByteBuffers.
 */
public final class EntityBatchOffloader {
    private static final Logger LOGGER = LoggerFactory.getLogger("RustOpt/Offloader");
    private static final int INITIAL_BUFFER_CAPACITY = 1024;
    private static final int METRICS_WINDOW = 100;

    /**
     * Caches whether a {@link LivingEntity} subclass overrides {@code LivingEntity#doPush(Entity)}.
     * Modded entities with custom push side effects are left to vanilla for full modpack safety.
     */
    private static final ClassValue<Boolean> HAS_CUSTOM_DO_PUSH = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            Class<?> current = type;
            while (current != null && current != LivingEntity.class && current != Object.class) {
                try {
                    current.getDeclaredMethod("doPush", Entity.class);
                    return Boolean.TRUE;
                } catch (NoSuchMethodException ignored) {
                    current = current.getSuperclass();
                } catch (SecurityException ex) {
                    return Boolean.TRUE;
                }
            }
            return Boolean.FALSE;
        }
    };

    // Off-heap Structure of Arrays (SoA) input buffers (64-byte aligned)
    private static AlignedNativeBuffer posXBuf;
    private static AlignedNativeBuffer posYBuf;
    private static AlignedNativeBuffer posZBuf;
    private static AlignedNativeBuffer velXBuf;
    private static AlignedNativeBuffer velYBuf;
    private static AlignedNativeBuffer velZBuf;
    private static AlignedNativeBuffer radiusBuf;
    private static AlignedNativeBuffer heightBuf;
    private static AlignedNativeBuffer flagsBuf;

    // Off-heap Structure of Arrays (SoA) output buffers (64-byte aligned)
    private static AlignedNativeBuffer outDxBuf;
    private static AlignedNativeBuffer outDyBuf;
    private static AlignedNativeBuffer outDzBuf;
    private static AlignedNativeBuffer outNeighborsBuf;

    // Scratch arrays reused across ticks on the main server thread (zero per-tick GC churn)
    private static Entity[] stagedEntities = new Entity[INITIAL_BUFFER_CAPACITY];
    private static int[] stagedFlags = new int[INITIAL_BUFFER_CAPACITY];
    private static int stagedCount = 0;
    private static int stagedManagedCount = 0;

    // Active tick tracking so LivingEntityMixin cancels pushEntities in O(1)
    private static ServerLevel activeLevel = null;
    private static final IntOpenHashSet batchedEntityIds = new IntOpenHashSet(INITIAL_BUFFER_CAPACITY);

    private static boolean loggedNativeErrorOnce = false;

    // Rolling performance telemetry for /rustopt stats
    private static final long[] rustNsRing = new long[METRICS_WINDOW];
    private static final long[] snapshotNsRing = new long[METRICS_WINDOW];
    private static final long[] applyNsRing = new long[METRICS_WINDOW];
    private static int ringIndex = 0;
    private static int ringCount = 0;
    private static long peakRustNs = 0L;
    private static int lastEntityCount = 0;
    private static int peakEntityCount = 0;
    private static long totalOffloadedTicks = 0L;
    private static long totalSkippedTicks = 0L;

    private EntityBatchOffloader() {
    }

    /**
     * Runs Phase 1 (Snapshot), Phase 2 (Rust Rayon Compute), and Phase 3 (Apply Deltas)
     * immediately before {@code ServerLevel} ticks its {@link EntityTickList}.
     */
    public static void beginLevelTick(ServerLevel level, EntityTickList entityTickList) {
        activeLevel = null;
        batchedEntityIds.clear();

        if (!RustOptMod.isNativeReady() || !RustOptConfig.isOffloadingActive()) {
            return;
        }

        final long snapshotStart = System.nanoTime();
        stagedCount = 0;
        stagedManagedCount = 0;

        final boolean applyDamping = RustOptConfig.VELOCITY_DAMPING.get() > 0.0;

        // Collect eligible entities from the active ticking entity list.
        entityTickList.forEach(entity -> stageEntity(entity, applyDamping));

        final int count = stagedCount;
        final int managed = stagedManagedCount;
        lastEntityCount = managed;

        final int threshold = RustOptConfig.MIN_ENTITIES_THRESHOLD.get();
        if (managed < threshold || count <= 1) {
            totalSkippedTicks++;
            clearStagedReferences(count);
            return;
        }

        if (count > peakEntityCount) {
            peakEntityCount = count;
        }

        // Allocate or grow off-heap 64-byte-aligned SoA buffers (only happens on growth).
        ensureBuffers(count);

        // Phase 1: Write contiguous SoA snapshot directly to off-heap DirectByteBuffers.
        DoubleBuffer px = posXBuf.doubles();
        DoubleBuffer py = posYBuf.doubles();
        DoubleBuffer pz = posZBuf.doubles();
        FloatBuffer vx = velXBuf.floats();
        FloatBuffer vy = velYBuf.floats();
        FloatBuffer vz = velZBuf.floats();
        FloatBuffer rad = radiusBuf.floats();
        FloatBuffer hgt = heightBuf.floats();
        IntBuffer flg = flagsBuf.ints();

        for (int i = 0; i < count; i++) {
            Entity entity = stagedEntities[i];
            AABB box = entity.getBoundingBox();
            Vec3 vel = entity.getDeltaMovement();

            px.put(i, entity.getX());
            py.put(i, box.minY);
            pz.put(i, entity.getZ());

            vx.put(i, (float) vel.x);
            vy.put(i, (float) vel.y);
            vz.put(i, (float) vel.z);

            float halfWidth = (float) (0.5 * Math.max(box.getXsize(), box.getZsize()));
            float height = (float) box.getYsize();
            rad.put(i, halfWidth);
            hgt.put(i, height);
            flg.put(i, stagedFlags[i]);
        }

        final long snapshotElapsed = System.nanoTime() - snapshotStart;

        // Phase 2: Invoke Rust parallel 3D Spatial Hash Grid & repulsion kernel (Rayon).
        final float cellSize = RustOptConfig.SPATIAL_CELL_SIZE.get().floatValue();
        final float pushStrength = RustOptConfig.PUSH_STRENGTH.get().floatValue();
        final float damping = RustOptConfig.VELOCITY_DAMPING.get().floatValue();
        final float maxImpulse = RustOptConfig.MAX_IMPULSE.get().floatValue();

        final long rustNs = NativeBridge.stepEntityPhysics(
                count,
                posXBuf.getAddress(),
                posYBuf.getAddress(),
                posZBuf.getAddress(),
                velXBuf.getAddress(),
                velYBuf.getAddress(),
                velZBuf.getAddress(),
                radiusBuf.getAddress(),
                heightBuf.getAddress(),
                flagsBuf.getAddress(),
                outDxBuf.getAddress(),
                outDyBuf.getAddress(),
                outDzBuf.getAddress(),
                outNeighborsBuf.getAddress(),
                cellSize,
                pushStrength,
                damping,
                maxImpulse
        );

        if (rustNs < 0L) {
            if (!loggedNativeErrorOnce) {
                loggedNativeErrorOnce = true;
                LOGGER.error("[RustOpt] Native physics step returned error code {}. Falling back to vanilla for affected ticks.", rustNs);
            }
            clearStagedReferences(count);
            return;
        }

        // Phase 3: Apply computed deltas back onto Minecraft entities on the main thread.
        final long applyStart = System.nanoTime();
        final FloatBuffer outDx = outDxBuf.floats();
        final FloatBuffer outDy = outDyBuf.floats();
        final FloatBuffer outDz = outDzBuf.floats();
        final IntBuffer outNeighbors = outNeighborsBuf.ints();

        final boolean crammingEnabled = RustOptConfig.ENABLE_CRAMMING_DAMAGE.get();
        final int maxCramming = crammingEnabled
                ? level.getGameRules().getInt(GameRules.RULE_MAX_ENTITY_CRAMMING)
                : 0;

        activeLevel = level;
        for (int i = 0; i < count; i++) {
            int flags = stagedFlags[i];
            if ((flags & NativeBridge.FLAG_BATCH_MANAGED) == 0) {
                continue;
            }

            Entity entity = stagedEntities[i];
            batchedEntityIds.add(entity.getId());

            float dx = outDx.get(i);
            float dy = outDy.get(i);
            float dz = outDz.get(i);
            if (dx != 0.0f || dy != 0.0f || dz != 0.0f) {
                entity.push(dx, dy, dz);
            }

            if (maxCramming > 0 && entity instanceof LivingEntity living) {
                int neighbors = outNeighbors.get(i);
                if (neighbors > maxCramming && living.getRandom().nextInt(4) == 0) {
                    living.hurt(living.damageSources().cramming(), 6.0F);
                }
            }
        }

        final long applyElapsed = System.nanoTime() - applyStart;
        clearStagedReferences(count);
        recordMetrics(snapshotElapsed, rustNs, applyElapsed);
    }

    /**
     * Called by {@link com.rustopt.mixin.LivingEntityMixin} to skip vanilla's O(N^2)
     * {@code pushEntities()} loop when the entity was already solved by Rust this tick.
     */
    public static boolean isHandledByRust(LivingEntity entity) {
        return activeLevel != null
                && entity.level() == activeLevel
                && batchedEntityIds.contains(entity.getId());
    }

    /**
     * Clears per-tick active batch tracking at the end of entity ticking in {@code ServerLevel}.
     */
    public static void endLevelTick() {
        activeLevel = null;
        batchedEntityIds.clear();
    }

    /**
     * Releases off-heap DirectByteBuffers and clears cached entity references on server stop.
     */
    public static void releaseAll() {
        endLevelTick();
        Arrays.fill(stagedEntities, null);
        stagedCount = 0;
        stagedManagedCount = 0;

        releaseBuffer(posXBuf); posXBuf = null;
        releaseBuffer(posYBuf); posYBuf = null;
        releaseBuffer(posZBuf); posZBuf = null;
        releaseBuffer(velXBuf); velXBuf = null;
        releaseBuffer(velYBuf); velYBuf = null;
        releaseBuffer(velZBuf); velZBuf = null;
        releaseBuffer(radiusBuf); radiusBuf = null;
        releaseBuffer(heightBuf); heightBuf = null;
        releaseBuffer(flagsBuf); flagsBuf = null;
        releaseBuffer(outDxBuf); outDxBuf = null;
        releaseBuffer(outDyBuf); outDyBuf = null;
        releaseBuffer(outDzBuf); outDzBuf = null;
        releaseBuffer(outNeighborsBuf); outNeighborsBuf = null;
    }

    public static void resetMetrics() {
        Arrays.fill(rustNsRing, 0L);
        Arrays.fill(snapshotNsRing, 0L);
        Arrays.fill(applyNsRing, 0L);
        ringIndex = 0;
        ringCount = 0;
        peakRustNs = 0L;
        lastEntityCount = 0;
        peakEntityCount = 0;
        totalOffloadedTicks = 0L;
        totalSkippedTicks = 0L;
    }

    public static MetricsSnapshot getMetrics() {
        double avgRustUs = averageMicros(rustNsRing, ringCount);
        double avgSnapUs = averageMicros(snapshotNsRing, ringCount);
        double avgApplyUs = averageMicros(applyNsRing, ringCount);
        double peakRustUs = peakRustNs / 1_000.0;
        int capacity = (posXBuf != null) ? posXBuf.getCapacity() : 0;
        return new MetricsSnapshot(
                avgRustUs,
                peakRustUs,
                avgSnapUs,
                avgApplyUs,
                lastEntityCount,
                peakEntityCount,
                totalOffloadedTicks,
                totalSkippedTicks,
                capacity
        );
    }

    private static void stageEntity(Entity entity, boolean applyDamping) {
        if (entity == null || entity.isRemoved() || !entity.isAlive() || entity.isSpectator() || entity.isPassenger()) {
            return;
        }
        if (entity.noPhysics) {
            return;
        }

        int flags = 0;
        if (entity instanceof LivingEntity living) {
            boolean pushable = living.isPushable();
            boolean hasCustomTeam = hasCustomTeamCollision(living);
            boolean customDoPush = HAS_CUSTOM_DO_PUSH.get(living.getClass());

            if (pushable && !living.isVehicle() && !hasCustomTeam && !customDoPush) {
                flags = NativeBridge.FLAG_PUSHABLE
                        | NativeBridge.FLAG_CAN_PUSH
                        | NativeBridge.FLAG_BATCH_MANAGED;
                if (applyDamping && !(living instanceof Player)) {
                    flags |= NativeBridge.FLAG_APPLY_DAMPING;
                }
                stagedManagedCount++;
            } else if (pushable && !hasCustomTeam) {
                // Participates as a read-only collider so batched mobs are still repelled by it.
                flags = NativeBridge.FLAG_CAN_PUSH;
            }
        } else if (entity.isPushable()) {
            // Non-living pushable colliders (e.g., Boat, AbstractMinecart) act as push sources.
            flags = NativeBridge.FLAG_CAN_PUSH;
        }

        if (flags == 0) {
            return;
        }

        if (stagedCount >= stagedEntities.length) {
            int newLen = stagedEntities.length * 2;
            stagedEntities = Arrays.copyOf(stagedEntities, newLen);
            stagedFlags = Arrays.copyOf(stagedFlags, newLen);
        }
        stagedEntities[stagedCount] = entity;
        stagedFlags[stagedCount] = flags;
        stagedCount++;
    }

    private static boolean hasCustomTeamCollision(Entity entity) {
        Team team = entity.getTeam();
        return team != null && team.getCollisionRule() != Team.CollisionRule.ALWAYS;
    }

    private static void ensureBuffers(int required) {
        if (posXBuf == null) {
            int cap = Math.max(INITIAL_BUFFER_CAPACITY, Integer.highestOneBit(required - 1) << 1);
            posXBuf = AlignedNativeBuffer.ofDoubles(cap);
            posYBuf = AlignedNativeBuffer.ofDoubles(cap);
            posZBuf = AlignedNativeBuffer.ofDoubles(cap);
            velXBuf = AlignedNativeBuffer.ofFloats(cap);
            velYBuf = AlignedNativeBuffer.ofFloats(cap);
            velZBuf = AlignedNativeBuffer.ofFloats(cap);
            radiusBuf = AlignedNativeBuffer.ofFloats(cap);
            heightBuf = AlignedNativeBuffer.ofFloats(cap);
            flagsBuf = AlignedNativeBuffer.ofInts(cap);
            outDxBuf = AlignedNativeBuffer.ofFloats(cap);
            outDyBuf = AlignedNativeBuffer.ofFloats(cap);
            outDzBuf = AlignedNativeBuffer.ofFloats(cap);
            outNeighborsBuf = AlignedNativeBuffer.ofInts(cap);
            return;
        }

        if (required > posXBuf.getCapacity()) {
            posXBuf.ensureCapacity(required);
            posYBuf.ensureCapacity(required);
            posZBuf.ensureCapacity(required);
            velXBuf.ensureCapacity(required);
            velYBuf.ensureCapacity(required);
            velZBuf.ensureCapacity(required);
            radiusBuf.ensureCapacity(required);
            heightBuf.ensureCapacity(required);
            flagsBuf.ensureCapacity(required);
            outDxBuf.ensureCapacity(required);
            outDyBuf.ensureCapacity(required);
            outDzBuf.ensureCapacity(required);
            outNeighborsBuf.ensureCapacity(required);
        }
    }

    private static void clearStagedReferences(int count) {
        Arrays.fill(stagedEntities, 0, count, null);
        stagedCount = 0;
        stagedManagedCount = 0;
    }

    private static void recordMetrics(long snapNs, long rustNs, long applyNs) {
        rustNsRing[ringIndex] = rustNs;
        snapshotNsRing[ringIndex] = snapNs;
        applyNsRing[ringIndex] = applyNs;
        ringIndex = (ringIndex + 1) % METRICS_WINDOW;
        if (ringCount < METRICS_WINDOW) {
            ringCount++;
        }
        if (rustNs > peakRustNs) {
            peakRustNs = rustNs;
        }
        totalOffloadedTicks++;
    }

    private static double averageMicros(long[] ring, int count) {
        if (count == 0) {
            return 0.0;
        }
        long sum = 0L;
        for (int i = 0; i < count; i++) {
            sum += ring[i];
        }
        return (sum / (double) count) / 1_000.0;
    }

    private static void releaseBuffer(AlignedNativeBuffer buf) {
        if (buf != null) {
            buf.release();
        }
    }

    public record MetricsSnapshot(
            double avgRustMicros,
            double peakRustMicros,
            double avgSnapshotMicros,
            double avgApplyMicros,
            int lastEntityCount,
            int peakEntityCount,
            long totalOffloadedTicks,
            long totalSkippedTicks,
            int offHeapCapacity
    ) {
    }
}

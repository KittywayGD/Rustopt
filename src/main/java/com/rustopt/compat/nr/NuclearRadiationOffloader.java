package com.rustopt.compat.nr;

import com.rustopt.RustOptConfig;
import com.rustopt.RustOptMod;
import com.rustopt.nativebridge.AlignedNativeBuffer;
import com.rustopt.nativebridge.NativeBridge;
import igentuman.nr.api.RadiationQuality;
import igentuman.nr.api.shielding.ArmorProtectionRegistry;
import igentuman.nr.config.RadiationConfig;
import igentuman.nr.radiation.shielding.world.AttenuationResult;
import igentuman.nr.radiation.shielding.world.ShieldingRaycast;
import igentuman.nr.radiation.simulation.entity.EntityIgnoreFilter;
import igentuman.nr.radiation.simulation.inventory.InventoryRadCache;
import igentuman.nr.radiation.storage.EntityRadiationData;
import igentuman.nr.recipe.MutationRecipe;
import igentuman.nr.recipe.NRRecipes;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.phys.Vec3;

import java.nio.DoubleBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.List;

/**
 * Optional Rust-accelerated compatibility engine for {@code nuclear_radiation} ({@code igentuman.nr}).
 *
 * <p>Eliminates the O(N^2) {@code InventoryRadCache#rescan} + {@code getEntitiesOfClass} loop in
 * {@code EntityDoseProcessor#computeNearbyEntities} by:
 * <ol>
 *   <li>Scanning living entities at most once per tick (O(N)) to extract only truly radioactive
 *       sources ({@code bqXRay > 0 || bqNeutron > 0}).</li>
 *   <li>Short-circuiting immediately to zero dose when no active radioactive sources exist.</li>
 *   <li>Offloading receiver-to-source proximity broadphase and exact {@code 1 / (distSq + 1)}
 *       geometry calculation to Rust SIMD + Rayon over 64-byte aligned off-heap SoA buffers
 *       whenever active radioactive sources exist.</li>
 *   <li>Caching the exact minimum mutation dose thresholds across loaded {@link MutationRecipe}s
 *       so non-irradiated entities bypass recipe list scanning in O(1).</li>
 * </ol>
 */
public final class NuclearRadiationOffloader {
    private static final int INITIAL_RECV_CAPACITY = 1024;
    private static final int INITIAL_SRC_CAPACITY = 64;
    private static final int INITIAL_PAIR_CAPACITY = 4096;
    private static final int METRICS_WINDOW = 100;

    // Off-heap 64-byte aligned SoA buffers for Rust proximity computation
    private static AlignedNativeBuffer recvXBuf;
    private static AlignedNativeBuffer recvYBuf;
    private static AlignedNativeBuffer recvZBuf;
    private static AlignedNativeBuffer recvIdBuf;

    private static AlignedNativeBuffer srcXBuf;
    private static AlignedNativeBuffer srcYBuf;
    private static AlignedNativeBuffer srcZBuf;
    private static AlignedNativeBuffer srcIdBuf;

    private static AlignedNativeBuffer pairRecvBuf;
    private static AlignedNativeBuffer pairSrcBuf;
    private static AlignedNativeBuffer pairGeomBuf;

    // Reusable main-thread staging arrays
    private static LivingEntity[] stagedReceivers = new LivingEntity[INITIAL_RECV_CAPACITY];
    private static Vec3[] stagedRecvEyes = new Vec3[INITIAL_RECV_CAPACITY];
    private static int stagedRecvCount = 0;

    private static Vec3[] stagedSrcEyes = new Vec3[INITIAL_SRC_CAPACITY];
    private static int[] stagedSrcIds = new int[INITIAL_SRC_CAPACITY];
    private static double[] stagedSrcBqXRay = new double[INITIAL_SRC_CAPACITY];
    private static double[] stagedSrcBqNeutron = new double[INITIAL_SRC_CAPACITY];
    private static int stagedSrcCount = 0;

    // Active tick state for O(1) lookup inside EntityDoseProcessorMixin
    private static ServerLevel activeLevel = null;
    private static long activeGameTime = Long.MIN_VALUE;
    private static int activeSourceCount = 0;
    private static int activePairCount = 0;
    private static boolean activeTickValid = false;

    /** Maps receiver entityId -> packed long: (startPairIdx << 32) | (endPairIdx & 0xFFFFFFFFL). */
    private static final Int2LongOpenHashMap exposedRangeByEntityId = new Int2LongOpenHashMap(INITIAL_RECV_CAPACITY);

    // Exact mutation threshold cache (invalidated on RecipeManager identity / size change)
    private static RecipeManager cachedRecipeManager = null;
    private static int cachedMutationRecipeCount = -1;
    private static long cachedMutationCheckTick = Long.MIN_VALUE;
    private static double minMutationTotalDoseSv = Double.POSITIVE_INFINITY;
    private static double minMutationSvPerHour = Double.POSITIVE_INFINITY;

    // Telemetry counters
    private static final long[] totalNsRing = new long[METRICS_WINDOW];
    private static final long[] rustNsRing = new long[METRICS_WINDOW];
    private static int ringIdx = 0;
    private static int ringCount = 0;
    private static long lastMetricsGameTime = Long.MIN_VALUE;
    private static int lastReceivers = 0;
    private static int lastSources = 0;
    private static int lastPairs = 0;
    private static long skippedDuplicateRescans = 0L;
    private static long fastZeroSourceLookups = 0L;
    private static long shortCircuitedMutations = 0L;
    private static long acceleratedTicks = 0L;

    static {
        exposedRangeByEntityId.defaultReturnValue(0L);
    }

    private NuclearRadiationOffloader() {
    }

    public static boolean isActive() {
        return RustOptConfig.isNuclearRadiationAccelActive();
    }

    public static void recordSkippedDuplicateRescan() {
        skippedDuplicateRescans++;
    }

    /**
     * Executed at the start of {@code EntityExposureEvents#onLevelTick}.
     * Performs a single O(N) pass over living entities to identify active radioactive sources
     * and precomputes all exposed receiver-source pairs in Rust when sources exist.
     */
    public static void beginRadiationTick(ServerLevel level) {
        activeLevel = null;
        activeTickValid = false;
        activeSourceCount = 0;
        activePairCount = 0;
        exposedRangeByEntityId.clear();

        if (!isActive() || !RadiationConfig.masterEnabled() || !RadiationConfig.inventoryRadiationEnabled()) {
            return;
        }

        final long gameTime = level.getGameTime();
        final int interval = RadiationConfig.ENTITY_SIM_INTERVAL_TICKS.get();
        final boolean stagger = RadiationConfig.STAGGER_ENTITIES.get() && interval > 1;
        if (!stagger && (gameTime % interval) != 0L) {
            return;
        }

        final long startNs = System.nanoTime();
        stagedRecvCount = 0;
        stagedSrcCount = 0;

        for (Entity entity : level.getAllEntities()) {
            if (!(entity instanceof LivingEntity living) || !living.isAlive()) {
                continue;
            }
            if (EntityIgnoreFilter.shouldSkip(living)) {
                continue;
            }

            // Rescan inventory once per tick (InventoryRadCacheMixin prevents redundant O(N^2) rescans).
            InventoryRadCache cache = InventoryRadCache.get(living);
            cache.rescan(living, gameTime);

            Vec3 eyePos = living.getEyePosition();
            appendReceiver(living, eyePos);

            double bqXRay = cache.bqXRay();
            double bqNeutron = cache.bqNeutron();
            if (bqXRay != 0.0 || bqNeutron != 0.0) {
                appendSource(living.getId(), eyePos, bqXRay, bqNeutron);
            }
        }

        final int recvCount = stagedRecvCount;
        final int srcCount = stagedSrcCount;
        if (gameTime != lastMetricsGameTime) {
            lastMetricsGameTime = gameTime;
            lastReceivers = recvCount;
            lastSources = srcCount;
            lastPairs = 0;
        } else {
            lastReceivers += recvCount;
            lastSources += srcCount;
        }
        activeLevel = level;
        activeGameTime = gameTime;
        activeSourceCount = srcCount;

        long rustNs = 0L;
        if (srcCount == 0 || recvCount <= 1) {
            // Fast path: zero radioactive sources in this dimension -> computeNearbyEntities is O(1).
            activePairCount = 0;
            activeTickValid = true;
            if (recvCount > 0) {
                recordTickMetrics(System.nanoTime() - startNs, 0L);
            }
            clearReceiverRefs(recvCount);
            return;
        }

        final double maxRadius = RadiationConfig.MAX_SOURCE_RADIUS_M.get();
        if (maxRadius <= 0.0) {
            activePairCount = 0;
            activeTickValid = true;
            recordTickMetrics(System.nanoTime() - startNs, 0L);
            clearReceiverRefs(recvCount);
            return;
        }

        if (RustOptMod.isNativeReady()) {
            long rustStart = System.nanoTime();
            int pairCount = computeProximityRust(recvCount, srcCount, maxRadius);
            rustNs = System.nanoTime() - rustStart;
            if (pairCount >= 0) {
                activePairCount = pairCount;
                lastPairs += pairCount;
                indexPairsByReceiver(pairCount);
                activeTickValid = true;
            } else {
                // Native error fallback: let NuclearRadiation run vanilla for this tick.
                activeTickValid = false;
            }
        } else {
            // Pure-Java O(N * S) fallback when native library is unavailable on an unsupported OS.
            int pairCount = computeProximityJavaFallback(recvCount, srcCount, maxRadius);
            activePairCount = pairCount;
            lastPairs += pairCount;
            indexPairsByReceiver(pairCount);
            activeTickValid = true;
        }

        recordTickMetrics(System.nanoTime() - startNs, rustNs);
        clearReceiverRefs(recvCount);
    }

    /**
     * Evaluates the exact nearby-entity radiation dose for {@code receiver} using precomputed
     * Rust proximity pairs and main-thread {@link ShieldingRaycast#cast}.
     *
     * @param outSvAndAmbient length-2 array receiving {@code [sv, svAmbient]}
     * @return {@code true} if handled by RustOpt, {@code false} to fall back to NuclearRadiation
     */
    public static boolean computeNearbyDose(
            ServerLevel level,
            LivingEntity receiver,
            double gyPerBqSec,
            double dtSeconds,
            ArmorProtectionRegistry.Protection protection,
            long gameTime,
            RadiationQuality quality,
            double[] outSvAndAmbient
    ) {
        if (!activeTickValid || level != activeLevel || gameTime != activeGameTime) {
            return false;
        }

        if (!RadiationConfig.inventoryRadiationEnabled()) {
            outSvAndAmbient[0] = 0.0;
            outSvAndAmbient[1] = 0.0;
            return true;
        }

        if (activeSourceCount == 0) {
            fastZeroSourceLookups++;
            outSvAndAmbient[0] = 0.0;
            outSvAndAmbient[1] = 0.0;
            return true;
        }

        long packedRange = exposedRangeByEntityId.get(receiver.getId());
        if (packedRange == 0L) {
            outSvAndAmbient[0] = 0.0;
            outSvAndAmbient[1] = 0.0;
            return true;
        }

        int start = (int) (packedRange >>> 32);
        int end = (int) (packedRange & 0xFFFF_FFFFL);
        Vec3 recvEye = receiver.getEyePosition();
        double xrayShield = 1.0 - protection.xray();
        double neutronShield = 1.0 - protection.neutron();
        double qXRay = quality.qXRay;
        double qNeutron = quality.qNeutron;

        IntBuffer srcIdxBuf = pairSrcBuf.ints();
        DoubleBuffer geomBuf = pairGeomBuf.doubles();

        double sv = 0.0;
        double svAmbient = 0.0;
        for (int p = start; p < end; p++) {
            int s = srcIdxBuf.get(p);
            double geom = geomBuf.get(p);
            Vec3 srcEye = stagedSrcEyes[s];
            double bqXRay = stagedSrcBqXRay[s];
            double bqNeutron = stagedSrcBqNeutron[s];

            AttenuationResult att = ShieldingRaycast.cast(level, recvEye, srcEye);
            double dx = bqXRay * geom * gyPerBqSec * qXRay * dtSeconds * att.xrayPass();
            double dn = bqNeutron * geom * gyPerBqSec * qNeutron * dtSeconds * att.neutronPass();
            svAmbient += dx + dn;
            sv += dx * xrayShield + dn * neutronShield;
        }

        outSvAndAmbient[0] = sv;
        outSvAndAmbient[1] = svAmbient;
        return true;
    }

    /**
     * Returns {@code true} if {@code entity} cannot possibly satisfy any loaded {@link MutationRecipe}'s
     * {@code inRange(svTotalCareer, svPerHour)} bounds, avoiding redundant recipe iteration.
     */
    public static boolean canSkipMutationCheck(ServerLevel level, EntityRadiationData data) {
        if (!isActive()) {
            return false;
        }
        refreshMutationBoundsIfNeeded(level);
        if (cachedMutationRecipeCount == 0
                || data.svTotalCareer() < minMutationTotalDoseSv
                || data.svPerHour() < minMutationSvPerHour) {
            shortCircuitedMutations++;
            return true;
        }
        return false;
    }

    public static void endRadiationTick() {
        activeLevel = null;
        activeTickValid = false;
        activeSourceCount = 0;
        activePairCount = 0;
        exposedRangeByEntityId.clear();
        Arrays.fill(stagedSrcEyes, 0, stagedSrcCount, null);
        stagedSrcCount = 0;
    }

    public static void releaseAll() {
        endRadiationTick();
        Arrays.fill(stagedReceivers, null);
        Arrays.fill(stagedRecvEyes, null);
        Arrays.fill(stagedSrcEyes, null);
        cachedRecipeManager = null;
        cachedMutationRecipeCount = -1;

        releaseBuffer(recvXBuf); recvXBuf = null;
        releaseBuffer(recvYBuf); recvYBuf = null;
        releaseBuffer(recvZBuf); recvZBuf = null;
        releaseBuffer(recvIdBuf); recvIdBuf = null;
        releaseBuffer(srcXBuf); srcXBuf = null;
        releaseBuffer(srcYBuf); srcYBuf = null;
        releaseBuffer(srcZBuf); srcZBuf = null;
        releaseBuffer(srcIdBuf); srcIdBuf = null;
        releaseBuffer(pairRecvBuf); pairRecvBuf = null;
        releaseBuffer(pairSrcBuf); pairSrcBuf = null;
        releaseBuffer(pairGeomBuf); pairGeomBuf = null;
    }

    public static void resetMetrics() {
        Arrays.fill(totalNsRing, 0L);
        Arrays.fill(rustNsRing, 0L);
        ringIdx = 0;
        ringCount = 0;
        lastMetricsGameTime = Long.MIN_VALUE;
        lastReceivers = 0;
        lastSources = 0;
        lastPairs = 0;
        skippedDuplicateRescans = 0L;
        fastZeroSourceLookups = 0L;
        shortCircuitedMutations = 0L;
        acceleratedTicks = 0L;
    }

    public static NuclearRadiationCompat.TelemetrySnapshot getMetrics() {
        return new NuclearRadiationCompat.TelemetrySnapshot(
                averageMicros(totalNsRing, ringCount),
                averageMicros(rustNsRing, ringCount),
                lastReceivers,
                lastSources,
                lastPairs,
                skippedDuplicateRescans,
                fastZeroSourceLookups,
                shortCircuitedMutations,
                acceleratedTicks
        );
    }

    private static int computeProximityRust(int recvCount, int srcCount, double maxRadius) {
        ensureReceiverBuffers(recvCount);
        ensureSourceBuffers(srcCount);

        int maxPossiblePairs = (int) Math.min((long) recvCount * (long) srcCount, 262_144L);
        ensurePairBuffers(Math.max(1, maxPossiblePairs));

        DoubleBuffer rx = recvXBuf.doubles();
        DoubleBuffer ry = recvYBuf.doubles();
        DoubleBuffer rz = recvZBuf.doubles();
        IntBuffer rid = recvIdBuf.ints();
        for (int i = 0; i < recvCount; i++) {
            Vec3 eye = stagedRecvEyes[i];
            rx.put(i, eye.x);
            ry.put(i, eye.y);
            rz.put(i, eye.z);
            rid.put(i, stagedReceivers[i].getId());
        }

        DoubleBuffer sx = srcXBuf.doubles();
        DoubleBuffer sy = srcYBuf.doubles();
        DoubleBuffer sz = srcZBuf.doubles();
        IntBuffer sid = srcIdBuf.ints();
        for (int s = 0; s < srcCount; s++) {
            Vec3 eye = stagedSrcEyes[s];
            sx.put(s, eye.x);
            sy.put(s, eye.y);
            sz.put(s, eye.z);
            sid.put(s, stagedSrcIds[s]);
        }

        return NativeBridge.computeRadiationProximity(
                recvCount,
                srcCount,
                pairGeomBuf.getCapacity(),
                recvXBuf.getAddress(),
                recvYBuf.getAddress(),
                recvZBuf.getAddress(),
                recvIdBuf.getAddress(),
                srcXBuf.getAddress(),
                srcYBuf.getAddress(),
                srcZBuf.getAddress(),
                srcIdBuf.getAddress(),
                pairRecvBuf.getAddress(),
                pairSrcBuf.getAddress(),
                pairGeomBuf.getAddress(),
                maxRadius
        );
    }

    private static int computeProximityJavaFallback(int recvCount, int srcCount, double maxRadius) {
        int maxPossiblePairs = (int) Math.min((long) recvCount * (long) srcCount, 262_144L);
        ensurePairBuffers(Math.max(1, maxPossiblePairs));

        IntBuffer outRecv = pairRecvBuf.ints();
        IntBuffer outSrc = pairSrcBuf.ints();
        DoubleBuffer outGeom = pairGeomBuf.doubles();
        int cap = pairGeomBuf.getCapacity();
        double maxRSq = maxRadius * maxRadius;

        int cursor = 0;
        for (int r = 0; r < recvCount; r++) {
            Vec3 re = stagedRecvEyes[r];
            int rid = stagedReceivers[r].getId();
            for (int s = 0; s < srcCount; s++) {
                if (stagedSrcIds[s] == rid) {
                    continue;
                }
                Vec3 se = stagedSrcEyes[s];
                double dx = se.x - re.x;
                double dy = se.y - re.y;
                double dz = se.z - re.z;
                double distSq = dx * dx + dy * dy + dz * dz;
                if (distSq <= maxRSq) {
                    if (cursor >= cap) {
                        return cursor;
                    }
                    outRecv.put(cursor, r);
                    outSrc.put(cursor, s);
                    outGeom.put(cursor, 1.0 / (distSq + 1.0));
                    cursor++;
                }
            }
        }
        return cursor;
    }

    /**
     * Rust emits pairs strictly grouped in ascending receiver index order, so we build an
     * O(1) slice range map per receiver entityId in a single linear scan.
     */
    private static void indexPairsByReceiver(int pairCount) {
        if (pairCount <= 0) {
            return;
        }
        IntBuffer recvIdxBuf = pairRecvBuf.ints();
        int currentRecv = recvIdxBuf.get(0);
        int start = 0;
        for (int p = 1; p < pairCount; p++) {
            int nextRecv = recvIdxBuf.get(p);
            if (nextRecv != currentRecv) {
                int entityId = stagedReceivers[currentRecv].getId();
                exposedRangeByEntityId.put(entityId, (((long) start) << 32) | (p & 0xFFFF_FFFFL));
                currentRecv = nextRecv;
                start = p;
            }
        }
        int lastEntityId = stagedReceivers[currentRecv].getId();
        exposedRangeByEntityId.put(lastEntityId, (((long) start) << 32) | (pairCount & 0xFFFF_FFFFL));
    }

    private static void refreshMutationBoundsIfNeeded(ServerLevel level) {
        RecipeManager rm = level.getRecipeManager();
        long gameTime = level.getGameTime();
        if (rm == cachedRecipeManager && (gameTime - cachedMutationCheckTick) < 200L) {
            return;
        }
        List<RecipeHolder<MutationRecipe>> recipes = rm.getAllRecipesFor(NRRecipes.MUTATION_TYPE.get());
        double minTotal = Double.POSITIVE_INFINITY;
        double minRate = Double.POSITIVE_INFINITY;
        for (RecipeHolder<MutationRecipe> holder : recipes) {
            MutationRecipe recipe = holder.value();
            if (recipe.totalDoseSv() < minTotal) {
                minTotal = recipe.totalDoseSv();
            }
            if (recipe.minSvPerHour() < minRate) {
                minRate = recipe.minSvPerHour();
            }
        }
        cachedRecipeManager = rm;
        cachedMutationRecipeCount = recipes.size();
        cachedMutationCheckTick = gameTime;
        minMutationTotalDoseSv = minTotal;
        minMutationSvPerHour = minRate;
    }

    private static void appendReceiver(LivingEntity living, Vec3 eyePos) {
        if (stagedRecvCount >= stagedReceivers.length) {
            int next = stagedReceivers.length * 2;
            stagedReceivers = Arrays.copyOf(stagedReceivers, next);
            stagedRecvEyes = Arrays.copyOf(stagedRecvEyes, next);
        }
        stagedReceivers[stagedRecvCount] = living;
        stagedRecvEyes[stagedRecvCount] = eyePos;
        stagedRecvCount++;
    }

    private static void appendSource(int entityId, Vec3 eyePos, double bqXRay, double bqNeutron) {
        if (stagedSrcCount >= stagedSrcIds.length) {
            int next = stagedSrcIds.length * 2;
            stagedSrcEyes = Arrays.copyOf(stagedSrcEyes, next);
            stagedSrcIds = Arrays.copyOf(stagedSrcIds, next);
            stagedSrcBqXRay = Arrays.copyOf(stagedSrcBqXRay, next);
            stagedSrcBqNeutron = Arrays.copyOf(stagedSrcBqNeutron, next);
        }
        stagedSrcIds[stagedSrcCount] = entityId;
        stagedSrcEyes[stagedSrcCount] = eyePos;
        stagedSrcBqXRay[stagedSrcCount] = bqXRay;
        stagedSrcBqNeutron[stagedSrcCount] = bqNeutron;
        stagedSrcCount++;
    }

    private static void clearReceiverRefs(int count) {
        Arrays.fill(stagedReceivers, 0, count, null);
        Arrays.fill(stagedRecvEyes, 0, count, null);
        stagedRecvCount = 0;
    }

    private static void ensureReceiverBuffers(int required) {
        if (recvXBuf == null) {
            int cap = Math.max(INITIAL_RECV_CAPACITY, Integer.highestOneBit(required - 1) << 1);
            recvXBuf = AlignedNativeBuffer.ofDoubles(cap);
            recvYBuf = AlignedNativeBuffer.ofDoubles(cap);
            recvZBuf = AlignedNativeBuffer.ofDoubles(cap);
            recvIdBuf = AlignedNativeBuffer.ofInts(cap);
        } else if (required > recvXBuf.getCapacity()) {
            recvXBuf.ensureCapacity(required);
            recvYBuf.ensureCapacity(required);
            recvZBuf.ensureCapacity(required);
            recvIdBuf.ensureCapacity(required);
        }
    }

    private static void ensureSourceBuffers(int required) {
        if (srcXBuf == null) {
            int cap = Math.max(INITIAL_SRC_CAPACITY, Integer.highestOneBit(required - 1) << 1);
            srcXBuf = AlignedNativeBuffer.ofDoubles(cap);
            srcYBuf = AlignedNativeBuffer.ofDoubles(cap);
            srcZBuf = AlignedNativeBuffer.ofDoubles(cap);
            srcIdBuf = AlignedNativeBuffer.ofInts(cap);
        } else if (required > srcXBuf.getCapacity()) {
            srcXBuf.ensureCapacity(required);
            srcYBuf.ensureCapacity(required);
            srcZBuf.ensureCapacity(required);
            srcIdBuf.ensureCapacity(required);
        }
    }

    private static void ensurePairBuffers(int required) {
        if (pairRecvBuf == null) {
            int cap = Math.max(INITIAL_PAIR_CAPACITY, Integer.highestOneBit(required - 1) << 1);
            pairRecvBuf = AlignedNativeBuffer.ofInts(cap);
            pairSrcBuf = AlignedNativeBuffer.ofInts(cap);
            pairGeomBuf = AlignedNativeBuffer.ofDoubles(cap);
        } else if (required > pairRecvBuf.getCapacity()) {
            pairRecvBuf.ensureCapacity(required);
            pairSrcBuf.ensureCapacity(required);
            pairGeomBuf.ensureCapacity(required);
        }
    }

    private static void recordTickMetrics(long totalNs, long rustNs) {
        totalNsRing[ringIdx] = totalNs;
        rustNsRing[ringIdx] = rustNs;
        ringIdx = (ringIdx + 1) % METRICS_WINDOW;
        if (ringCount < METRICS_WINDOW) {
            ringCount++;
        }
        acceleratedTicks++;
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
}

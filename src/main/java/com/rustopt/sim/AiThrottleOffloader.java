package com.rustopt.sim;

import com.rustopt.RustOptConfig;
import com.rustopt.RustOptMod;
import com.rustopt.nativebridge.AlignedNativeBuffer;
import com.rustopt.nativebridge.NativeBridge;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.npc.AbstractVillager;
import net.minecraft.world.level.entity.EntityTickList;

import java.nio.DoubleBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.List;

/**
 * Rust SIMD distance-based Mob AI throttler.
 *
 * <p>Keeps nearby mobs and protected mobs (bosses, named, tamed, in combat, hurt, falling,
 * swimming, trading villagers) at full 20 Hz, while smoothly staggering distant idle mobs
 * to 10 Hz / 5 Hz via Rust Rayon evaluation over 64-byte aligned off-heap SoA buffers.
 */
public final class AiThrottleOffloader {
    private static final int INITIAL_MOB_CAPACITY = 512;
    private static final int INITIAL_PLAYER_CAPACITY = 16;
    private static final int METRICS_WINDOW = 100;

    private static AlignedNativeBuffer mobXBuf;
    private static AlignedNativeBuffer mobYBuf;
    private static AlignedNativeBuffer mobZBuf;
    private static AlignedNativeBuffer mobIdBuf;
    private static AlignedNativeBuffer mobFlagsBuf;
    private static AlignedNativeBuffer outSkipBuf;

    private static AlignedNativeBuffer playerXBuf;
    private static AlignedNativeBuffer playerYBuf;
    private static AlignedNativeBuffer playerZBuf;

    private static Mob[] stagedMobs = new Mob[INITIAL_MOB_CAPACITY];
    private static int stagedCount = 0;

    private static ServerLevel activeLevel = null;
    private static final IntOpenHashSet throttledMobIds = new IntOpenHashSet(INITIAL_MOB_CAPACITY);

    // Telemetry
    private static final long[] rustNsRing = new long[METRICS_WINDOW];
    private static int ringIdx = 0;
    private static int ringCount = 0;
    private static long lastMetricsGameTime = Long.MIN_VALUE;
    private static int lastTotalMobs = 0;
    private static int lastThrottledMobs = 0;
    private static long totalAiTicksSkipped = 0L;

    private AiThrottleOffloader() {
    }

    public static void beginLevelTick(ServerLevel level, EntityTickList entityTickList) {
        activeLevel = null;
        throttledMobIds.clear();

        if (!RustOptMod.isNativeReady() || !RustOptConfig.isAiThrottleActive()) {
            return;
        }

        stagedCount = 0;
        entityTickList.forEach(entity -> {
            if (entity instanceof Mob mob && mob.isAlive() && !mob.isRemoved() && !mob.isNoAi()) {
                if (stagedCount >= stagedMobs.length) {
                    stagedMobs = Arrays.copyOf(stagedMobs, stagedMobs.length * 2);
                }
                stagedMobs[stagedCount++] = mob;
            }
        });

        final int mobCount = stagedCount;
        if (mobCount == 0) {
            return;
        }

        List<ServerPlayer> players = level.players();
        int playerCount = 0;
        for (ServerPlayer p : players) {
            if (!p.isSpectator() && p.isAlive()) {
                playerCount++;
            }
        }

        ensureMobBuffers(mobCount);
        if (playerCount > 0) {
            ensurePlayerBuffers(playerCount);
        }

        DoubleBuffer mx = mobXBuf.doubles();
        DoubleBuffer my = mobYBuf.doubles();
        DoubleBuffer mz = mobZBuf.doubles();
        IntBuffer mid = mobIdBuf.ints();
        IntBuffer mflg = mobFlagsBuf.ints();

        for (int i = 0; i < mobCount; i++) {
            Mob mob = stagedMobs[i];
            mx.put(i, mob.getX());
            my.put(i, mob.getY());
            mz.put(i, mob.getZ());
            mid.put(i, mob.getId());
            mflg.put(i, isProtectedMob(mob) ? NativeBridge.AI_FLAG_PROTECTED : 0);
        }

        long pxPtr = 0L, pyPtr = 0L, pzPtr = 0L;
        if (playerCount > 0) {
            DoubleBuffer px = playerXBuf.doubles();
            DoubleBuffer py = playerYBuf.doubles();
            DoubleBuffer pz = playerZBuf.doubles();
            int pIdx = 0;
            for (ServerPlayer p : players) {
                if (!p.isSpectator() && p.isAlive()) {
                    px.put(pIdx, p.getX());
                    py.put(pIdx, p.getY());
                    pz.put(pIdx, p.getZ());
                    pIdx++;
                }
            }
            pxPtr = playerXBuf.getAddress();
            pyPtr = playerYBuf.getAddress();
            pzPtr = playerZBuf.getAddress();
        }

        float nearDist = RustOptConfig.AI_NEAR_DIST.get().floatValue();
        float farDist = RustOptConfig.AI_FAR_DIST.get().floatValue();
        int midInterval = RustOptConfig.AI_MID_INTERVAL.get();
        int farInterval = RustOptConfig.AI_FAR_INTERVAL.get();
        long gameTime = level.getGameTime();

        long t0 = System.nanoTime();
        int skipped = NativeBridge.computeAiThrottle(
                mobCount,
                playerCount,
                mobXBuf.getAddress(),
                mobYBuf.getAddress(),
                mobZBuf.getAddress(),
                mobIdBuf.getAddress(),
                mobFlagsBuf.getAddress(),
                pxPtr,
                pyPtr,
                pzPtr,
                outSkipBuf.getAddress(),
                nearDist,
                farDist,
                midInterval,
                farInterval,
                gameTime
        );
        long elapsedNs = System.nanoTime() - t0;

        if (skipped > 0) {
            IntBuffer outSkip = outSkipBuf.ints();
            activeLevel = level;
            for (int i = 0; i < mobCount; i++) {
                if (outSkip.get(i) != 0) {
                    throttledMobIds.add(stagedMobs[i].getId());
                }
            }
            totalAiTicksSkipped += skipped;
        }

        if (gameTime != lastMetricsGameTime) {
            lastMetricsGameTime = gameTime;
            lastTotalMobs = mobCount;
            lastThrottledMobs = Math.max(0, skipped);
        } else {
            lastTotalMobs += mobCount;
            lastThrottledMobs += Math.max(0, skipped);
        }
        recordMetrics(elapsedNs);

        Arrays.fill(stagedMobs, 0, mobCount, null);
        stagedCount = 0;
    }

    public static boolean shouldSkipAi(Mob mob) {
        return activeLevel != null
                && mob.level() == activeLevel
                && throttledMobIds.contains(mob.getId());
    }

    public static void endLevelTick() {
        activeLevel = null;
        throttledMobIds.clear();
    }

    public static void releaseAll() {
        endLevelTick();
        Arrays.fill(stagedMobs, null);
        stagedCount = 0;

        releaseBuffer(mobXBuf); mobXBuf = null;
        releaseBuffer(mobYBuf); mobYBuf = null;
        releaseBuffer(mobZBuf); mobZBuf = null;
        releaseBuffer(mobIdBuf); mobIdBuf = null;
        releaseBuffer(mobFlagsBuf); mobFlagsBuf = null;
        releaseBuffer(outSkipBuf); outSkipBuf = null;
        releaseBuffer(playerXBuf); playerXBuf = null;
        releaseBuffer(playerYBuf); playerYBuf = null;
        releaseBuffer(playerZBuf); playerZBuf = null;
    }

    public static void resetMetrics() {
        Arrays.fill(rustNsRing, 0L);
        ringIdx = 0;
        ringCount = 0;
        lastMetricsGameTime = Long.MIN_VALUE;
        lastTotalMobs = 0;
        lastThrottledMobs = 0;
        totalAiTicksSkipped = 0L;
    }

    public static TelemetrySnapshot getMetrics() {
        return new TelemetrySnapshot(
                averageMicros(rustNsRing, ringCount),
                lastThrottledMobs,
                lastTotalMobs,
                totalAiTicksSkipped
        );
    }

    private static boolean isProtectedMob(Mob mob) {
        if (mob.getTarget() != null
                || mob.isAggressive()
                || mob.hurtTime > 0
                || mob.isOnFire()
                || mob.isInWater()
                || !mob.onGround()
                || mob.hasCustomName()
                || mob.isVehicle()
                || mob.isPassenger()
                || mob.getMaxHealth() >= 100.0f) {
            return true;
        }
        if (mob instanceof TamableAnimal tamable && tamable.isTame()) {
            return true;
        }
        return mob instanceof AbstractVillager villager && villager.isTrading();
    }

    private static void ensureMobBuffers(int required) {
        if (mobXBuf == null) {
            int cap = Math.max(INITIAL_MOB_CAPACITY, Integer.highestOneBit(Math.max(1, required - 1)) << 1);
            mobXBuf = AlignedNativeBuffer.ofDoubles(cap);
            mobYBuf = AlignedNativeBuffer.ofDoubles(cap);
            mobZBuf = AlignedNativeBuffer.ofDoubles(cap);
            mobIdBuf = AlignedNativeBuffer.ofInts(cap);
            mobFlagsBuf = AlignedNativeBuffer.ofInts(cap);
            outSkipBuf = AlignedNativeBuffer.ofInts(cap);
        } else if (required > mobXBuf.getCapacity()) {
            mobXBuf.ensureCapacity(required);
            mobYBuf.ensureCapacity(required);
            mobZBuf.ensureCapacity(required);
            mobIdBuf.ensureCapacity(required);
            mobFlagsBuf.ensureCapacity(required);
            outSkipBuf.ensureCapacity(required);
        }
    }

    private static void ensurePlayerBuffers(int required) {
        if (playerXBuf == null) {
            int cap = Math.max(INITIAL_PLAYER_CAPACITY, Integer.highestOneBit(Math.max(1, required - 1)) << 1);
            playerXBuf = AlignedNativeBuffer.ofDoubles(cap);
            playerYBuf = AlignedNativeBuffer.ofDoubles(cap);
            playerZBuf = AlignedNativeBuffer.ofDoubles(cap);
        } else if (required > playerXBuf.getCapacity()) {
            playerXBuf.ensureCapacity(required);
            playerYBuf.ensureCapacity(required);
            playerZBuf.ensureCapacity(required);
        }
    }

    private static void recordMetrics(long ns) {
        rustNsRing[ringIdx] = ns;
        ringIdx = (ringIdx + 1) % METRICS_WINDOW;
        if (ringCount < METRICS_WINDOW) {
            ringCount++;
        }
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

    public record TelemetrySnapshot(
            double avgMicros,
            int lastThrottledMobs,
            int lastTotalMobs,
            long totalAiTicksSkipped
    ) {
    }
}

package com.rustopt.sim;

import com.rustopt.RustOptConfig;
import com.rustopt.RustOptMod;
import com.rustopt.mixin.ExperienceOrbAccessor;
import com.rustopt.mixin.ItemEntityAccessor;
import com.rustopt.nativebridge.AlignedNativeBuffer;
import com.rustopt.nativebridge.NativeBridge;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.entity.EntityTickList;

import java.nio.DoubleBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;

/**
 * Rust O(N) spatial hash merger for ground {@link ItemEntity} stacks and {@link ExperienceOrb}s.
 *
 * <p>Eliminates vanilla's O(N^2) {@code ItemEntity#mergeWithNeighbours()} and
 * {@code ExperienceOrb#scanForEntities()} AABB searches in mob farms and quarries while
 * delegating every actual stack/orb merge back to Minecraft's own vanilla merge methods
 * on the main server thread (guaranteeing zero item duplication or NBT corruption).
 */
public final class ItemXpMergeOffloader {
    private static final int INITIAL_CAPACITY = 256;
    private static final int INITIAL_PAIR_CAPACITY = 1024;
    private static final int METRICS_WINDOW = 100;

    private static AlignedNativeBuffer posXBuf;
    private static AlignedNativeBuffer posYBuf;
    private static AlignedNativeBuffer posZBuf;
    private static AlignedNativeBuffer typeKeyBuf;
    private static AlignedNativeBuffer outABuf;
    private static AlignedNativeBuffer outBBuf;

    private static ItemEntity[] stagedItems = new ItemEntity[INITIAL_CAPACITY];
    private static int stagedItemCount = 0;

    private static ExperienceOrb[] stagedOrbs = new ExperienceOrb[INITIAL_CAPACITY];
    private static int stagedOrbCount = 0;

    private static ServerLevel activeLevel = null;
    private static final IntOpenHashSet handledItemIds = new IntOpenHashSet(INITIAL_CAPACITY);
    private static final IntOpenHashSet handledOrbIds = new IntOpenHashSet(INITIAL_CAPACITY);

    // Telemetry
    private static final long[] rustNsRing = new long[METRICS_WINDOW];
    private static int ringIdx = 0;
    private static int ringCount = 0;
    private static long totalItemsMerged = 0L;
    private static long totalOrbsMerged = 0L;
    private static int lastItemCount = 0;
    private static int lastOrbCount = 0;

    private ItemXpMergeOffloader() {
    }

    public static void beginLevelTick(ServerLevel level, EntityTickList entityTickList) {
        activeLevel = null;
        handledItemIds.clear();
        handledOrbIds.clear();

        if (!RustOptMod.isNativeReady() || !RustOptConfig.isItemMergeActive()) {
            return;
        }

        stagedItemCount = 0;
        stagedOrbCount = 0;

        entityTickList.forEach(entity -> {
            if (entity.isRemoved() || !entity.isAlive()) {
                return;
            }
            if (entity instanceof ItemEntity item) {
                if (((ItemEntityAccessor) item).rustopt$isMergable()) {
                    if (stagedItemCount >= stagedItems.length) {
                        stagedItems = Arrays.copyOf(stagedItems, stagedItems.length * 2);
                    }
                    stagedItems[stagedItemCount++] = item;
                }
            } else if (entity instanceof ExperienceOrb orb) {
                if (stagedOrbCount >= stagedOrbs.length) {
                    stagedOrbs = Arrays.copyOf(stagedOrbs, stagedOrbs.length * 2);
                }
                stagedOrbs[stagedOrbCount++] = orb;
            }
        });

        final int itemCount = stagedItemCount;
        final int orbCount = stagedOrbCount;
        final int minCount = RustOptConfig.ITEM_MERGE_MIN_COUNT.get();

        long rustNs = 0L;
        if (itemCount >= minCount) {
            lastItemCount = itemCount;
            rustNs += mergeItemsBatch(level, itemCount);
        }
        if (orbCount >= minCount) {
            lastOrbCount = orbCount;
            rustNs += mergeOrbsBatch(level, orbCount);
        }

        if (rustNs > 0L) {
            recordMetrics(rustNs);
        }

        Arrays.fill(stagedItems, 0, itemCount, null);
        Arrays.fill(stagedOrbs, 0, orbCount, null);
        stagedItemCount = 0;
        stagedOrbCount = 0;
    }

    public static boolean isItemHandledByRust(ItemEntity item) {
        return activeLevel != null
                && item.level() == activeLevel
                && handledItemIds.contains(item.getId());
    }

    public static boolean isOrbHandledByRust(ExperienceOrb orb) {
        return activeLevel != null
                && orb.level() == activeLevel
                && handledOrbIds.contains(orb.getId());
    }

    public static void endLevelTick() {
        activeLevel = null;
        handledItemIds.clear();
        handledOrbIds.clear();
    }

    public static void releaseAll() {
        endLevelTick();
        Arrays.fill(stagedItems, null);
        Arrays.fill(stagedOrbs, null);
        stagedItemCount = 0;
        stagedOrbCount = 0;

        releaseBuffer(posXBuf); posXBuf = null;
        releaseBuffer(posYBuf); posYBuf = null;
        releaseBuffer(posZBuf); posZBuf = null;
        releaseBuffer(typeKeyBuf); typeKeyBuf = null;
        releaseBuffer(outABuf); outABuf = null;
        releaseBuffer(outBBuf); outBBuf = null;
    }

    public static void resetMetrics() {
        Arrays.fill(rustNsRing, 0L);
        ringIdx = 0;
        ringCount = 0;
        totalItemsMerged = 0L;
        totalOrbsMerged = 0L;
        lastItemCount = 0;
        lastOrbCount = 0;
    }

    public static TelemetrySnapshot getMetrics() {
        return new TelemetrySnapshot(
                averageMicros(rustNsRing, ringCount),
                totalItemsMerged,
                totalOrbsMerged,
                lastItemCount,
                lastOrbCount
        );
    }

    private static long mergeItemsBatch(ServerLevel level, int count) {
        ensureBuffers(count, Math.max(INITIAL_PAIR_CAPACITY, count * 4));

        DoubleBuffer px = posXBuf.doubles();
        DoubleBuffer py = posYBuf.doubles();
        DoubleBuffer pz = posZBuf.doubles();
        LongBuffer keys = typeKeyBuf.longs();

        for (int i = 0; i < count; i++) {
            ItemEntity item = stagedItems[i];
            px.put(i, item.getX());
            py.put(i, item.getY());
            pz.put(i, item.getZ());
            ItemStack stack = item.getItem();
            keys.put(i, System.identityHashCode(stack.getItem()));
        }

        float radius = RustOptConfig.ITEM_MERGE_RADIUS.get().floatValue();
        long t0 = System.nanoTime();
        int pairs = NativeBridge.findSpatialMergePairs(
                count,
                outABuf.getCapacity(),
                posXBuf.getAddress(),
                posYBuf.getAddress(),
                posZBuf.getAddress(),
                typeKeyBuf.getAddress(),
                outABuf.getAddress(),
                outBBuf.getAddress(),
                radius
        );
        long elapsed = System.nanoTime() - t0;

        if (pairs < 0) {
            return 0L;
        }

        activeLevel = level;
        for (int i = 0; i < count; i++) {
            handledItemIds.add(stagedItems[i].getId());
        }

        IntBuffer outA = outABuf.ints();
        IntBuffer outB = outBBuf.ints();
        for (int p = 0; p < pairs; p++) {
            ItemEntity a = stagedItems[outA.get(p)];
            ItemEntity b = stagedItems[outB.get(p)];
            if (a.isRemoved() || b.isRemoved()) {
                continue;
            }
            ItemEntityAccessor accA = (ItemEntityAccessor) a;
            ItemEntityAccessor accB = (ItemEntityAccessor) b;
            if (!accA.rustopt$isMergable() || !accB.rustopt$isMergable()) {
                continue;
            }
            int beforeCount = a.getItem().getCount() + b.getItem().getCount();
            boolean aRemovedBefore = a.isRemoved();
            boolean bRemovedBefore = b.isRemoved();
            accA.rustopt$tryToMerge(b);
            if ((!aRemovedBefore && a.isRemoved()) || (!bRemovedBefore && b.isRemoved())) {
                totalItemsMerged++;
            } else if (a.getItem().getCount() + b.getItem().getCount() != beforeCount) {
                totalItemsMerged++;
            }
        }

        return elapsed;
    }

    private static long mergeOrbsBatch(ServerLevel level, int count) {
        ensureBuffers(count, Math.max(INITIAL_PAIR_CAPACITY, count * 4));

        DoubleBuffer px = posXBuf.doubles();
        DoubleBuffer py = posYBuf.doubles();
        DoubleBuffer pz = posZBuf.doubles();
        LongBuffer keys = typeKeyBuf.longs();

        for (int i = 0; i < count; i++) {
            ExperienceOrb orb = stagedOrbs[i];
            px.put(i, orb.getX());
            py.put(i, orb.getY());
            pz.put(i, orb.getZ());
            keys.put(i, orb.value);
        }

        float radius = RustOptConfig.XP_MERGE_RADIUS.get().floatValue();
        long t0 = System.nanoTime();
        int pairs = NativeBridge.findSpatialMergePairs(
                count,
                outABuf.getCapacity(),
                posXBuf.getAddress(),
                posYBuf.getAddress(),
                posZBuf.getAddress(),
                typeKeyBuf.getAddress(),
                outABuf.getAddress(),
                outBBuf.getAddress(),
                radius
        );
        long elapsed = System.nanoTime() - t0;

        if (pairs < 0) {
            return 0L;
        }

        activeLevel = level;
        for (int i = 0; i < count; i++) {
            handledOrbIds.add(stagedOrbs[i].getId());
        }

        IntBuffer outA = outABuf.ints();
        IntBuffer outB = outBBuf.ints();
        for (int p = 0; p < pairs; p++) {
            ExperienceOrb a = stagedOrbs[outA.get(p)];
            ExperienceOrb b = stagedOrbs[outB.get(p)];
            if (a.isRemoved() || b.isRemoved()) {
                continue;
            }
            ExperienceOrbAccessor accA = (ExperienceOrbAccessor) a;
            if (accA.rustopt$canMerge(b)) {
                accA.rustopt$merge(b);
                totalOrbsMerged++;
            }
        }

        return elapsed;
    }

    private static void ensureBuffers(int requiredItems, int requiredPairs) {
        if (posXBuf == null) {
            int cap = Math.max(INITIAL_CAPACITY, Integer.highestOneBit(Math.max(1, requiredItems - 1)) << 1);
            int pCap = Math.max(INITIAL_PAIR_CAPACITY, Integer.highestOneBit(Math.max(1, requiredPairs - 1)) << 1);
            posXBuf = AlignedNativeBuffer.ofDoubles(cap);
            posYBuf = AlignedNativeBuffer.ofDoubles(cap);
            posZBuf = AlignedNativeBuffer.ofDoubles(cap);
            typeKeyBuf = AlignedNativeBuffer.ofLongs(cap);
            outABuf = AlignedNativeBuffer.ofInts(pCap);
            outBBuf = AlignedNativeBuffer.ofInts(pCap);
        } else {
            if (requiredItems > posXBuf.getCapacity()) {
                posXBuf.ensureCapacity(requiredItems);
                posYBuf.ensureCapacity(requiredItems);
                posZBuf.ensureCapacity(requiredItems);
                typeKeyBuf.ensureCapacity(requiredItems);
            }
            if (requiredPairs > outABuf.getCapacity()) {
                int capped = Math.min(requiredPairs, 65_536);
                if (capped > outABuf.getCapacity()) {
                    outABuf.ensureCapacity(capped);
                    outBBuf.ensureCapacity(capped);
                }
            }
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
            long totalItemsMerged,
            long totalOrbsMerged,
            int lastItemCount,
            int lastOrbCount
    ) {
    }
}

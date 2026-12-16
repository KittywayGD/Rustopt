package com.rustopt.sim;

import com.rustopt.RustOptConfig;
import com.rustopt.RustOptMod;
import com.rustopt.nativebridge.AlignedNativeBuffer;
import com.rustopt.nativebridge.NativeBridge;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Rust-accelerated directional chunk send prioritizer and singleplayer burst pacer.
 *
 * <p>Replaces vanilla's boxed {@code Stream<Long>} isotropic sort and unthrottled
 * singleplayer burst dump in {@code PlayerChunkSender#collectChunksToSend}:
 * <ul>
 *   <li>Prioritizes chunks ahead of the player's camera view vector using Rust SIMD partial selection.</li>
 *   <li>Always sends immediate chunks within {@code immediateChunkRadius} around the player without delay.</li>
 *   <li>Paces singleplayer chunk bursts ({@code soloMaxChunksPerTick}) to prevent massive frame drops
 *       and Sodium chunk-rebuild freezes when increasing Render Distance or flying.</li>
 * </ul>
 */
public final class ChunkSendOffloader {
    private static final int INITIAL_CAPACITY = 1024;
    private static final int METRICS_WINDOW = 100;

    // 64-byte aligned off-heap SoA buffers
    private static AlignedNativeBuffer chunkXBuf;
    private static AlignedNativeBuffer chunkZBuf;
    private static AlignedNativeBuffer outIndicesBuf;

    private static long[] stagedPackedPos = new long[INITIAL_CAPACITY];

    // Active player look vector captured during PlayerChunkSender#sendNextChunks
    private static float activeLookX = 0.0f;
    private static float activeLookZ = 0.0f;

    // Rolling telemetry
    private static final long[] sortNsRing = new long[METRICS_WINDOW];
    private static int ringIdx = 0;
    private static int ringCount = 0;
    private static long totalChunksPrioritized = 0L;
    private static long totalBatchesPaced = 0L;
    private static int lastPendingCount = 0;

    private ChunkSendOffloader() {
    }

    public static boolean isActive() {
        return RustOptMod.isNativeReady() && RustOptConfig.isChunkLoadingAccelActive();
    }

    public static void setActivePlayerLook(float lookX, float lookZ) {
        activeLookX = lookX;
        activeLookZ = lookZ;
    }

    public static void clearActivePlayerLook() {
        activeLookX = 0.0f;
        activeLookZ = 0.0f;
    }

    /**
     * Selects and removes the highest-priority ready {@link LevelChunk}s from {@code pendingChunks}.
     *
     * @return list of chunks to send this tick, or {@code null} to fall back to vanilla
     */
    public static List<LevelChunk> collectPrioritizedChunks(
            LongSet pendingChunks,
            ChunkMap chunkMap,
            ChunkPos playerChunkPos,
            int batchQuotaFloor,
            boolean memoryConnection
    ) {
        final int pendingCount = pendingChunks.size();
        if (pendingCount == 0) {
            return List.of();
        }

        lastPendingCount = pendingCount;

        int maxToSend;
        boolean paced = false;
        if (memoryConnection) {
            int soloCap = RustOptConfig.CHUNK_SOLO_MAX_PER_TICK.get();
            int effectiveQuota = Math.max(1, batchQuotaFloor);
            maxToSend = (soloCap > 0) ? Math.min(effectiveQuota, soloCap) : pendingCount;
            if (pendingCount > maxToSend) {
                paced = true;
            }
        } else {
            maxToSend = Math.max(1, batchQuotaFloor);
        }

        ensureBuffers(pendingCount);
        if (stagedPackedPos.length < pendingCount) {
            stagedPackedPos = new long[Math.max(pendingCount, stagedPackedPos.length * 2)];
        }

        IntBuffer cxBuf = chunkXBuf.ints();
        IntBuffer czBuf = chunkZBuf.ints();

        int idx = 0;
        LongIterator it = pendingChunks.iterator();
        while (it.hasNext()) {
            long packed = it.nextLong();
            stagedPackedPos[idx] = packed;
            cxBuf.put(idx, ChunkPos.getX(packed));
            czBuf.put(idx, ChunkPos.getZ(packed));
            idx++;
        }

        // Over-fetch slightly so chunks whose getChunkToSend() is still null don't starve the quota.
        int overfetch = Math.min(idx, maxToSend + 16);
        float lookBias = RustOptConfig.CHUNK_LOOK_BIAS.get().floatValue();
        float immediateRadius = RustOptConfig.CHUNK_IMMEDIATE_RADIUS.get().floatValue();

        long t0 = System.nanoTime();
        int selectedCount = NativeBridge.prioritizeChunks(
                idx,
                overfetch,
                outIndicesBuf.getCapacity(),
                chunkXBuf.getAddress(),
                chunkZBuf.getAddress(),
                outIndicesBuf.getAddress(),
                playerChunkPos.x,
                playerChunkPos.z,
                activeLookX,
                activeLookZ,
                lookBias,
                immediateRadius
        );
        long elapsedNs = System.nanoTime() - t0;

        if (selectedCount < 0) {
            return null; // Graceful fallback to vanilla collectChunksToSend
        }

        double immRSq = immediateRadius * immediateRadius;
        IntBuffer outIndices = outIndicesBuf.ints();
        List<LevelChunk> result = new ArrayList<>(Math.min(selectedCount, maxToSend + 16));

        for (int k = 0; k < selectedCount; k++) {
            int origIdx = outIndices.get(k);
            long packed = stagedPackedPos[origIdx];

            // Once we've hit maxToSend, only keep adding chunks inside the immediate radius.
            if (result.size() >= maxToSend) {
                int dx = ChunkPos.getX(packed) - playerChunkPos.x;
                int dz = ChunkPos.getZ(packed) - playerChunkPos.z;
                if ((dx * dx + dz * dz) > immRSq) {
                    break;
                }
            }

            LevelChunk chunk = chunkMap.getChunkToSend(packed);
            if (chunk != null) {
                result.add(chunk);
                pendingChunks.remove(packed);
            }
        }

        recordMetrics(elapsedNs, result.size(), paced);
        return result;
    }

    public static void releaseAll() {
        clearActivePlayerLook();
        releaseBuffer(chunkXBuf); chunkXBuf = null;
        releaseBuffer(chunkZBuf); chunkZBuf = null;
        releaseBuffer(outIndicesBuf); outIndicesBuf = null;
    }

    public static void resetMetrics() {
        Arrays.fill(sortNsRing, 0L);
        ringIdx = 0;
        ringCount = 0;
        totalChunksPrioritized = 0L;
        totalBatchesPaced = 0L;
        lastPendingCount = 0;
    }

    public static TelemetrySnapshot getMetrics() {
        return new TelemetrySnapshot(
                averageMicros(sortNsRing, ringCount),
                totalChunksPrioritized,
                totalBatchesPaced,
                lastPendingCount
        );
    }

    private static void ensureBuffers(int required) {
        if (chunkXBuf == null) {
            int cap = Math.max(INITIAL_CAPACITY, Integer.highestOneBit(Math.max(1, required - 1)) << 1);
            chunkXBuf = AlignedNativeBuffer.ofInts(cap);
            chunkZBuf = AlignedNativeBuffer.ofInts(cap);
            outIndicesBuf = AlignedNativeBuffer.ofInts(cap);
        } else if (required > chunkXBuf.getCapacity()) {
            chunkXBuf.ensureCapacity(required);
            chunkZBuf.ensureCapacity(required);
            outIndicesBuf.ensureCapacity(required);
        }
    }

    private static void recordMetrics(long sortNs, int sentCount, boolean paced) {
        sortNsRing[ringIdx] = sortNs;
        ringIdx = (ringIdx + 1) % METRICS_WINDOW;
        if (ringCount < METRICS_WINDOW) {
            ringCount++;
        }
        totalChunksPrioritized += sentCount;
        if (paced && sentCount > 0) {
            totalBatchesPaced++;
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
            double avgSortMicros,
            long totalChunksSent,
            long totalBatchesPaced,
            int lastPendingCount
    ) {
    }
}

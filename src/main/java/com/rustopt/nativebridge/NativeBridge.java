package com.rustopt.nativebridge;

import java.nio.ByteBuffer;

/**
 * Pure JNI bridge to the Rust native simulation kernel ({@code rustopt_native}).
 *
 * <p>Deliberately avoids {@code java.lang.foreign} (requires {@code --enable-preview} on Java 21)
 * and {@code org.lwjgl.system.MemoryUtil} (absent on dedicated NeoForge servers). All off-heap
 * data is backed by standard {@link ByteBuffer#allocateDirect(int)} buffers.
 */
public final class NativeBridge {
    /** Entity receives repulsion impulses from colliding neighbors. */
    public static final int FLAG_PUSHABLE = 1 << 0;
    /** Entity can exert repulsion impulses onto other entities. */
    public static final int FLAG_CAN_PUSH = 1 << 1;
    /** Entity bypasses vanilla {@code LivingEntity#pushEntities} during this tick. */
    public static final int FLAG_BATCH_MANAGED = 1 << 2;
    /** Entity receives optional SIMD velocity damping. */
    public static final int FLAG_APPLY_DAMPING = 1 << 3;

    /** Client render culling input flag: never cull by angular size or crowd density. */
    public static final int RENDER_FLAG_ALWAYS_VISIBLE = 1 << 0;
    /** Client render culling input flag: entity casts a ground shadow. */
    public static final int RENDER_FLAG_HAS_SHADOW = 1 << 1;

    /** Client render culling output bit: object passed frustum/distance/angular/density culling. */
    public static final int OUT_VISIBLE = 1 << 0;
    /** Client render culling output bit: object's ground shadow should render. */
    public static final int OUT_SHADOW_VISIBLE = 1 << 1;

    /** AI throttling input flag: mob must always run full 20 Hz AI. */
    public static final int AI_FLAG_PROTECTED = 1 << 0;

    private NativeBridge() {
    }

    /**
     * Extracts the raw native base address of a {@code DirectByteBuffer}.
     * Called strictly once per allocation or buffer resize — never on the per-tick hot path.
     *
     * @param buffer a direct {@link ByteBuffer}
     * @return native memory address, or {@code 0L} on failure
     */
    public static native long getDirectBufferAddress(ByteBuffer buffer);

    /**
     * Initializes or reconfigures the dedicated Rayon worker pool and persistent spatial grid.
     *
     * @param requestedThreads desired worker thread count, or {@code 0} for automatic sizing
     * @return active worker thread count, or {@code -1} on failure
     */
    public static native int initEngine(int requestedThreads);

    /**
     * @return active Rayon worker thread count, or {@code 0} if uninitialized
     */
    public static native int getActiveThreadCount();

    /**
     * Releases native scratch buffers and shuts down the Rayon worker pool.
     */
    public static native void shutdownEngine();

    /**
     * Runs the parallel 3D spatial hash broadphase and entity repulsion pass over
     * 64-byte-aligned off-heap Structure-of-Arrays (SoA) buffers.
     *
     * @return elapsed Rust compute duration in nanoseconds, or {@code -1L} on error
     */
    public static native long stepEntityPhysics(
            int count,
            long posXPtr,
            long posYPtr,
            long posZPtr,
            long velXPtr,
            long velYPtr,
            long velZPtr,
            long radiusPtr,
            long heightPtr,
            long flagsPtr,
            long outDxPtr,
            long outDyPtr,
            long outDzPtr,
            long outNeighborsPtr,
            float cellSize,
            float pushStrength,
            float damping,
            float maxImpulse
    );

    /**
     * Computes all exposed {@code (receiver, radioactive_source)} pairs within {@code maxRadius}
     * and their exact geometric inverse-square attenuation factor {@code 1.0 / (distSq + 1.0)}
     * for optional NuclearRadiation acceleration.
     *
     * @return number of pairs written into the output buffers, or {@code -1} on error
     */
    public static native int computeRadiationProximity(
            int recvCount,
            int srcCount,
            int maxPairs,
            long recvXPtr,
            long recvYPtr,
            long recvZPtr,
            long recvIdPtr,
            long srcXPtr,
            long srcYPtr,
            long srcZPtr,
            long srcIdPtr,
            long outPairRecvPtr,
            long outPairSrcPtr,
            long outPairGeomPtr,
            double maxRadius
    );

    /**
     * Diffs AE2 storage stack counts ({@code prev} vs {@code curr}) using SIMD + Rayon,
     * updates {@code prev} in-place, pre-zeroes {@code curr} for the next tick, and writes
     * only changed {@code (keyId, newAmount)} entries into the output buffers.
     *
     * @return number of changed entries written, or {@code -1} on error
     */
    public static native int diffStorageAmounts(
            int count,
            int maxOut,
            long prevPtr,
            long currPtr,
            long outIdsPtr,
            long outAmountsPtr
    );

    /**
     * Runs parallel SIMD frustum, distance, projected angular-size, ground-shadow distance,
     * and optional 3D crowd-density culling over 64-byte aligned off-heap SoA buffers.
     *
     * @return packed {@code long}: {@code (culledObjects << 32) | (culledShadows & 0xFFFFFFFFL)},
     *         or {@code -1L} on error
     */
    public static native long cullRenderBatch(
            int count,
            long posXPtr,
            long posYPtr,
            long posZPtr,
            long radiusPtr,
            long flagsPtr,
            long planesPtr,
            long outMaskPtr,
            double camX,
            double camY,
            double camZ,
            float maxDist,
            float shadowMaxDist,
            float minAngularSize,
            float closeProtectDist,
            float densityCellSize,
            int maxPerCell
    );

    /**
     * Prioritizes pending chunks to send to a player using distance + camera view direction,
     * always selecting immediate chunks within {@code immediateRadius} first without throttling.
     *
     * @return number of selected indices written into {@code outIndicesPtr}, or {@code -1} on error
     */
    public static native int prioritizeChunks(
            int count,
            int maxToSelect,
            int maxOut,
            long chunkXPtr,
            long chunkZPtr,
            long outIndicesPtr,
            int playerCx,
            int playerCz,
            float lookX,
            float lookZ,
            float lookBias,
            float immediateRadius
    );

    /**
     * Evaluates distance-based Mob AI throttling in parallel across Rayon threads.
     *
     * @return number of mobs scheduled to skip {@code serverAiStep()} on this tick, or {@code -1} on error
     */
    public static native int computeAiThrottle(
            int mobCount,
            int playerCount,
            long mobXPtr,
            long mobYPtr,
            long mobZPtr,
            long mobIdPtr,
            long mobFlagsPtr,
            long playerXPtr,
            long playerYPtr,
            long playerZPtr,
            long outSkipPtr,
            float nearDist,
            float farDist,
            int midInterval,
            int farInterval,
            long gameTime
    );

    /**
     * Finds O(N) spatial merge candidate pairs {@code (a, b)} sharing identical {@code typeKey}
     * within {@code mergeRadius} using Rust's flat 3D spatial hash grid.
     *
     * @return number of candidate pairs written into {@code outAPtr}/{@code outBPtr}, or {@code -1} on error
     */
    public static native int findSpatialMergePairs(
            int count,
            int maxPairs,
            long posXPtr,
            long posYPtr,
            long posZPtr,
            long typeKeyPtr,
            long outAPtr,
            long outBPtr,
            float mergeRadius
    );
}

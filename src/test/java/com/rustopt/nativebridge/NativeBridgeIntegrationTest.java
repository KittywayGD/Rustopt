package com.rustopt.nativebridge;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end JNI integration test verifying standard Java 21 (no --enable-preview, no LWJGL)
 * against the compiled Rust native cdylib.
 */
class NativeBridgeIntegrationTest {

    @BeforeAll
    static void loadNative() {
        assertTrue(NativeLoader.load(),
                () -> "Failed to load native library: " + NativeLoader.getFailureReason());
        int threads = NativeBridge.initEngine(2);
        assertEquals(2, threads);
        assertEquals(2, NativeBridge.getActiveThreadCount());
    }

    @AfterAll
    static void tearDownNative() {
        NativeBridge.shutdownEngine();
    }

    @Test
    void alignedNativeBufferEnforces64ByteAlignmentAndDynamicGrowth() {
        AlignedNativeBuffer buf = AlignedNativeBuffer.ofDoubles(16);
        try {
            long addr1 = buf.getAddress();
            assertTrue(addr1 > 0L);
            assertEquals(0L, addr1 & 63L, "Buffer address must be 64-byte aligned");
            assertEquals(addr1, NativeBridge.getDirectBufferAddress(buf.alignedSlice()),
                    "Aligned slice native address must match cached address");

            buf.ensureCapacity(200);
            assertTrue(buf.getCapacity() >= 200);
            long addr2 = buf.getAddress();
            assertTrue(addr2 > 0L);
            assertEquals(0L, addr2 & 63L, "Resized buffer address must remain 64-byte aligned");
        } finally {
            buf.release();
        }
    }

    @Test
    void stepEntityPhysicsComputesSymmetricRepulsionThroughJni() {
        int count = 2;
        AlignedNativeBuffer posX = AlignedNativeBuffer.ofDoubles(count);
        AlignedNativeBuffer posY = AlignedNativeBuffer.ofDoubles(count);
        AlignedNativeBuffer posZ = AlignedNativeBuffer.ofDoubles(count);
        AlignedNativeBuffer velX = AlignedNativeBuffer.ofFloats(count);
        AlignedNativeBuffer velY = AlignedNativeBuffer.ofFloats(count);
        AlignedNativeBuffer velZ = AlignedNativeBuffer.ofFloats(count);
        AlignedNativeBuffer radius = AlignedNativeBuffer.ofFloats(count);
        AlignedNativeBuffer height = AlignedNativeBuffer.ofFloats(count);
        AlignedNativeBuffer flags = AlignedNativeBuffer.ofInts(count);
        AlignedNativeBuffer outDx = AlignedNativeBuffer.ofFloats(count);
        AlignedNativeBuffer outDy = AlignedNativeBuffer.ofFloats(count);
        AlignedNativeBuffer outDz = AlignedNativeBuffer.ofFloats(count);
        AlignedNativeBuffer outNeighbors = AlignedNativeBuffer.ofInts(count);

        try {
            // Place two entities 0.2 blocks apart on X with radius 0.3 (overlapping AABBs).
            posX.doubles().put(0, 100.0).put(1, 100.2);
            posY.doubles().put(0, 64.0).put(1, 64.0);
            posZ.doubles().put(0, -50.0).put(1, -50.0);

            radius.floats().put(0, 0.3f).put(1, 0.3f);
            height.floats().put(0, 1.8f).put(1, 1.8f);

            int managedFlags = NativeBridge.FLAG_PUSHABLE
                    | NativeBridge.FLAG_CAN_PUSH
                    | NativeBridge.FLAG_BATCH_MANAGED;
            flags.ints().put(0, managedFlags).put(1, managedFlags);

            long elapsedNs = NativeBridge.stepEntityPhysics(
                    count,
                    posX.getAddress(), posY.getAddress(), posZ.getAddress(),
                    velX.getAddress(), velY.getAddress(), velZ.getAddress(),
                    radius.getAddress(), height.getAddress(), flags.getAddress(),
                    outDx.getAddress(), outDy.getAddress(), outDz.getAddress(),
                    outNeighbors.getAddress(),
                    2.0f, 0.05f, 0.0f, 1.5f
            );

            assertTrue(elapsedNs >= 0L, "Native step must succeed");
            assertEquals(1, outNeighbors.ints().get(0));
            assertEquals(1, outNeighbors.ints().get(1));

            // Entity 0 is pushed in -X, Entity 1 is pushed in +X with equal magnitude.
            float dx0 = outDx.floats().get(0);
            float dx1 = outDx.floats().get(1);
            assertTrue(dx0 < -0.01f, "Expected negative X push for entity 0, got " + dx0);
            assertTrue(dx1 > 0.01f, "Expected positive X push for entity 1, got " + dx1);
            assertEquals(-dx0, dx1, 1e-5f);
            assertEquals(0.0f, outDz.floats().get(0), 1e-6f);
            assertEquals(0.0f, outDz.floats().get(1), 1e-6f);
        } finally {
            posX.release(); posY.release(); posZ.release();
            velX.release(); velY.release(); velZ.release();
            radius.release(); height.release(); flags.release();
            outDx.release(); outDy.release(); outDz.release();
            outNeighbors.release();
        }
    }

    @Test
    void stepEntityPhysicsRejectsNullPointersSafelyWithoutCrashingJvm() {
        long res = NativeBridge.stepEntityPhysics(
                10,
                0L, 0L, 0L,
                0L, 0L, 0L,
                0L, 0L, 0L,
                0L, 0L, 0L,
                0L,
                2.0f, 0.05f, 0.0f, 1.5f
        );
        assertEquals(-1L, res, "Null pointers must be safely rejected by Rust FFI guard");
    }

    @Test
    void computeRadiationProximityMatchesExactInverseSquareThroughJni() {
        AlignedNativeBuffer recvX = AlignedNativeBuffer.ofDoubles(3);
        AlignedNativeBuffer recvY = AlignedNativeBuffer.ofDoubles(3);
        AlignedNativeBuffer recvZ = AlignedNativeBuffer.ofDoubles(3);
        AlignedNativeBuffer recvId = AlignedNativeBuffer.ofInts(3);

        AlignedNativeBuffer srcX = AlignedNativeBuffer.ofDoubles(2);
        AlignedNativeBuffer srcY = AlignedNativeBuffer.ofDoubles(2);
        AlignedNativeBuffer srcZ = AlignedNativeBuffer.ofDoubles(2);
        AlignedNativeBuffer srcId = AlignedNativeBuffer.ofInts(2);

        AlignedNativeBuffer outRecv = AlignedNativeBuffer.ofInts(16);
        AlignedNativeBuffer outSrc = AlignedNativeBuffer.ofInts(16);
        AlignedNativeBuffer outGeom = AlignedNativeBuffer.ofDoubles(16);

        try {
            recvX.doubles().put(0, 0.0).put(1, 3.0).put(2, 100.0);
            recvY.doubles().put(0, 64.0).put(1, 68.0).put(2, 64.0);
            recvZ.doubles().put(0, 0.0).put(1, 0.0).put(2, 0.0);
            recvId.ints().put(0, 10).put(1, 11).put(2, 12);

            srcX.doubles().put(0, 0.0).put(1, 3.0);
            srcY.doubles().put(0, 64.0).put(1, 68.0);
            srcZ.doubles().put(0, 0.0).put(1, 2.0);
            srcId.ints().put(0, 10).put(1, 99);

            int pairs = NativeBridge.computeRadiationProximity(
                    3, 2, 16,
                    recvX.getAddress(), recvY.getAddress(), recvZ.getAddress(), recvId.getAddress(),
                    srcX.getAddress(), srcY.getAddress(), srcZ.getAddress(), srcId.getAddress(),
                    outRecv.getAddress(), outSrc.getAddress(), outGeom.getAddress(),
                    16.0
            );

            assertEquals(3, pairs);
            assertEquals(0, outRecv.ints().get(0));
            assertEquals(1, outSrc.ints().get(0));
            assertEquals(1.0 / 30.0, outGeom.doubles().get(0), 1e-12);

            assertEquals(1, outRecv.ints().get(1));
            assertEquals(0, outSrc.ints().get(1));
            assertEquals(1.0 / 26.0, outGeom.doubles().get(1), 1e-12);

            assertEquals(1, outRecv.ints().get(2));
            assertEquals(1, outSrc.ints().get(2));
            assertEquals(1.0 / 5.0, outGeom.doubles().get(2), 1e-12);
        } finally {
            recvX.release(); recvY.release(); recvZ.release(); recvId.release();
            srcX.release(); srcY.release(); srcZ.release(); srcId.release();
            outRecv.release(); outSrc.release(); outGeom.release();
        }
    }

    @Test
    void diffStorageAmountsDetectsChangesUpdatesPrevAndZeroesCurrThroughJni() {
        int n = 4096;
        AlignedNativeBuffer prev = AlignedNativeBuffer.ofLongs(n);
        AlignedNativeBuffer curr = AlignedNativeBuffer.ofLongs(n);
        AlignedNativeBuffer outIds = AlignedNativeBuffer.ofInts(n);
        AlignedNativeBuffer outAmounts = AlignedNativeBuffer.ofLongs(n);

        try {
            assertEquals(0L, prev.getAddress() & 63L);
            assertEquals(0L, curr.getAddress() & 63L);

            for (int i = 0; i < n; i++) {
                prev.longs().put(i, 100L);
                curr.longs().put(i, 100L);
            }
            prev.longs().put(5, 0L);
            curr.longs().put(5, 64L);      // added
            curr.longs().put(2048, 5000L); // updated
            curr.longs().put(4095, 0L);    // removed

            int changed = NativeBridge.diffStorageAmounts(
                    n, n,
                    prev.getAddress(), curr.getAddress(),
                    outIds.getAddress(), outAmounts.getAddress()
            );

            assertEquals(3, changed);
            assertEquals(5, outIds.ints().get(0));
            assertEquals(64L, outAmounts.longs().get(0));
            assertEquals(2048, outIds.ints().get(1));
            assertEquals(5000L, outAmounts.longs().get(1));
            assertEquals(4095, outIds.ints().get(2));
            assertEquals(0L, outAmounts.longs().get(2));

            // Verify prev updated in-place and curr pre-zeroed for next tick.
            assertEquals(64L, prev.longs().get(5));
            assertEquals(5000L, prev.longs().get(2048));
            assertEquals(0L, prev.longs().get(4095));
            assertEquals(0L, curr.longs().get(0));
            assertEquals(0L, curr.longs().get(2048));
        } finally {
            prev.release(); curr.release(); outIds.release(); outAmounts.release();
        }
    }

    @Test
    void cullRenderBatchPerformsFrustumShadowAndCrowdDensityCullingThroughJni() {
        int n = 12;
        AlignedNativeBuffer posX = AlignedNativeBuffer.ofDoubles(n);
        AlignedNativeBuffer posY = AlignedNativeBuffer.ofDoubles(n);
        AlignedNativeBuffer posZ = AlignedNativeBuffer.ofDoubles(n);
        AlignedNativeBuffer radius = AlignedNativeBuffer.ofFloats(n);
        AlignedNativeBuffer flags = AlignedNativeBuffer.ofInts(n);
        AlignedNativeBuffer planes = AlignedNativeBuffer.ofFloats(24);
        AlignedNativeBuffer outMask = AlignedNativeBuffer.ofInts(n);

        try {
            // Simple box frustum looking down -Z: x,y in [-100, 100], z in [-100, -0.1]
            float[] boxPlanes = {
                    1f, 0f, 0f, 100f,
                    -1f, 0f, 0f, 100f,
                    0f, 1f, 0f, 100f,
                    0f, -1f, 0f, 100f,
                    0f, 0f, -1f, -0.1f,
                    0f, 0f, 1f, 100f
            };
            for (int p = 0; p < 24; p++) {
                planes.floats().put(p, boxPlanes[p]);
            }

            // 0: behind camera -> culled
            posX.doubles().put(0, 0.0); posY.doubles().put(0, 0.0); posZ.doubles().put(0, 10.0);
            radius.floats().put(0, 0.5f); flags.ints().put(0, NativeBridge.RENDER_FLAG_HAS_SHADOW);

            // 1..10: 10 mobs packed inside one 2x2x2 cell at z=-20.1..-20.55 (maxPerCell=3)
            for (int i = 1; i <= 10; i++) {
                posX.doubles().put(i, 0.2);
                posY.doubles().put(i, 0.2);
                posZ.doubles().put(i, -20.1 - (i - 1) * 0.05);
                radius.floats().put(i, 0.6f);
                flags.ints().put(i, NativeBridge.RENDER_FLAG_HAS_SHADOW);
            }

            // 11: protected boss in same cell -> ALWAYS visible
            posX.doubles().put(11, 0.2); posY.doubles().put(11, 0.2); posZ.doubles().put(11, -20.9);
            radius.floats().put(11, 0.6f);
            flags.ints().put(11, NativeBridge.RENDER_FLAG_ALWAYS_VISIBLE | NativeBridge.RENDER_FLAG_HAS_SHADOW);

            long packed = NativeBridge.cullRenderBatch(
                    n,
                    posX.getAddress(), posY.getAddress(), posZ.getAddress(),
                    radius.getAddress(), flags.getAddress(),
                    planes.getAddress(), outMask.getAddress(),
                    0.0, 0.0, 0.0,
                    96.0f, 16.0f, 0.008f, 6.0f, 2.0f, 3
            );

            assertTrue(packed >= 0L);
            int culledObj = (int) (packed >>> 32);
            int culledShad = (int) (packed & 0xFFFF_FFFFL);

            assertEquals(0, outMask.ints().get(0), "Behind camera must be culled");
            assertEquals(NativeBridge.OUT_VISIBLE, outMask.ints().get(1), "Closest mob kept, shadow culled at z=-20");
            assertEquals(NativeBridge.OUT_VISIBLE, outMask.ints().get(11), "Protected boss always visible");
            assertEquals(8, culledObj);  // 1 frustum + 7 crowd density
            assertEquals(4, culledShad); // 3 kept mobs + 1 boss beyond shadowMaxDist=16
        } finally {
            posX.release(); posY.release(); posZ.release();
            radius.release(); flags.release(); planes.release(); outMask.release();
        }
    }

    @Test
    void prioritizeChunksPrefersImmediateAndForwardChunksThroughJni() {
        int n = 5;
        AlignedNativeBuffer cx = AlignedNativeBuffer.ofInts(n);
        AlignedNativeBuffer cz = AlignedNativeBuffer.ofInts(n);
        AlignedNativeBuffer out = AlignedNativeBuffer.ofInts(n);

        try {
            // Player at (0, 0) looking towards +Z
            // 0: behind (0, -6), 1: ahead (0, +8), 2: immediate (1, -1), 3: far behind (0, -20), 4: immediate (0, 0)
            cx.ints().put(0, 0).put(1, 0).put(2, 1).put(3, 0).put(4, 0);
            cz.ints().put(0, -6).put(1, 8).put(2, -1).put(3, -20).put(4, 0);

            int selected = NativeBridge.prioritizeChunks(
                    n, 3, n,
                    cx.getAddress(), cz.getAddress(), out.getAddress(),
                    0, 0,
                    0.0f, 1.0f,
                    1.5f, 3.0f
            );

            assertEquals(3, selected);
            assertEquals(4, out.ints().get(0));
            assertEquals(2, out.ints().get(1));
            assertEquals(1, out.ints().get(2));
        } finally {
            cx.release(); cz.release(); out.release();
        }
    }

    @Test
    void computeAiThrottleSkipsDistantMobsAndProtectsNearAndFlaggedThroughJni() {
        int m = 3;
        AlignedNativeBuffer mx = AlignedNativeBuffer.ofDoubles(m);
        AlignedNativeBuffer my = AlignedNativeBuffer.ofDoubles(m);
        AlignedNativeBuffer mz = AlignedNativeBuffer.ofDoubles(m);
        AlignedNativeBuffer mid = AlignedNativeBuffer.ofInts(m);
        AlignedNativeBuffer mflg = AlignedNativeBuffer.ofInts(m);
        AlignedNativeBuffer outSkip = AlignedNativeBuffer.ofInts(m);

        AlignedNativeBuffer px = AlignedNativeBuffer.ofDoubles(1);
        AlignedNativeBuffer py = AlignedNativeBuffer.ofDoubles(1);
        AlignedNativeBuffer pz = AlignedNativeBuffer.ofDoubles(1);

        try {
            // Player at (0, 64, 0)
            px.doubles().put(0, 0.0); py.doubles().put(0, 64.0); pz.doubles().put(0, 0.0);

            // 0: near (10 blocks) -> never skipped
            // 1: far (80 blocks, id=1, gameTime=0 -> (1+0)%4 != 0) -> skipped!
            // 2: far protected boss (80 blocks, id=2) -> never skipped!
            mx.doubles().put(0, 10.0).put(1, 80.0).put(2, 80.0);
            my.doubles().put(0, 64.0).put(1, 64.0).put(2, 64.0);
            mz.doubles().put(0, 0.0).put(1, 0.0).put(2, 0.0);
            mid.ints().put(0, 0).put(1, 1).put(2, 2);
            mflg.ints().put(0, 0).put(1, 0).put(2, NativeBridge.AI_FLAG_PROTECTED);

            int skipped = NativeBridge.computeAiThrottle(
                    m, 1,
                    mx.getAddress(), my.getAddress(), mz.getAddress(),
                    mid.getAddress(), mflg.getAddress(),
                    px.getAddress(), py.getAddress(), pz.getAddress(),
                    outSkip.getAddress(),
                    32.0f, 64.0f, 2, 4, 0L
            );

            assertEquals(1, skipped);
            assertEquals(0, outSkip.ints().get(0));
            assertEquals(1, outSkip.ints().get(1));
            assertEquals(0, outSkip.ints().get(2));
        } finally {
            mx.release(); my.release(); mz.release(); mid.release(); mflg.release(); outSkip.release();
            px.release(); py.release(); pz.release();
        }
    }

    @Test
    void findSpatialMergePairsMatchesSameTypeNearbyItemsThroughJni() {
        int n = 4;
        AlignedNativeBuffer px = AlignedNativeBuffer.ofDoubles(n);
        AlignedNativeBuffer py = AlignedNativeBuffer.ofDoubles(n);
        AlignedNativeBuffer pz = AlignedNativeBuffer.ofDoubles(n);
        AlignedNativeBuffer keys = AlignedNativeBuffer.ofLongs(n);
        AlignedNativeBuffer outA = AlignedNativeBuffer.ofInts(16);
        AlignedNativeBuffer outB = AlignedNativeBuffer.ofInts(16);

        try {
            // 0 & 1: same type (42), 0.7 blocks apart -> MATCH
            // 2: different type (99), 0.1 blocks away -> IGNORE
            // 3: same type (42), 10 blocks away -> IGNORE
            px.doubles().put(0, 0.0).put(1, 0.7).put(2, 0.1).put(3, 10.0);
            py.doubles().put(0, 64.0).put(1, 64.0).put(2, 64.0).put(3, 64.0);
            pz.doubles().put(0, 0.0).put(1, 0.0).put(2, 0.0).put(3, 0.0);
            keys.longs().put(0, 42L).put(1, 42L).put(2, 99L).put(3, 42L);

            int pairs = NativeBridge.findSpatialMergePairs(
                    n, 16,
                    px.getAddress(), py.getAddress(), pz.getAddress(),
                    keys.getAddress(), outA.getAddress(), outB.getAddress(),
                    1.5f
            );

            assertEquals(1, pairs);
            assertEquals(0, outA.ints().get(0));
            assertEquals(1, outB.ints().get(0));
        } finally {
            px.release(); py.release(); pz.release(); keys.release(); outA.release(); outB.release();
        }
    }
}

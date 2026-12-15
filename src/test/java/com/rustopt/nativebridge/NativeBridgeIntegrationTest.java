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
}

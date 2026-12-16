package com.rustopt.client;

import com.rustopt.RustOptConfig;
import com.rustopt.RustOptMod;
import com.rustopt.nativebridge.AlignedNativeBuffer;
import com.rustopt.nativebridge.NativeBridge;
import it.unimi.dsi.fastutil.ints.Int2ByteOpenHashMap;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;

/**
 * Client-only Rust SIMD + Rayon render culling coordinator.
 *
 * <p>Runs once at the start of {@code LevelRenderer#renderLevel} on the main camera pass:
 * <ol>
 *   <li>Extracts the 6 normalized camera-relative frustum planes from {@code proj * view}.</li>
 *   <li>Snapshots client entities into 64-byte aligned off-heap SoA buffers and runs
 *       {@link NativeBridge#cullRenderBatch} (frustum, distance, projected angular size,
 *       ground-shadow distance, and 3D crowd-density budgeting).</li>
 *   <li>Caches per-entity visibility and shadow bits in an O(1) primitive map for
 *       {@code EntityRenderDispatcherMixin}.</li>
 *   <li>Provides O(1) main-camera frustum/distance/budget checks for
 *       {@code BlockEntityRenderDispatcherMixin} and {@code SingleQuadParticleMixin}.</li>
 * </ol>
 *
 * <p>Fully compatible with Sodium, Iris (shadow passes with different camera positions are
 * untouched), EntityCulling, ImmediatelyFast, and MoreCulling.
 */
public final class ClientRenderOffloader {
    private static final int INITIAL_ENTITY_CAPACITY = 1024;
    private static final int FRAME_WINDOW = 120;

    // 64-byte aligned off-heap SoA buffers for entity render culling
    private static AlignedNativeBuffer posXBuf;
    private static AlignedNativeBuffer posYBuf;
    private static AlignedNativeBuffer posZBuf;
    private static AlignedNativeBuffer radiusBuf;
    private static AlignedNativeBuffer flagsBuf;
    private static AlignedNativeBuffer planesBuf;
    private static AlignedNativeBuffer outMaskBuf;

    private static int[] stagedEntityIds = new int[INITIAL_ENTITY_CAPACITY];
    private static final Int2ByteOpenHashMap entityVisibilityMask = new Int2ByteOpenHashMap(INITIAL_ENTITY_CAPACITY);

    // Reusable JOML clip matrix & extracted 6 frustum planes (camera-relative)
    private static final Matrix4f clipMatrix = new Matrix4f();
    private static final float[] cachedPlanes = new float[24];

    // Active frame state (guards Iris shadow passes from main-camera culling)
    private static boolean inMainRenderLevel = false;
    private static boolean entityMaskValid = false;
    private static double mainCamX = 0.0;
    private static double mainCamY = 0.0;
    private static double mainCamZ = 0.0;

    // Per-frame counters
    private static long lastFrameStartNs = 0L;
    private static int frameTotalEntities = 0;
    private static int frameCulledEntities = 0;
    private static int frameCulledShadows = 0;
    private static int frameCulledBlockEntities = 0;
    private static int frameRenderedParticles = 0;
    private static int frameCulledParticles = 0;

    // Rolling FPS & culling telemetry
    private static final long[] frameDeltaNsRing = new long[FRAME_WINDOW];
    private static final long[] rustCullNsRing = new long[FRAME_WINDOW];
    private static int frameRingIdx = 0;
    private static int frameRingCount = 0;
    private static int lastTotalEntities = 0;
    private static int lastCulledEntities = 0;
    private static int lastCulledShadows = 0;
    private static int lastCulledBlockEntities = 0;
    private static int lastCulledParticles = 0;
    private static long totalFrames = 0L;

    static {
        entityVisibilityMask.defaultReturnValue((byte) -1);
    }

    private ClientRenderOffloader() {
    }

    public static boolean isActive() {
        return RustOptConfig.isClientRenderAccelActive();
    }

    /**
     * Executed at {@code @At("HEAD")} of {@code LevelRenderer#renderLevel}.
     */
    public static void beginRenderLevel(
            ClientLevel level,
            Camera camera,
            Matrix4f frustumMatrix,
            Matrix4f projectionMatrix
    ) {
        final long nowNs = System.nanoTime();
        if (lastFrameStartNs != 0L) {
            long delta = nowNs - lastFrameStartNs;
            if (delta > 0L && delta < 2_000_000_000L) {
                frameDeltaNsRing[frameRingIdx] = delta;
            }
        }
        lastFrameStartNs = nowNs;

        inMainRenderLevel = true;
        entityMaskValid = false;
        entityVisibilityMask.clear();
        frameTotalEntities = 0;
        frameCulledEntities = 0;
        frameCulledShadows = 0;
        frameCulledBlockEntities = 0;
        frameRenderedParticles = 0;
        frameCulledParticles = 0;

        if (level == null || camera == null || frustumMatrix == null || projectionMatrix == null || !isActive()) {
            return;
        }

        Vec3 camPos = camera.getPosition();
        mainCamX = camPos.x;
        mainCamY = camPos.y;
        mainCamZ = camPos.z;

        // Extract 6 normalized camera-relative frustum planes from projection * modelView.
        clipMatrix.set(projectionMatrix).mul(frustumMatrix);
        extractNormalizedFrustumPlanes(clipMatrix, cachedPlanes);

        // Snapshot all client entities for parallel Rust SIMD culling.
        if (!RustOptConfig.CLIENT_ENTITY_CULLING.get()) {
            return;
        }

        int count = 0;
        for (Entity ignored : level.entitiesForRendering()) {
            count++;
        }
        frameTotalEntities = count;
        if (count == 0) {
            return;
        }

        Entity cameraEntity = camera.getEntity();
        float maxDist = RustOptConfig.CLIENT_ENTITY_MAX_DIST.get().floatValue();
        float shadowMaxDist = RustOptConfig.CLIENT_SHADOW_MAX_DIST.get().floatValue();
        float minAngular = RustOptConfig.CLIENT_MIN_ANGULAR_SIZE.get().floatValue();
        float closeProtect = RustOptConfig.CLIENT_CLOSE_PROTECT_DIST.get().floatValue();
        int maxPerCell = RustOptConfig.CLIENT_MAX_ENTITIES_PER_CELL.get();
        float cellSize = (maxPerCell > 0) ? 2.0f : 0.0f;

        if (RustOptMod.isNativeReady()) {
            ensureBuffers(count);
            if (stagedEntityIds.length < count) {
                stagedEntityIds = new int[Math.max(count, stagedEntityIds.length * 2)];
            }

            DoubleBuffer px = posXBuf.doubles();
            DoubleBuffer py = posYBuf.doubles();
            DoubleBuffer pz = posZBuf.doubles();
            FloatBuffer rad = radiusBuf.floats();
            IntBuffer flg = flagsBuf.ints();

            int idx = 0;
            for (Entity entity : level.entitiesForRendering()) {
                if (idx >= count) {
                    break;
                }
                AABB box = entity.getBoundingBox();
                double cx = (box.minX + box.maxX) * 0.5;
                double cy = (box.minY + box.maxY) * 0.5;
                double cz = (box.minZ + box.maxZ) * 0.5;
                double sx = box.maxX - box.minX;
                double sy = box.maxY - box.minY;
                double sz = box.maxZ - box.minZ;
                float boundingRadius = (float) (0.5 * Math.sqrt(sx * sx + sy * sy + sz * sz));

                int flags = 0;
                if (isProtectedEntity(entity, cameraEntity)) {
                    flags |= NativeBridge.RENDER_FLAG_ALWAYS_VISIBLE;
                }
                if (entity instanceof LivingEntity || boundingRadius > 0.1f) {
                    flags |= NativeBridge.RENDER_FLAG_HAS_SHADOW;
                }

                px.put(idx, cx);
                py.put(idx, cy);
                pz.put(idx, cz);
                rad.put(idx, boundingRadius);
                flg.put(idx, flags);
                stagedEntityIds[idx] = entity.getId();
                idx++;
            }

            FloatBuffer pl = planesBuf.floats();
            for (int p = 0; p < 24; p++) {
                pl.put(p, cachedPlanes[p]);
            }

            long cullStart = System.nanoTime();
            long packedStats = NativeBridge.cullRenderBatch(
                    idx,
                    posXBuf.getAddress(),
                    posYBuf.getAddress(),
                    posZBuf.getAddress(),
                    radiusBuf.getAddress(),
                    flagsBuf.getAddress(),
                    planesBuf.getAddress(),
                    outMaskBuf.getAddress(),
                    mainCamX,
                    mainCamY,
                    mainCamZ,
                    maxDist,
                    shadowMaxDist,
                    minAngular,
                    closeProtect,
                    cellSize,
                    maxPerCell
            );
            long cullElapsed = System.nanoTime() - cullStart;
            rustCullNsRing[frameRingIdx] = cullElapsed;

            if (packedStats >= 0L) {
                frameCulledEntities = (int) (packedStats >>> 32);
                frameCulledShadows = (int) (packedStats & 0xFFFF_FFFFL);

                IntBuffer outMask = outMaskBuf.ints();
                for (int i = 0; i < idx; i++) {
                    entityVisibilityMask.put(stagedEntityIds[i], (byte) outMask.get(i));
                }
                entityMaskValid = true;
            }
        }
    }

    /**
     * Executed at {@code @At("RETURN")} of {@code LevelRenderer#renderLevel}.
     */
    public static void endRenderLevel() {
        inMainRenderLevel = false;
        entityMaskValid = false;

        lastTotalEntities = frameTotalEntities;
        lastCulledEntities = frameCulledEntities;
        lastCulledShadows = frameCulledShadows;
        lastCulledBlockEntities = frameCulledBlockEntities;
        lastCulledParticles = frameCulledParticles;

        frameRingIdx = (frameRingIdx + 1) % FRAME_WINDOW;
        if (frameRingCount < FRAME_WINDOW) {
            frameRingCount++;
        }
        totalFrames++;
    }

    /**
     * Fast O(1) lookup called by {@code EntityRenderDispatcherMixin#shouldRender}.
     * Returns {@code false} only on the main camera pass when Rust culled this entity.
     */
    public static boolean shouldRenderEntity(Entity entity, double camX, double camY, double camZ) {
        if (!inMainRenderLevel || !entityMaskValid || !isMainCamera(camX, camY, camZ)) {
            return true;
        }
        byte mask = entityVisibilityMask.get(entity.getId());
        if (mask == -1) {
            return true;
        }
        return (mask & NativeBridge.OUT_VISIBLE) != 0;
    }

    /**
     * Fast O(1) lookup called by {@code EntityRenderDispatcherMixin#renderShadow}.
     */
    public static boolean shouldRenderEntityShadow(Entity entity) {
        if (!inMainRenderLevel || !isActive()) {
            return true;
        }
        if (entityMaskValid) {
            byte mask = entityVisibilityMask.get(entity.getId());
            if (mask != -1) {
                return (mask & NativeBridge.OUT_SHADOW_VISIBLE) != 0;
            }
        }
        double maxDist = RustOptConfig.CLIENT_SHADOW_MAX_DIST.get();
        double dx = entity.getX() - mainCamX;
        double dy = entity.getY() - mainCamY;
        double dz = entity.getZ() - mainCamZ;
        if (dx * dx + dy * dy + dz * dz > maxDist * maxDist) {
            frameCulledShadows++;
            return false;
        }
        return true;
    }

    /**
     * Fast O(1) distance + frustum check called by {@code BlockEntityRenderDispatcherMixin#render}.
     * Respects {@link BlockEntityRenderer#shouldRenderOffScreen(BlockEntity)} (beacons, portals, etc.)
     * and never touches Iris shadow passes.
     */
    public static <E extends BlockEntity> boolean shouldRenderBlockEntity(
            E blockEntity,
            BlockEntityRenderer<E> renderer,
            Camera camera
    ) {
        if (!inMainRenderLevel || !isActive() || !RustOptConfig.CLIENT_BLOCK_ENTITY_CULLING.get()) {
            return true;
        }
        if (renderer == null || renderer.shouldRenderOffScreen(blockEntity)) {
            return true;
        }
        if (camera != null) {
            Vec3 cPos = camera.getPosition();
            if (!isMainCamera(cPos.x, cPos.y, cPos.z)) {
                return true;
            }
        }

        BlockPos pos = blockEntity.getBlockPos();
        double rx = (pos.getX() + 0.5) - mainCamX;
        double ry = (pos.getY() + 0.5) - mainCamY;
        double rz = (pos.getZ() + 0.5) - mainCamZ;
        double distSq = rx * rx + ry * ry + rz * rz;

        double closeDist = RustOptConfig.CLIENT_CLOSE_PROTECT_DIST.get();
        if (distSq <= closeDist * closeDist) {
            return true;
        }

        double maxDist = RustOptConfig.CLIENT_BLOCK_ENTITY_MAX_DIST.get();
        if (distSq > maxDist * maxDist) {
            frameCulledBlockEntities++;
            return false;
        }

        // Generous 1.75-block bounding sphere guards multi-block / animated tech machines.
        if (!sphereInFrustum((float) rx, (float) ry, (float) rz, 1.75f, cachedPlanes)) {
            frameCulledBlockEntities++;
            return false;
        }
        return true;
    }

    /**
     * Fast O(1) distance, frustum, and per-frame budget check called by {@code SingleQuadParticleMixin#render}.
     */
    public static boolean shouldRenderParticle(double px, double py, double pz, Camera camera) {
        if (!inMainRenderLevel || !isActive() || !RustOptConfig.CLIENT_PARTICLE_CULLING.get()) {
            return true;
        }
        if (camera != null) {
            Vec3 cPos = camera.getPosition();
            if (!isMainCamera(cPos.x, cPos.y, cPos.z)) {
                return true;
            }
        }

        int maxPerFrame = RustOptConfig.CLIENT_MAX_PARTICLES_PER_FRAME.get();
        if (maxPerFrame > 0 && frameRenderedParticles >= maxPerFrame) {
            frameCulledParticles++;
            return false;
        }

        double rx = px - mainCamX;
        double ry = py - mainCamY;
        double rz = pz - mainCamZ;
        double distSq = rx * rx + ry * ry + rz * rz;

        double maxDist = RustOptConfig.CLIENT_PARTICLE_MAX_DIST.get();
        if (distSq > maxDist * maxDist) {
            frameCulledParticles++;
            return false;
        }

        if (distSq > 9.0 && !sphereInFrustum((float) rx, (float) ry, (float) rz, 0.75f, cachedPlanes)) {
            frameCulledParticles++;
            return false;
        }

        frameRenderedParticles++;
        return true;
    }

    public static void releaseAll() {
        inMainRenderLevel = false;
        entityMaskValid = false;
        entityVisibilityMask.clear();

        releaseBuffer(posXBuf); posXBuf = null;
        releaseBuffer(posYBuf); posYBuf = null;
        releaseBuffer(posZBuf); posZBuf = null;
        releaseBuffer(radiusBuf); radiusBuf = null;
        releaseBuffer(flagsBuf); flagsBuf = null;
        releaseBuffer(planesBuf); planesBuf = null;
        releaseBuffer(outMaskBuf); outMaskBuf = null;
    }

    public static void resetMetrics() {
        Arrays.fill(frameDeltaNsRing, 0L);
        Arrays.fill(rustCullNsRing, 0L);
        frameRingIdx = 0;
        frameRingCount = 0;
        lastFrameStartNs = 0L;
        lastTotalEntities = 0;
        lastCulledEntities = 0;
        lastCulledShadows = 0;
        lastCulledBlockEntities = 0;
        lastCulledParticles = 0;
        totalFrames = 0L;
    }

    public static ClientRenderCompat.TelemetrySnapshot getMetrics() {
        double avgFrameMs = averageMillis(frameDeltaNsRing, frameRingCount);
        double avgFps = (avgFrameMs > 0.001) ? (1000.0 / avgFrameMs) : 0.0;
        double avgRustCullUs = averageMicros(rustCullNsRing, frameRingCount);
        return new ClientRenderCompat.TelemetrySnapshot(
                avgFps,
                avgFrameMs,
                avgRustCullUs,
                lastTotalEntities,
                lastCulledEntities,
                lastCulledShadows,
                lastCulledBlockEntities,
                lastCulledParticles,
                totalFrames
        );
    }

    private static boolean isProtectedEntity(Entity entity, Entity cameraEntity) {
        if (entity == cameraEntity
                || entity instanceof Player
                || entity.noCulling
                || entity.hasCustomName()
                || entity.isVehicle()
                || entity.isPassenger()) {
            return true;
        }
        return entity instanceof LivingEntity living && living.getMaxHealth() >= 100.0f;
    }

    private static boolean isMainCamera(double camX, double camY, double camZ) {
        double dx = camX - mainCamX;
        double dy = camY - mainCamY;
        double dz = camZ - mainCamZ;
        return (dx * dx + dy * dy + dz * dz) < 0.01;
    }

    /**
     * Gribb-Hartmann frustum plane extraction from column-major JOML {@code clip = proj * view}.
     */
    private static void extractNormalizedFrustumPlanes(Matrix4f m, float[] out) {
        // Left:   row3 + row0
        writeNormalizedPlane(out, 0,  m.m03() + m.m00(), m.m13() + m.m10(), m.m23() + m.m20(), m.m33() + m.m30());
        // Right:  row3 - row0
        writeNormalizedPlane(out, 4,  m.m03() - m.m00(), m.m13() - m.m10(), m.m23() - m.m20(), m.m33() - m.m30());
        // Bottom: row3 + row1
        writeNormalizedPlane(out, 8,  m.m03() + m.m01(), m.m13() + m.m11(), m.m23() + m.m21(), m.m33() + m.m31());
        // Top:    row3 - row1
        writeNormalizedPlane(out, 12, m.m03() - m.m01(), m.m13() - m.m11(), m.m23() - m.m21(), m.m33() - m.m31());
        // Near:   row3 + row2
        writeNormalizedPlane(out, 16, m.m03() + m.m02(), m.m13() + m.m12(), m.m23() + m.m22(), m.m33() + m.m32());
        // Far:    row3 - row2
        writeNormalizedPlane(out, 20, m.m03() - m.m02(), m.m13() - m.m12(), m.m23() - m.m22(), m.m33() - m.m32());
    }

    private static void writeNormalizedPlane(float[] out, int offset, float a, float b, float c, float d) {
        float len = (float) Math.sqrt(a * a + b * b + c * c);
        if (len > 1e-6f) {
            float inv = 1.0f / len;
            out[offset] = a * inv;
            out[offset + 1] = b * inv;
            out[offset + 2] = c * inv;
            out[offset + 3] = d * inv;
        } else {
            out[offset] = 0.0f;
            out[offset + 1] = 0.0f;
            out[offset + 2] = 0.0f;
            out[offset + 3] = 1.0f;
        }
    }

    private static boolean sphereInFrustum(float rx, float ry, float rz, float radius, float[] p) {
        float negR = -radius;
        return (p[0] * rx + p[1] * ry + p[2] * rz + p[3] >= negR)
                && (p[4] * rx + p[5] * ry + p[6] * rz + p[7] >= negR)
                && (p[8] * rx + p[9] * ry + p[10] * rz + p[11] >= negR)
                && (p[12] * rx + p[13] * ry + p[14] * rz + p[15] >= negR)
                && (p[16] * rx + p[17] * ry + p[18] * rz + p[19] >= negR)
                && (p[20] * rx + p[21] * ry + p[22] * rz + p[23] >= negR);
    }

    private static void ensureBuffers(int required) {
        if (posXBuf == null) {
            int cap = Math.max(INITIAL_ENTITY_CAPACITY, Integer.highestOneBit(Math.max(1, required - 1)) << 1);
            posXBuf = AlignedNativeBuffer.ofDoubles(cap);
            posYBuf = AlignedNativeBuffer.ofDoubles(cap);
            posZBuf = AlignedNativeBuffer.ofDoubles(cap);
            radiusBuf = AlignedNativeBuffer.ofFloats(cap);
            flagsBuf = AlignedNativeBuffer.ofInts(cap);
            planesBuf = AlignedNativeBuffer.ofFloats(24);
            outMaskBuf = AlignedNativeBuffer.ofInts(cap);
        } else if (required > posXBuf.getCapacity()) {
            posXBuf.ensureCapacity(required);
            posYBuf.ensureCapacity(required);
            posZBuf.ensureCapacity(required);
            radiusBuf.ensureCapacity(required);
            flagsBuf.ensureCapacity(required);
            outMaskBuf.ensureCapacity(required);
        }
    }

    private static double averageMillis(long[] ring, int count) {
        long sum = 0L;
        int valid = 0;
        for (int i = 0; i < count; i++) {
            if (ring[i] > 0L) {
                sum += ring[i];
                valid++;
            }
        }
        return valid == 0 ? 0.0 : (sum / (double) valid) / 1_000_000.0;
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

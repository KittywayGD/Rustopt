package com.rustopt.client;

import net.neoforged.fml.loading.FMLEnvironment;

/**
 * Dedicated-server-safe facade for the client FPS render culling engine.
 *
 * <p>Holds zero direct references to {@code net.minecraft.client.*} classes so
 * {@code RustOptMod} and {@code RustOptCommand} can safely query client FPS telemetry
 * without loading client-only bytecode on dedicated servers.
 */
public final class ClientRenderCompat {
    private ClientRenderCompat() {
    }

    public static boolean isClientDist() {
        return FMLEnvironment.dist.isClient();
    }

    public static void releaseIfClient() {
        if (isClientDist()) {
            ClientRenderOffloader.releaseAll();
        }
    }

    public static void resetMetricsIfClient() {
        if (isClientDist()) {
            ClientRenderOffloader.resetMetrics();
        }
    }

    public static TelemetrySnapshot getMetricsIfClient() {
        if (!isClientDist()) {
            return null;
        }
        return ClientRenderOffloader.getMetrics();
    }

    public record TelemetrySnapshot(
            double avgFps,
            double avgFrameMs,
            double avgRustCullMicros,
            int lastTotalEntities,
            int lastCulledEntities,
            int lastCulledShadows,
            int lastCulledBlockEntities,
            int lastCulledParticles,
            long totalFrames
    ) {
    }
}

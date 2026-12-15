package com.rustopt.compat.ae2;

import net.neoforged.fml.ModList;

/**
 * Safe facade for optional Applied Energistics 2 ({@code ae2}) integration.
 *
 * <p>Holds zero direct references to {@code appeng.*} classes so core mod classes
 * ({@code RustOptMod}, {@code RustOptCommand}) can safely query status and telemetry
 * even when AE2 is absent from the modpack.
 */
public final class Ae2Compat {
    public static final String MOD_ID = "ae2";

    private Ae2Compat() {
    }

    public static boolean isModPresent() {
        ModList modList = ModList.get();
        return modList != null && modList.isLoaded(MOD_ID);
    }

    public static void releaseIfLoaded() {
        if (isModPresent()) {
            Ae2StorageOffloader.releaseAll();
        }
    }

    public static void resetMetricsIfLoaded() {
        if (isModPresent()) {
            Ae2StorageOffloader.resetMetrics();
        }
    }

    public static TelemetrySnapshot getMetricsIfLoaded() {
        if (!isModPresent()) {
            return null;
        }
        return Ae2StorageOffloader.getMetrics();
    }

    public record TelemetrySnapshot(
            double avgDiffMicros,
            double avgRustDiffMicros,
            int lastTrackedKeys,
            int lastWatchedKeys,
            int lastChangedKeys,
            long watchedFastPathTicks,
            long rustFullDiffTicks,
            long throttledRefreshTicks,
            int activeGrids
    ) {
    }
}

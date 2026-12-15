package com.rustopt.compat.nr;

import net.neoforged.fml.ModList;

/**
 * Safe facade for optional {@code nuclear_radiation} integration.
 *
 * <p>Holds zero direct references to {@code igentuman.nr.*} classes so core mod classes
 * ({@code RustOptMod}, {@code RustOptCommand}) can safely query status and telemetry
 * even when NuclearRadiation is absent from the modpack.
 */
public final class NuclearRadiationCompat {
    public static final String MOD_ID = "nuclear_radiation";

    private NuclearRadiationCompat() {
    }

    public static boolean isModPresent() {
        ModList modList = ModList.get();
        return modList != null && modList.isLoaded(MOD_ID);
    }

    public static void releaseIfLoaded() {
        if (isModPresent()) {
            NuclearRadiationOffloader.releaseAll();
        }
    }

    public static void resetMetricsIfLoaded() {
        if (isModPresent()) {
            NuclearRadiationOffloader.resetMetrics();
        }
    }

    public static TelemetrySnapshot getMetricsIfLoaded() {
        if (!isModPresent()) {
            return null;
        }
        return NuclearRadiationOffloader.getMetrics();
    }

    public record TelemetrySnapshot(
            double avgTotalMicros,
            double avgRustProximityMicros,
            int lastReceivers,
            int lastActiveSources,
            int lastExposedPairs,
            long skippedDuplicateRescans,
            long fastZeroSourceLookups,
            long shortCircuitedMutations,
            long acceleratedTicks
    ) {
    }
}

package com.rustopt;

import com.rustopt.client.ClientRenderCompat;
import com.rustopt.client.RustOptClientInit;
import com.rustopt.command.RustOptCommand;
import com.rustopt.compat.ae2.Ae2Compat;
import com.rustopt.compat.nr.NuclearRadiationCompat;
import com.rustopt.nativebridge.NativeBridge;
import com.rustopt.nativebridge.NativeLoader;
import com.rustopt.sim.AiThrottleOffloader;
import com.rustopt.sim.ChunkSendOffloader;
import com.rustopt.sim.EntityBatchOffloader;
import com.rustopt.sim.ItemXpMergeOffloader;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Main NeoForge 1.21.1 entry point for RustOpt.
 *
 * <p>Extracts and loads the platform-specific Rust native library right inside the {@code @Mod}
 * constructor. If loading fails on an unsupported OS/architecture, all offloading hooks remain
 * gracefully inactive and Minecraft continues running vanilla simulation without crashing.
 */
@Mod(RustOptMod.MOD_ID)
public final class RustOptMod {
    public static final String MOD_ID = "rustopt";
    private static final Logger LOGGER = LoggerFactory.getLogger("RustOpt");

    private static volatile boolean nativeReady = false;

    public RustOptMod(IEventBus modEventBus, ModContainer modContainer) {
        // Load native binary immediately in @Mod constructor with graceful fallback.
        if (NativeLoader.load()) {
            try {
                int threads = NativeBridge.initEngine(0);
                if (threads > 0) {
                    nativeReady = true;
                    LOGGER.info("[RustOpt] Native Rust engine initialized with {} Rayon worker threads.", threads);
                } else {
                    LOGGER.warn("[RustOpt] Native engine init returned {}. Disabling Rust offloading.", threads);
                }
            } catch (UnsatisfiedLinkError | RuntimeException ex) {
                LOGGER.warn("[RustOpt] Failed to initialize Rust engine ({}). Falling back to vanilla.",
                        ex.getMessage(), ex);
                nativeReady = false;
            }
        }

        modContainer.registerConfig(ModConfig.Type.COMMON, RustOptConfig.SPEC);
        modEventBus.addListener(this::onConfigLoading);
        modEventBus.addListener(this::onConfigReloading);

        NeoForge.EVENT_BUS.addListener(this::onRegisterCommands);
        NeoForge.EVENT_BUS.addListener(this::onServerStopping);

        if (ClientRenderCompat.isClientDist()) {
            RustOptClientInit.register(modEventBus);
        }
    }

    public static boolean isNativeReady() {
        return nativeReady;
    }

    private void onConfigLoading(ModConfigEvent.Loading event) {
        if (event.getConfig().getSpec() == RustOptConfig.SPEC) {
            applyConfiguredThreadCount();
            if (ClientRenderCompat.isClientDist()) {
                RustOptClientInit.onConfigLoaded();
            }
        }
    }

    private void onConfigReloading(ModConfigEvent.Reloading event) {
        if (event.getConfig().getSpec() == RustOptConfig.SPEC) {
            applyConfiguredThreadCount();
        }
    }

    private void applyConfiguredThreadCount() {
        if (!nativeReady) {
            return;
        }
        try {
            int requested = RustOptConfig.RAYON_THREADS.get();
            int actual = NativeBridge.initEngine(requested);
            if (actual > 0) {
                LOGGER.info("[RustOpt] Configured Rayon worker pool: {} threads (requested: {}).",
                        actual, requested == 0 ? "auto" : requested);
            } else {
                LOGGER.warn("[RustOpt] Failed to reconfigure Rayon worker pool (code {}).", actual);
            }
        } catch (UnsatisfiedLinkError | RuntimeException ex) {
            LOGGER.warn("[RustOpt] Error applying native thread configuration: {}", ex.getMessage(), ex);
        }
    }

    private void onRegisterCommands(RegisterCommandsEvent event) {
        RustOptCommand.register(event.getDispatcher());
    }

    private void onServerStopping(ServerStoppingEvent event) {
        EntityBatchOffloader.releaseAll();
        AiThrottleOffloader.releaseAll();
        ItemXpMergeOffloader.releaseAll();
        ChunkSendOffloader.releaseAll();
        NuclearRadiationCompat.releaseIfLoaded();
        Ae2Compat.releaseIfLoaded();
        ClientRenderCompat.releaseIfClient();
    }
}

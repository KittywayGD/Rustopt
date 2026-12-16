package com.rustopt.client;

import com.rustopt.RustOptConfig;
import com.rustopt.RustOptMod;
import com.rustopt.sim.EntityBatchOffloader;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.server.IntegratedServer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lightweight live performance HUD overlay toggled via {@code /rustopt hud}.
 *
 * <p>Displays real-time FPS, frame time (ms), server tick time (MSPT / TPS in singleplayer),
 * and RustOpt native telemetry. Automatically hides when F1 (hideGui) or F3 (debug screen)
 * is open, and incurs zero draw overhead when toggled off.
 */
public final class RustOptHudOverlay {
    public enum Position {
        TOP_LEFT,
        TOP_RIGHT,
        BOTTOM_LEFT,
        BOTTOM_RIGHT;

        public static Position parse(String raw) {
            if (raw == null) {
                return TOP_LEFT;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "top_right", "topright", "tr" -> TOP_RIGHT;
                case "bottom_left", "bottomleft", "bl" -> BOTTOM_LEFT;
                case "bottom_right", "bottomright", "br" -> BOTTOM_RIGHT;
                default -> TOP_LEFT;
            };
        }
    }

    private static final int MARGIN = 6;
    private static final int PAD_X = 6;
    private static final int PAD_Y = 5;
    private static final int LINE_GAP = 2;

    private static final int BG_COLOR = 0xB010141C;
    private static final int BORDER_COLOR = 0x77323C4E;
    private static final int ACCENT_ACTIVE = 0xFF38D39F;
    private static final int ACCENT_PAUSED = 0xFFF4C542;
    private static final int ACCENT_FALLBACK = 0xFFFF5C5C;

    private static final int COLOR_TITLE = 0xFFFFD166;
    private static final int COLOR_GOOD = 0xFF55FF88;
    private static final int COLOR_WARN = 0xFFFFD166;
    private static final int COLOR_BAD = 0xFFFF5555;
    private static final int COLOR_SUBTLE = 0xFFB8C4D4;

    private static volatile boolean visible = false;
    private static volatile Position position = Position.TOP_LEFT;
    private static boolean initializedFromConfig = false;

    private RustOptHudOverlay() {
    }

    public static void syncDefaultsFromConfig() {
        if (!initializedFromConfig && RustOptConfig.SPEC.isLoaded()) {
            visible = RustOptConfig.CLIENT_HUD_DEFAULT_ENABLED.get();
            position = Position.parse(RustOptConfig.CLIENT_HUD_POSITION.get());
            initializedFromConfig = true;
        }
    }

    public static boolean toggle() {
        syncDefaultsFromConfig();
        visible = !visible;
        return visible;
    }

    public static void setVisible(boolean show) {
        syncDefaultsFromConfig();
        visible = show;
    }

    public static boolean isVisible() {
        syncDefaultsFromConfig();
        return visible;
    }

    public static Position setPosition(Position newPos) {
        syncDefaultsFromConfig();
        position = (newPos != null) ? newPos : Position.TOP_LEFT;
        return position;
    }

    public static Position getPosition() {
        syncDefaultsFromConfig();
        return position;
    }

    public static void render(GuiGraphics graphics, DeltaTracker deltaTracker) {
        if (!visible) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.options.hideGui || mc.getDebugOverlay().showDebugScreen()) {
            return;
        }

        Font font = mc.font;
        boolean nativeReady = RustOptMod.isNativeReady();
        boolean active = nativeReady && RustOptConfig.isOffloadingActive();

        int accentColor = !nativeReady ? ACCENT_FALLBACK : (active ? ACCENT_ACTIVE : ACCENT_PAUSED);
        String stateTag = !nativeReady ? "FALLBACK" : (active ? "ON" : "OFF");

        ClientRenderCompat.TelemetrySnapshot clientStats = ClientRenderOffloader.getMetrics();
        int instantFps = mc.getFps();
        double frameMs = clientStats.avgFrameMs() > 0.01
                ? clientStats.avgFrameMs()
                : (instantFps > 0 ? 1000.0 / instantFps : 0.0);
        int fpsColor = instantFps >= 60 ? COLOR_GOOD : (instantFps >= 30 ? COLOR_WARN : COLOR_BAD);

        List<HudLine> lines = new ArrayList<>(4);
        lines.add(new HudLine("RustOpt [" + stateTag + "]", active ? COLOR_TITLE : accentColor));
        lines.add(new HudLine(
                String.format(Locale.ROOT, "FPS: %d  (%.1f ms)", instantFps, frameMs),
                fpsColor
        ));

        IntegratedServer server = mc.getSingleplayerServer();
        if (server != null) {
            double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
            double tps = mspt <= 50.0 ? 20.0 : Math.min(20.0, 1000.0 / mspt);
            int msptColor = mspt <= 35.0 ? COLOR_GOOD : (mspt <= 50.0 ? COLOR_WARN : COLOR_BAD);
            lines.add(new HudLine(
                    String.format(Locale.ROOT, "Tick: %.1f ms  (%.1f TPS)", mspt, tps),
                    msptColor
            ));
        }

        if (active) {
            EntityBatchOffloader.MetricsSnapshot phys = EntityBatchOffloader.getMetrics();
            double totalRustUs = phys.avgRustMicros() + clientStats.avgRustCullMicros();
            int culledTotal = clientStats.lastCulledEntities()
                    + clientStats.lastCulledBlockEntities()
                    + clientStats.lastCulledShadows();
            lines.add(new HudLine(
                    String.format(Locale.ROOT, "Rust: %.0f \u00B5s | Culled: %d", totalRustUs, culledTotal),
                    COLOR_SUBTLE
            ));
        }

        int maxWidth = 0;
        for (HudLine line : lines) {
            int w = font.width(line.text());
            if (w > maxWidth) {
                maxWidth = w;
            }
        }

        int lineHeight = font.lineHeight;
        int boxW = maxWidth + PAD_X * 2 + 2;
        int boxH = lines.size() * lineHeight + (lines.size() - 1) * LINE_GAP + PAD_Y * 2;

        int screenW = graphics.guiWidth();
        int screenH = graphics.guiHeight();

        int x = switch (position) {
            case TOP_LEFT, BOTTOM_LEFT -> MARGIN;
            case TOP_RIGHT, BOTTOM_RIGHT -> Math.max(MARGIN, screenW - boxW - MARGIN);
        };
        int y = switch (position) {
            case TOP_LEFT, TOP_RIGHT -> MARGIN;
            case BOTTOM_LEFT, BOTTOM_RIGHT -> Math.max(MARGIN, screenH - boxH - MARGIN);
        };

        // Background + subtle border + left status accent stripe
        graphics.fill(x, y, x + boxW, y + boxH, BG_COLOR);
        graphics.fill(x, y, x + boxW, y + 1, BORDER_COLOR);
        graphics.fill(x, y + boxH - 1, x + boxW, y + boxH, BORDER_COLOR);
        graphics.fill(x + boxW - 1, y, x + boxW, y + boxH, BORDER_COLOR);
        graphics.fill(x, y, x + 2, y + boxH, accentColor);

        int textX = x + PAD_X + 2;
        int textY = y + PAD_Y;
        for (HudLine line : lines) {
            graphics.drawString(font, line.text(), textX, textY, line.color(), true);
            textY += lineHeight + LINE_GAP;
        }
    }

    private record HudLine(String text, int color) {
    }
}

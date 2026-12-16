package com.rustopt.client;

import com.mojang.brigadier.CommandDispatcher;
import com.rustopt.RustOptMod;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * Client-only initializer registering the live performance HUD overlay and the
 * client-side {@code /rustopt hud} command. Never loaded on dedicated servers.
 */
public final class RustOptClientInit {
    private static final ResourceLocation HUD_LAYER_ID =
            ResourceLocation.fromNamespaceAndPath(RustOptMod.MOD_ID, "perf_hud");

    private RustOptClientInit() {
    }

    public static void register(IEventBus modEventBus) {
        modEventBus.addListener(RustOptClientInit::onRegisterGuiLayers);
        NeoForge.EVENT_BUS.addListener(RustOptClientInit::onRegisterClientCommands);
    }

    public static void onConfigLoaded() {
        RustOptHudOverlay.syncDefaultsFromConfig();
    }

    private static void onRegisterGuiLayers(RegisterGuiLayersEvent event) {
        event.registerAboveAll(HUD_LAYER_ID, RustOptHudOverlay::render);
    }

    private static void onRegisterClientCommands(RegisterClientCommandsEvent event) {
        registerHudCommand(event.getDispatcher());
    }

    private static void registerHudCommand(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
                Commands.literal("rustopt")
                        .then(Commands.literal("hud")
                                .executes(ctx -> toggleHud(ctx.getSource()))
                                .then(Commands.literal("top_left")
                                        .executes(ctx -> moveHud(ctx.getSource(), RustOptHudOverlay.Position.TOP_LEFT)))
                                .then(Commands.literal("top_right")
                                        .executes(ctx -> moveHud(ctx.getSource(), RustOptHudOverlay.Position.TOP_RIGHT)))
                                .then(Commands.literal("bottom_left")
                                        .executes(ctx -> moveHud(ctx.getSource(), RustOptHudOverlay.Position.BOTTOM_LEFT)))
                                .then(Commands.literal("bottom_right")
                                        .executes(ctx -> moveHud(ctx.getSource(), RustOptHudOverlay.Position.BOTTOM_RIGHT))))
        );
    }

    private static int toggleHud(CommandSourceStack source) {
        boolean visible = RustOptHudOverlay.toggle();
        source.sendSuccess(() -> Component.literal("[RustOpt] Live HUD is now " + (visible ? "ON" : "OFF") + ".")
                .withStyle(visible ? ChatFormatting.GREEN : ChatFormatting.YELLOW), false);
        return 1;
    }

    private static int moveHud(CommandSourceStack source, RustOptHudOverlay.Position pos) {
        RustOptHudOverlay.setPosition(pos);
        RustOptHudOverlay.setVisible(true);
        source.sendSuccess(() -> Component.literal("[RustOpt] Live HUD moved to " + pos.name() + ".")
                .withStyle(ChatFormatting.AQUA), false);
        return 1;
    }
}

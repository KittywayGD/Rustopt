package com.rustopt.mixin;

import com.rustopt.sim.ChunkSendOffloader;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Replaces vanilla's boxed isotropic chunk sort and unthrottled singleplayer burst dump
 * in {@link PlayerChunkSender} with Rust SIMD directional prioritization and smooth pacing.
 */
@Mixin(PlayerChunkSender.class)
public abstract class PlayerChunkSenderMixin {
    @Shadow
    @Final
    private LongSet pendingChunks;

    @Shadow
    @Final
    private boolean memoryConnection;

    @Shadow
    private float batchQuota;

    @Inject(method = "sendNextChunks", at = @At("HEAD"))
    private void rustopt$capturePlayerLook(ServerPlayer player, CallbackInfo ci) {
        if (ChunkSendOffloader.isActive() && player != null) {
            Vec3 look = player.getLookAngle();
            ChunkSendOffloader.setActivePlayerLook((float) look.x, (float) look.z);
        }
    }

    @Inject(method = "sendNextChunks", at = @At("RETURN"))
    private void rustopt$clearPlayerLook(ServerPlayer player, CallbackInfo ci) {
        ChunkSendOffloader.clearActivePlayerLook();
    }

    @Inject(method = "collectChunksToSend", at = @At("HEAD"), cancellable = true)
    private void rustopt$prioritizeChunksToSend(
            ChunkMap chunkMap,
            ChunkPos playerChunkPos,
            CallbackInfoReturnable<List<LevelChunk>> cir
    ) {
        if (!ChunkSendOffloader.isActive()) {
            return;
        }
        List<LevelChunk> selected = ChunkSendOffloader.collectPrioritizedChunks(
                this.pendingChunks,
                chunkMap,
                playerChunkPos,
                Mth.floor(this.batchQuota),
                this.memoryConnection
        );
        if (selected != null) {
            cir.setReturnValue(selected);
        }
    }
}

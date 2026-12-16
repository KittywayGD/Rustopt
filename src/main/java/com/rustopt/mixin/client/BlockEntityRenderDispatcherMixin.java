package com.rustopt.mixin.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.rustopt.client.ClientRenderOffloader;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.annotation.Nullable;

/**
 * Applies fast main-camera distance and frustum culling to non-offscreen BlockEntities
 * (reducing draw-call pressure in large modded machine rooms while preserving beacons/portals).
 */
@Mixin(BlockEntityRenderDispatcher.class)
public abstract class BlockEntityRenderDispatcherMixin {
    @Shadow
    public Camera camera;

    @Shadow
    @Nullable
    public abstract <E extends BlockEntity> BlockEntityRenderer<E> getRenderer(E blockEntity);

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private <E extends BlockEntity> void rustopt$cullBlockEntity(
            E blockEntity,
            float partialTick,
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            CallbackInfo ci
    ) {
        BlockEntityRenderer<E> renderer = this.getRenderer(blockEntity);
        if (!ClientRenderOffloader.shouldRenderBlockEntity(blockEntity, renderer, this.camera)) {
            ci.cancel();
        }
    }
}

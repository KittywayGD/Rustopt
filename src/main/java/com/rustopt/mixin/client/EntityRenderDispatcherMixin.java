package com.rustopt.mixin.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.rustopt.client.ClientRenderOffloader;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.LevelReader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Applies precomputed Rust SIMD entity visibility and ground-shadow culling results in O(1)
 * on the main camera pass (leaving Iris shadow passes untouched).
 */
@Mixin(EntityRenderDispatcher.class)
public abstract class EntityRenderDispatcherMixin {
    @Inject(method = "shouldRender", at = @At("HEAD"), cancellable = true)
    private <E extends Entity> void rustopt$cullEntity(
            E entity,
            Frustum frustum,
            double camX,
            double camY,
            double camZ,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (!ClientRenderOffloader.shouldRenderEntity(entity, camX, camY, camZ)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "renderShadow", at = @At("HEAD"), cancellable = true)
    private static void rustopt$cullDistantShadow(
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            Entity entity,
            float weight,
            float partialTicks,
            LevelReader level,
            float size,
            CallbackInfo ci
    ) {
        if (!ClientRenderOffloader.shouldRenderEntityShadow(entity)) {
            ci.cancel();
        }
    }
}

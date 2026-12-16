package com.rustopt.mixin.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.rustopt.client.ClientRenderOffloader;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.SingleQuadParticle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Applies main-camera distance, frustum, and per-frame budget culling to quad particles
 * directly at {@link SingleQuadParticle#render}, remaining 100% conflict-free with Sodium and Iris.
 */
@Mixin(SingleQuadParticle.class)
public abstract class SingleQuadParticleMixin {
    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void rustopt$cullParticle(
            VertexConsumer buffer,
            Camera renderInfo,
            float partialTicks,
            CallbackInfo ci
    ) {
        ParticleAccessor accessor = (ParticleAccessor) this;
        if (!ClientRenderOffloader.shouldRenderParticle(
                accessor.rustopt$getX(),
                accessor.rustopt$getY(),
                accessor.rustopt$getZ(),
                renderInfo
        )) {
            ci.cancel();
        }
    }
}

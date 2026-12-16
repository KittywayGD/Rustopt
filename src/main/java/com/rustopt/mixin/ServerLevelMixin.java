package com.rustopt.mixin;

import com.rustopt.sim.AiThrottleOffloader;
import com.rustopt.sim.EntityBatchOffloader;
import com.rustopt.sim.ItemXpMergeOffloader;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.entity.EntityTickList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/**
 * Hooks the start and end of entity ticking in {@link ServerLevel#tick(BooleanSupplier)} to
 * execute the Snapshot -> Rust Compute -> Apply Deltas cycle on the main server thread.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelMixin {
    @Shadow
    @Final
    EntityTickList entityTickList;

    @Inject(
            method = "tick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/entity/EntityTickList;forEach(Ljava/util/function/Consumer;)V"
            )
    )
    private void rustopt$beforeEntityTick(BooleanSupplier hasTimeLeft, CallbackInfo ci) {
        ServerLevel self = (ServerLevel) (Object) this;
        EntityBatchOffloader.beginLevelTick(self, this.entityTickList);
        AiThrottleOffloader.beginLevelTick(self, this.entityTickList);
        ItemXpMergeOffloader.beginLevelTick(self, this.entityTickList);
    }

    @Inject(
            method = "tick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/entity/EntityTickList;forEach(Ljava/util/function/Consumer;)V",
                    shift = At.Shift.AFTER
            )
    )
    private void rustopt$afterEntityTick(BooleanSupplier hasTimeLeft, CallbackInfo ci) {
        EntityBatchOffloader.endLevelTick();
        AiThrottleOffloader.endLevelTick();
        ItemXpMergeOffloader.endLevelTick();
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void rustopt$onTickReturn(BooleanSupplier hasTimeLeft, CallbackInfo ci) {
        EntityBatchOffloader.endLevelTick();
        AiThrottleOffloader.endLevelTick();
        ItemXpMergeOffloader.endLevelTick();
    }
}

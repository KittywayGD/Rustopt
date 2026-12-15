package com.rustopt.mixin.compat.ae2;

import appeng.api.networking.storage.IStorageWatcherNode;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.me.helpers.InterestManager;
import appeng.me.helpers.StackWatcher;
import appeng.me.service.StorageService;
import appeng.me.storage.NetworkStorage;
import com.google.common.collect.SetMultimap;
import com.google.common.math.StatsAccumulator;
import com.rustopt.compat.ae2.Ae2StorageOffloader;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Accelerates {@link StorageService#updateCachedStacks()} using targeted watched-key diffing
 * ({@code O(W)}) and Rust SIMD/Rayon off-heap diffing when global watchers are active, while
 * keeping {@code cachedAvailableStacks} and {@code inventoryRefreshStats} 100% vanilla-accurate.
 */
@Mixin(value = StorageService.class, remap = false)
public abstract class StorageServiceMixin {
    @Shadow
    @Final
    private SetMultimap<AEKey, StackWatcher<IStorageWatcherNode>> interests;

    @Shadow
    @Final
    private InterestManager<StackWatcher<IStorageWatcherNode>> interestManager;

    @Shadow
    @Final
    private NetworkStorage storage;

    @Shadow
    @Final
    private KeyCounter cachedAvailableStacks;

    @Shadow
    @Final
    private Object2LongMap<AEKey> cachedAvailableAmounts;

    @Shadow
    private boolean cachedStacksNeedUpdate;

    @Shadow
    @Final
    private StatsAccumulator inventoryRefreshStats;

    @Shadow
    protected abstract void postWatcherUpdate(AEKey what, long amount);

    @Unique
    private Ae2StorageOffloader.DiffSession rustopt$diffSession;

    @Unique
    private int rustopt$tickCounter = 0;

    @Inject(method = "onServerEndTick", at = @At("HEAD"), cancellable = true)
    private void rustopt$optionalRefreshThrottle(CallbackInfo ci) {
        if (!Ae2StorageOffloader.isActive()) {
            return;
        }
        int interval = Ae2StorageOffloader.getRefreshIntervalTicks();
        if (interval > 1 && !this.interestManager.isEmpty()) {
            this.rustopt$tickCounter++;
            if (this.rustopt$tickCounter < interval) {
                this.cachedStacksNeedUpdate = true;
                Ae2StorageOffloader.recordThrottledRefresh();
                ci.cancel();
                return;
            }
            this.rustopt$tickCounter = 0;
        }
    }

    @Inject(method = "updateCachedStacks", at = @At("HEAD"), cancellable = true)
    private void rustopt$acceleratedUpdateCachedStacks(CallbackInfo ci) {
        if (!Ae2StorageOffloader.isActive()) {
            if (this.rustopt$diffSession != null) {
                this.rustopt$diffSession.syncBackToVanillaIfNeeded(
                        this.cachedAvailableStacks,
                        this.cachedAvailableAmounts
                );
            }
            return;
        }

        long startTime = System.nanoTime();
        try {
            this.cachedStacksNeedUpdate = false;
            this.cachedAvailableStacks.clear();
            this.storage.getAvailableStacks(this.cachedAvailableStacks);
            this.cachedAvailableStacks.removeEmptySubmaps();

            if (this.rustopt$diffSession == null) {
                this.rustopt$diffSession = Ae2StorageOffloader.createSession();
            }

            this.rustopt$diffSession.diffAndNotify(
                    this.cachedAvailableStacks,
                    this.interests,
                    this.interestManager,
                    this::postWatcherUpdate
            );
        } finally {
            this.inventoryRefreshStats.add(System.nanoTime() - startTime);
        }

        ci.cancel();
    }
}

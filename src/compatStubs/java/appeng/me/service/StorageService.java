package appeng.me.service;

import appeng.api.networking.storage.IStorageWatcherNode;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.me.helpers.InterestManager;
import appeng.me.helpers.StackWatcher;
import appeng.me.storage.NetworkStorage;
import com.google.common.collect.SetMultimap;
import com.google.common.math.StatsAccumulator;
import it.unimi.dsi.fastutil.objects.Object2LongMap;

public class StorageService {
    private SetMultimap<AEKey, StackWatcher<IStorageWatcherNode>> interests;
    private InterestManager<StackWatcher<IStorageWatcherNode>> interestManager;
    private NetworkStorage storage;
    private KeyCounter cachedAvailableStacks;
    private Object2LongMap<AEKey> cachedAvailableAmounts;
    private boolean cachedStacksNeedUpdate;
    private StatsAccumulator inventoryRefreshStats;

    public void onServerEndTick() {}
    private void updateCachedStacks() {}
    private void postWatcherUpdate(AEKey key, long amount) {}
}

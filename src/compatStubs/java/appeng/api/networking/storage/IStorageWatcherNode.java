package appeng.api.networking.storage;

import appeng.api.stacks.AEKey;

public interface IStorageWatcherNode {
    void onStackChange(AEKey what, long amount);
}

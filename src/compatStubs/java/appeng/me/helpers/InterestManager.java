package appeng.me.helpers;

import appeng.api.stacks.AEKey;

import java.util.Collection;
import java.util.Collections;

public class InterestManager<T> {
    public boolean isEmpty() { return true; }
    public Collection<T> get(AEKey key) { return Collections.emptyList(); }
    public Collection<T> getAllStacksWatchers() { return Collections.emptyList(); }
}

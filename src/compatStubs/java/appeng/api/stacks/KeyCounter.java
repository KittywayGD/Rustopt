package appeng.api.stacks;

import it.unimi.dsi.fastutil.objects.Object2LongMap;

import java.util.Collections;
import java.util.Iterator;

public final class KeyCounter implements Iterable<Object2LongMap.Entry<AEKey>> {
    public void clear() {}
    public void removeEmptySubmaps() {}
    public long get(AEKey key) { return 0L; }
    public int size() { return 0; }

    @Override
    public Iterator<Object2LongMap.Entry<AEKey>> iterator() {
        return Collections.emptyIterator();
    }
}

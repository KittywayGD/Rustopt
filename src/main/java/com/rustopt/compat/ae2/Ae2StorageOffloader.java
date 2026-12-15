package com.rustopt.compat.ae2;

import appeng.api.networking.storage.IStorageWatcherNode;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.me.helpers.InterestManager;
import appeng.me.helpers.StackWatcher;
import com.google.common.collect.SetMultimap;
import com.rustopt.RustOptConfig;
import com.rustopt.RustOptMod;
import com.rustopt.nativebridge.AlignedNativeBuffer;
import com.rustopt.nativebridge.NativeBridge;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.ObjLongConsumer;

/**
 * Optional Rust-accelerated storage diff engine for Applied Energistics 2 ({@code ae2}).
 *
 * <p>Replaces the 3 full {@code O(N)} HashMap diff + clear + rebuild passes inside
 * {@code StorageService#updateCachedStacks()} with two zero-desync fast paths:
 * <ol>
 *   <li><b>Watched-Key Fast Path ({@code O(W)}):</b> when no {@code allStacksWatchers} are active,
 *       only diffs the specific keys in {@code interests.keySet()} (e.g. Level Emitters, Storage
 *       Monitors) instead of hashing and rebuilding tens of thousands of unwatched ME entries.</li>
 *   <li><b>Rust SIMD + Rayon Full Diff:</b> when global {@code allStacksWatchers} are active,
 *       maintains 64-byte-aligned off-heap {@code prevAmounts} / {@code currAmounts} buffers and
 *       invokes {@link NativeBridge#diffStorageAmounts} to detect all additions, modifications,
 *       and removals in a single vectorized sweep while pre-zeroing {@code curr} for the next tick.</li>
 * </ol>
 */
public final class Ae2StorageOffloader {
    private static final int INITIAL_KEY_CAPACITY = 1024;
    private static final int METRICS_WINDOW = 100;

    // Weak set of live per-grid sessions so all off-heap buffers are released cleanly on server stop.
    private static final Set<DiffSession> LIVE_SESSIONS =
            Collections.newSetFromMap(new WeakHashMap<>());

    // Rolling performance telemetry for /rustopt stats
    private static final long[] diffNsRing = new long[METRICS_WINDOW];
    private static final long[] rustNsRing = new long[METRICS_WINDOW];
    private static int ringIdx = 0;
    private static int ringCount = 0;
    private static int lastTrackedKeys = 0;
    private static int lastWatchedKeys = 0;
    private static int lastChangedKeys = 0;
    private static long watchedFastPathTicks = 0L;
    private static long rustFullDiffTicks = 0L;
    private static long throttledRefreshTicks = 0L;

    private Ae2StorageOffloader() {
    }

    public static boolean isActive() {
        return RustOptConfig.isAe2AccelActive();
    }

    public static int getRefreshIntervalTicks() {
        return RustOptConfig.AE2_CACHE_REFRESH_INTERVAL.get();
    }

    public static void recordThrottledRefresh() {
        throttledRefreshTicks++;
    }

    public static DiffSession createSession() {
        DiffSession session = new DiffSession();
        synchronized (LIVE_SESSIONS) {
            LIVE_SESSIONS.add(session);
        }
        return session;
    }

    public static void releaseAll() {
        synchronized (LIVE_SESSIONS) {
            for (DiffSession session : LIVE_SESSIONS) {
                if (session != null) {
                    session.release();
                }
            }
            LIVE_SESSIONS.clear();
        }
    }

    public static void resetMetrics() {
        Arrays.fill(diffNsRing, 0L);
        Arrays.fill(rustNsRing, 0L);
        ringIdx = 0;
        ringCount = 0;
        lastTrackedKeys = 0;
        lastWatchedKeys = 0;
        lastChangedKeys = 0;
        watchedFastPathTicks = 0L;
        rustFullDiffTicks = 0L;
        throttledRefreshTicks = 0L;
    }

    public static Ae2Compat.TelemetrySnapshot getMetrics() {
        int grids;
        synchronized (LIVE_SESSIONS) {
            grids = LIVE_SESSIONS.size();
        }
        return new Ae2Compat.TelemetrySnapshot(
                averageMicros(diffNsRing, ringCount),
                averageMicros(rustNsRing, ringCount),
                lastTrackedKeys,
                lastWatchedKeys,
                lastChangedKeys,
                watchedFastPathTicks,
                rustFullDiffTicks,
                throttledRefreshTicks,
                grids
        );
    }

    private static void recordMetrics(long diffNs, long rustNs) {
        diffNsRing[ringIdx] = diffNs;
        rustNsRing[ringIdx] = rustNs;
        ringIdx = (ringIdx + 1) % METRICS_WINDOW;
        if (ringCount < METRICS_WINDOW) {
            ringCount++;
        }
    }

    private static double averageMicros(long[] ring, int count) {
        if (count == 0) {
            return 0.0;
        }
        long sum = 0L;
        for (int i = 0; i < count; i++) {
            sum += ring[i];
        }
        return (sum / (double) count) / 1_000.0;
    }

    /**
     * Per-{@code StorageService} diff state (one instance per ME grid / subnetwork).
     */
    public static final class DiffSession {
        private final Object2LongOpenHashMap<AEKey> watchedPrev = new Object2LongOpenHashMap<>(64);
        private boolean inFullDiffMode = false;
        private boolean hasEverRun = false;

        // Dense AEKey <-> int ID table for Rust SIMD full-diff mode
        private final Object2IntOpenHashMap<AEKey> keyToId = new Object2IntOpenHashMap<>(INITIAL_KEY_CAPACITY);
        private AEKey[] idToKey = new AEKey[INITIAL_KEY_CAPACITY];
        private int keyCount = 0;

        // 64-byte aligned off-heap buffers (lazily allocated only when full-diff mode activates)
        private AlignedNativeBuffer prevAmountsBuf;
        private AlignedNativeBuffer currAmountsBuf;
        private AlignedNativeBuffer outIdsBuf;
        private AlignedNativeBuffer outAmountsBuf;

        // Java fallback arrays when native library is unavailable
        private long[] fallbackPrev;
        private long[] fallbackCurr;

        DiffSession() {
            watchedPrev.defaultReturnValue(0L);
            keyToId.defaultReturnValue(-1);
        }

        /**
         * Runs the accelerated watcher diff pass after {@code cachedAvailableStacks} has been refreshed.
         */
        public void diffAndNotify(
                KeyCounter currentStacks,
                SetMultimap<AEKey, StackWatcher<IStorageWatcherNode>> interests,
                InterestManager<StackWatcher<IStorageWatcherNode>> interestManager,
                ObjLongConsumer<AEKey> postWatcherUpdate
        ) {
            final long startNs = System.nanoTime();
            final boolean hasAllWatchers = !interestManager.getAllStacksWatchers().isEmpty();

            if (!hasAllWatchers) {
                if (inFullDiffMode) {
                    transitionToWatchedOnly(currentStacks, interests);
                }
                int changed = runWatchedOnlyDiff(currentStacks, interests, postWatcherUpdate);
                hasEverRun = true;
                watchedFastPathTicks++;
                lastWatchedKeys = interests.keySet().size();
                lastTrackedKeys = Math.max(lastTrackedKeys, currentStacks.size());
                lastChangedKeys = changed;
                recordMetrics(System.nanoTime() - startNs, 0L);
                return;
            }

            // Global allStacksWatchers active: use Rust SIMD + Rayon off-heap diff.
            long rustNs = 0L;
            int changed;
            if (!inFullDiffMode) {
                // Transition tick: flush any watched-key deltas and seed dense prevAmounts baseline.
                changed = runWatchedOnlyDiff(currentStacks, interests, postWatcherUpdate);
                seedFullDiffBaseline(currentStacks);
                inFullDiffMode = true;
            } else if (RustOptMod.isNativeReady()) {
                long[] rustTimeOut = new long[1];
                changed = runRustFullDiff(currentStacks, postWatcherUpdate, rustTimeOut);
                rustNs = rustTimeOut[0];
            } else {
                changed = runJavaFullDiffFallback(currentStacks, postWatcherUpdate);
            }

            hasEverRun = true;
            rustFullDiffTicks++;
            lastTrackedKeys = keyCount;
            lastWatchedKeys = interests.keySet().size();
            lastChangedKeys = changed;
            recordMetrics(System.nanoTime() - startNs, rustNs);
        }

        /**
         * Called when RustOpt is toggled OFF so vanilla {@code StorageService#cachedAvailableAmounts}
         * is cleanly resynchronized before handing control back to vanilla AE2.
         */
        public void syncBackToVanillaIfNeeded(
                KeyCounter currentStacks,
                Object2LongMap<AEKey> vanillaAmounts
        ) {
            if (!hasEverRun) {
                return;
            }
            vanillaAmounts.clear();
            for (Object2LongMap.Entry<AEKey> entry : currentStacks) {
                vanillaAmounts.put(entry.getKey(), entry.getLongValue());
            }
            resetState();
        }

        private int runWatchedOnlyDiff(
                KeyCounter currentStacks,
                SetMultimap<AEKey, StackWatcher<IStorageWatcherNode>> interests,
                ObjLongConsumer<AEKey> postWatcherUpdate
        ) {
            Set<AEKey> watchedKeys = interests.keySet();
            int changed = 0;

            for (AEKey key : watchedKeys) {
                long newAmt = currentStacks.get(key);
                long oldAmt = watchedPrev.getLong(key);
                if (newAmt != oldAmt) {
                    if (newAmt == 0L) {
                        watchedPrev.removeLong(key);
                    } else {
                        watchedPrev.put(key, newAmt);
                    }
                    postWatcherUpdate.accept(key, newAmt);
                    changed++;
                }
            }

            // Prune entries that are no longer watched so the map stays O(W).
            if (watchedPrev.size() > watchedKeys.size()) {
                watchedPrev.keySet().removeIf(k -> !watchedKeys.contains(k));
            }
            return changed;
        }

        private void transitionToWatchedOnly(
                KeyCounter currentStacks,
                SetMultimap<AEKey, StackWatcher<IStorageWatcherNode>> interests
        ) {
            inFullDiffMode = false;
            watchedPrev.clear();
            for (AEKey key : interests.keySet()) {
                long amt = currentStacks.get(key);
                if (amt != 0L) {
                    watchedPrev.put(key, amt);
                }
            }
        }

        private void seedFullDiffBaseline(KeyCounter currentStacks) {
            if (RustOptMod.isNativeReady()) {
                int needed = Math.max(INITIAL_KEY_CAPACITY, Math.max(keyCount, currentStacks.size() + 64));
                ensureNativeBuffers(needed);

                // Zero prev and curr before seeding current snapshot.
                LongBuffer prev = prevAmountsBuf.longs();
                LongBuffer curr = currAmountsBuf.longs();
                for (int i = 0; i < keyCount; i++) {
                    prev.put(i, 0L);
                    curr.put(i, 0L);
                }

                for (Object2LongMap.Entry<AEKey> entry : currentStacks) {
                    int id = getOrAssignKeyId(entry.getKey());
                    ensureNativeBuffers(keyCount);
                    prevAmountsBuf.longs().put(id, entry.getLongValue());
                    currAmountsBuf.longs().put(id, 0L);
                }
            } else {
                int needed = Math.max(INITIAL_KEY_CAPACITY, Math.max(keyCount, currentStacks.size() + 64));
                ensureFallbackArrays(needed);
                Arrays.fill(fallbackPrev, 0, keyCount, 0L);
                Arrays.fill(fallbackCurr, 0, keyCount, 0L);
                for (Object2LongMap.Entry<AEKey> entry : currentStacks) {
                    int id = getOrAssignKeyId(entry.getKey());
                    ensureFallbackArrays(keyCount);
                    fallbackPrev[id] = entry.getLongValue();
                    fallbackCurr[id] = 0L;
                }
            }
        }

        private int runRustFullDiff(
                KeyCounter currentStacks,
                ObjLongConsumer<AEKey> postWatcherUpdate,
                long[] rustTimeOut
        ) {
            ensureNativeBuffers(Math.max(INITIAL_KEY_CAPACITY, keyCount));

            // Write current amounts into pre-zeroed off-heap `currAmountsBuf`.
            LongBuffer curr = currAmountsBuf.longs();
            for (Object2LongMap.Entry<AEKey> entry : currentStacks) {
                int id = getOrAssignKeyId(entry.getKey());
                if (id >= currAmountsBuf.getCapacity()) {
                    ensureNativeBuffers(keyCount);
                    curr = currAmountsBuf.longs();
                }
                curr.put(id, entry.getLongValue());
            }

            if (keyCount == 0) {
                return 0;
            }

            long t0 = System.nanoTime();
            int changedCount = NativeBridge.diffStorageAmounts(
                    keyCount,
                    outIdsBuf.getCapacity(),
                    prevAmountsBuf.getAddress(),
                    currAmountsBuf.getAddress(),
                    outIdsBuf.getAddress(),
                    outAmountsBuf.getAddress()
            );
            rustTimeOut[0] = System.nanoTime() - t0;

            if (changedCount < 0) {
                return 0;
            }

            IntBuffer ids = outIdsBuf.ints();
            LongBuffer amounts = outAmountsBuf.longs();
            for (int k = 0; k < changedCount; k++) {
                int id = ids.get(k);
                long newAmt = amounts.get(k);
                postWatcherUpdate.accept(idToKey[id], newAmt);
            }
            return changedCount;
        }

        private int runJavaFullDiffFallback(
                KeyCounter currentStacks,
                ObjLongConsumer<AEKey> postWatcherUpdate
        ) {
            ensureFallbackArrays(Math.max(INITIAL_KEY_CAPACITY, keyCount));
            for (Object2LongMap.Entry<AEKey> entry : currentStacks) {
                int id = getOrAssignKeyId(entry.getKey());
                if (id >= fallbackCurr.length) {
                    ensureFallbackArrays(keyCount);
                }
                fallbackCurr[id] = entry.getLongValue();
            }

            int changed = 0;
            for (int i = 0; i < keyCount; i++) {
                long p = fallbackPrev[i];
                long c = fallbackCurr[i];
                fallbackCurr[i] = 0L;
                if (p != c) {
                    fallbackPrev[i] = c;
                    postWatcherUpdate.accept(idToKey[i], c);
                    changed++;
                }
            }
            return changed;
        }

        private int getOrAssignKeyId(AEKey key) {
            int existing = keyToId.getInt(key);
            if (existing >= 0) {
                return existing;
            }
            int id = keyCount++;
            if (id >= idToKey.length) {
                idToKey = Arrays.copyOf(idToKey, idToKey.length * 2);
            }
            idToKey[id] = key;
            keyToId.put(key, id);
            return id;
        }

        private void ensureNativeBuffers(int required) {
            if (prevAmountsBuf == null) {
                int cap = Math.max(INITIAL_KEY_CAPACITY, Integer.highestOneBit(Math.max(1, required - 1)) << 1);
                prevAmountsBuf = AlignedNativeBuffer.ofLongs(cap);
                currAmountsBuf = AlignedNativeBuffer.ofLongs(cap);
                outIdsBuf = AlignedNativeBuffer.ofInts(cap);
                outAmountsBuf = AlignedNativeBuffer.ofLongs(cap);
            } else if (required > prevAmountsBuf.getCapacity()) {
                prevAmountsBuf.ensureCapacityPreserving(required);
                currAmountsBuf.ensureCapacityPreserving(required);
                outIdsBuf.ensureCapacity(required);
                outAmountsBuf.ensureCapacity(required);
            }
        }

        private void ensureFallbackArrays(int required) {
            if (fallbackPrev == null) {
                int cap = Math.max(INITIAL_KEY_CAPACITY, required);
                fallbackPrev = new long[cap];
                fallbackCurr = new long[cap];
            } else if (required > fallbackPrev.length) {
                int cap = fallbackPrev.length;
                while (cap < required) {
                    cap *= 2;
                }
                fallbackPrev = Arrays.copyOf(fallbackPrev, cap);
                fallbackCurr = Arrays.copyOf(fallbackCurr, cap);
            }
        }

        private void resetState() {
            inFullDiffMode = false;
            hasEverRun = false;
            watchedPrev.clear();
            keyToId.clear();
            Arrays.fill(idToKey, 0, keyCount, null);
            keyCount = 0;
        }

        void release() {
            resetState();
            releaseBuffer(prevAmountsBuf); prevAmountsBuf = null;
            releaseBuffer(currAmountsBuf); currAmountsBuf = null;
            releaseBuffer(outIdsBuf); outIdsBuf = null;
            releaseBuffer(outAmountsBuf); outAmountsBuf = null;
            fallbackPrev = null;
            fallbackCurr = null;
        }

        private static void releaseBuffer(AlignedNativeBuffer buf) {
            if (buf != null) {
                buf.release();
            }
        }
    }
}

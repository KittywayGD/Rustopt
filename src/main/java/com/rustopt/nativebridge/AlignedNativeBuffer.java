package com.rustopt.nativebridge;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;

/**
 * Off-heap {@link ByteBuffer#allocateDirect(int)} wrapper manually aligned to 64 bytes
 * (cache line / AVX-512 SIMD boundary) with zero-copy native address caching.
 *
 * <p>Key memory safety guarantees:
 * <ul>
 *   <li>Holds a strong reference to {@link #rawStorage} for its entire lifetime so the JDK
 *       {@code Cleaner} cannot reclaim off-heap RAM while Rust dereferences {@link #alignedAddress}.</li>
 *   <li>Calls {@link NativeBridge#getDirectBufferAddress(ByteBuffer)} strictly once per allocation
 *       or dynamic resize — never per tick.</li>
 *   <li>Uses {@link ByteOrder#nativeOrder()} so typed views match Rust's native endianness.</li>
 * </ul>
 */
public final class AlignedNativeBuffer {
    public static final int ALIGNMENT_BYTES = 64;

    private final int elementSizeBytes;

    // Strong reference preventing the JDK DirectByteBuffer Cleaner from freeing native memory.
    @SuppressWarnings("FieldCanBeLocal")
    private ByteBuffer rawStorage;
    private ByteBuffer alignedSlice;
    private DoubleBuffer doubleView;
    private FloatBuffer floatView;
    private IntBuffer intView;
    private LongBuffer longView;
    private final boolean isLongType;

    private long alignedAddress;
    private int elementCapacity;

    private AlignedNativeBuffer(int initialElements, int elementSizeBytes, boolean isLongType) {
        if (initialElements <= 0) {
            throw new IllegalArgumentException("initialElements must be positive");
        }
        this.elementSizeBytes = elementSizeBytes;
        this.isLongType = isLongType;
        allocate(initialElements, false);
    }

    public static AlignedNativeBuffer ofDoubles(int initialElements) {
        return new AlignedNativeBuffer(initialElements, Double.BYTES, false);
    }

    public static AlignedNativeBuffer ofFloats(int initialElements) {
        return new AlignedNativeBuffer(initialElements, Float.BYTES, false);
    }

    public static AlignedNativeBuffer ofInts(int initialElements) {
        return new AlignedNativeBuffer(initialElements, Integer.BYTES, false);
    }

    public static AlignedNativeBuffer ofLongs(int initialElements) {
        return new AlignedNativeBuffer(initialElements, Long.BYTES, true);
    }

    /**
     * Ensures this off-heap buffer can store at least {@code requiredElements}.
     * Must only be called on the main server thread outside of an active Rust compute call.
     */
    public void ensureCapacity(int requiredElements) {
        ensureCapacityInternal(requiredElements, false);
    }

    /**
     * Same as {@link #ensureCapacity(int)}, preserving existing contents when resizing.
     */
    public void ensureCapacityPreserving(int requiredElements) {
        ensureCapacityInternal(requiredElements, true);
    }

    private void ensureCapacityInternal(int requiredElements, boolean preserveContents) {
        if (requiredElements <= elementCapacity) {
            return;
        }
        int newCapacity = elementCapacity;
        while (newCapacity < requiredElements) {
            newCapacity = Math.multiplyExact(newCapacity, 2);
        }
        allocate(newCapacity, preserveContents);
    }

    private void allocate(int newElementCapacity, boolean preserveContents) {
        int byteCapacity = Math.multiplyExact(newElementCapacity, elementSizeBytes);
        // Over-allocate by ALIGNMENT_BYTES so we can always carve out a 64-byte aligned slice.
        ByteBuffer raw = ByteBuffer.allocateDirect(Math.addExact(byteCapacity, ALIGNMENT_BYTES));

        long rawAddr = NativeBridge.getDirectBufferAddress(raw);
        if (rawAddr <= 0L) {
            throw new IllegalStateException(
                    "NativeBridge.getDirectBufferAddress returned invalid address: " + rawAddr);
        }

        int misalignment = (int) (rawAddr & (ALIGNMENT_BYTES - 1L));
        int padding = (misalignment == 0) ? 0 : (ALIGNMENT_BYTES - misalignment);
        long aligned = rawAddr + padding;

        if ((aligned & (ALIGNMENT_BYTES - 1L)) != 0L) {
            throw new IllegalStateException("Computed native address is not 64-byte aligned: " + aligned);
        }

        ByteBuffer dup = raw.duplicate();
        dup.position(padding);
        dup.limit(padding + byteCapacity);
        ByteBuffer slice = dup.slice().order(ByteOrder.nativeOrder());

        if (preserveContents && this.alignedSlice != null) {
            ByteBuffer oldRead = this.alignedSlice.duplicate();
            oldRead.position(0).limit(oldRead.capacity());
            ByteBuffer newWrite = slice.duplicate();
            newWrite.position(0);
            newWrite.put(oldRead);
        }

        this.rawStorage = raw;
        this.alignedSlice = slice;
        this.doubleView = (!isLongType && elementSizeBytes == Double.BYTES) ? slice.asDoubleBuffer() : null;
        this.floatView = (elementSizeBytes == Float.BYTES) ? slice.asFloatBuffer() : null;
        this.intView = (elementSizeBytes == Integer.BYTES) ? slice.asIntBuffer() : null;
        this.longView = (isLongType && elementSizeBytes == Long.BYTES) ? slice.asLongBuffer() : null;
        this.alignedAddress = aligned;
        this.elementCapacity = newElementCapacity;
    }

    /**
     * @return the cached 64-byte aligned native memory pointer for JNI calls
     */
    public long getAddress() {
        return alignedAddress;
    }

    public int getCapacity() {
        return elementCapacity;
    }

    public DoubleBuffer doubles() {
        if (doubleView == null) {
            throw new IllegalStateException("Buffer is not a double buffer");
        }
        return doubleView;
    }

    public FloatBuffer floats() {
        if (floatView == null) {
            throw new IllegalStateException("Buffer is not a float buffer");
        }
        return floatView;
    }

    public IntBuffer ints() {
        if (intView == null) {
            throw new IllegalStateException("Buffer is not an int buffer");
        }
        return intView;
    }

    public LongBuffer longs() {
        if (longView == null) {
            throw new IllegalStateException("Buffer is not a long buffer");
        }
        return longView;
    }

    public ByteBuffer rawStorage() {
        return rawStorage;
    }

    public ByteBuffer alignedSlice() {
        return alignedSlice;
    }

    /**
     * Drops strong references so the JVM Cleaner can reclaim off-heap memory on shutdown.
     */
    public void release() {
        this.alignedAddress = 0L;
        this.elementCapacity = 0;
        this.doubleView = null;
        this.floatView = null;
        this.intView = null;
        this.longView = null;
        this.alignedSlice = null;
        this.rawStorage = null;
    }
}

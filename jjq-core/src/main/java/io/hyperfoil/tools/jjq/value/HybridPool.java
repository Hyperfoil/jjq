package io.hyperfoil.tools.jjq.value;

import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Virtual-thread-safe hybrid object pool modeled on Vert.x / Jackson's
 * {@code HybridJacksonPool}:
 * <ul>
 *   <li><b>Platform threads</b> ({@code !Thread.currentThread().isVirtual()}):
 *       fast {@link ThreadLocal} storage with zero atomics and zero contention.</li>
 *   <li><b>Virtual threads</b> ({@code Thread.currentThread().isVirtual()}):
 *       cache-line-padded striped lock-free Treiber stack
 *       ({@link AtomicReferenceArray}) indexed by a hashed thread-id probe,
 *       bounded per stripe so bursty virtual-thread traffic never retains
 *       unbounded heap.</li>
 * </ul>
 *
 * <p>Callers must pair {@link #acquire()} with {@link #release(Object)} (or
 * {@link #acquireExclusive()} with {@link #releaseExclusive(Object)};
 * oversized buffers failing {@code retainable} are discarded automatically).
 * Platform threads
 * retain one instance per thread until replaced; virtual threads pop an
 * exclusive instance from their stripe and push it back on release (fresh
 * {@code Node} per push avoids ABA).</p>
 *
 * @param <T> pooled buffer/workspace type
 */
public final class HybridPool<T> {

    /** 16 references * 4B compressed oops = 64B cache-line stride between stripes. */
    private static final int CACHE_LINE_SHIFT = 4;

    /** Default per-stripe depth cap so pooled memory stays bounded after VT bursts. */
    private static final int DEFAULT_MAX_PER_STRIPE = 4;

    private final ThreadLocal<T> platformLocal;
    private final Supplier<T> factory;
    private final Predicate<T> retainable;
    private final int maxPerStripe;

    /** Lazily initialized on first virtual-thread access so platform-only apps pay zero memory. */
    private volatile StripedStack<T> virtualPool;

    /**
     * Create a hybrid pool.
     *
     * @param factory    creates a new instance when a thread/stripe is empty
     * @param retainable returns {@code true} if an instance may be kept in the pool
     *                   after use ({@code false} discards oversized buffers)
     */
    public HybridPool(Supplier<T> factory, Predicate<T> retainable) {
        this(factory, retainable, DEFAULT_MAX_PER_STRIPE);
    }

    /**
     * Create a hybrid pool with an explicit per-stripe depth cap for virtual threads.
     *
     * @param factory      creates a new instance when a thread/stripe is empty
     * @param retainable   returns {@code true} if an instance may be kept in the pool
     * @param maxPerStripe maximum buffered instances per stripe on virtual threads
     */
    public HybridPool(Supplier<T> factory, Predicate<T> retainable, int maxPerStripe) {
        this.factory = factory;
        this.retainable = retainable;
        this.maxPerStripe = maxPerStripe;
        this.platformLocal = ThreadLocal.withInitial(factory);
    }

    /**
     * Acquire an instance for the current thread.
     * On platform threads returns the thread-local instance; on virtual
     * threads pops an exclusive instance from the current stripe (or creates
     * a fresh one if the stripe is empty).
     */
    public T acquire() {
        if (Thread.currentThread().isVirtual()) {
            return virtualPool().pop(factory);
        }
        return platformLocal.get();
    }

    /**
     * Acquire an exclusive instance even for reentrant callers (like
     * {@code CharOutput} / {@code LegacyJsonOutput}): pops from the
     * platform {@code ThreadLocal} (clearing it while in use) or from the
     * virtual-thread striped stack.
     */
    public T acquireExclusive() {
        if (Thread.currentThread().isVirtual()) {
            return virtualPool().pop(factory);
        }
        T value = platformLocal.get();
        if (value == null) {
            return factory.get();
        }
        platformLocal.set(null);
        return value;
    }

    /**
     * Release an instance acquired via {@link #acquire()}.
     * Oversized instances (failing {@code retainable}) are discarded: on
     * platform threads the thread-local is reset to a fresh instance, and on
     * virtual threads the buffer is simply not pushed back.
     */
    public void release(T value) {
        if (value == null) {
            return;
        }
        if (Thread.currentThread().isVirtual()) {
            if (retainable.test(value)) {
                virtualPool().push(value, maxPerStripe);
            }
            return;
        }
        if (!retainable.test(value)) {
            platformLocal.set(factory.get());
        }
    }

    /**
     * Release an instance acquired via {@link #acquireExclusive()}.
     */
    public void releaseExclusive(T value) {
        if (value == null || !retainable.test(value)) {
            return;
        }
        if (Thread.currentThread().isVirtual()) {
            virtualPool().push(value, maxPerStripe);
        } else {
            platformLocal.set(value);
        }
    }

    /** Current number of buffered instances in the virtual-thread pool (for tests/metrics). */
    int virtualPoolSize() {
        StripedStack<T> vp = virtualPool;
        return vp == null ? 0 : vp.size();
    }

    private StripedStack<T> virtualPool() {
        StripedStack<T> vp = virtualPool;
        if (vp == null) {
            vp = initVirtualPool();
        }
        return vp;
    }

    private synchronized StripedStack<T> initVirtualPool() {
        StripedStack<T> vp = virtualPool;
        if (vp == null) {
            int stripes = roundToPowerOfTwo(Math.max(2, Runtime.getRuntime().availableProcessors() * 2));
            vp = new StripedStack<>(stripes);
            virtualPool = vp;
        }
        return vp;
    }

    private static int roundToPowerOfTwo(int value) {
        if (value <= 1) return 1;
        return 1 << (32 - Integer.numberOfLeadingZeros(value - 1));
    }

    /** Cache-line-padded striped lock-free Treiber stack for virtual threads. */
    private static final class StripedStack<T> {
        private final AtomicReferenceArray<Node<T>> tops;
        private final int stripeMask;
        private final int stripeCount;

        StripedStack(int stripeCount) {
            this.stripeCount = stripeCount;
            this.tops = new AtomicReferenceArray<>(stripeCount << CACHE_LINE_SHIFT);
            this.stripeMask = (stripeCount - 1) << CACHE_LINE_SHIFT;
        }

        private int stripeIndex() {
            // Mix threadId bits (virtual threads allocate sequential IDs)
            // and shift onto the cache-line-padded stride.
            long id = Thread.currentThread().threadId();
            int h = (int) (id ^ (id >>> 32));
            h ^= (h << 13);
            h ^= (h >>> 17);
            h ^= (h << 5);
            return (h << CACHE_LINE_SHIFT) & stripeMask;
        }

        T pop(Supplier<T> factory) {
            int idx = stripeIndex();
            while (true) {
                Node<T> head = tops.get(idx);
                if (head == null) {
                    return factory.get();
                }
                if (tops.compareAndSet(idx, head, head.next)) {
                    head.next = null; // avoid GC nepotism
                    return head.value;
                }
            }
        }

        void push(T value, int maxPerStripe) {
            int idx = stripeIndex();
            Node<T> node = null;
            for (int attempts = 0; attempts < 4; attempts++) {
                Node<T> head = tops.get(idx);
                int level = (head == null) ? 1 : head.level + 1;
                if (level > maxPerStripe) {
                    return; // stripe full — drop cleanly
                }
                if (node == null) {
                    node = new Node<>(value, head, level);
                } else {
                    node.next = head;
                    node.level = level;
                }
                if (tops.compareAndSet(idx, head, node)) {
                    return;
                }
            }
            // High contention after 4 retries: drop cleanly instead of spinning.
        }

        int size() {
            int total = 0;
            for (int s = 0; s < stripeCount; s++) {
                Node<T> n = tops.get(s << CACHE_LINE_SHIFT);
                while (n != null) {
                    total++;
                    n = n.next;
                }
            }
            return total;
        }
    }

    private static final class Node<T> {
        final T value;
        Node<T> next;
        int level;

        Node(T value, Node<T> next, int level) {
            this.value = value;
            this.next = next;
            this.level = level;
        }
    }
}

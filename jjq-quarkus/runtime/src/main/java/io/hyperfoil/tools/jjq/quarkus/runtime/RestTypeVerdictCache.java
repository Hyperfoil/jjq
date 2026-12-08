package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.reflect.Type;

/**
 * Contention-free verdict cache for parameterized REST types (issue #271):
 * replaces the per-provider 1-slot {@code volatile Last*} record plus
 * {@code ClassValue<ConcurrentHashMap<Type, ...>>} pair.
 *
 * <p>Quarkus REST resolves each endpoint's declared generic type once and
 * passes the same {@link Type} singleton on every request, so a flat
 * per-raw-class table keyed by <b>identity</b> makes the steady-state
 * lookup zero-allocation, zero-{@code volatile}-write, and
 * zero-{@code hashCode}. Under multi-endpoint load the old design
 * ping-ponged the shared 1-slot across event loops — every miss re-hashed
 * the recursive {@code ParameterizedType} structure, allocated a fresh
 * {@code Last*} record, and wrote the shared field.</p>
 *
 * <p>Lookup order: identity scan (hot), then {@code equals()} scan
 * (equal-but-distinct instances, matching {@code ConcurrentHashMap.get}
 * semantics without adding duplicates), then compute and copy-on-write
 * append under the table lock. Tables are tiny (distinct generic types
 * per raw class = distinct endpoint signatures, typically single digits)
 * and bounded by {@link #MAX_ENTRIES}; beyond the cap the verdict is
 * recomputed per call rather than growing unboundedly under dynamic
 * types.</p>
 *
 * <p>Reads are lock-free: the {@code keys}/{@code values} arrays are
 * published via volatile references and always replaced wholesale, so a
 * reader sees either the old or the new complete pair.</p>
 */
abstract class RestTypeVerdictCache {

    /** Distinct generic types cached per raw class; beyond this, recompute. */
    private static final int MAX_ENTRIES = 64;

    /**
     * Immutable table snapshot: one volatile load serves a hit, and the
     * keys/values pair can never be observed torn (no split-field write
     * ordering to preserve).
     */
    private record Snapshot(Type[] keys, int[] values) {}

    private static final Snapshot EMPTY = new Snapshot(new Type[0], new int[0]);

    /**
     * 1-slot memo for the single-endpoint steady state: one volatile read
     * serves the hit. Written only on table insertions (once per distinct
     * type, and never past the entry cap), never on table hits —
     * multi-endpoint alternation and uncapped lookups never touch it, so
     * no cross-core ping-pong.
     */
    private record Slot(Class<?> type, Type genericType, int verdict) {}
    private volatile Slot last;

    /** Flat per-raw-class table: identity-keyed (Type[], int[]) pairs. */
    private static final class Table {
        volatile Snapshot snapshot = EMPTY;

        /**
         * Insert an entry unless an equal one exists or the cap is reached.
         *
         * @return true when the entry was inserted (the caller may memo it)
         */
        synchronized boolean add(Type genericType, int verdict) {
            Snapshot snap = snapshot;
            Type[] ks = snap.keys();
            // Re-check under the lock: another thread may have added an
            // equal (or identical) entry while we computed.
            for (int i = 0; i < ks.length; i++) {
                if (ks[i] == genericType || ks[i].equals(genericType)) {
                    return false;
                }
            }
            if (ks.length >= MAX_ENTRIES) {
                return false; // bounded: recompute per call instead of growing
            }
            Type[] newKeys = new Type[ks.length + 1];
            int[] newValues = new int[ks.length + 1];
            System.arraycopy(ks, 0, newKeys, 0, ks.length);
            System.arraycopy(snap.values(), 0, newValues, 0, ks.length);
            newKeys[ks.length] = genericType;
            newValues[ks.length] = verdict;
            snapshot = new Snapshot(newKeys, newValues); // single atomic publication
            return true;
        }
    }

    private final ClassValue<Table> tables = new ClassValue<>() {
        @Override
        protected Table computeValue(Class<?> type) {
            return new Table();
        }
    };

    /** Compute the verdict for a first-seen generic type (cold path). */
    protected abstract int compute(Class<?> type, Type genericType);

    /**
     * Cached verdict for a parameterized type under the given raw class.
     *
     * @param type        the raw runtime class (table selector)
     * @param genericType the declared generic type (identity-keyed)
     * @return the cached or computed verdict
     */
    final int get(Class<?> type, Type genericType) {
        // 1-slot memo: single-endpoint steady state (one volatile read).
        Slot slot = last;
        if (slot != null && slot.type() == type && slot.genericType() == genericType) {
            return slot.verdict();
        }
        Table table = tables.get(type);
        Snapshot snap = table.snapshot; // one volatile load per lookup
        // Identity scan: Quarkus passes constant Type singletons per endpoint.
        Type[] ks = snap.keys();
        for (int i = 0; i < ks.length; i++) {
            if (ks[i] == genericType) {
                return snap.values()[i];
            }
        }
        // equals() scan: equal-but-distinct instances bind to the first
        // equal entry (ConcurrentHashMap.get semantics, no duplicate adds).
        for (int i = 0; i < ks.length; i++) {
            if (ks[i].equals(genericType)) {
                return snap.values()[i];
            }
        }
        int verdict = compute(type, genericType);
        // Memo only real insertions: past the entry cap (or on a lost
        // race), recompute silently — never write the shared slot.
        if (table.add(genericType, verdict)) {
            last = new Slot(type, genericType, verdict);
        }
        return verdict;
    }

    /** Number of cached entries for a raw class (test hook). */
    final int entryCount(Class<?> type) {
        return tables.get(type).snapshot.keys().length;
    }
}

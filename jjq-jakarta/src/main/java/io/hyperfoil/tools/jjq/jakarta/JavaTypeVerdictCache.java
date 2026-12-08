package io.hyperfoil.tools.jjq.jakarta;

import org.hibernate.type.descriptor.java.JavaType;

/**
 * Contention-free verdict cache for Hibernate {@link JavaType} descriptors
 * (issue #273): {@link JqValueFormatMapper} consults the collection-binding
 * verdict on every JSON-column read and write, and Hibernate passes the same
 * {@code JavaType} instance per column binding, so a flat identity-keyed
 * table makes the steady-state lookup zero-allocation,
 * zero-{@code volatile}-write, and zero-{@code hashCode} — no
 * {@code ParameterizedType} walk, no {@code getActualTypeArguments()} clone,
 * and no per-access {@code Type} construction for descriptors that build
 * their generic type on each {@code getJavaType()} call.
 *
 * <p>Mirrors the REST verdict cache design (issue #271): a 1-slot memo
 * serves the single-column steady state with one volatile read and is
 * written only on table insertions, so multi-column alternation never
 * ping-pongs a shared field across threads; a flat copy-on-write table
 * serves alternation without volatile writes; and {@link #MAX_ENTRIES}
 * bounds growth under dynamic descriptors (beyond the cap the verdict is
 * recomputed per call instead of cached). Reads are lock-free: the
 * keys/values pair is published as one immutable snapshot, so a reader sees
 * either the old or the new complete pair.</p>
 *
 * <p>Instance-scoped (one cache per {@code JqValueFormatMapper}, matching
 * the #271 REST verdict caches on the {@code @Singleton} providers): the
 * table holds strong identity references without eviction, so it must die
 * with its mapper instead of surviving {@code SessionFactory} restarts —
 * each new factory's fresh descriptors would otherwise fill the cap and
 * pin the old ones. The verdict itself is a pure reflection of the
 * descriptor's generic type structure, which is fixed per descriptor:
 * {@code getJavaType()} may return a fresh instance per call but always
 * describes the same type.</p>
 */
final class JavaTypeVerdictCache {

    /** Distinct JavaType descriptors cached; beyond this, recompute. */
    private static final int MAX_ENTRIES = 64;

    /**
     * Immutable table snapshot: one volatile load serves a hit, and the
     * keys/values pair can never be observed torn.
     */
    private record Snapshot(JavaType<?>[] keys, boolean[] values) {}

    private static final Snapshot EMPTY = new Snapshot(new JavaType<?>[0], new boolean[0]);

    /**
     * 1-slot memo for the single-column steady state: one volatile read
     * serves the hit. Written only on table insertions (once per distinct
     * descriptor, and never past the entry cap), never on table hits —
     * multi-column alternation and uncapped lookups never touch it, so no
     * cross-core ping-pong.
     */
    private record Slot(JavaType<?> javaType, boolean verdict) {}
    private volatile Slot last;

    private volatile Snapshot snapshot = EMPTY;

    /** Compute the verdict for a first-seen descriptor (cold path). */
    private static boolean compute(JavaType<?> javaType) {
        return CollectionSupport.bindsThroughMapper(javaType.getJavaType());
    }

    /**
     * Insert an entry unless the cap is reached.
     *
     * @return true when the entry was inserted (the caller may memo it)
     */
    private synchronized boolean add(JavaType<?> javaType, boolean verdict) {
        Snapshot snap = snapshot;
        JavaType<?>[] ks = snap.keys();
        // Re-check under the lock: another thread may have added the same
        // descriptor while we computed.
        for (int i = 0; i < ks.length; i++) {
            if (ks[i] == javaType) {
                return false;
            }
        }
        if (ks.length >= MAX_ENTRIES) {
            return false; // bounded: recompute per call instead of growing
        }
        JavaType<?>[] newKeys = new JavaType<?>[ks.length + 1];
        boolean[] newValues = new boolean[ks.length + 1];
        System.arraycopy(ks, 0, newKeys, 0, ks.length);
        System.arraycopy(snap.values(), 0, newValues, 0, ks.length);
        newKeys[ks.length] = javaType;
        newValues[ks.length] = verdict;
        snapshot = new Snapshot(newKeys, newValues); // single atomic publication
        return true;
    }

    /**
     * Cached collection-binding verdict for a column's Java type.
     *
     * @param javaType the Hibernate type descriptor passed by the ORM
     * @return true when values of this type bind through the mapper
     */
    boolean bindsThroughMapper(JavaType<?> javaType) {
        // 1-slot memo: single-column steady state (one volatile read).
        Slot slot = last;
        if (slot != null && slot.javaType() == javaType) {
            return slot.verdict();
        }
        Snapshot snap = snapshot; // one volatile load per lookup
        // Identity scan: Hibernate passes the same descriptor per column.
        JavaType<?>[] ks = snap.keys();
        for (int i = 0; i < ks.length; i++) {
            if (ks[i] == javaType) {
                return snap.values()[i];
            }
        }
        boolean verdict = compute(javaType);
        // Memo only real insertions: past the entry cap (or on a lost
        // race), recompute silently — never write the shared slot.
        if (add(javaType, verdict)) {
            last = new Slot(javaType, verdict);
        }
        return verdict;
    }

    /** Number of cached descriptors (test hook). */
    int entryCount() {
        return snapshot.keys().length;
    }
}

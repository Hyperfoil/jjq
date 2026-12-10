package io.hyperfoil.tools.jjq.mapper;

import java.util.ArrayDeque;

/**
 * Thread-local stack of "currently deserializing parents" for
 * {@code @JsonBackReference} auto-linking (issue #291). Only types with
 * {@code @JsonManagedReference} fields push; children with
 * {@code @JsonBackReference} fields walk the stack top-down for the first
 * type-compatible parent. Lazy ThreadLocal allocation (matching
 * {@link TypeBindings}): no ArrayDeque materializes until the first push.
 */
final class BackReferenceContext {

    // Lazy: null until the first push (review finding 4 — withInitial
    // allocates an empty deque on every thread that calls peek()).
    private static final ThreadLocal<ArrayDeque<Object>> STACK = new ThreadLocal<>();

    private BackReferenceContext() {}

    /** Push the enclosing instance while deserializing managed-ref fields. */
    static void push(Object parent) {
        var stack = STACK.get();
        if (stack == null) {
            stack = new ArrayDeque<>();
            STACK.set(stack);
        }
        stack.push(parent);
    }

    /** Pop after managed-ref field deserialization (finally block). */
    static void pop() {
        var stack = STACK.get();
        if (stack == null) return;
        if (!stack.isEmpty()) stack.pop();
        if (stack.isEmpty()) STACK.remove();
    }

    /**
     * The nearest type-compatible parent, or null for top-level
     * deserialization. Walks top-down (issue #291 review): multiple
     * stack levels find the nearest ancestor of the requested type,
     * so non-compat wrappers are transparent.
     */
    static Object findCompatible(Class<?> backRefType) {
        var stack = STACK.get();
        if (stack == null || stack.isEmpty()) return null;
        for (Object candidate : stack) {
            if (backRefType.isInstance(candidate)) {
                return candidate;
            }
        }
        return null;
    }
}

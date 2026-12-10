package io.hyperfoil.tools.jjq.mapper;

import java.util.ArrayDeque;

/**
 * Thread-local stack of "currently deserializing parents" for
 * {@code @JsonBackReference} auto-linking (issue #291): when a child type
 * with a back-reference field deserializes inside a parent's field list,
 * the back-reference is set to the nearest enclosing parent — the
 * top of the stack. Mirrors {@link TypeBindings}'s thread-local pattern.
 *
 * <p>Only POJOs participate: records are immutable and cannot receive a
 * field assignment after construction. The parent pushes itself before
 * deserializing its fields; the child peeks the top and assigns it to
 * any field resolved as a back-reference at mapping build time.</p>
 */
final class BackReferenceContext {

    private static final ThreadLocal<ArrayDeque<Object>> STACK =
            ThreadLocal.withInitial(ArrayDeque::new);

    private BackReferenceContext() {}

    /** Push the enclosing instance before deserializing its nested fields. */
    static Object push(Object parent) {
        STACK.get().push(parent);
        return parent;
    }

    /** Pop after field deserialization completes (finally block). */
    static void pop() {
        var stack = STACK.get();
        if (!stack.isEmpty()) stack.pop();
        if (stack.isEmpty()) STACK.remove();  // avoid thread-local leaks
    }

    /** The nearest enclosing parent, or null for top-level deserialization. */
    static Object peek() {
        var stack = STACK.get();
        return stack.isEmpty() ? null : stack.peek();
    }

    /** Clear any orphaned state (paranoia: leak detection in tests). */
    static void clear() {
        STACK.remove();
    }
}

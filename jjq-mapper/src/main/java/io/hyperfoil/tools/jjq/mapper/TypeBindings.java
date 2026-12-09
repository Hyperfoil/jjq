package io.hyperfoil.tools.jjq.mapper;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.HashMap;
import java.util.Map;

/**
 * Per-binding type-variable resolution for generic bean types (issue #283).
 * A parameterized target ({@code Page<Order>} via {@code TypeToken}) binds
 * the owner class's {@link TypeVariable}s to its actual arguments; field
 * bindings inside the bean then substitute variables ({@code List<T>} with
 * {@code T=Order} becomes {@code List<Order>}) instead of erasing them to
 * {@code Object}.
 *
 * <p>The mapping structure (fields, kinds, raw classes) stays cached per
 * raw {@code Class} — only the variable resolution varies per call, so it
 * rides a {@code ThreadLocal} context exactly like {@link IdentityScope}:
 * pushed when a parameterized target enters bean binding, restored when it
 * leaves, never leaking across calls or threads. Substitution is
 * transitive through type arguments: a field resolving to another
 * parameterized type ({@code ApiResponse<Page<Order>>}'s {@code T}) re-enters
 * binding with its own variables, so no parent chain is needed.</p>
 *
 * <p>Beans bound through their raw class (no parameterized target) observe
 * no active bindings and keep today's erasure behavior — the documented
 * leniency for raw-type usage, matching Jackson.</p>
 */
final class TypeBindings {

    private static final ThreadLocal<TypeBindings> CURRENT = new ThreadLocal<>();

    private final Map<TypeVariable<?>, Type> bindings;

    private TypeBindings(Map<TypeVariable<?>, Type> bindings) {
        this.bindings = bindings;
    }

    /**
     * Push bindings for a parameterized owner ({@code Page<Order>} binds
     * {@code Page}'s variables), returning the previous context for
     * {@link #restore} in a {@code finally}.
     */
    static TypeBindings enter(ParameterizedType owner) {
        TypeBindings previous = CURRENT.get();
        Class<?> raw = (Class<?>) owner.getRawType();
        TypeVariable<?>[] variables = raw.getTypeParameters();
        Type[] arguments = owner.getActualTypeArguments();
        Map<TypeVariable<?>, Type> map = new HashMap<>(variables.length * 2);
        for (int i = 0; i < Math.min(variables.length, arguments.length); i++) {
            map.put(variables[i], arguments[i]);
        }
        CURRENT.set(new TypeBindings(map));
        return previous;
    }

    /** Restore the previous context (the value {@link #enter} returned). */
    static void restore(TypeBindings previous) {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }

    /**
     * Substitute active type variables in the given type. Returns the same
     * instance when no bindings are active or the type carries no bound
     * variable — the zero-cost path for non-generic binds.
     */
    static Type resolveActive(Type type) {
        TypeBindings current = CURRENT.get();
        return current == null ? type : ResolvedParameterizedType.substitute(type, current.bindings);
    }
}

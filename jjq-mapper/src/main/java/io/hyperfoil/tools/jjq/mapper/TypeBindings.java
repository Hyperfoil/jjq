package io.hyperfoil.tools.jjq.mapper;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.HashMap;
import java.util.Map;

/**
 * Per-binding type-variable resolution for generic bean types (issue #283).
 * A parameterized target ({@code Page<Order>} via {@code TypeToken}) binds
 * the owner class's {@link TypeVariable}s to its actual arguments — and,
 * transitively, every generic superclass's variables through the chain
 * ({@code class Sub<T> extends Base<T>} bound as {@code Sub<Order>} binds
 * {@code Base}'s distinct {@code T} too; {@code class OrderPage extends
 * Base<Order>} binds it from the superclass declaration alone). Field
 * bindings inside the bean then substitute variables ({@code List<T>} with
 * {@code T=Order} becomes {@code List<Order>}) instead of erasing them to
 * {@code Object}.
 *
 * <p>The mapping structure (fields, kinds, raw classes) stays cached per
 * raw {@code Class} — only the variable resolution varies per call, so it
 * rides a {@code ThreadLocal} context exactly like {@link IdentityScope}:
 * pushed when a parameterized (or generically-derived) target enters bean
 * binding, restored when it leaves, never leaking across calls or threads.
 * Substitution is transitive through type arguments: a field resolving to
 * another parameterized type ({@code ApiResponse<Page<Order>>}'s
 * {@code T}) re-enters binding with its own variables, so no parent chain
 * is needed.</p>
 *
 * <p>Beans bound through their raw class with no generic ancestry observe
 * no bindings and keep today's erasure behavior — the documented leniency
 * for raw-type usage, matching Jackson.</p>
 */
final class TypeBindings {

    private static final ThreadLocal<TypeBindings> CURRENT = new ThreadLocal<>();

    /** Token from {@link #enterFor}: nothing was bound, {@link #leave} is a no-op. */
    static final TypeBindings NONE = new TypeBindings(null);

    /** Token meaning "restore to no active bindings" (the context before a top-level enter). */
    private static final TypeBindings EMPTY = new TypeBindings(new HashMap<>());

    /**
     * Whether a class's superclass chain carries a parameterized step whose
     * raw type declares variables ({@code OrderPage extends Base<Order>}) —
     * cached per class so the hot Class-overload bind path pays one array
     * load for the overwhelmingly common no-generics case.
     */
    private static final java.lang.ClassValue<Boolean> GENERIC_SUPERCHAIN =
            new java.lang.ClassValue<>() {
                @Override
                protected Boolean computeValue(Class<?> type) {
                    for (Class<?> c = type; c != null && c != Object.class; ) {
                        Type superclass = c.getGenericSuperclass();
                        if (superclass instanceof ParameterizedType pt
                                && pt.getRawType() instanceof Class<?> raw
                                && raw.getTypeParameters().length > 0) {
                            return true;
                        }
                        if (!(superclass instanceof Class<?> cls)) {
                            break;
                        }
                        c = cls;
                    }
                    return false;
                }
            };

    /** Whether the class inherits generic type arguments through its superclass chain. */
    static boolean hasGenericSuperchain(Class<?> type) {
        return GENERIC_SUPERCHAIN.get(type);
    }

    /** Whether type-variable bindings are currently active on this thread. */
    static boolean bindingsActive() {
        return CURRENT.get() != null;
    }

    /**
     * Whether the active bindings were entered for exactly this bean class —
     * a caller that resolved the parameterized target (bindRecord /
     * bindPlainPojo / FieldMapping) already handled the chain, so the raw
     * Class-path bind must not re-enter. Bindings entered for a DIFFERENT
     * bean (an outer generic context, e.g. inside a custom converter) do
     * not block entering for this one.
     */
    static boolean isActiveFor(Class<?> type) {
        TypeBindings current = CURRENT.get();
        return current != null && current.owner == type;
    }

    private final Map<TypeVariable<?>, Type> bindings;
    /** Raw class these bindings were entered for (the bean being bound). */
    private final Class<?> owner;

    private TypeBindings(Map<TypeVariable<?>, Type> bindings) {
        this(bindings, null);
    }

    private TypeBindings(Map<TypeVariable<?>, Type> bindings, Class<?> owner) {
        this.bindings = bindings;
        this.owner = owner;
    }

    /**
     * Enter bindings for a bean target when it carries type variables: a
     * parameterized type whose raw type matches ({@code Page<Order>}), or
     * the class's generic superclass chain declaring arguments
     * ({@code OrderPage extends Base<Order>}). Returns the token for
     * {@link #leave} — {@link #NONE} when nothing was bound.
     */
    static TypeBindings enterFor(Type genericType, Class<?> raw) {
        Map<TypeVariable<?>, Type> map = null;
        if (genericType instanceof ParameterizedType pt && pt.getRawType() == raw) {
            map = newMap(raw.getTypeParameters(), pt.getActualTypeArguments());
        }
        // Generic superclasses: substitute the chain's arguments through the
        // cumulative map, so Sub<T> extends Base<T> with T=Order binds
        // Base's distinct T variable too, and OrderPage extends Base<Order>
        // binds it from the declaration alone. Plain non-generic
        // intermediate superclasses are stepped past (ExtendedOrderPage
        // extends OrderPage extends BasePojo<Order> — matching the
        // GENERIC_SUPERCHAIN walk exactly).
        Class<?> current = raw;
        while (current != null && current != Object.class) {
            Type superclass = current.getGenericSuperclass();

            if (superclass instanceof Class<?> superCls) {
                current = superCls;
                continue;
            }
            if (!(superclass instanceof ParameterizedType superPt)
                    || !(superPt.getRawType() instanceof Class<?> superRaw)
                    || superRaw.getTypeParameters().length == 0) {
                break;
            }
            if (map == null) {
                map = new HashMap<>();
            }
            Type[] declared = superPt.getActualTypeArguments();
            Type[] args = new Type[declared.length];
            for (int i = 0; i < args.length; i++) {
                args[i] = ResolvedParameterizedType.substitute(declared[i], map);
            }
            putAll(superRaw.getTypeParameters(), args, map);
            current = superRaw;
        }
        if (map == null || map.isEmpty()) {
            return NONE;
        }
        TypeBindings previous = CURRENT.get();
        CURRENT.set(new TypeBindings(map, raw));
        return previous != null ? previous : EMPTY;
    }

    /**
     * Restore the context {@link #enterFor} replaced. {@link #NONE} is a
     * no-op (nothing entered); {@code EMPTY} clears the active bindings
     * (a top-level enter had no previous context).
     */
    static void leave(TypeBindings token) {
        if (token == NONE) {
            return;
        }
        if (token == EMPTY) {
            CURRENT.remove();
            return;
        }
        CURRENT.set(token);
    }

    private static Map<TypeVariable<?>, Type> newMap(TypeVariable<?>[] variables, Type[] arguments) {
        Map<TypeVariable<?>, Type> map = new HashMap<>(Math.max(2, variables.length * 2));
        putAll(variables, arguments, map);
        return map;
    }

    private static void putAll(TypeVariable<?>[] variables, Type[] arguments,
            Map<TypeVariable<?>, Type> map) {
        for (int i = 0; i < Math.min(variables.length, arguments.length); i++) {
            map.put(variables[i], arguments[i]);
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

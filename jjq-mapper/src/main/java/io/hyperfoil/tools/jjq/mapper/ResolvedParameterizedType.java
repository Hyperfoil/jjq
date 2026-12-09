package io.hyperfoil.tools.jjq.mapper;

import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.Map;

/**
 * Immutable {@link ParameterizedType} with substituted arguments (issue
 * #283): reflection offers no way to construct a parameterized type, so
 * variable substitution ({@code List<T>} + {@code T=Order}) rebuilds one.
 *
 * <p>Matches the {@link ParameterizedType} contract: {@link #equals} and
 * {@link #hashCode} follow the JDK's member-array semantics.</p>
 */
final class ResolvedParameterizedType implements ParameterizedType {

    private final Class<?> raw;
    private final Type[] arguments;

    private ResolvedParameterizedType(Class<?> raw, Type[] arguments) {
        this.raw = raw;
        this.arguments = arguments;
    }

    /** A parameterized type with already-resolved arguments. */
    static ParameterizedType of(Class<?> raw, Type[] arguments) {
        return new ResolvedParameterizedType(raw, arguments.clone());
    }

    @Override
    public Type[] getActualTypeArguments() {
        return arguments.clone();
    }

    @Override
    public Type getRawType() {
        return raw;
    }

    @Override
    public Type getOwnerType() {
        return null;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ParameterizedType other)) return false;
        return getRawType().equals(other.getRawType())
                && java.util.Arrays.equals(arguments, other.getActualTypeArguments())
                && other.getOwnerType() == null;
    }

    @Override
    public int hashCode() {
        return java.util.Arrays.hashCode(arguments) ^ raw.hashCode();
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(raw.getName()).append('<');
        for (int i = 0; i < arguments.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(arguments[i].getTypeName());
        }
        return sb.append('>').toString();
    }

    /**
     * Substitute the given type variables throughout a type (issue #283):
     * variables map through the bindings (unbound ones stay), parameterized
     * arguments rebuild recursively, a generic array whose component
     * resolves to a concrete class collapses to that class's array type
     * ({@code T[]} with {@code T=Order} becomes {@code Order[].class}), and
     * a bounded wildcard whose bound carries variables unwraps to the
     * substituted bound ({@code ? extends T} with {@code T=Order} becomes
     * {@code Order} — the element binding semantics of a bounded wildcard
     * are its bound's).
     */
    static Type substitute(Type type, Map<TypeVariable<?>, Type> bindings) {
        if (type instanceof TypeVariable<?> variable) {
            Type resolved = bindings.get(variable);
            return resolved != null ? resolved : type;
        }
        if (type instanceof ParameterizedType pt) {
            Type[] args = pt.getActualTypeArguments();
            Type[] resolved = new Type[args.length];
            boolean changed = false;
            for (int i = 0; i < args.length; i++) {
                resolved[i] = substitute(args[i], bindings);
                changed |= resolved[i] != args[i];
            }
            return changed && pt.getRawType() instanceof Class<?> raw
                    ? of(raw, resolved) : type;
        }
        if (type instanceof java.lang.reflect.WildcardType wildcard) {
            // Upper-bounded: unwrap to the substituted bound. Lower-bounded
            // (? super T): the bound drives element binding the same way.
            if (wildcard.getLowerBounds().length > 0) {
                Type bound = wildcard.getLowerBounds()[0];
                Type resolved = substitute(bound, bindings);
                return resolved != bound ? resolved : type;
            }
            Type[] upper = wildcard.getUpperBounds();
            if (upper.length > 0 && !(upper[0] == Object.class)) {
                Type resolved = substitute(upper[0], bindings);
                return resolved != upper[0] ? resolved : type;
            }
            return type;
        }
        if (type instanceof GenericArrayType array) {
            Type component = substitute(array.getGenericComponentType(), bindings);
            if (component == array.getGenericComponentType()) {
                return type;
            }
            if (component instanceof Class<?> cls) {
                return cls.arrayType();
            }
            return new ResolvedGenericArrayType(component);
        }
        return type;
    }

    /** Generic array with a resolved (non-class) component, e.g. {@code Page<Order>[]}. */
    private record ResolvedGenericArrayType(Type component) implements GenericArrayType {
        @Override
        public Type getGenericComponentType() {
            return component;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof GenericArrayType other
                    && component.equals(other.getGenericComponentType());
        }

        @Override
        public int hashCode() {
            return component.hashCode();
        }
    }
}

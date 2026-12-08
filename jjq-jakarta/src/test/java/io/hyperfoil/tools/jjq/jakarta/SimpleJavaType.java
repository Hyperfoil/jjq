package io.hyperfoil.tools.jjq.jakarta;

/**
 * Minimal {@link org.hibernate.type.descriptor.java.JavaType} implementation
 * for tests and benchmarks: only {@code getJavaTypeClass()} /
 * {@code getJavaType()} are used by {@link JqValueFormatMapper}.
 */
class SimpleJavaType<T> implements org.hibernate.type.descriptor.java.JavaType<T> {
    private final Class<T> clazz;
    private final java.lang.reflect.Type genericType;

    SimpleJavaType(Class<T> clazz) {
        this(clazz, clazz);
    }

    SimpleJavaType(Class<T> clazz, java.lang.reflect.Type genericType) {
        this.clazz = clazz;
        this.genericType = genericType;
    }

    @Override
    public Class<T> getJavaTypeClass() {
        return clazz;
    }

    @Override
    public java.lang.reflect.Type getJavaType() {
        return genericType;
    }

    @Override
    public org.hibernate.type.descriptor.jdbc.JdbcType getRecommendedJdbcType(
            org.hibernate.type.descriptor.jdbc.JdbcTypeIndicators indicators) {
        throw new UnsupportedOperationException();
    }

    @Override
    public T fromString(CharSequence string) {
        throw new UnsupportedOperationException();
    }

    @Override
    public <X> X unwrap(T value, Class<X> type, org.hibernate.type.descriptor.WrapperOptions options) {
        throw new UnsupportedOperationException();
    }

    @Override
    public <X> T wrap(X value, org.hibernate.type.descriptor.WrapperOptions options) {
        throw new UnsupportedOperationException();
    }
}

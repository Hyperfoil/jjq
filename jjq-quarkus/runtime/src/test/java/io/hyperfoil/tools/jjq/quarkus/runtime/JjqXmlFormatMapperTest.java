package io.hyperfoil.tools.jjq.quarkus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/** XML FormatMapper backed by jjq-xml (#298). */
class JjqXmlFormatMapperTest {

    record Person(String name, int age) {
    }

    record Team(java.util.List<String> members) {
    }

    private final JjqXmlFormatMapper xml =
            new JjqXmlFormatMapper(JqMapper.create());

    @Test
    void typedRecordRoundTripsThroughXml() {
        Person person = new Person("Alice", 30);
        String document = xml.toString(person, new SimpleJavaType<>(Person.class), null);
        assertTrue(document.contains("<Person>"), document);
        assertTrue(document.contains("<name>Alice</name>"), document);
        assertEquals(person, xml.fromString(document,
                new SimpleJavaType<>(Person.class), null));
    }

    @Test
    void stringColumnsStayRawXml() {
        String raw = "<root><value>1</value></root>";
        assertEquals(raw, xml.fromString(raw, new SimpleJavaType<>(String.class), null));
        assertEquals(raw, xml.toString(raw, new SimpleJavaType<>(String.class), null));
    }

    @Test
    void singleElementCollectionFieldRoundTrips() throws Exception {
        var teamType = new SimpleJavaType<>(Team.class);
        Team team = new Team(java.util.List.of("Alice"));
        String document = xml.toString(team, teamType, null);
        assertEquals(team, xml.fromString(document, teamType, null));
    }

    @Test
    void topLevelCollectionAndEmptyCollectionRoundTrip() throws Exception {
        var listType = new SimpleJavaType<>((Class) java.util.List.class,
                listType());
        java.util.List<String> list = java.util.List.of("a", "b");
        String document = xml.toString(list, listType, null);
        assertEquals(list, xml.fromString(document, listType, null));

        java.util.List<String> empty = java.util.List.of();
        String emptyDocument = xml.toString(empty, listType, null);
        assertEquals(empty, xml.fromString(emptyDocument, listType, null));
    }

    private static java.lang.reflect.Type listType() throws Exception {
        return new Object() {
            @SuppressWarnings("unused")
            java.util.List<String> values;
        }.getClass().getDeclaredField("values").getGenericType();
    }

    @Test
    void nullStaysNull() {
        assertEquals(null, xml.fromString(null, new SimpleJavaType<>(Person.class), null));
        assertEquals(null, xml.toString(null, new SimpleJavaType<>(Person.class), null));
    }

    static final class SimpleJavaType<T>
            implements org.hibernate.type.descriptor.java.JavaType<T> {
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
        public <X> X unwrap(T value, Class<X> type,
                org.hibernate.type.descriptor.WrapperOptions options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <X> T wrap(X value,
                org.hibernate.type.descriptor.WrapperOptions options) {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    void charArraysUseStringWireFormNotCollectionWrapper() {
        String document = xml.toString(new char[0],
                new SimpleJavaType<>((Class) char[].class), null);
        org.junit.jupiter.api.Assertions.assertFalse(document.contains("<item>"), document);
    }

}

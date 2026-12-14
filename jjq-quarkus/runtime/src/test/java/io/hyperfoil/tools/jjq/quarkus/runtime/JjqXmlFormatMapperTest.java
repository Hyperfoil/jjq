package io.hyperfoil.tools.jjq.quarkus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/** XML FormatMapper backed by jjq-xml (#298). */
class JjqXmlFormatMapperTest {

    record Person(String name, int age) {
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
    void nullStaysNull() {
        assertEquals(null, xml.fromString(null, new SimpleJavaType<>(Person.class), null));
        assertEquals(null, xml.toString(null, new SimpleJavaType<>(Person.class), null));
    }

    static final class SimpleJavaType<T>
            implements org.hibernate.type.descriptor.java.JavaType<T> {
        private final Class<T> clazz;

        SimpleJavaType(Class<T> clazz) {
            this.clazz = clazz;
        }

        @Override
        public Class<T> getJavaTypeClass() {
            return clazz;
        }

        @Override
        public java.lang.reflect.Type getJavaType() {
            return clazz;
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
}

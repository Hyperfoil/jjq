package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.quarkus.arc.ClientProxy;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbException;

/** An application-supplied Jsonb producer wins over the extension's @Reserve bean. */
class JjqJsonbUserOverrideTest {

    public static class UserJsonb implements Jsonb {
        @Override
        public <T> T fromJson(String str, Class<T> type) throws JsonbException {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T fromJson(String str, Type runtimeType) throws JsonbException {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T fromJson(Reader reader, Class<T> type) throws JsonbException {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T fromJson(Reader reader, Type runtimeType) throws JsonbException {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T fromJson(InputStream stream, Class<T> type) throws JsonbException {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T fromJson(InputStream stream, Type runtimeType) throws JsonbException {
            throw new UnsupportedOperationException();
        }

        @Override
        public String toJson(Object object) throws JsonbException {
            return "\"user-jsonb\"";
        }

        @Override
        public String toJson(Object object, Type runtimeType) throws JsonbException {
            return "\"user-jsonb\"";
        }

        @Override
        public void toJson(Object object, Writer writer) throws JsonbException {
            throw new UnsupportedOperationException();
        }

        @Override
        public void toJson(Object object, Type runtimeType, Writer writer) throws JsonbException {
            throw new UnsupportedOperationException();
        }

        @Override
        public void toJson(Object object, OutputStream stream) throws JsonbException {
            throw new UnsupportedOperationException();
        }

        @Override
        public void toJson(Object object, Type runtimeType, OutputStream stream) throws JsonbException {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
        }
    }

    @Singleton
    public static class UserJsonbProducer {
        @Produces
        @Singleton
        public Jsonb jsonb() {
            return new UserJsonb();
        }
    }

    public static class Payload {
        public String value = "x";
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(UserJsonb.class, UserJsonbProducer.class,
                    Payload.class));

    @Inject
    Jsonb jsonb;

    @Test
    void userProducerOverridesExtensionBeanWithoutAmbiguity() {
        assertInstanceOf(UserJsonb.class, ClientProxy.unwrap(jsonb));
        assertEquals("\"user-jsonb\"", jsonb.toJson(new Payload()));
    }
}

package io.hyperfoil.tools.jjq.jakarta;

import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.annotation.Annotation;
import java.lang.reflect.Type;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.Providers;

/** JAX-RS {@code ContextResolver<JqMapper>} lookup (issue #296). */
class MapperResolverTest {

    record Body(String name) {
    }

    private static final JqMapper FALLBACK = JqMapper.create();
    private static final JqMapper CUSTOM = JqMapper.builder()
            .namingStrategy(io.hyperfoil.tools.jjq.mapper.JqNaming.Strategy.SNAKE_CASE)
            .build();

    private static Providers providers(ContextResolver<JqMapper> exact,
            ContextResolver<JqMapper> fallback) {
        return new Providers() {
            @Override
            public <T> MessageBodyReader<T> getMessageBodyReader(Class<T> type,
                    Type genericType, Annotation[] annotations, MediaType mediaType) {
                return null;
            }

            @Override
            public <T> MessageBodyWriter<T> getMessageBodyWriter(Class<T> type,
                    Type genericType, Annotation[] annotations, MediaType mediaType) {
                return null;
            }

            @Override
            public <T extends Throwable> ExceptionMapper<T> getExceptionMapper(Class<T> type) {
                return null;
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> ContextResolver<T> getContextResolver(Class<T> contextType,
                    MediaType mediaType) {
                if (contextType != JqMapper.class) return null;
                ContextResolver<JqMapper> resolver = mediaType != null ? exact : fallback;
                return (ContextResolver<T>) resolver;
            }
        };
    }

    @Test
    void exactMediaTypeWins() {
        ContextResolver<JqMapper> exact = type -> CUSTOM;
        assertSame(CUSTOM, MapperResolver.resolve(
                providers(exact, type -> FALLBACK), FALLBACK, Body.class,
                MediaType.APPLICATION_JSON_TYPE));
    }

    @Test
    void nullMediaTypeFallsBackToTheGeneralResolver() {
        ContextResolver<JqMapper> general = type -> CUSTOM;
        assertSame(CUSTOM, MapperResolver.resolve(
                providers(null, general), FALLBACK, Body.class, null));
    }

    @Test
    void absentResolversKeepTheApplicationMapper() {
        assertSame(FALLBACK, MapperResolver.resolve(
                providers(null, null), FALLBACK, Body.class,
                MediaType.APPLICATION_JSON_TYPE));
        assertSame(FALLBACK, MapperResolver.resolve(null, FALLBACK, Body.class,
                MediaType.APPLICATION_JSON_TYPE));
    }

    @Test
    void resolverReturningNullKeepsTheApplicationMapper() {
        assertSame(FALLBACK, MapperResolver.resolve(
                providers(type -> null, type -> null), FALLBACK, Body.class,
                MediaType.APPLICATION_JSON_TYPE));
    }
}

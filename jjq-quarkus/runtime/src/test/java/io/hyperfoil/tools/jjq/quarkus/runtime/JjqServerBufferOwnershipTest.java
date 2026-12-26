package io.hyperfoil.tools.jjq.quarkus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.util.AbstractMap;
import java.util.Map;

import org.jboss.resteasy.reactive.server.spi.ServerHttpResponse;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.ws.rs.core.MediaType;

class JjqServerBufferOwnershipTest {

    private static final OutputStream BROKEN = new OutputStream() {
        @Override
        public void write(int b) throws IOException {
            throw new IOException("broken");
        }
    };

    private static final Map<String, Object> UNREADABLE = new AbstractMap<>() {
        @Override
        public Set<Entry<String, Object>> entrySet() {
            throw new IllegalStateException("unreadable");
        }
    };

    private final JqMapper mapper = JqMapper.create();

    static void assertReturnedOnce(Class<? extends Throwable> failure, Class<? extends Throwable> cause,
            Executable failing) throws Throwable {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            executor.submit(() -> {
                Set<ByteOutput> held = Collections.newSetFromMap(new IdentityHashMap<>());
                try {
                    ByteOutput sentinel = JqValues.acquireByteBuffer();
                    held.add(JqValues.acquireByteBuffer());
                    JqValues.discardByteBuffer(sentinel);
                    Throwable thrown = assertThrowsExactly(failure, failing);
                    assertEquals(cause, thrown.getCause() == null ? null : thrown.getCause().getClass());
                    ByteOutput first = JqValues.acquireByteBuffer();
                    held.add(first);
                    ByteOutput second = JqValues.acquireByteBuffer();
                    held.add(second);
                    assertEquals(1, (first == sentinel ? 1 : 0) + (second == sentinel ? 1 : 0));
                } finally {
                    held.forEach(JqValues::discardByteBuffer);
                }
                return null;
            }).get();
        } catch (ExecutionException e) {
            throw e.getCause();
        }
    }

    private static ServerRequestContext context(String failingMethod) {
        ClassLoader loader = JjqServerBufferOwnershipTest.class.getClassLoader();
        ServerHttpResponse response = (ServerHttpResponse) Proxy.newProxyInstance(loader,
                new Class<?>[] { ServerHttpResponse.class }, (proxy, method, args) -> {
                    if (method.getName().equals(failingMethod)) {
                        throw new IllegalStateException(failingMethod);
                    }
                    return proxy;
                });
        return (ServerRequestContext) Proxy.newProxyInstance(loader,
                new Class<?>[] { ServerRequestContext.class }, (proxy, method, args) -> {
                    if (method.getName().equals(failingMethod)) {
                        throw new IllegalStateException(failingMethod);
                    }
                    if (method.getName().equals("getResponseMediaType")) {
                        return MediaType.APPLICATION_JSON_TYPE;
                    }
                    if (method.getName().equals("getResteasyReactiveResourceInfo")) {
                        return null;
                    }
                    return response;
                });
    }

    @Test
    void failingStreamReturnsTheBufferOnce() throws Throwable {
        assertReturnedOnce(IOException.class, null, () -> new JjqServerMessageBodyWriter(mapper).writeTo(Map.of("a", 1),
                Map.class, Map.class, null, null, null, BROKEN));
    }

    @Test
    void failingStreamSerializationReturnsTheBufferOnce() throws Throwable {
        assertReturnedOnce(IllegalStateException.class, null, () -> new JjqServerMessageBodyWriter(mapper).writeTo(UNREADABLE,
                Map.class, Map.class, null, null, null, OutputStream.nullOutputStream()));
    }

    @Test
    void failingResponseSerializationReturnsTheBufferOnce() throws Throwable {
        assertReturnedOnce(IllegalStateException.class, null, () -> new JjqServerMessageBodyWriter(mapper).writeResponse(UNREADABLE,
                Map.class, context("none")));
    }

    @Test
    void missingResponseReturnsTheBufferOnce() throws Throwable {
        assertReturnedOnce(IllegalStateException.class, null, () -> new JjqServerMessageBodyWriter(mapper).writeResponse(
                Map.of("a", 1), Map.class, context("serverResponse")));
    }

    @Test
    void failingResponseEndReturnsTheBufferOnce() throws Throwable {
        assertReturnedOnce(IllegalStateException.class, null, () -> new JjqServerMessageBodyWriter(mapper).writeResponse(Map.of("a", 1),
                Map.class, context("end")));
    }

    @Test
    void failingResponseEndReturnsTheValueBufferOnce() throws Throwable {
        assertReturnedOnce(IllegalStateException.class, null, () -> new JjqValueServerMessageBodyWriter().writeResponse(JqValues.parse("[1]"),
                null, context("end")));
    }
}

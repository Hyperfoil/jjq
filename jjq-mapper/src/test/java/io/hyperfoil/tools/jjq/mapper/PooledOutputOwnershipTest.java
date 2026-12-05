package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import io.hyperfoil.tools.jjq.value.BytOutput;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValues;

class PooledOutputOwnershipTest {

    private static final JqMapper MAPPER = JqMapper.create();

    public record Inner(int x) {
    }

    public record Reentrant(String first, String raw, String nested) {
        @Override
        public String raw() {
            return new String(JqValues.serializeToBytes(JqString.of("b")), StandardCharsets.UTF_8);
        }

        @Override
        public String nested() {
            return new String(MAPPER.toJsonBytes(new Inner(1)), StandardCharsets.UTF_8);
        }
    }

    public record Failing(String first) {
        @Override
        public String first() {
            throw new IllegalStateException("accessor");
        }
    }

    static void assertReturnedOnce(Class<? extends Throwable> failure, Class<? extends Throwable> cause,
            Executable failing) throws Throwable {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            executor.submit(() -> {
                Set<BytOutput> held = Collections.newSetFromMap(new IdentityHashMap<>());
                try {
                    BytOutput sentinel = JqValues.acquireByteBuffer();
                    held.add(JqValues.acquireByteBuffer());
                    JqValues.discardByteBuffer(sentinel);
                    Throwable thrown = assertThrowsExactly(failure, failing);
                    assertEquals(cause, thrown.getCause() == null ? null : thrown.getCause().getClass());
                    BytOutput first = JqValues.acquireByteBuffer();
                    held.add(first);
                    BytOutput second = JqValues.acquireByteBuffer();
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

    @Test
    void accessorSerializingAnotherValueKeepsTheOuterJson() {
        assertEquals("{\"first\":\"a\",\"raw\":\"\\\"b\\\"\",\"nested\":\"{\\\"x\\\":1}\"}",
                new String(MAPPER.toJsonBytes(new Reentrant("a", null, null)), StandardCharsets.UTF_8));
    }

    @Test
    void failedEncodeReturnsTheBufferOnce() throws Throwable {
        assertReturnedOnce(JqMapperException.class, IllegalStateException.class, () -> MAPPER.toJsonBytes(new Failing("a")));
    }
}

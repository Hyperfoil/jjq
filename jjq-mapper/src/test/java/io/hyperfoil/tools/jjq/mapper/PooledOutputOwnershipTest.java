package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.PrettyPrintOptions;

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

    public record ReentrantString(String first, String raw, String nested, String pretty, String depthLimited) {
        @Override
        public String raw() {
            return JqValues.serialize(JqString.of("b"));
        }

        @Override
        public String nested() {
            return MAPPER.toJson(new Inner(1));
        }

        @Override
        public String pretty() {
            return JqValues.toPrettyJsonString(JqArray.of(List.of(JqString.of("p"))), PrettyPrintOptions.JACKSON);
        }

        @Override
        public String depthLimited() {
            return JqValues.toJsonStringDepthLimited(JqString.of("d"));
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

    static void assertSerializerReturnedOnce(Class<? extends Throwable> failure, Class<? extends Throwable> cause,
            Executable failing) throws Throwable {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            executor.submit(() -> {
                Set<StringBuilder> held = Collections.newSetFromMap(new IdentityHashMap<>());
                try {
                    StringBuilder sentinel = JqValues.acquireSerializerBuffer();
                    held.add(JqValues.acquireSerializerBuffer());
                    JqValues.discardSerializerBuffer(sentinel);
                    Throwable thrown = assertThrowsExactly(failure, failing);
                    assertEquals(cause, thrown.getCause() == null ? null : thrown.getCause().getClass());
                    StringBuilder first = JqValues.acquireSerializerBuffer();
                    held.add(first);
                    StringBuilder second = JqValues.acquireSerializerBuffer();
                    held.add(second);
                    assertEquals(1, (first == sentinel ? 1 : 0) + (second == sentinel ? 1 : 0));
                } finally {
                    held.forEach(JqValues::discardSerializerBuffer);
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
    void accessorSerializingAnotherValueToStringKeepsTheOuterJson() {
        assertEquals(
                "{\"first\":\"a\",\"raw\":\"\\\"b\\\"\",\"nested\":\"{\\\"x\\\":1}\","
                        + "\"pretty\":\"[ \\\"p\\\" ]\",\"depthLimited\":\"\\\"d\\\"\"}",
                MAPPER.toJson(new ReentrantString("a", null, null, null, null)));
    }

    @Test
    void failedEncodeReturnsTheBufferOnce() throws Throwable {
        assertReturnedOnce(JqMapperException.class, IllegalStateException.class, () -> MAPPER.toJsonBytes(new Failing("a")));
    }

    @Test
    void failedStringEncodeReturnsTheBufferOnce() throws Throwable {
        assertSerializerReturnedOnce(JqMapperException.class, IllegalStateException.class,
                () -> MAPPER.toJson(new Failing("a")));
    }

    @Test
    void failedUnmappedStringEncodeReturnsTheBufferOnce() throws Throwable {
        assertSerializerReturnedOnce(JqMapperException.class, IllegalStateException.class,
                () -> MAPPER.toJson(List.of(new Failing("a"))));
    }
}

package io.hyperfoil.tools.jjq.jakarta;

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
import java.util.AbstractMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkiverse.httpproblem.HttpProblem;

class JqBodyBufferTest {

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

    @Test
    void failingStreamReturnsTheBufferOnce() throws Throwable {
        assertReturnedOnce(IOException.class, null, () -> new JqMappedMessageBodyWriter().writeTo(Map.of("a", 1),
                Map.class, Map.class, null, null, null, BROKEN));
    }

    @Test
    void failingSerializationReturnsTheBufferOnce() throws Throwable {
        assertReturnedOnce(IllegalStateException.class, null, () -> new JqMappedMessageBodyWriter().writeTo(UNREADABLE,
                Map.class, Map.class, null, null, null, OutputStream.nullOutputStream()));
    }

    @Test
    void failingProblemParameterKeepsTheBuffer() throws Throwable {
        HttpProblem problem = HttpProblem.builder().withStatus(jakarta.ws.rs.core.Response.Status.BAD_REQUEST).with("broken", UNREADABLE).build();
        assertReturnedOnce(IllegalStateException.class, null, () -> new JqProblemWriter().writeTo(problem,
                HttpProblem.class, HttpProblem.class, null, null, null, OutputStream.nullOutputStream()));
    }

    @Test
    void failingProblemEncodingReturnsTheBufferOnce() throws Throwable {
        Map<String, JqValue> fields = new AbstractMap<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public Set<Entry<String, JqValue>> entrySet() {
                throw new IllegalStateException("unreadable");
            }
        };
        HttpProblem problem = HttpProblem.builder().withStatus(jakarta.ws.rs.core.Response.Status.BAD_REQUEST)
                .with("broken", JqObject.ofTrusted(fields)).build();
        assertReturnedOnce(IllegalStateException.class, null, () -> new JqProblemWriter().writeTo(problem,
                HttpProblem.class, HttpProblem.class, null, null, null, OutputStream.nullOutputStream()));
    }
}

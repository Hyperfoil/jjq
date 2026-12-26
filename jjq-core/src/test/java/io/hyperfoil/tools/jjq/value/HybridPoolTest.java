package io.hyperfoil.tools.jjq.value;

import io.hyperfoil.tools.jjq.JqProgram;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Concurrency, boundedness, and retention tests for {@link HybridPool}
 * across both platform threads and virtual threads.
 */
class HybridPoolTest {

    @Test
    void platformThreadUsesThreadLocalNotVirtualPool() {
        HybridPool<StringBuilder> pool = new HybridPool<>(
                () -> new StringBuilder(64),
                sb -> sb.capacity() <= 256,
                2);
        StringBuilder a = pool.acquire();
        a.append("hello");
        pool.release(a);
        assertEquals(0, pool.virtualPoolSize(), "platform thread must not touch virtual pool");
        assertSame(a, pool.acquire(), "platform thread should reuse its thread-local");

        // Oversized buffer is replaced on release
        a.ensureCapacity(1024);
        pool.release(a);
        StringBuilder fresh = pool.acquire();
        assertNotSame(a, fresh, "oversized buffer must be discarded");
        assertTrue(fresh.capacity() <= 256);
    }

    @Test
    void acquireExclusiveHandlesReentrancyOnPlatformThread() {
        HybridPool<StringBuilder> pool = new HybridPool<>(
                () -> new StringBuilder(32),
                sb -> sb.capacity() <= 256,
                2);
        StringBuilder outer = pool.acquireExclusive();
        StringBuilder inner = pool.acquireExclusive();
        assertNotSame(outer, inner, "reentrant acquireExclusive must yield independent storage");
        pool.releaseExclusive(inner);
        pool.releaseExclusive(outer);
        assertEquals(0, pool.virtualPoolSize());
    }

    @Test
    void virtualThreadsShareBoundedStripedPoolWithNoCorruption() throws Exception {
        AtomicInteger created = new AtomicInteger();
        int maxPerStripe = 2;
        HybridPool<StringBuilder> pool = new HybridPool<>(
                () -> {
                    created.incrementAndGet();
                    return new StringBuilder(64);
                },
                sb -> sb.capacity() <= 512,
                maxPerStripe);

        int tasks = 2000;
        List<Callable<String>> work = new ArrayList<>(tasks);
        for (int i = 0; i < tasks; i++) {
            final int id = i;
            work.add(() -> {
                assertTrue(Thread.currentThread().isVirtual());
                StringBuilder sb = pool.acquire();
                try {
                    sb.setLength(0);
                    sb.append("vt-payload-").append(id);
                    // Yield occasionally to interleave virtual threads across carriers
                    if ((id & 7) == 0) Thread.yield();
                    return sb.toString();
                } finally {
                    pool.release(sb);
                }
            });
        }

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> futures = exec.invokeAll(work);
            for (int i = 0; i < tasks; i++) {
                assertEquals("vt-payload-" + i, futures.get(i).get());
            }
        }

        int maxStripes = 1 << (32 - Integer.numberOfLeadingZeros(
                Math.max(2, Runtime.getRuntime().availableProcessors() * 2) - 1));
        int poolSize = pool.virtualPoolSize();
        assertTrue(poolSize > 0, "virtual pool should retain reusable buffers");
        assertTrue(poolSize <= maxStripes * maxPerStripe,
                "virtual pool size " + poolSize + " exceeded bound " + (maxStripes * maxPerStripe));
        assertTrue(created.get() < tasks,
                "virtual threads should reuse pooled buffers instead of allocating one per VT: created="
                        + created.get());
    }

    @Test
    void virtualThreadsDiscardOversizedBuffers() throws Exception {
        HybridPool<StringBuilder> pool = new HybridPool<>(
                () -> new StringBuilder(64),
                sb -> sb.capacity() <= 256,
                2);
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            exec.submit(() -> {
                StringBuilder sb = pool.acquire();
                sb.ensureCapacity(2048);
                pool.release(sb);
            }).get();
        }
        assertEquals(0, pool.virtualPoolSize(), "oversized buffer must not enter virtual pool");
    }

    @Test
    void jjqCoreSerializationAndProgramsWorkConcurrentlyOnVirtualThreads() throws Exception {
        JqProgram prog = JqProgram.compile("[.items[] | .value * 2] | add");
        String inputJson = "{\"items\":[{\"value\":1},{\"value\":2},{\"value\":3}]}";
        byte[] inputBytes = inputJson.getBytes(StandardCharsets.UTF_8);

        int tasks = 500;
        List<Callable<Void>> work = new ArrayList<>(tasks);
        for (int i = 0; i < tasks; i++) {
            final int id = i;
            work.add(() -> {
                // ByteOutput acquire/release
                ByteOutput out = JqValues.acquireByteBuffer();
                out.writeByte('{');
                out.writeBytes("\"id\":".getBytes(StandardCharsets.UTF_8));
                out.writeLong(id);
                out.writeByte('}');
                byte[] bytes = JqValues.releaseByteBuffer(out);
                assertEquals("{\"id\":" + id + "}", new String(bytes, StandardCharsets.UTF_8));

                // CharOutput acquire/close
                try (CharOutput co = CharOutput.acquire()) {
                    co.append("{\"n\":").append(id).append('}');
                    assertEquals("{\"n\":" + id + "}", co.toString());
                }

                // StringBuilder serializer buffer + parse + interning + needsEscaping
                JqValue parsed = JqValues.parseStrict(inputBytes);
                assertEquals(inputJson, parsed.toJsonString());
                assertFalse(JqString.needsEscaping("clean-ascii-string-" + "x".repeat(80) + id));
                assertTrue(JqString.needsEscaping("dirty-string-" + "x".repeat(80) + "\"" + id));

                // JqProgram VM pooling on virtual threads
                JqValue res = prog.apply(parsed);
                assertEquals("12", res.toJsonString());
                return null;
            });
        }

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Future<Void> f : exec.invokeAll(work)) {
                f.get();
            }
        }
    }

    @Test
    void serializerBufferIsExclusiveAcrossNestedBorrowsOnPlatformThread() throws IOException {
        StringBuilder outer = JqValues.acquireSerializerBuffer();
        try {
            outer.append("outer-prefix:");

            StringBuilder inner = JqValues.acquireSerializerBuffer();
            assertNotSame(outer, inner, "nested acquireSerializerBuffer must return an independent buffer");
            inner.append("inner");
            assertEquals("inner", JqValues.releaseSerializerBuffer(inner));

            assertEquals("\"ser\"", JqValues.serialize(JqString.of("ser")));

            StringWriter writer = new StringWriter();
            JqValues.serializeTo(JqString.of("wr"), writer);
            assertEquals("\"wr\"", writer.toString());

            assertEquals("[ \"p\" ]", JqValues.toPrettyJsonString(
                    JqArray.of(List.of(JqString.of("p"))), PrettyPrintOptions.JACKSON));

            assertEquals("[\"dl\"]", JqValues.toJsonStringDepthLimited(
                    JqArray.of(List.of(JqString.of("dl")))));

            outer.append("outer-suffix");
        } catch (Throwable t) {
            JqValues.discardSerializerBuffer(outer);
            throw t;
        }
        assertEquals("outer-prefix:outer-suffix", JqValues.releaseSerializerBuffer(outer));
    }

    @Test
    void serializerBufferReturnsOnceOnVirtualThread() throws Throwable {
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            exec.submit(() -> {
                Set<StringBuilder> held = Collections.newSetFromMap(new IdentityHashMap<>());
                try {
                    StringBuilder sentinel = JqValues.acquireSerializerBuffer();
                    held.add(JqValues.acquireSerializerBuffer());
                    JqValues.discardSerializerBuffer(sentinel);

                    assertEquals("\"ok\"", JqValues.serialize(JqString.of("ok")));

                    StringBuilder first = JqValues.acquireSerializerBuffer();
                    held.add(first);
                    StringBuilder second = JqValues.acquireSerializerBuffer();
                    held.add(second);
                    assertEquals(1, (first == sentinel ? 1 : 0) + (second == sentinel ? 1 : 0));
                } finally {
                    held.forEach(JqValues::discardSerializerBuffer);
                }

                // Failing Writer in serializeTo must return the pooled CharOutput once
                Set<CharOutput> heldChar = Collections.newSetFromMap(new IdentityHashMap<>());
                try {
                    CharOutput sentinel = CharOutput.acquire();
                    heldChar.add(CharOutput.acquire());
                    sentinel.close();

                    Writer failingWriter = new Writer() {
                        @Override
                        public void write(char[] cbuf, int off, int len) throws IOException {
                            throw new IOException("write failed");
                        }

                        @Override
                        public void flush() {
                        }

                        @Override
                        public void close() {
                        }
                    };
                    assertThrows(IOException.class,
                            () -> JqValues.serializeTo(JqString.of("boom"), failingWriter));

                    CharOutput first = CharOutput.acquire();
                    heldChar.add(first);
                    CharOutput second = CharOutput.acquire();
                    heldChar.add(second);
                    assertEquals(1, (first == sentinel ? 1 : 0) + (second == sentinel ? 1 : 0));
                } finally {
                    heldChar.forEach(CharOutput::close);
                }
                return null;
            }).get();
        } catch (ExecutionException e) {
            throw e.getCause();
        }
    }
}

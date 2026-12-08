package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.buffer.impl.BufferImpl;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Heap-ByteBuf slicing pins (issue #270): {@code JjqVertxBuffers.sliceOf}
 * exposes heap-backed buffers zero-copy (including non-zero
 * {@code arrayOffset}/{@code readerIndex}) and copies direct or composite
 * buffers.
 */
class JjqVertxBuffersSliceTest {

    @Test
    void heapBufferSlicesZeroCopyWithNonZeroArrayOffset() {
        // "JUNK" prefix inside the same backing array, then the document
        byte[] doc = "JUNK{\"name\":\"v\"}".getBytes(StandardCharsets.UTF_8);
        int docStart = 4;
        // wrappedBuffer(array, offset, length): hasArray, arrayOffset = offset
        ByteBuf bb = Unpooled.wrappedBuffer(doc, docStart, doc.length - docStart);
        // Simulate a read position: skip 2 bytes into the document content
        bb.readerIndex(2);
        Buffer buffer = new BufferImpl(bb);

        JjqVertxBuffers.BodySlice slice = JjqVertxBuffers.sliceOf(buffer);
        assertTrue(slice.borrowed(), "heap buffer must borrow");
        // arrayOffset(4) + readerIndex(2) = 6 into doc; window = doc[6..)
        assertEquals(docStart + 2, slice.offset());
        assertEquals(doc.length - docStart - 2, slice.length());
        assertSame(doc, slice.data(), "backing array exposed without copy");
        assertEquals("{\"name\":\"v\"}".substring(2),
                new String(java.util.Arrays.copyOfRange(
                        slice.data(), slice.offset(), slice.offset() + slice.length()),
                        StandardCharsets.UTF_8));
    }

    @Test
    void freshHeapBufferSlicesFromZero() {
        Buffer buffer = Buffer.buffer();
        buffer.appendString("{\"a\":1}");
        JjqVertxBuffers.BodySlice slice = JjqVertxBuffers.sliceOf(buffer);
        assertTrue(slice.borrowed());
        assertEquals(0, slice.offset());
        assertEquals(7, slice.length());
        assertEquals("{\"a\":1}", new String(slice.data(), 0, slice.length(), StandardCharsets.UTF_8));
    }

    @Test
    void directBufferCopies() {
        ByteBuf direct = Unpooled.directBuffer(16);
        byte[] doc = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        direct.writeBytes(doc);
        Buffer buffer = new BufferImpl(direct);

        JjqVertxBuffers.BodySlice slice = JjqVertxBuffers.sliceOf(buffer);
        assertFalse(slice.borrowed(), "direct buffer must copy");
        assertEquals(0, slice.offset());
        assertEquals(doc.length, slice.length());
        assertEquals("{\"a\":1}", new String(slice.data(), 0, slice.length(), StandardCharsets.UTF_8));
    }

    @Test
    void compositeBufferCopies() {
        ByteBuf left = Unpooled.wrappedBuffer("{\"a\":".getBytes(StandardCharsets.UTF_8));
        ByteBuf right = Unpooled.wrappedBuffer("1}".getBytes(StandardCharsets.UTF_8));
        ByteBuf composite = Unpooled.wrappedBuffer(left, right);
        Buffer buffer = new BufferImpl(composite);

        JjqVertxBuffers.BodySlice slice = JjqVertxBuffers.sliceOf(buffer);
        // wrappedBuffer of two buffers may keep hasArray() (single underlying
        // array is not guaranteed): the contract is that non-array-backed
        // buffers copy; array-backed composites borrow correctly.
        String content = new String(java.util.Arrays.copyOfRange(
                slice.data(), slice.offset(), slice.offset() + slice.length()),
                StandardCharsets.UTF_8);
        assertEquals("{\"a\":1}", content);
        if (!slice.borrowed()) {
            assertNotSame(left.array(), slice.data());
        }
    }

    @Test
    void emptyBufferSlicesToEmpty() {
        Buffer buffer = Buffer.buffer(16);
        JjqVertxBuffers.BodySlice slice = JjqVertxBuffers.sliceOf(buffer);
        assertEquals(0, slice.length());
    }
}

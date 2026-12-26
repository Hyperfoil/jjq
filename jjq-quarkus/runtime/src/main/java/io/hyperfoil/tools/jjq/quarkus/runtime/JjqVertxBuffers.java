package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.netty.buffer.ByteBuf;
import io.quarkus.vertx.utils.NoBoundChecksBuffer;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.impl.buffer.VertxByteBufAllocator;
import io.vertx.ext.web.RequestBody;
import org.jboss.resteasy.reactive.server.spi.ServerHttpResponse;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;
import org.jboss.resteasy.reactive.server.vertx.VertxResteasyReactiveRequestContext;

import java.io.IOException;

/**
 * Shared Vert.x buffer helpers for jjq's Quarkus REST server writers and
 * readers: single-copy direct {@link ByteBuf} response handoff and
 * single-copy buffered request reads without intermediate stream wrappers.
 */
final class JjqVertxBuffers {

    /** Fallback header name for non-Vert.x ServerHttpResponse implementations. */
    private static final CharSequence CONTENT_LENGTH = "Content-Length";

    private JjqVertxBuffers() {}

    /**
     * Finish the HTTP response from jjq's thread-local {@link ByteOutput}
     * and apply the buffer retention check. On Vert.x, copies once straight
     * into a pooled direct Netty {@link ByteBuf} wrapped in
     * {@link NoBoundChecksBuffer} so Vert.x sets {@code content-length}
     * automatically with its pre-hashed header constant.
     */
    static void endResponse(ByteOutput out, ServerRequestContext context) {
        try {
            ServerHttpResponse response = context.serverResponse();
            if (response instanceof VertxResteasyReactiveRequestContext vertxCtx) {
                int len = out.size();
                ByteBuf direct = VertxByteBufAllocator.POOLED_ALLOCATOR.directBuffer(len);
                try {
                    direct.writeBytes(out.rawBytes(), 0, len);
                } catch (Throwable t) {
                    direct.release();
                    throw t;
                }
                vertxCtx.end(new NoBoundChecksBuffer(direct));
            } else {
                byte[] body = java.util.Arrays.copyOf(out.rawBytes(), out.size());
                response.setResponseHeader(CONTENT_LENGTH, Integer.toString(body.length));
                response.end(body);
            }
        } finally {
            JqValues.discardByteBuffer(out);
        }
    }

    /**
     * Read the full request body into a single byte array. When Vert.x has
     * already buffered the body on the {@code RoutingContext} and no filter
     * has installed a custom {@code InputStream}, reads directly from the
     * Vert.x {@link Buffer} — avoiding {@code createInputStream()}'s extra
     * {@code ByteArrayInputStream} wrapper and copy.
     */
    static byte[] readBodyBytes(ServerRequestContext context) throws IOException {
        if (context instanceof VertxResteasyReactiveRequestContext vertxCtx
                && !vertxCtx.hasInputStream()) {
            RequestBody body = vertxCtx.getContext().body();
            if (body != null) {
                Buffer buf = body.buffer();
                if (buf != null) {
                    return buf.getBytes();
                }
            }
        }
        return JqMappedMessageBodyReader.readAllBytes(context.getInputStream());
    }

    /**
     * A request body as a byte slice: either an owned copy or a borrowed
     * window into a larger buffer (issue #270). Borrowed slices are only
     * valid for decodes that never retain the backing array — the
     * {@code RoutingContext} owns the buffer for the duration of the
     * request.
     */
    record BodySlice(byte[] data, int offset, int length, boolean borrowed) {}

    /**
     * Read the request body as a slice (issue #270): when Vert.x buffered
     * the body in a heap-backed Netty {@code ByteBuf} (the
     * {@code BodyHandler} default on Vert.x 5), expose
     * {@code (array, arrayOffset + readerIndex, readableBytes)} directly —
     * zero {@code byte[]} allocation, zero copy. Direct or composite
     * buffers, and {@code InputStream} paths, produce an owned copy.
     */
    static BodySlice readBodySlice(ServerRequestContext context) throws IOException {
        if (context instanceof VertxResteasyReactiveRequestContext vertxCtx
                && !vertxCtx.hasInputStream()) {
            RequestBody body = vertxCtx.getContext().body();
            if (body != null) {
                Buffer buf = body.buffer();
                if (buf != null) {
                    return sliceOf(buf);
                }
            }
        }
        byte[] bytes = JqMappedMessageBodyReader.readAllBytes(context.getInputStream());
        return new BodySlice(bytes, 0, bytes.length, false);
    }

    /**
     * Slice of a Vert.x {@link Buffer}: heap-backed buffers expose their
     * array zero-copy; anything else copies once. The buffer is owned by
     * the {@code RoutingContext} — never retained or released here, only
     * read synchronously during body decoding.
     */
    static BodySlice sliceOf(Buffer buf) {
        if (buf instanceof io.vertx.core.internal.buffer.BufferInternal internal) {
            // unwrap() is a single field read; getByteBuf() would allocate a
            // SlicedByteBuf per call. Safe: this helper never mutates indices
            // or releases the buffer.
            ByteBuf bb = internal.unwrap();
            if (bb == null) {
                bb = internal.getByteBuf();
            }
            if (bb != null && bb.hasArray()) {
                return new BodySlice(bb.array(), bb.arrayOffset() + bb.readerIndex(),
                        bb.readableBytes(), true);
            }
        }
        byte[] copy = buf.getBytes();
        return new BodySlice(copy, 0, copy.length, false);
    }
}

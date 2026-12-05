package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.value.BytOutput;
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
     * Finish the HTTP response from jjq's thread-local {@link BytOutput}
     * and apply the buffer retention check. On Vert.x, copies once straight
     * into a pooled direct Netty {@link ByteBuf} wrapped in
     * {@link NoBoundChecksBuffer} so Vert.x sets {@code content-length}
     * automatically with its pre-hashed header constant.
     */
    static void endResponse(BytOutput out, ServerRequestContext context) {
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
}

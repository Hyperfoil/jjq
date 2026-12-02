package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.CharOutput;
import io.hyperfoil.tools.jjq.value.HybridPool;

/** Copies legacy writer output without sharing active scratch or creating a String. */
final class LegacyJsonOutput {
    private static final int INITIAL_CHARS = 128;
    private static final int MAX_RETAINED_CHARS = 1024 * 1024;
    private static final HybridPool<StringBuilder> BUFFERS = new HybridPool<>(
            () -> new StringBuilder(INITIAL_CHARS),
            sb -> sb.capacity() <= MAX_RETAINED_CHARS);

    private LegacyJsonOutput() {}

    static <T> void append(Mapping<T> mapping, T value, CharOutput out, JqMapper mapper) {
        StringBuilder buffer = BUFFERS.acquireExclusive();
        try {
            mapping.appendJson(value, buffer, mapper);
            out.append(buffer);
        } finally {
            buffer.setLength(0);
            BUFFERS.releaseExclusive(buffer);
        }
    }
}

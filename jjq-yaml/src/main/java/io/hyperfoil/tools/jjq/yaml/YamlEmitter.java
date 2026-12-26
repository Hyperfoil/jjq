package io.hyperfoil.tools.jjq.yaml;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.HybridPool;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqBoolean;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * YAML emitter for {@link JqValue} trees (no dependencies).
 *
 * <p>Scalars that would reparse as another type (or break structure) are
 * double-quoted; everything else emits bare. Multi-line strings use
 * {@code \n} escapes. Round-trip safety is structural: bare scalars are
 * accepted only when the parser itself would read them back as strings
 * ({@link YamlParser#parsesAsPlainString}).</p>
 *
 * <p>Output shape follows {@link YamlEmitOptions}: historical output is
 * {@link YamlEmitOptions#DEFAULT} (2-space indent, block everywhere).
 * Flow collections force flow for everything nested inline with them;
 * flow scalars are quoted more aggressively (`,[]{}`, flow-significant
 * colons) since those end plain scalars in flow context (issue #164).</p>
 */
final class YamlEmitter {

    private static final int MAX_RETAINED_SB_CAP = 1024 * 1024;
    private static final HybridPool<StringBuilder> SB_POOL =
            new HybridPool<>(() -> new StringBuilder(1024), sb -> sb.capacity() <= MAX_RETAINED_SB_CAP);

    private static final String SPACES = " ".repeat(64);
    private static final byte[] SPACE_BYTES = new byte[64];
    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();
    private static final byte[] HEX_BYTES = "0123456789abcdef".getBytes(StandardCharsets.ISO_8859_1);

    private static final byte[] DOC_SEP_BYTES = {'-', '-', '-', '\n'};
    private static final byte[] NULL_BYTES = {'n', 'u', 'l', 'l'};
    private static final byte[] NAN_BYTES = {'.', 'n', 'a', 'n'};
    private static final byte[] INF_BYTES = {'.', 'i', 'n', 'f'};
    private static final byte[] NEG_INF_BYTES = {'-', '.', 'i', 'n', 'f'};
    private static final byte[] EMPTY_MAP_BYTES = {'{', '}'};
    private static final byte[] EMPTY_SEQ_BYTES = {'[', ']'};
    private static final byte[] DASH_SPACE = {'-', ' '};
    private static final byte[] DASH_NL = {'-', '\n'};
    private static final byte[] COLON_SPACE = {':', ' '};
    private static final byte[] COLON_NL = {':', '\n'};
    private static final byte[] COMMA_SPACE = {',', ' '};
    private static final byte[] ESC_QUOTE = {'\\', '"'};
    private static final byte[] ESC_BSLASH = {'\\', '\\'};
    private static final byte[] ESC_LF = {'\\', 'n'};
    private static final byte[] ESC_CR = {'\\', 'r'};
    private static final byte[] ESC_TAB = {'\\', 't'};

    static {
        Arrays.fill(SPACE_BYTES, (byte) ' ');
    }

    private final int indentWidth;
    private final boolean seqFlow;
    private final boolean mapFlow;

    private YamlEmitter(YamlEmitOptions options) {
        YamlEmitOptions effective = options != null ? options : YamlEmitOptions.DEFAULT;
        this.indentWidth = effective.indentWidth();
        this.seqFlow = effective.sequenceStyle() == YamlEmitOptions.Style.FLOW;
        this.mapFlow = effective.mappingStyle() == YamlEmitOptions.Style.FLOW;
    }

    // ========================================================================
    //  String / StringBuilder entry points
    // ========================================================================

    static String emit(JqValue value) {
        return emit(value, YamlEmitOptions.DEFAULT);
    }

    static String emit(JqValue value, YamlEmitOptions options) {
        int estimate = value.estimatedSizeInBytes();
        if (estimate > MAX_RETAINED_SB_CAP) {
            StringBuilder sb = new StringBuilder(estimate + (estimate >>> 3));
            emit(value, sb, options);
            return sb.toString();
        }
        StringBuilder sb = SB_POOL.acquireExclusive();
        try {
            sb.setLength(0);
            if (estimate > 1 && estimate > sb.capacity()) {
                sb.ensureCapacity(Math.min(MAX_RETAINED_SB_CAP, estimate + (estimate >>> 3)));
            }
            emit(value, sb, options);
            return sb.toString();
        } finally {
            SB_POOL.releaseExclusive(sb);
        }
    }

    static void emit(JqValue value, StringBuilder sb) {
        emit(value, sb, YamlEmitOptions.DEFAULT);
    }

    static void emit(JqValue value, StringBuilder sb, YamlEmitOptions options) {
        int start = sb.length();
        new YamlEmitter(options).appendValue(sb, value, 0, false);
        if (sb.length() == start || sb.charAt(sb.length() - 1) != '\n') {
            sb.append('\n');
        }
    }

    static String emitAll(List<JqValue> documents, YamlEmitOptions options) {
        if (documents.isEmpty()) return "";
        StringBuilder sb = SB_POOL.acquireExclusive();
        try {
            sb.setLength(0);
            YamlEmitter emitter = new YamlEmitter(options);
            for (int i = 0; i < documents.size(); i++) {
                if (i > 0) sb.append("---\n");
                int start = sb.length();
                emitter.appendValue(sb, documents.get(i), 0, false);
                if (sb.length() == start || sb.charAt(sb.length() - 1) != '\n') {
                    sb.append('\n');
                }
            }
            return sb.toString();
        } finally {
            SB_POOL.releaseExclusive(sb);
        }
    }

    // ========================================================================
    //  ByteOutput / byte[] / OutputStream entry points (zero intermediate String)
    // ========================================================================

    static byte[] emitBytes(JqValue value, YamlEmitOptions options) {
        ByteOutput out = JqValues.acquireByteBufferFor(value.estimatedSizeInBytes());
        boolean ok = false;
        try {
            emit(value, out, options);
            ok = true;
            return JqValues.releaseByteBuffer(out);
        } finally {
            if (!ok) JqValues.discardByteBuffer(out);
        }
    }

    static void emit(JqValue value, OutputStream os, YamlEmitOptions options) throws IOException {
        ByteOutput out = JqValues.acquireByteBufferFor(value.estimatedSizeInBytes());
        boolean written = false;
        try {
            emit(value, out, options);
            written = true;
            JqValues.writeByteBuffer(out, os);
        } finally {
            if (!written) JqValues.discardByteBuffer(out);
        }
    }

    static void emit(JqValue value, ByteOutput out, YamlEmitOptions options) {
        int start = out.size();
        new YamlEmitter(options).appendValueBytes(out, value, 0, false);
        if (out.size() == start || !endsWithNewline(out)) {
            out.writeByte('\n');
        }
    }

    static byte[] emitAllBytes(List<JqValue> documents, YamlEmitOptions options) {
        if (documents.isEmpty()) return new byte[0];
        int estimate = 0;
        for (int i = 0; i < documents.size(); i++) {
            estimate += documents.get(i).estimatedSizeInBytes() + 4;
        }
        ByteOutput out = JqValues.acquireByteBufferFor(estimate);
        boolean ok = false;
        try {
            emitAll(documents, out, options);
            ok = true;
            return JqValues.releaseByteBuffer(out);
        } finally {
            if (!ok) JqValues.discardByteBuffer(out);
        }
    }

    static void emitAll(List<JqValue> documents, OutputStream os, YamlEmitOptions options) throws IOException {
        if (documents.isEmpty()) return;
        int estimate = 0;
        for (int i = 0; i < documents.size(); i++) {
            estimate += documents.get(i).estimatedSizeInBytes() + 4;
        }
        ByteOutput out = JqValues.acquireByteBufferFor(estimate);
        boolean written = false;
        try {
            emitAll(documents, out, options);
            written = true;
            JqValues.writeByteBuffer(out, os);
        } finally {
            if (!written) JqValues.discardByteBuffer(out);
        }
    }

    static void emitAll(List<JqValue> documents, ByteOutput out, YamlEmitOptions options) {
        if (documents.isEmpty()) return;
        YamlEmitter emitter = new YamlEmitter(options);
        for (int i = 0; i < documents.size(); i++) {
            if (i > 0) out.writeBytes(DOC_SEP_BYTES);
            int start = out.size();
            emitter.appendValueBytes(out, documents.get(i), 0, false);
            if (out.size() == start || !endsWithNewline(out)) {
                out.writeByte('\n');
            }
        }
    }

    private static boolean endsWithNewline(ByteOutput out) {
        int sz = out.size();
        return sz > 0 && out.rawBytes()[sz - 1] == '\n';
    }

    // ========================================================================
    //  StringBuilder emission
    // ========================================================================

    private void appendValue(StringBuilder sb, JqValue value, int indent, boolean flow) {
        if (value.isNull()) {
            sb.append("null");
        } else if (value.isBoolean()) {
            sb.append(((JqBoolean) value).booleanValue() ? "true" : "false");
        } else if (value.isNumber()) {
            appendNumber(sb, (JqNumber) value);
        } else if (value.isString()) {
            if (flow) {
                appendFlowScalar(sb, value.stringValue());
            } else {
                appendScalar(sb, value.stringValue());
            }
        } else if (value.isArray()) {
            if (flow || seqFlow) {
                appendFlowSequence(sb, (JqArray) value);
            } else {
                appendSequence(sb, (JqArray) value, indent);
            }
        } else if (value.isObject()) {
            if (flow || mapFlow) {
                appendFlowMapping(sb, (JqObject) value);
            } else {
                appendMapping(sb, (JqObject) value, indent);
            }
        } else {
            sb.append("null");
        }
    }

    private static void appendNumber(StringBuilder sb, JqNumber number) {
        if (number.isLongBacked()) {
            sb.append(number.longValue());
            return;
        }
        double d = number.doubleValue();
        if (Double.isNaN(d)) {
            sb.append(".nan");
        } else if (d == Double.POSITIVE_INFINITY) {
            sb.append(".inf");
        } else if (d == Double.NEGATIVE_INFINITY) {
            sb.append("-.inf");
        } else {
            number.appendTo(sb);
        }
    }

    /** A collection value on an opened block line: nested block goes deeper. */
    private boolean isBlockCollection(JqValue value) {
        return value.isArray() && ((JqArray) value).size() > 0 && !seqFlow
                || value.isObject() && ((JqObject) value).size() > 0 && !mapFlow;
    }

    private void appendMapping(StringBuilder sb, JqObject obj, int indent) {
        int size = obj.size();
        if (size == 0) {
            sb.append("{}");
            return;
        }
        for (int k = 0; k < size; k++) {
            // At indent 0 this is a no-op (already at line start).
            indent(sb, indent);
            appendScalar(sb, obj.keyAt(k));
            sb.append(':');
            JqValue value = obj.valueAt(k);
            if (isBlockCollection(value)) {
                sb.append('\n');
                appendValue(sb, value, indent + indentWidth, false);
            } else {
                sb.append(' ');
                appendValue(sb, value, indent + indentWidth, false);
                sb.append('\n');
            }
        }
    }

    private void appendSequence(StringBuilder sb, JqArray arr, int indent) {
        int arrSize = arr.size();
        if (arrSize == 0) {
            sb.append("[]");
            return;
        }
        for (int i = 0; i < arrSize; i++) {
            indent(sb, indent);
            JqValue item = arr.getElement(i);
            if (item instanceof JqObject obj && obj.size() > 0 && !mapFlow) {
                // Compact `- key: value` first pair; subsequent keys align at
                // column `indent + 2` directly beneath key 0 regardless of
                // indentWidth (valid YAML 1.2 for all indent widths 1..10).
                sb.append("- ");
                int keyIndent = indent + 2;
                int objSize = obj.size();
                for (int k = 0; k < objSize; k++) {
                    if (k > 0) indent(sb, keyIndent);
                    appendScalar(sb, obj.keyAt(k));
                    sb.append(':');
                    JqValue value = obj.valueAt(k);
                    int valIndent = seqMapValueIndent(value, keyIndent);
                    if (isBlockCollection(value)) {
                        sb.append('\n');
                        appendValue(sb, value, valIndent, false);
                    } else {
                        sb.append(' ');
                        appendValue(sb, value, valIndent, false);
                        sb.append('\n');
                    }
                }
            } else if (isBlockCollection(item)) {
                sb.append("-\n");
                appendValue(sb, item, indent + indentWidth, false);
            } else {
                // Scalars, empty containers and flow collections stay inline
                // (`- null`, `- {}`, `- [a, b]`).
                sb.append("- ");
                appendValue(sb, item, indent + indentWidth, false);
                sb.append('\n');
            }
        }
    }

    /**
     * Indent for a value nested under a sequence-item mapping key (issue
     * #181): a nested block mapping must sit one level deeper than its
     * key — same-indent mappings are siblings by the block rules and
     * reparse promoted with a nulled key. Block sequences stay at the
     * key level (valid compact notation, reparses fine), as do
     * scalars, empties and flow values.
     */
    private int seqMapValueIndent(JqValue value, int keyIndent) {
        if (value.isObject() && isBlockCollection(value)) {
            return keyIndent + indentWidth;
        }
        return keyIndent;
    }

    private void appendFlowSequence(StringBuilder sb, JqArray arr) {
        sb.append('[');
        for (int i = 0; i < arr.size(); i++) {
            if (i > 0) sb.append(", ");
            appendValue(sb, arr.getElement(i), 0, true);
        }
        sb.append(']');
    }

    private void appendFlowMapping(StringBuilder sb, JqObject obj) {
        sb.append('{');
        int size = obj.size();
        for (int k = 0; k < size; k++) {
            if (k > 0) sb.append(", ");
            appendFlowScalar(sb, obj.keyAt(k));
            sb.append(": ");
            appendValue(sb, obj.valueAt(k), 0, true);
        }
        sb.append('}');
    }

    private static void indent(StringBuilder sb, int indent) {
        int rem = indent;
        while (rem > 64) {
            sb.append(SPACES);
            rem -= 64;
        }
        if (rem > 0) sb.append(SPACES, 0, rem);
    }

    private static void appendScalar(StringBuilder sb, String s) {
        if (YamlParser.parsesAsPlainString(s)) {
            sb.append(s);
            return;
        }
        appendQuoted(sb, s);
    }

    /**
     * Flow-context scalar: bare only when no `,[]{}` and no
     * flow-significant colon (trailing, or followed by space/tab or a
     * flow indicator) appear — all of those end a plain scalar in flow
     * context. Everything else goes through double quotes.
     */
    private static void appendFlowScalar(StringBuilder sb, String s) {
        if (isFlowPlain(s)) {
            sb.append(s);
            return;
        }
        appendQuoted(sb, s);
    }

    private static boolean isFlowPlain(String s) {
        if (!YamlParser.parsesAsPlainString(s)) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ',' || c == '[' || c == ']' || c == '{' || c == '}') return false;
            if (c == ':') {
                if (i + 1 >= s.length()) return false;
                char n = s.charAt(i + 1);
                if (n == ' ' || n == '\t' || n == ',' || n == '['
                        || n == ']' || n == '{' || n == '}') return false;
            }
        }
        return true;
    }

    private static void appendQuoted(StringBuilder sb, String s) {
        sb.append('"');
        int len = s.length();
        int last = 0;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> {
                    if (i > last) sb.append(s, last, i);
                    sb.append("\\\"");
                    last = i + 1;
                }
                case '\\' -> {
                    if (i > last) sb.append(s, last, i);
                    sb.append("\\\\");
                    last = i + 1;
                }
                case '\n' -> {
                    if (i > last) sb.append(s, last, i);
                    sb.append("\\n");
                    last = i + 1;
                }
                case '\r' -> {
                    if (i > last) sb.append(s, last, i);
                    sb.append("\\r");
                    last = i + 1;
                }
                case '\t' -> {
                    if (i > last) sb.append(s, last, i);
                    sb.append("\\t");
                    last = i + 1;
                }
                default -> {
                    if (c < 0x20 || c == 0x7f) {
                        if (i > last) sb.append(s, last, i);
                        sb.append("\\x")
                                .append(HEX_LOWER[(c >>> 4) & 0xF])
                                .append(HEX_LOWER[c & 0xF]);
                        last = i + 1;
                    } else if (c >= 0x80 && c <= 0x9f) {
                        // C1 controls are not printable YAML even quoted
                        // raw (NEL raw would read back as a line break),
                        // so escape them (issue #163).
                        if (i > last) sb.append(s, last, i);
                        appendUnicodeEscape(sb, c);
                        last = i + 1;
                    } else if (Character.isHighSurrogate(c)
                            && i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                        // Valid astral pair: raw UTF-8 round-trips, escaped form bloats.
                        i++;
                    } else if (Character.isSurrogate(c)) {
                        // Lone surrogate: raw output cannot survive UTF-8
                        // encoding (decodes as U+FFFD), so escape it (#138).
                        if (i > last) sb.append(s, last, i);
                        appendUnicodeEscape(sb, c);
                        last = i + 1;
                    }
                }
            }
        }
        if (last == 0) {
            sb.append(s);
        } else if (last < len) {
            sb.append(s, last, len);
        }
        sb.append('"');
    }

    private static void appendUnicodeEscape(StringBuilder sb, char c) {
        sb.append("\\u")
                .append(HEX_LOWER[(c >>> 12) & 0xF])
                .append(HEX_LOWER[(c >>> 8) & 0xF])
                .append(HEX_LOWER[(c >>> 4) & 0xF])
                .append(HEX_LOWER[c & 0xF]);
    }

    // ========================================================================
    //  ByteOutput direct UTF-8 emission
    // ========================================================================

    private void appendValueBytes(ByteOutput out, JqValue value, int indent, boolean flow) {
        if (value.isNull()) {
            out.writeBytes(NULL_BYTES);
        } else if (value.isBoolean()) {
            if (((JqBoolean) value).booleanValue()) out.writeTrue();
            else out.writeFalse();
        } else if (value.isNumber()) {
            appendNumberBytes(out, (JqNumber) value);
        } else if (value.isString()) {
            if (flow) {
                appendFlowScalarBytes(out, value.stringValue());
            } else {
                appendScalarBytes(out, value.stringValue());
            }
        } else if (value.isArray()) {
            if (flow || seqFlow) {
                appendFlowSequenceBytes(out, (JqArray) value);
            } else {
                appendSequenceBytes(out, (JqArray) value, indent);
            }
        } else if (value.isObject()) {
            if (flow || mapFlow) {
                appendFlowMappingBytes(out, (JqObject) value);
            } else {
                appendMappingBytes(out, (JqObject) value, indent);
            }
        } else {
            out.writeBytes(NULL_BYTES);
        }
    }

    private static void appendNumberBytes(ByteOutput out, JqNumber number) {
        if (number.isLongBacked()) {
            out.writeLong(number.longValue());
            return;
        }
        double d = number.doubleValue();
        if (Double.isNaN(d)) {
            out.writeBytes(NAN_BYTES);
        } else if (d == Double.POSITIVE_INFINITY) {
            out.writeBytes(INF_BYTES);
        } else if (d == Double.NEGATIVE_INFINITY) {
            out.writeBytes(NEG_INF_BYTES);
        } else {
            number.appendToBytes(out);
        }
    }

    private void appendMappingBytes(ByteOutput out, JqObject obj, int indent) {
        int size = obj.size();
        if (size == 0) {
            out.writeBytes(EMPTY_MAP_BYTES);
            return;
        }
        for (int k = 0; k < size; k++) {
            indentBytes(out, indent);
            appendScalarBytes(out, obj.keyAt(k));
            JqValue value = obj.valueAt(k);
            if (isBlockCollection(value)) {
                out.writeBytes(COLON_NL);
                appendValueBytes(out, value, indent + indentWidth, false);
            } else {
                out.writeBytes(COLON_SPACE);
                appendValueBytes(out, value, indent + indentWidth, false);
                out.writeByte('\n');
            }
        }
    }

    private void appendSequenceBytes(ByteOutput out, JqArray arr, int indent) {
        int arrSize = arr.size();
        if (arrSize == 0) {
            out.writeBytes(EMPTY_SEQ_BYTES);
            return;
        }
        for (int i = 0; i < arrSize; i++) {
            indentBytes(out, indent);
            JqValue item = arr.getElement(i);
            if (item instanceof JqObject obj && obj.size() > 0 && !mapFlow) {
                out.writeBytes(DASH_SPACE);
                int keyIndent = indent + 2;
                int objSize = obj.size();
                for (int k = 0; k < objSize; k++) {
                    if (k > 0) indentBytes(out, keyIndent);
                    appendScalarBytes(out, obj.keyAt(k));
                    JqValue value = obj.valueAt(k);
                    int valIndent = seqMapValueIndent(value, keyIndent);
                    if (isBlockCollection(value)) {
                        out.writeBytes(COLON_NL);
                        appendValueBytes(out, value, valIndent, false);
                    } else {
                        out.writeBytes(COLON_SPACE);
                        appendValueBytes(out, value, valIndent, false);
                        out.writeByte('\n');
                    }
                }
            } else if (isBlockCollection(item)) {
                out.writeBytes(DASH_NL);
                appendValueBytes(out, item, indent + indentWidth, false);
            } else {
                out.writeBytes(DASH_SPACE);
                appendValueBytes(out, item, indent + indentWidth, false);
                out.writeByte('\n');
            }
        }
    }

    private void appendFlowSequenceBytes(ByteOutput out, JqArray arr) {
        out.writeByte('[');
        for (int i = 0; i < arr.size(); i++) {
            if (i > 0) out.writeBytes(COMMA_SPACE);
            appendValueBytes(out, arr.getElement(i), 0, true);
        }
        out.writeByte(']');
    }

    private void appendFlowMappingBytes(ByteOutput out, JqObject obj) {
        out.writeByte('{');
        int size = obj.size();
        for (int k = 0; k < size; k++) {
            if (k > 0) out.writeBytes(COMMA_SPACE);
            appendFlowScalarBytes(out, obj.keyAt(k));
            out.writeBytes(COLON_SPACE);
            appendValueBytes(out, obj.valueAt(k), 0, true);
        }
        out.writeByte('}');
    }

    private static void indentBytes(ByteOutput out, int indent) {
        int rem = indent;
        while (rem > 64) {
            out.writeBytes(SPACE_BYTES);
            rem -= 64;
        }
        if (rem > 0) out.writeBytes(SPACE_BYTES, 0, rem);
    }

    private static void appendScalarBytes(ByteOutput out, String s) {
        if (YamlParser.parsesAsPlainString(s)) {
            out.writeUTF8(s);
            return;
        }
        appendQuotedBytes(out, s);
    }

    private static void appendFlowScalarBytes(ByteOutput out, String s) {
        if (isFlowPlain(s)) {
            out.writeUTF8(s);
            return;
        }
        appendQuotedBytes(out, s);
    }

    private static void appendQuotedBytes(ByteOutput out, String s) {
        out.writeByte('"');
        int len = s.length();
        int last = 0;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> {
                    if (i > last) writeUtf8Range(out, s, last, i);
                    out.writeBytes(ESC_QUOTE);
                    last = i + 1;
                }
                case '\\' -> {
                    if (i > last) writeUtf8Range(out, s, last, i);
                    out.writeBytes(ESC_BSLASH);
                    last = i + 1;
                }
                case '\n' -> {
                    if (i > last) writeUtf8Range(out, s, last, i);
                    out.writeBytes(ESC_LF);
                    last = i + 1;
                }
                case '\r' -> {
                    if (i > last) writeUtf8Range(out, s, last, i);
                    out.writeBytes(ESC_CR);
                    last = i + 1;
                }
                case '\t' -> {
                    if (i > last) writeUtf8Range(out, s, last, i);
                    out.writeBytes(ESC_TAB);
                    last = i + 1;
                }
                default -> {
                    if (c < 0x20 || c == 0x7f) {
                        if (i > last) writeUtf8Range(out, s, last, i);
                        out.writeByte('\\');
                        out.writeByte('x');
                        out.writeByte(HEX_BYTES[(c >>> 4) & 0xF]);
                        out.writeByte(HEX_BYTES[c & 0xF]);
                        last = i + 1;
                    } else if (c >= 0x80 && c <= 0x9f) {
                        if (i > last) writeUtf8Range(out, s, last, i);
                        appendUnicodeEscapeBytes(out, c);
                        last = i + 1;
                    } else if (Character.isHighSurrogate(c)
                            && i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                        i++;
                    } else if (Character.isSurrogate(c)) {
                        if (i > last) writeUtf8Range(out, s, last, i);
                        appendUnicodeEscapeBytes(out, c);
                        last = i + 1;
                    }
                }
            }
        }
        if (last == 0) {
            out.writeUTF8(s);
        } else if (last < len) {
            writeUtf8Range(out, s, last, len);
        }
        out.writeByte('"');
    }

    private static void appendUnicodeEscapeBytes(ByteOutput out, char c) {
        out.writeByte('\\');
        out.writeByte('u');
        out.writeByte(HEX_BYTES[(c >>> 12) & 0xF]);
        out.writeByte(HEX_BYTES[(c >>> 8) & 0xF]);
        out.writeByte(HEX_BYTES[(c >>> 4) & 0xF]);
        out.writeByte(HEX_BYTES[c & 0xF]);
    }

    private static void writeUtf8Range(ByteOutput out, String s, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                out.writeByte(c);
            } else if (c < 0x800) {
                out.writeByte(0xC0 | (c >> 6));
                out.writeByte(0x80 | (c & 0x3F));
            } else if (Character.isHighSurrogate(c) && i + 1 < end
                    && Character.isLowSurrogate(s.charAt(i + 1))) {
                int cp = Character.toCodePoint(c, s.charAt(++i));
                out.writeByte(0xF0 | (cp >> 18));
                out.writeByte(0x80 | ((cp >> 12) & 0x3F));
                out.writeByte(0x80 | ((cp >> 6) & 0x3F));
                out.writeByte(0x80 | (cp & 0x3F));
            } else {
                out.writeByte(0xE0 | (c >> 12));
                out.writeByte(0x80 | ((c >> 6) & 0x3F));
                out.writeByte(0x80 | (c & 0x3F));
            }
        }
    }
}

package io.hyperfoil.tools.jjq.cli;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqBoolean;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.xml.JqXml;
import io.hyperfoil.tools.jjq.yaml.JqYaml;
import io.hyperfoil.tools.jjq.yaml.YamlEmitOptions;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Byte-oriented CLI result formatter. Writes compact, raw, pretty, colorized,
 * YAML, and XML outputs directly into a {@link ByteOutput} without building
 * intermediate per-value {@code String} trees for JSON output.
 */
final class CliFormatter {

    private static final byte[] RESET = bytes("\033[0m");
    private static final byte[] DIM = bytes("\033[2m");
    private static final byte[] YELLOW = bytes("\033[33m");
    private static final byte[] CYAN = bytes("\033[36m");
    private static final byte[] GREEN = bytes("\033[32m");
    private static final byte[] BLUE_BOLD = bytes("\033[1;34m");
    private static final byte[] YAML_DOC_SEPARATOR = bytes("---\n");
    private static final byte[] ARRAY_OPEN = bytes("[\n");
    private static final byte[] OBJECT_OPEN = bytes("{\n");
    private static final byte[] EMPTY_ARRAY = bytes("[]");
    private static final byte[] EMPTY_OBJECT = bytes("{}");
    private static final byte[] COLON_SPACE = bytes(": ");
    private static final byte[] SPACES = new byte[64];

    static {
        Arrays.fill(SPACES, (byte) ' ');
    }

    private final boolean compactOutput;
    private final boolean rawOutput;
    private final boolean joinOutput;
    private final boolean sortKeys;
    private final boolean tab;
    private final boolean colorOutput;
    private final boolean yamlOutput;
    private final boolean xmlOutput;
    private final int indent;
    private final YamlEmitOptions yamlOptions;

    CliFormatter(boolean compactOutput, boolean rawOutput, boolean joinOutput,
                 boolean sortKeys, boolean tab, boolean colorOutput,
                 boolean yamlOutput, boolean xmlOutput, int indent,
                 YamlEmitOptions yamlOptions) {
        this.compactOutput = compactOutput;
        this.rawOutput = rawOutput;
        this.joinOutput = joinOutput;
        this.sortKeys = sortKeys;
        this.tab = tab;
        this.colorOutput = colorOutput;
        this.yamlOutput = yamlOutput;
        this.xmlOutput = xmlOutput;
        this.indent = indent;
        this.yamlOptions = yamlOptions;
    }

    /**
     * Append one CLI result. {@code firstOutput} suppresses the YAML document
     * separator before the first result (matching the historical CLI output).
     */
    void appendValue(JqValue value, boolean firstOutput, ByteOutput out) {
        if (yamlOutput && !(rawOutput && value instanceof JqString)) {
            if (!firstOutput) out.writeBytes(YAML_DOC_SEPARATOR);
            JqYaml.toYaml(value, out, yamlOptions);
            return;
        }
        if (xmlOutput && !(rawOutput && value instanceof JqString)) {
            JqXml.toXml(value, out);
            out.writeByte('\n');
            return;
        }
        if (rawOutput && value instanceof JqString s) {
            s.appendRawToBytes(out);
        } else if (compactOutput) {
            appendCompact(value, out);
        } else {
            appendPretty(value, out, 0);
        }
        if (!joinOutput) out.writeByte('\n');
    }

    private void appendCompact(JqValue value, ByteOutput out) {
        if (!sortKeys && !colorOutput) {
            value.appendToBytes(out);
            return;
        }
        if (value instanceof JqArray arr) {
            int size = arr.size();
            if (size == 0) {
                out.writeBytes(EMPTY_ARRAY);
                return;
            }
            out.writeByte('[');
            for (int i = 0; i < size; i++) {
                if (i > 0) out.writeByte(',');
                appendCompact(arr.elementAt(i), out);
            }
            out.writeByte(']');
            return;
        }
        if (value instanceof JqObject obj) {
            int size = obj.size();
            if (size == 0) {
                out.writeBytes(EMPTY_OBJECT);
                return;
            }
            out.writeByte('{');
            if (sortKeys) {
                String[] keys = new String[size];
                JqValue[] values = new JqValue[size];
                int[] order = new int[size];
                for (int i = 0; i < size; i++) {
                    keys[i] = obj.keyAt(i);
                    values[i] = obj.valueAt(i);
                    order[i] = i;
                }
                if (size > 1) {
                    int[] aux = new int[size];
                    sortIndices(order, aux, keys, 0, size);
                }
                for (int i = 0; i < size; i++) {
                    int idx = order[i];
                    if (i > 0) out.writeByte(',');
                    appendCompactEntry(keys[idx], values[idx], out);
                }
            } else {
                for (int i = 0; i < size; i++) {
                    if (i > 0) out.writeByte(',');
                    appendCompactEntry(obj.keyAt(i), obj.valueAt(i), out);
                }
            }
            out.writeByte('}');
            return;
        }
        if (colorOutput) {
            writeColorPrefix(value, out);
            value.appendToBytes(out);
            out.writeBytes(RESET);
        } else {
            value.appendToBytes(out);
        }
    }

    private void appendCompactEntry(String key, JqValue value, ByteOutput out) {
        if (colorOutput) out.writeBytes(BLUE_BOLD);
        JqValues.appendJsonString(out, key);
        if (colorOutput) out.writeBytes(RESET);
        out.writeByte(':');
        appendCompact(value, out);
    }

    private static boolean isScalar(JqValue value) {
        return value instanceof JqNull || value instanceof JqBoolean
                || value instanceof JqNumber || value instanceof JqString;
    }

    private static void writeColorPrefix(JqValue value, ByteOutput out) {
        byte[] color;
        if (value instanceof JqNull) color = DIM;
        else if (value instanceof JqBoolean) color = YELLOW;
        else if (value instanceof JqNumber) color = CYAN;
        else if (value instanceof JqString) color = GREEN;
        else return;
        out.writeBytes(color);
    }

    private void appendPretty(JqValue value, ByteOutput out, int depth) {
        if (value instanceof JqArray arr) {
            int size = arr.size();
            if (size == 0) {
                out.writeBytes(EMPTY_ARRAY);
                return;
            }
            out.writeBytes(ARRAY_OPEN);
            for (int i = 0; i < size; i++) {
                writeIndent(out, depth + 1);
                appendPretty(arr.elementAt(i), out, depth + 1);
                if (i < size - 1) out.writeByte(',');
                out.writeByte('\n');
            }
            writeIndent(out, depth);
            out.writeByte(']');
            return;
        }
        if (value instanceof JqObject obj) {
            int size = obj.size();
            if (size == 0) {
                out.writeBytes(EMPTY_OBJECT);
                return;
            }
            out.writeBytes(OBJECT_OPEN);
            if (sortKeys) {
                String[] keys = new String[size];
                JqValue[] values = new JqValue[size];
                int[] order = new int[size];
                for (int i = 0; i < size; i++) {
                    keys[i] = obj.keyAt(i);
                    values[i] = obj.valueAt(i);
                    order[i] = i;
                }
                if (size > 1) {
                    int[] aux = new int[size];
                    sortIndices(order, aux, keys, 0, size);
                }
                for (int i = 0; i < size; i++) {
                    int idx = order[i];
                    appendPrettyEntry(keys[idx], values[idx], out, depth, i < size - 1);
                }
            } else {
                for (int i = 0; i < size; i++) {
                    appendPrettyEntry(obj.keyAt(i), obj.valueAt(i), out, depth, i < size - 1);
                }
            }
            writeIndent(out, depth);
            out.writeByte('}');
            return;
        }
        if (colorOutput) {
            writeColorPrefix(value, out);
            value.appendToBytes(out);
            out.writeBytes(RESET);
        } else {
            value.appendToBytes(out);
        }
    }

    private static void sortIndices(int[] order, int[] aux, String[] keys, int from, int to) {
        if (to - from <= 1) return;
        int mid = (from + to) >>> 1;
        sortIndices(order, aux, keys, from, mid);
        sortIndices(order, aux, keys, mid, to);
        if (keys[order[mid - 1]].compareTo(keys[order[mid]]) <= 0) return;
        int i = from;
        int j = mid;
        int k = from;
        while (i < mid && j < to) {
            if (keys[order[i]].compareTo(keys[order[j]]) <= 0) aux[k++] = order[i++];
            else aux[k++] = order[j++];
        }
        while (i < mid) aux[k++] = order[i++];
        while (j < to) aux[k++] = order[j++];
        System.arraycopy(aux, from, order, from, to - from);
    }

    private void appendPrettyEntry(String key, JqValue value,
                                   ByteOutput out, int depth, boolean comma) {
        writeIndent(out, depth + 1);
        if (colorOutput) out.writeBytes(BLUE_BOLD);
        JqValues.appendJsonString(out, key);
        if (colorOutput) out.writeBytes(RESET);
        out.writeBytes(COLON_SPACE);
        appendPretty(value, out, depth + 1);
        if (comma) out.writeByte(',');
        out.writeByte('\n');
    }

    private void writeIndent(ByteOutput out, int depth) {
        if (depth <= 0) return;
        if (tab) {
            for (int i = 0; i < depth; i++) out.writeByte('\t');
            return;
        }
        int spaces = depth * indent;
        while (spaces > 0) {
            int n = Math.min(spaces, SPACES.length);
            out.writeBytes(SPACES, 0, n);
            spaces -= n;
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}

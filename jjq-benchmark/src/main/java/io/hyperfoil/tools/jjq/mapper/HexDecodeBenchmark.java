package io.hyperfoil.tools.jjq.mapper;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * Issue #304 verification: tracks the shared 256-byte hex-nibble table on
 * {@code \\uXXXX}-heavy strict parsing and deferred string materialization,
 * plain ASCII parsing (table stays cold), and {@code DirectReader} UUID
 * reads (kept on {@code UUID.fromString} for regression tracking).
 *
 * <pre>
 * mvn package -Pbenchmark -DskipTests
 * java -jar jjq-benchmark/target/jjq-benchmark-*.jar HexDecodeBenchmark \
 *   -wi 3 -i 5 -f 2 -prof gc -rf json -rff hex-decode.json
 * </pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgs = {"-Xmx2g", "-Xms2g"})
@State(Scope.Benchmark)
public class HexDecodeBenchmark {

    private static final String UUID_TEXT = "550e8400-e29b-41d4-a716-446655440000";

    private String unicodeJson;
    private byte[] unicodeBytes;
    private String asciiJson;
    private byte[] asciiBytes;
    private byte[] uuidBytes;

    @Setup(Level.Trial)
    public void setup() {
        StringBuilder unicode = new StringBuilder(2048);
        StringBuilder ascii = new StringBuilder(2048);
        unicode.append("{\"data\":\"");
        ascii.append("{\"data\":\"");
        for (int i = 0; i < 64; i++) {
            unicode.append("\\u0041\\u00e9\\u4e2d\\uD83D\\uDE00");
            ascii.append("Ae--");
        }
        unicode.append("\"}");
        ascii.append("\"}");
        unicodeJson = unicode.toString();
        unicodeBytes = unicodeJson.getBytes(StandardCharsets.UTF_8);
        asciiJson = ascii.toString();
        asciiBytes = asciiJson.getBytes(StandardCharsets.UTF_8);
        uuidBytes = ("\"" + UUID_TEXT + "\"").getBytes(StandardCharsets.US_ASCII);
    }

    /** Lenient parse only (defers string unescaping). */
    @Benchmark
    public JqValue parse_unicode_lenient() {
        return JqValues.parse(unicodeJson);
    }

    /** Lenient byte parse plus string materialization (exercises JqString unescape). */
    @Benchmark
    public String decode_unicode_string() {
        return ((JqObject) JqValues.parse(unicodeBytes)).get("data").stringValue();
    }

    @Benchmark
    public JqValue parse_unicode_strict() {
        return JqValues.parseStrict(unicodeBytes);
    }

    @Benchmark
    public JqValue parse_ascii_lenient() {
        return JqValues.parse(asciiJson);
    }

    @Benchmark
    public JqValue parse_ascii_strict() {
        return JqValues.parseStrict(asciiBytes);
    }

    @Benchmark
    public java.util.UUID direct_read_uuid() {
        JqValues.JqCursor cursor = JqValues.strictCursor(uuidBytes);
        if (!cursor.beginDocument()) {
            throw new IllegalStateException("UUID document did not begin");
        }
        return DirectReader.readUuid(cursor, cursor.peekValue());
    }
}

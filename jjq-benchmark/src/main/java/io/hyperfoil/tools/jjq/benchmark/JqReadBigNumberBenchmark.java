package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * Benchmarks tiered {@link BigDecimal} and {@link BigInteger} parsing
 * (issue #356): 19–36 digit 128-bit fast path (IEEE {@code decimal128}),
 * 37–308 digit 128-byte pooled buffer, and &gt; 308 digit {@code O(n^1.5)}
 * divide-and-conquer across cursor reads, {@code @JqMapped} DTOs, deferred
 * integer materialization, and JDK {@code new BigDecimal/BigInteger} baselines.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Fork(2)
@State(Scope.Benchmark)
public class JqReadBigNumberBenchmark {

    private static final int BATCH = 128;

    private static final ParseOptions WIDE = ParseOptions.defaults()
            .withMaxNumberLength(100_000)
            .withMaxNumberScale(100_000);

    @JqMapped
    public record LedgerDto(
            String txId,
            BigDecimal amount,
            BigDecimal fee,
            BigDecimal fxRate,
            BigInteger sequence,
            BigInteger accountHash
    ) {}

    private byte[] dec128ArrayJson;
    private String[] dec128Strings;

    private byte[] int128ArrayJson;
    private String[] int128Strings;

    private byte[] dec150ArrayJson;
    private String[] dec150Strings;

    private byte[][] ledgerDtoJson;
    private JqMapper directMapper;
    private JqMapper treeMapper;
    private int dtoIdx;

    private byte[] dec500Bytes;
    private String dec500String;
    private byte[] dec2000Bytes;
    private String dec2000String;
    private byte[] dec10000Bytes;
    private String dec10000String;

    private byte[] int10000Bytes;
    private String int10000String;

    @Setup
    public void setup() {
        Random rnd = new Random(35600);

        dec128Strings = new String[BATCH];
        int128Strings = new String[BATCH];
        dec150Strings = new String[BATCH];

        StringBuilder dec128Sb = new StringBuilder("[");
        StringBuilder int128Sb = new StringBuilder("[");
        StringBuilder dec150Sb = new StringBuilder("[");

        for (int i = 0; i < BATCH; i++) {
            if (i > 0) {
                dec128Sb.append(',');
                int128Sb.append(',');
                dec150Sb.append(',');
            }
            // 20..34 digit IEEE decimal128 values
            int len128 = 20 + rnd.nextInt(15);
            int frac128 = 2 + rnd.nextInt(len128 - 3);
            String d128 = randomDigits(rnd, len128);
            String decLit = (rnd.nextBoolean() ? "-" : "")
                    + d128.substring(0, len128 - frac128) + "." + d128.substring(len128 - frac128);
            dec128Strings[i] = decLit;
            dec128Sb.append(decLit);

            // 20..34 digit BigInteger values
            String intLit = (rnd.nextBoolean() ? "-" : "") + randomDigits(rnd, 20 + rnd.nextInt(15));
            int128Strings[i] = intLit;
            int128Sb.append(intLit);

            // 150-digit decimals (tier 3: 128-byte buffer)
            String d150 = randomDigits(rnd, 150);
            String dec150Lit = (rnd.nextBoolean() ? "-" : "")
                    + d150.substring(0, 75) + "." + d150.substring(75);
            dec150Strings[i] = dec150Lit;
            dec150Sb.append(dec150Lit);
        }
        dec128Sb.append(']');
        int128Sb.append(']');
        dec150Sb.append(']');

        dec128ArrayJson = dec128Sb.toString().getBytes(StandardCharsets.US_ASCII);
        int128ArrayJson = int128Sb.toString().getBytes(StandardCharsets.US_ASCII);
        dec150ArrayJson = dec150Sb.toString().getBytes(StandardCharsets.US_ASCII);

        directMapper = JqMapper.create();
        treeMapper = JqMapper.builder().generatedMappingsEnabled(false).build();
        ledgerDtoJson = new byte[BATCH][];
        for (int i = 0; i < BATCH; i++) {
            LedgerDto dto = new LedgerDto(
                    "tx-" + i,
                    new BigDecimal(dec128Strings[i]),
                    new BigDecimal(dec128Strings[(i + 17) % BATCH]),
                    new BigDecimal(dec128Strings[(i + 53) % BATCH]),
                    new BigInteger(int128Strings[i]),
                    new BigInteger(int128Strings[(i + 31) % BATCH])
            );
            ledgerDtoJson[i] = directMapper.toJsonBytes(dto);
        }

        // Multi-hundred / multi-thousand digit stress inputs (tier 4: O(n^1.5) D&C)
        String d500 = randomDigits(rnd, 500);
        dec500String = d500.substring(0, 250) + "." + d500.substring(250);
        dec500Bytes = dec500String.getBytes(StandardCharsets.US_ASCII);

        String d2000 = randomDigits(rnd, 2000);
        dec2000String = d2000.substring(0, 1000) + "." + d2000.substring(1000);
        dec2000Bytes = dec2000String.getBytes(StandardCharsets.US_ASCII);

        String d10000 = randomDigits(rnd, 10_000);
        dec10000String = d10000.substring(0, 5000) + "." + d10000.substring(5000);
        dec10000Bytes = dec10000String.getBytes(StandardCharsets.US_ASCII);

        int10000String = randomDigits(rnd, 10_000);
        int10000Bytes = int10000String.getBytes(StandardCharsets.US_ASCII);
    }

    private static String randomDigits(Random rnd, int len) {
        StringBuilder sb = new StringBuilder(len);
        sb.append((char) ('1' + rnd.nextInt(9)));
        for (int i = 1; i < len; i++) {
            sb.append((char) ('0' + rnd.nextInt(10)));
        }
        return sb.toString();
    }

    // --- Tier 2: 20-34 digit (IEEE decimal128) ---

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int cursor_readBigDecimal_128bit() {
        JqValues.JqCursor c = JqValues.strictCursor(dec128ArrayJson);
        c.beginArray();
        int acc = 0;
        while (c.nextElement()) {
            acc += c.readBigDecimal().scale();
        }
        return acc;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int jdk_newBigDecimal_128bit() {
        int acc = 0;
        for (String s : dec128Strings) {
            acc += new BigDecimal(s).scale();
        }
        return acc;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int cursor_readBigInteger_128bit() {
        JqValues.JqCursor c = JqValues.strictCursor(int128ArrayJson);
        c.beginArray();
        int acc = 0;
        while (c.nextElement()) {
            acc += c.readBigInteger().signum();
        }
        return acc;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int jdk_newBigInteger_128bit() {
        int acc = 0;
        for (String s : int128Strings) {
            acc += new BigInteger(s).signum();
        }
        return acc;
    }

    // --- Tier 3: 150-digit (128-byte pooled buffer) ---

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int cursor_readBigDecimal_150d() {
        JqValues.JqCursor c = JqValues.strictCursor(dec150ArrayJson);
        c.beginArray();
        int acc = 0;
        while (c.nextElement()) {
            acc += c.readBigDecimal().scale();
        }
        return acc;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int jdk_newBigDecimal_150d() {
        int acc = 0;
        for (String s : dec150Strings) {
            acc += new BigDecimal(s).scale();
        }
        return acc;
    }

    // --- End-to-end 20-34 digit DTO ---

    @Benchmark
    public LedgerDto dto_decimal128_direct() {
        int i = dtoIdx;
        dtoIdx = (i + 1) & (BATCH - 1);
        return directMapper.fromJsonStrict(ledgerDtoJson[i], LedgerDto.class);
    }

    @Benchmark
    public LedgerDto dto_decimal128_reflection_direct() {
        int i = dtoIdx;
        dtoIdx = (i + 1) & (BATCH - 1);
        return treeMapper.fromJsonStrict(ledgerDtoJson[i], LedgerDto.class);
    }

    @Benchmark
    public LedgerDto dto_decimal128_tree() {
        int i = dtoIdx;
        dtoIdx = (i + 1) & (BATCH - 1);
        return directMapper.fromJqValue(JqValues.parseStrict(ledgerDtoJson[i]), LedgerDto.class);
    }

    // --- Tier 4: > 308 digits O(n^1.5) divide-and-conquer vs JDK O(n^2) ---

    @Benchmark
    public BigDecimal cursor_readBigDecimal_500d() {
        JqValues.JqCursor c = JqValues.strictCursor(dec500Bytes, WIDE);
        c.beginDocument();
        return c.readBigDecimal();
    }

    @Benchmark
    public BigDecimal jdk_newBigDecimal_500d() {
        return new BigDecimal(dec500String);
    }

    @Benchmark
    public BigDecimal cursor_readBigDecimal_2000d() {
        JqValues.JqCursor c = JqValues.strictCursor(dec2000Bytes, WIDE);
        c.beginDocument();
        return c.readBigDecimal();
    }

    @Benchmark
    public BigDecimal jdk_newBigDecimal_2000d() {
        return new BigDecimal(dec2000String);
    }

    @Benchmark
    public BigDecimal cursor_readBigDecimal_10000d() {
        JqValues.JqCursor c = JqValues.strictCursor(dec10000Bytes, WIDE);
        c.beginDocument();
        return c.readBigDecimal();
    }

    @Benchmark
    public BigDecimal jdk_newBigDecimal_10000d() {
        return new BigDecimal(dec10000String);
    }

    @Benchmark
    public BigDecimal deferred_materialize_10000d() {
        return JqValues.parseStrict(int10000Bytes, WIDE).decimalValue();
    }

    @Benchmark
    public BigInteger jdk_newBigInteger_10000d() {
        return new BigInteger(int10000String);
    }
}

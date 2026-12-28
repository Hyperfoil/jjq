package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqNumber;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * Benchmarks direct {@link ByteOutput} {@link BigDecimal} and {@link BigInteger}
 * serialization (issue #351) against the previous {@link JqNumber}/{@link String}
 * allocation paths, reporting both latency and per-op allocation via {@code -prof gc}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class JqWriteBigNumberBenchmark {

    @Param({"prices", "compact18", "large40", "scientific"})
    String decimalDist;

    private static final int SAMPLES = 1024;
    private static final int MASK = SAMPLES - 1;

    private BigDecimal[] decimals;
    private long[] compactUnscaled;
    private int[] compactScales;
    private BigInteger[] compactBigInts;
    private BigInteger[] largeBigInts;
    private LedgerRecord[] records;
    private JqMapper mapper;
    private ByteOutput out;
    private int idx;

    public record LedgerRecord(
            BigDecimal amount,
            BigDecimal tax,
            BigDecimal total,
            BigInteger sequence
    ) {}

    @Setup
    public void setup() {
        Random rnd = new Random(35100);
        decimals = new BigDecimal[SAMPLES];
        compactUnscaled = new long[SAMPLES];
        compactScales = new int[SAMPLES];
        compactBigInts = new BigInteger[SAMPLES];
        largeBigInts = new BigInteger[SAMPLES];
        records = new LedgerRecord[SAMPLES];

        for (int i = 0; i < SAMPLES; i++) {
            long u = rnd.nextLong(1, 10_000_000L);
            if (rnd.nextBoolean()) u = -u;
            compactUnscaled[i] = u;
            compactScales[i] = 2;

            decimals[i] = switch (decimalDist) {
                case "prices" -> BigDecimal.valueOf(u, 2); // 10% end in 0 (trailing zero strip)
                case "compact18" -> {
                    long c = rnd.nextLong(100_000_000_000_000L, 999_999_999_999_999_999L);
                    if (rnd.nextBoolean()) c = -c;
                    yield BigDecimal.valueOf(c, 4);
                }
                case "large40" -> {
                    BigInteger bi = new BigInteger(130, rnd).add(BigInteger.TEN.pow(38));
                    if (rnd.nextBoolean()) bi = bi.negate();
                    yield new BigDecimal(bi, 10);
                }
                case "scientific" -> {
                    long c = rnd.nextLong(1, 1_000_000L);
                    if (rnd.nextBoolean()) c = -c;
                    yield BigDecimal.valueOf(c, rnd.nextBoolean() ? 25 : -25);
                }
                default -> throw new IllegalStateException(decimalDist);
            };

            compactBigInts[i] = BigInteger.valueOf(rnd.nextLong());
            largeBigInts[i] = new BigInteger(130, rnd).add(BigInteger.TEN.pow(38));
            if (rnd.nextBoolean()) largeBigInts[i] = largeBigInts[i].negate();

            BigDecimal amt = BigDecimal.valueOf(rnd.nextLong(100, 1_000_000L), 2);
            BigDecimal tax = BigDecimal.valueOf(rnd.nextLong(10, 100_000L), 2);
            records[i] = new LedgerRecord(amt, tax, amt.add(tax), compactBigInts[i]);
        }
        mapper = JqMapper.create();
        out = new ByteOutput(256);
    }

    private int next() {
        int i = idx;
        idx = (i + 1) & MASK;
        return i;
    }

    /** Direct #351 jq-normalized BigDecimal serialization into ByteOutput. */
    @Benchmark
    public int bigDecimal_direct() {
        out.reset();
        out.writeBigDecimal(decimals[next()]);
        return out.size();
    }

    /** Legacy pre-#351 path: stripTrailingZeros + toPlainString/toString + writeAsciiString. */
    @Benchmark
    public int bigDecimal_legacy() {
        BigDecimal bd = decimals[next()];
        out.reset();
        BigDecimal stripped = bd.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            if (stripped.scale() < -20) {
                out.writeAsciiString(stripped.toString());
            } else {
                out.writeAsciiString(stripped.toBigInteger().toString());
            }
        } else if (stripped.scale() > 20) {
            out.writeAsciiString(stripped.toString());
        } else {
            out.writeAsciiString(stripped.toPlainString());
        }
        return out.size();
    }

    /** Direct #351 scale-preserving (JSON-B) serialization on fresh uncached compact BigDecimal. */
    @Benchmark
    public int javaBigDecimal_fresh_direct() {
        int i = next();
        BigDecimal bd = BigDecimal.valueOf(compactUnscaled[i], compactScales[i]);
        out.reset();
        out.writeJavaBigDecimal(bd);
        return out.size();
    }

    /** Legacy scale-preserving serialization (bd.toString()) on fresh uncached compact BigDecimal. */
    @Benchmark
    public int javaBigDecimal_fresh_legacyToString() {
        int i = next();
        BigDecimal bd = BigDecimal.valueOf(compactUnscaled[i], compactScales[i]);
        out.reset();
        out.writeAsciiString(bd.toString());
        return out.size();
    }

    /** Direct #351 compact BigInteger (bitLength < 64) serialization. */
    @Benchmark
    public int bigInteger_compact_direct() {
        out.reset();
        out.writeBigInteger(compactBigInts[next()]);
        return out.size();
    }

    /** Legacy compact BigInteger serialization via BigInteger.toString(). */
    @Benchmark
    public int bigInteger_compact_legacyToString() {
        out.reset();
        out.writeAsciiString(compactBigInts[next()].toString());
        return out.size();
    }

    /** Direct #351 large 40-digit BigInteger serialization. */
    @Benchmark
    public int bigInteger_large40_direct() {
        out.reset();
        out.writeBigInteger(largeBigInts[next()]);
        return out.size();
    }

    /** Legacy large 40-digit BigInteger serialization via BigInteger.toString(). */
    @Benchmark
    public int bigInteger_large40_legacyToString() {
        out.reset();
        out.writeAsciiString(largeBigInts[next()].toString());
        return out.size();
    }

    /** End-to-end JqMapper.appendJsonBytes on a record with 3 BigDecimal + 1 BigInteger fields. */
    @Benchmark
    public int mapperRecord_appendJsonBytes() {
        out.reset();
        mapper.appendJsonBytes(records[next()], out);
        return out.size();
    }

    /** Legacy JqNumber.of(bd) tree allocation + appendToBytes equivalent for comparison. */
    @Benchmark
    public int mapperRecord_treeToJqValue() {
        out.reset();
        mapper.toJqValue(records[next()]).appendToBytes(out);
        return out.size();
    }
}

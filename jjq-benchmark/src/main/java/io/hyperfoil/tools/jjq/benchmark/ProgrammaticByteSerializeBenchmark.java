package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqBoolean;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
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

import java.util.AbstractList;
import java.util.RandomAccess;
import java.util.concurrent.TimeUnit;

/**
 * Benchmarks {@link JqValues#serializeToByteOutput(JqValue)} for programmatically
 * constructed {@link JqArray} and {@link JqObject} trees where
 * {@link JqValue#estimatedSizeInBytes()} is {@code 1} (issue #331).
 *
 * <ul>
 *   <li>{@code leafObjects_4mb}: ~4 MB programmatic array of {@code JqObject.ofArrays} rows (h5m bulk-import shape)</li>
 *   <li>{@code leafObjects_1_5mb}: ~1.5 MB programmatic array (just above 1 MB pool cap)</li>
 *   <li>{@code leafObjects_500kb}: ~500 KB programmatic array (medium container within 1 MB cap)</li>
 *   <li>{@code numbersArray_2mb}: ~1.7 MB programmatic array of 200K numbers</li>
 *   <li>{@code wrapperObject_2mb}: 4-field programmatic root object wrapping a ~2 MB array</li>
 *   <li>{@code lazyList_2mb}: ~2 MB opaque {@code externalList} array (tests unexpected &gt;1 MB handoff)</li>
 *   <li>{@code smallProgrammaticObject}: tiny 5-field programmatic object (regression guard)</li>
 * </ul>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgs = {"-Xms2g", "-Xmx2g"})
@State(Scope.Benchmark)
public class ProgrammaticByteSerializeBenchmark {

    private JqValue leafObjects4Mb;
    private JqValue leafObjects1_5Mb;
    private JqValue leafObjects500Kb;
    private JqValue numbersArray2Mb;
    private JqValue wrapperObject2Mb;
    private JqValue lazyList2Mb;
    private JqValue smallProgrammaticObject;

    @Setup(Level.Trial)
    public void setup() {
        leafObjects4Mb = buildLeafObjectArray(2500);
        leafObjects1_5Mb = buildLeafObjectArray(1000);
        leafObjects500Kb = buildLeafObjectArray(320);

        JqValue[] nums = new JqValue[200_000];
        for (int i = 0; i < nums.length; i++) {
            nums[i] = (i & 3) == 0 ? JqNumber.of(i * 0.125 + 100.5) : JqNumber.of(100_000L + i);
        }
        numbersArray2Mb = JqArray.ofTrusted(nums);

        JqArray inner2Mb = buildLeafObjectArray(1300);
        wrapperObject2Mb = JqObject.ofEntries(
                "runId", 4242,
                "schema", "urn:h5m:benchmark:1.0",
                "active", true,
                "samples", inner2Mb);

        JqValue[] lazyBacking = new JqValue[1300];
        for (int i = 0; i < lazyBacking.length; i++) {
            lazyBacking[i] = inner2Mb.elementAt(i);
        }
        lazyList2Mb = JqArray.ofTrusted(new OpaqueList(lazyBacking));

        smallProgrammaticObject = JqObject.ofEntries(
                "id", 42,
                "name", "hero",
                "level", 99,
                "active", true,
                "tag", "fast");
    }

    private static JqArray buildLeafObjectArray(int count) {
        String[] sharedKeys = {
                "timestamp", "host", "subsystem", "metric", "phase",
                "min", "mean", "p50", "p90", "p99", "max",
                "count", "errors", "valid", "note", "payload"
        };
        JqValue[] rows = new JqValue[count];
        for (int i = 0; i < count; i++) {
            JqValue[] vals = new JqValue[]{
                    JqNumber.of(1_700_000_000_000L + i * 1000L),
                    JqString.of("worker-node-" + (i & 15) + ".cluster.internal"),
                    JqString.of("http.client.pool"),
                    JqString.of("request.latency.microseconds.bucket_" + (i % 64)),
                    JqString.of((i & 1) == 0 ? "steady-state" : "ramp-up"),
                    JqNumber.of(12.5 + (i % 17) * 0.25),
                    JqNumber.of(145.75 + (i % 97) * 0.5),
                    JqNumber.of(120.0 + (i % 50)),
                    JqNumber.of(240.25 + (i % 80)),
                    JqNumber.of(480.5 + (i % 120)),
                    JqNumber.of(910.125 + (i % 200)),
                    JqNumber.of(50_000L + i),
                    JqNumber.of(i % 7),
                    JqBoolean.of((i & 3) != 0),
                    (i % 10) == 0 ? JqNull.NULL : JqString.of("ok-run-" + i),
                    JqString.of("k".repeat(120) + "-" + i + "-" + "v".repeat(120) + "-" + "m".repeat(900))
            };
            rows[i] = JqObject.ofArrays(sharedKeys, vals, sharedKeys.length);
        }
        return JqArray.ofTrusted(rows);
    }

    private static final class OpaqueList extends AbstractList<JqValue> implements RandomAccess {
        private final JqValue[] items;

        OpaqueList(JqValue[] items) {
            this.items = items;
        }

        @Override
        public JqValue get(int index) {
            return items[index];
        }

        @Override
        public int size() {
            return items.length;
        }
    }

    @Benchmark
    public JqValues.SerializedBytes leafObjects_4mb() {
        return JqValues.serializeToByteOutput(leafObjects4Mb);
    }

    @Benchmark
    public JqValues.SerializedBytes leafObjects_1_5mb() {
        return JqValues.serializeToByteOutput(leafObjects1_5Mb);
    }

    @Benchmark
    public JqValues.SerializedBytes leafObjects_500kb() {
        return JqValues.serializeToByteOutput(leafObjects500Kb);
    }

    @Benchmark
    public JqValues.SerializedBytes numbersArray_2mb() {
        return JqValues.serializeToByteOutput(numbersArray2Mb);
    }

    @Benchmark
    public JqValues.SerializedBytes wrapperObject_2mb() {
        return JqValues.serializeToByteOutput(wrapperObject2Mb);
    }

    @Benchmark
    public JqValues.SerializedBytes lazyList_2mb() {
        return JqValues.serializeToByteOutput(lazyList2Mb);
    }

    @Benchmark
    public JqValues.SerializedBytes smallProgrammaticObject() {
        return JqValues.serializeToByteOutput(smallProgrammaticObject);
    }
}

package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqServerMessageBodyReader;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqServerMessageBodyWriter;
import org.openjdk.jmh.annotations.*;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.concurrent.TimeUnit;

/**
 * Writeability/dispatch verdict cache under multi-endpoint load (issue
 * #271): alternating parameterized endpoints ({@code List<A>},
 * {@code List<B>}, {@code Map<String, C>}) defeat the old 1-slot
 * {@code volatile Last*} fast path, forcing a
 * {@code ConcurrentHashMap.get} (recursive ParameterizedType hashing) plus
 * a fresh {@code Last*} allocation plus a shared volatile write per
 * lookup. The flat identity table serves the same alternation with zero
 * allocation, zero volatile writes, and zero hashing.
 *
 * <pre>{@code
 * mvn package -pl jjq-core,jjq-jackson,jjq-fastjson2,jjq-mapper,jjq-mapper-processor,jjq-jakarta,jjq-quarkus/runtime,jjq-quarkus/deployment,jjq-benchmark -DskipTests -Pbenchmark
 * java -jar jjq-benchmark/target/jjq-benchmark-*.jar RestVerdictCacheBenchmark -prof gc
 * }</pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgs = {"-Xmx2g", "-Xms2g"})
@State(Scope.Benchmark)
public class RestVerdictCacheBenchmark {

    @JqMapped
    public record OrderDto(String id, int quantity) {}

    @JqMapped
    public record UserDto(String name, int age) {}

    @JqMapped
    public record ItemDto(String sku, double price) {}

    private JqMapper mapper;
    private Type listOrders;
    private Type listUsers;
    private Type listItems;
    private Type mapUsers;
    /** Alternating (raw, generic) endpoint pairs — raw class matches each generic type's raw type. */
    private Class<?>[] alternatingRaws;
    private Type[] alternating;
    private JjqServerMessageBodyWriter writer;
    private JjqServerMessageBodyReader reader;

    /** Constant generic type singleton, the shape Quarkus REST passes per endpoint. */
    private static final class Generic implements ParameterizedType {
        private final Class<?> raw;
        private final Type[] args;

        Generic(Class<?> raw, Type... args) {
            this.raw = raw;
            this.args = args;
        }

        @Override public Type[] getActualTypeArguments() { return args; }
        @Override public Type getRawType() { return raw; }
        @Override public Type getOwnerType() { return null; }
    }

    @Setup
    public void setup() {
        mapper = JqMapper.create();
        listOrders = new Generic(java.util.List.class, OrderDto.class);
        listUsers = new Generic(java.util.List.class, UserDto.class);
        listItems = new Generic(java.util.List.class, ItemDto.class);
        mapUsers = new Generic(java.util.Map.class, String.class, UserDto.class);
        alternating = new Type[]{listOrders, listUsers, mapUsers, listItems};
        alternatingRaws = new Class<?>[]{java.util.List.class, java.util.List.class,
                java.util.Map.class, java.util.List.class};
        writer = new JjqServerMessageBodyWriter(mapper);
        reader = new JjqServerMessageBodyReader(mapper);
    }

    /** Steady-state single-endpoint hit (the old 1-slot's best case). */
    @Benchmark
    public boolean writer_singleEndpoint() {
        return writer.isWriteable(java.util.List.class, listOrders, (java.lang.annotation.Annotation[]) null, null);
    }

    /** Four parameterized endpoints alternating per request: the #271 shape. */
    @Benchmark
    public boolean writer_fourEndpointsAlternating() {
        boolean r = false;
        for (int i = 0; i < alternating.length; i++) {
            r ^= writer.isWriteable(alternatingRaws[i], alternating[i],
                    (java.lang.annotation.Annotation[]) null, null);
        }
        return r;
    }

    /** Reader verdicts (isReadable + readFrom consult the cache twice per request). */
    @Benchmark
    public boolean reader_fourEndpointsAlternating() {
        boolean any = false;
        for (int i = 0; i < alternating.length; i++) {
            any |= reader.isReadable(alternatingRaws[i], alternating[i],
                    (java.lang.annotation.Annotation[]) null, null);
        }
        return any;
    }
}

package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyWriter;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqType;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import org.openjdk.jmh.annotations.*;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Dispatch overhead of the default-mode REST JSON writers (issue #269):
 * every response consults {@code CollectionSupport.isDirectlyMappable}
 * (three {@code Class.isAnnotationPresent} lookups) through
 * {@code JqMappedMessageBodyWriter.handlesType} / {@code serializeBody}
 * and the reader's {@code dispatchMode}. The fix caches the verdict in a
 * {@code ClassValue}; these rows measure the dispatch alone, with the
 * payload shapes the issue calls out.
 *
 * <pre>{@code
 * mvn package -pl jjq-core,jjq-jackson,jjq-fastjson2,jjq-mapper,jjq-jakarta,jjq-quarkus/runtime,jjq-quarkus/deployment,jjq-benchmark -DskipTests -Pbenchmark
 * java -jar jjq-benchmark/target/jjq-benchmark-*.jar RestWriterDispatchBenchmark -prof gc
 * }</pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgs = {"-Xmx2g", "-Xms2g"})
@State(Scope.Benchmark)
public class RestWriterDispatchBenchmark {

    @JqMapped
    public record UserDto(String name, int age, boolean active) {}

    @JqType(discriminator = "method", existingProperty = true, mappings = {
            @io.hyperfoil.tools.jjq.mapper.JqSubtype(value = "A", type = KindA.class),
            @io.hyperfoil.tools.jjq.mapper.JqSubtype(value = "B", type = KindB.class)
    })
    public sealed interface KindFamily permits KindA, KindB {}
    public record KindA(String method, String a) implements KindFamily {}
    public record KindB(String method, String b) implements KindFamily {}

    private JqMapper mapper;
    private Type listOfUsers;
    private Type mapOfUsers;
    private List<UserDto> users;
    private List<KindFamily> family;
    private ByteOutput out;

    @Setup
    public void setup() {
        mapper = JqMapper.create();
        listOfUsers = new ParameterizedType() {
            @Override public Type[] getActualTypeArguments() { return new Type[]{UserDto.class}; }
            @Override public Type getRawType() { return List.class; }
            @Override public Type getOwnerType() { return null; }
        };
        mapOfUsers = new ParameterizedType() {
            @Override public Type[] getActualTypeArguments() { return new Type[]{String.class, UserDto.class}; }
            @Override public Type getRawType() { return java.util.Map.class; }
            @Override public Type getOwnerType() { return null; }
        };
        users = new ArrayList<>();
        for (int i = 0; i < 3; i++) users.add(new UserDto("u" + i, i, true));
        family = new ArrayList<>();
        for (int i = 0; i < 3; i++) family.add(new KindA("A", "x" + i));
        out = new ByteOutput(64);
    }

    // ---- handlesType (the per-response writability verdict) ----

    /** @JqMapped record hit: previously three isAnnotationPresent calls per response. */
    @Benchmark
    public boolean handles_jqMapped() {
        return JqMappedMessageBodyWriter.handlesType(UserDto.class, UserDto.class);
    }

    /** @JqType family hit. */
    @Benchmark
    public boolean handles_jqType() {
        return JqMappedMessageBodyWriter.handlesType(KindFamily.class, KindFamily.class);
    }

    /** List<@JqMapped>: runtime ArrayList misses all three lookups, then the element check runs. */
    @Benchmark
    public boolean handles_listOfMapped() {
        return JqMappedMessageBodyWriter.handlesType(ArrayList.class, listOfUsers);
    }

    /** Map<String, @JqMapped>: HashMap runtime class. */
    @Benchmark
    public boolean handles_mapOfMapped() {
        return JqMappedMessageBodyWriter.handlesType(java.util.HashMap.class, mapOfUsers);
    }

    /** Negative control: unannotated scalar stays a decline. */
    @Benchmark
    public boolean handles_plainString() {
        return JqMappedMessageBodyWriter.handlesType(String.class, String.class);
    }

    // ---- dispatchMode (the per-request readability verdict) ----

    @Benchmark
    public int dispatch_listOfMapped() {
        return JqMappedMessageBodyReader.dispatchMode(ArrayList.class, listOfUsers);
    }

    // ---- serializeBody dispatch (the per-response route selection) ----

    /** The per-response dispatch itself: route a @JqMapped single object. */
    @Benchmark
    public Object serialize_jqMapped() {
        out.reset();
        JqMappedMessageBodyWriter.serializeBody(mapper, users.get(0), UserDto.class, out);
        return out;
    }

    /** Route a List<@JqMapped> response (isDirectlyMappable miss + instanceof Collection). */
    @Benchmark
    public Object serialize_listOfMapped() {
        out.reset();
        JqMappedMessageBodyWriter.serializeBody(mapper, users, ArrayList.class, out);
        return out;
    }

    /**
     * Route a @JqType family response. Note: this intentionally measures the
     * real default-mode route — the Quarkus server writer passes
     * {@code value.getClass()} (the unannotated runtime record, here KindA),
     * so {@code isDirectlyMappable} misses and the body serializes through
     * the tree fallback exactly as the issue describes ("1-2
     * isAnnotationPresent calls miss on every request"). Annotating the
     * member records with @JqMapped would exercise appendJsonBytes instead;
     * that is a potential writer improvement, not current behavior.
     */
    @Benchmark
    public Object serialize_jqType() {
        out.reset();
        JqMappedMessageBodyWriter.serializeBody(mapper, family.get(0), KindA.class, out);
        return out;
    }
}

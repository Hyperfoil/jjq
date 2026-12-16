package io.hyperfoil.tools.jjq.benchmark;

import java.util.List;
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

import io.hyperfoil.tools.jjq.jsonb.JjqJsonbProvider;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.annotation.JsonbProperty;
import tools.jackson.databind.ObjectMapper;

/**
 * Jakarta JSON-B provider comparison on a representative REST payload:
 * jjq-jsonb vs Eclipse Yasson 3 vs Jackson 3 (issue #317).
 *
 * <pre>{@code
 * mvn package -pl jjq-benchmark -am -DskipTests -Pbenchmark
 * java -jar jjq-benchmark/target/jjq-benchmark-*.jar JsonbProviderBenchmark
 * }</pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgs = {"-Xmx2g", "-Xms2g"})
@State(Scope.Benchmark)
public class JsonbProviderBenchmark {

    public static class Payload {
        @JsonbProperty("display_name")
        public String displayName;
        public int age;
        public double score;
        public boolean active;
        public String email;
        public List<String> tags;

        public Payload() {}

        public Payload(String displayName, int age, double score, boolean active,
                String email, List<String> tags) {
            this.displayName = displayName;
            this.age = age;
            this.score = score;
            this.active = active;
            this.email = email;
            this.tags = tags;
        }
    }

    private Jsonb jjq;
    private Jsonb yasson;
    private ObjectMapper jackson;
    private Payload payload;
    private String json;

    @Setup(Level.Trial)
    public void setup() {
        jjq = new JjqJsonbProvider().create().build();
        yasson = new org.eclipse.yasson.JsonBindingProvider().create().build();
        jackson = new ObjectMapper();
        payload = new Payload("Ada Lovelace", 36, 98.5, true,
                "ada@example.com", List.of("math", "history", "computing"));
        json = jjq.toJson(payload);
    }

    @Benchmark
    public String serialize_jjq() {
        return jjq.toJson(payload);
    }

    @Benchmark
    public String serialize_yasson() {
        return yasson.toJson(payload);
    }

    @Benchmark
    public String serialize_jackson3() {
        return jackson.writeValueAsString(payload);
    }

    @Benchmark
    public Payload deserialize_jjq() {
        return jjq.fromJson(json, Payload.class);
    }

    @Benchmark
    public Payload deserialize_yasson() {
        return yasson.fromJson(json, Payload.class);
    }

    @Benchmark
    public Payload deserialize_jackson3() {
        return jackson.readValue(json, Payload.class);
    }
}

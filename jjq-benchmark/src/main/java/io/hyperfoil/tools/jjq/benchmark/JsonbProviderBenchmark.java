package io.hyperfoil.tools.jjq.benchmark;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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

import com.fasterxml.jackson.annotation.JsonProperty;

import io.hyperfoil.tools.jjq.jsonb.JjqJsonbProvider;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.TypeToken;
import io.hyperfoil.tools.jjq.mapper.jackson.JacksonAnnotationBridge;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.annotation.JsonbProperty;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Apples-to-apples JSON-B vs jjq-mapper (Jackson bridge, reflective &amp;
 * generated) vs Jackson 3 vs Eclipse Yasson 3 comparison across single POJOs
 * (with and without {@code double} fields), UTF-8 byte/stream I/O, and
 * 50-element lists.
 *
 * <pre>{@code
 * ./mvnw package -pl jjq-benchmark -am -DskipTests -Pbenchmark
 * java -jar jjq-benchmark/target/jjq-benchmark-*.jar JsonbProviderBenchmark -prof gc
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
        @JsonProperty("display_name")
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

    /** Twin of {@link Payload} with {@code int score} to isolate {@code double} converter cost. */
    public static class PayloadInt {
        @JsonbProperty("display_name")
        @JsonProperty("display_name")
        public String displayName;
        public int age;
        public int score;
        public boolean active;
        public String email;
        public List<String> tags;

        public PayloadInt() {}

        public PayloadInt(String displayName, int age, int score, boolean active,
                String email, List<String> tags) {
            this.displayName = displayName;
            this.age = age;
            this.score = score;
            this.active = active;
            this.email = email;
            this.tags = tags;
        }
    }

    private Jsonb jjqJsonb;
    private Jsonb yasson;
    private JqMapper jjqMapper;
    private ObjectMapper jackson3;

    private Payload payload;
    private BenchmarkRecords.GenJsonbPayload genPayload;
    private PayloadInt payloadInt;
    private List<Payload> payloadList;
    private List<BenchmarkRecords.GenJsonbPayload> genPayloadList;

    private String json;
    private byte[] jsonBytes;
    private String jsonInt;
    private byte[] jsonIntBytes;
    private byte[] listBytes;

    private Type listPayloadType;
    private Type listGenPayloadType;
    private TypeReference<List<Payload>> jacksonListRef;

    private ByteArrayOutputStream reusableOut;

    @Setup(Level.Trial)
    public void setup() {
        jjqJsonb = new JjqJsonbProvider().create().build();
        yasson = new org.eclipse.yasson.JsonBindingProvider().create().build();
        jjqMapper = JqMapper.builder().bridge(new JacksonAnnotationBridge()).build();
        jackson3 = new ObjectMapper();

        payload = new Payload("Ada Lovelace", 36, 98.5, true,
                "ada@example.com", List.of("math", "history", "computing"));
        genPayload = new BenchmarkRecords.GenJsonbPayload("Ada Lovelace", 36, 98.5, true,
                "ada@example.com", List.of("math", "history", "computing"));
        payloadInt = new PayloadInt("Ada Lovelace", 36, 98, true,
                "ada@example.com", List.of("math", "history", "computing"));

        payloadList = new ArrayList<>(50);
        genPayloadList = new ArrayList<>(50);
        for (int i = 0; i < 50; i++) {
            List<String> tags = List.of("tag-" + i, "history", "computing");
            payloadList.add(new Payload("Ada Lovelace " + i, 20 + i, 80.5 + i * 0.25, (i & 1) == 0,
                    "ada" + i + "@example.com", tags));
            genPayloadList.add(new BenchmarkRecords.GenJsonbPayload("Ada Lovelace " + i, 20 + i,
                    80.5 + i * 0.25, (i & 1) == 0, "ada" + i + "@example.com", tags));
        }

        json = jjqJsonb.toJson(payload);
        jsonBytes = json.getBytes(StandardCharsets.UTF_8);
        jsonInt = jjqJsonb.toJson(payloadInt);
        jsonIntBytes = jsonInt.getBytes(StandardCharsets.UTF_8);
        listBytes = jjqJsonb.toJson(payloadList).getBytes(StandardCharsets.UTF_8);

        listPayloadType = new TypeToken<List<Payload>>() {}.getType();
        listGenPayloadType = new TypeToken<List<BenchmarkRecords.GenJsonbPayload>>() {}.getType();
        jacksonListRef = new TypeReference<>() {};
        reusableOut = new ByteArrayOutputStream(16_384);

        // Verify parity across all engines before measuring.
        verify("jjq-jsonb", jjqJsonb.fromJson(json, Payload.class));
        verify("jjq-mapper", jjqMapper.fromJson(jsonBytes, Payload.class));
        verify("jackson3", jackson3.readValue(jsonBytes, Payload.class));
        verify("yasson", yasson.fromJson(json, Payload.class));
        BenchmarkRecords.GenJsonbPayload genCheck =
                jjqMapper.fromJson(jsonBytes, BenchmarkRecords.GenJsonbPayload.class);
        if (!"Ada Lovelace".equals(genCheck.getDisplayName()) || genCheck.getScore() != 98.5) {
            throw new IllegalStateException("jjq-gen parity mismatch: " + genCheck.getDisplayName());
        }
    }

    private static void verify(String label, Payload p) {
        if (!"Ada Lovelace".equals(p.displayName) || p.age != 36 || p.score != 98.5
                || !p.active || !"ada@example.com".equals(p.email)
                || p.tags == null || p.tags.size() != 3) {
            throw new IllegalStateException(label + " parity mismatch: " + p.displayName);
        }
    }

    // ---- 1. Single Payload (with double), String ----

    @Benchmark
    public String ser_str_jjq_jsonb() {
        return jjqJsonb.toJson(payload);
    }

    @Benchmark
    public String ser_str_jjq_mapper() {
        return jjqMapper.toJson(payload);
    }

    @Benchmark
    public String ser_str_jjq_gen() {
        return jjqMapper.toJson(genPayload);
    }

    @Benchmark
    public String ser_str_jackson3() {
        return jackson3.writeValueAsString(payload);
    }

    @Benchmark
    public String ser_str_yasson() {
        return yasson.toJson(payload);
    }

    @Benchmark
    public Payload deser_str_jjq_jsonb() {
        return jjqJsonb.fromJson(json, Payload.class);
    }

    @Benchmark
    public Payload deser_str_jjq_mapper() {
        return jjqMapper.fromJson(json, Payload.class);
    }

    @Benchmark
    public BenchmarkRecords.GenJsonbPayload deser_str_jjq_gen() {
        return jjqMapper.fromJson(json, BenchmarkRecords.GenJsonbPayload.class);
    }

    @Benchmark
    public Payload deser_str_jackson3() {
        return jackson3.readValue(json, Payload.class);
    }

    @Benchmark
    public Payload deser_str_yasson() {
        return yasson.fromJson(json, Payload.class);
    }

    // ---- 2. Single Payload (with double), UTF-8 bytes / stream (REST path) ----

    @Benchmark
    public int ser_bytes_jjq_jsonb() {
        reusableOut.reset();
        jjqJsonb.toJson(payload, reusableOut);
        return reusableOut.size();
    }

    @Benchmark
    public int ser_bytes_jjq_mapper() {
        return jjqMapper.toJsonBytes(payload).length;
    }

    @Benchmark
    public int ser_bytes_jjq_gen() {
        return jjqMapper.toJsonBytes(genPayload).length;
    }

    @Benchmark
    public int ser_bytes_jackson3() {
        return jackson3.writeValueAsBytes(payload).length;
    }

    @Benchmark
    public int ser_bytes_yasson() {
        reusableOut.reset();
        yasson.toJson(payload, reusableOut);
        return reusableOut.size();
    }

    @Benchmark
    public Payload deser_bytes_jjq_jsonb() {
        return jjqJsonb.fromJson(new ByteArrayInputStream(jsonBytes), Payload.class);
    }

    @Benchmark
    public Payload deser_bytes_jjq_mapper() {
        return jjqMapper.fromJson(jsonBytes, Payload.class);
    }

    @Benchmark
    public BenchmarkRecords.GenJsonbPayload deser_bytes_jjq_gen() {
        return jjqMapper.fromJson(jsonBytes, BenchmarkRecords.GenJsonbPayload.class);
    }

    @Benchmark
    public Payload deser_bytes_jackson3() {
        return jackson3.readValue(jsonBytes, Payload.class);
    }

    @Benchmark
    public Payload deser_bytes_yasson() {
        return yasson.fromJson(new ByteArrayInputStream(jsonBytes), Payload.class);
    }

    // ---- 3. Single PayloadInt (no double), UTF-8 bytes / stream ----

    @Benchmark
    public int ser_int_bytes_jjq_jsonb() {
        reusableOut.reset();
        jjqJsonb.toJson(payloadInt, reusableOut);
        return reusableOut.size();
    }

    @Benchmark
    public int ser_int_bytes_jjq_mapper() {
        return jjqMapper.toJsonBytes(payloadInt).length;
    }

    @Benchmark
    public int ser_int_bytes_jackson3() {
        return jackson3.writeValueAsBytes(payloadInt).length;
    }

    @Benchmark
    public PayloadInt deser_int_bytes_jjq_jsonb() {
        return jjqJsonb.fromJson(new ByteArrayInputStream(jsonIntBytes), PayloadInt.class);
    }

    @Benchmark
    public PayloadInt deser_int_bytes_jjq_mapper() {
        return jjqMapper.fromJson(jsonIntBytes, PayloadInt.class);
    }

    @Benchmark
    public PayloadInt deser_int_bytes_jackson3() {
        return jackson3.readValue(jsonIntBytes, PayloadInt.class);
    }

    // ---- 4. List<Payload> (50 objects), UTF-8 bytes / stream ----

    @Benchmark
    public int ser_list_jjq_jsonb() {
        reusableOut.reset();
        jjqJsonb.toJson(payloadList, reusableOut);
        return reusableOut.size();
    }

    @Benchmark
    public int ser_list_jjq_mapper() {
        return jjqMapper.toJsonBytes(payloadList).length;
    }

    @Benchmark
    public int ser_list_jjq_gen() {
        return jjqMapper.toJsonBytes(genPayloadList).length;
    }

    @Benchmark
    public int ser_list_jackson3() {
        return jackson3.writeValueAsBytes(payloadList).length;
    }

    @Benchmark
    public int ser_list_yasson() {
        reusableOut.reset();
        yasson.toJson(payloadList, reusableOut);
        return reusableOut.size();
    }

    @Benchmark
    public List<Payload> deser_list_jjq_jsonb() {
        return jjqJsonb.fromJson(new ByteArrayInputStream(listBytes), listPayloadType);
    }

    @Benchmark
    public List<Payload> deser_list_jjq_mapper() {
        return jjqMapper.fromJson(listBytes, listPayloadType);
    }

    @Benchmark
    public List<BenchmarkRecords.GenJsonbPayload> deser_list_jjq_gen() {
        return jjqMapper.fromJson(listBytes, listGenPayloadType);
    }

    @Benchmark
    public List<Payload> deser_list_jackson3() {
        return jackson3.readValue(listBytes, jacksonListRef);
    }

    @Benchmark
    public List<Payload> deser_list_yasson() {
        return yasson.fromJson(new ByteArrayInputStream(listBytes), listPayloadType);
    }
}

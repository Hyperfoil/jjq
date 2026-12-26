package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.jakarta.JqValueFormatMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import org.hibernate.type.descriptor.java.JavaType;
import org.openjdk.jmh.annotations.*;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Hibernate JSON-column access through {@link JqValueFormatMapper} (issue
 * #273): collection/map columns previously serialized into a UTF-8
 * {@code ByteOutput} and decoded back with {@code new String(..., UTF_8)},
 * and every read/write re-walked the declared {@code ParameterizedType}
 * ({@code getActualTypeArguments()} clone plus assignability chain) before
 * dispatch. The fix serializes straight to chars and caches the
 * collection-binding verdict per {@code JavaType} descriptor.
 *
 * <p>Rows mirror one column access: {@code toString(value, javaType, null)}
 * for the write path and {@code fromString(json, javaType, null)} for the
 * read path; the record row is the control (its dispatch was already
 * cached since #269).</p>
 *
 * <pre>{@code
 * mvn package -pl jjq-core,jjq-jackson,jjq-fastjson2,jjq-mapper,jjq-jakarta,jjq-benchmark -DskipTests -Pbenchmark
 * java -jar jjq-benchmark/target/jjq-benchmark-*.jar HibernateFormatMapperBenchmark -prof gc
 * }</pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgs = {"-Xmx2g", "-Xms2g"})
@State(Scope.Benchmark)
public class HibernateFormatMapperBenchmark {

    private JqValueFormatMapper mapper;
    private JavaType<BenchmarkRecords.SimpleRecord> recordType;
    private JavaType<List<BenchmarkRecords.SimpleRecord>> listType;
    private JavaType<Map<String, BenchmarkRecords.SimpleRecord>> mapType;
    private List<BenchmarkRecords.SimpleRecord> list;
    private Map<String, BenchmarkRecords.SimpleRecord> map;
    private String listJson;

    @Setup
    public void setup() throws Exception {
        mapper = new JqValueFormatMapper(JqMapper.create());
        recordType = new BenchJavaType<>(BenchmarkRecords.SimpleRecord.class);
        var listField = new Object() {
            @SuppressWarnings("unused")
            List<BenchmarkRecords.SimpleRecord> items;
        }.getClass().getDeclaredField("items");
        listType = new BenchJavaType<>((Class) List.class, listField.getGenericType());
        var mapField = new Object() {
            @SuppressWarnings("unused")
            Map<String, BenchmarkRecords.SimpleRecord> items;
        }.getClass().getDeclaredField("items");
        mapType = new BenchJavaType<>((Class) Map.class, mapField.getGenericType());

        list = new ArrayList<>();
        map = new LinkedHashMap<>();
        for (int i = 0; i < 16; i++) {
            var record = new BenchmarkRecords.SimpleRecord(
                    "hero" + i, 20 + i, i + 0.5, (i & 1) == 0, "hero" + i + "@example.com");
            list.add(record);
            map.put("key" + i, record);
        }
        listJson = mapper.toString(list, listType, null);
    }

    /** Control row: single @JqMapped record column write (dispatch cached since #269). */
    @Benchmark
    public String toString_record() {
        return mapper.toString(list.get(0), recordType, null);
    }

    /** List&lt;@JqMapped&gt; column write: verdict cache + char serialization. */
    @Benchmark
    public String toString_listOfMapped() {
        return mapper.toString(list, listType, null);
    }

    /** Map&lt;String, @JqMapped&gt; column write: verdict cache + char serialization. */
    @Benchmark
    public String toString_mapOfMapped() {
        return mapper.toString(map, mapType, null);
    }

    /** List&lt;@JqMapped&gt; column read: verdict cache ahead of the mapper bind. */
    @Benchmark
    public Object fromString_listOfMapped() {
        return mapper.fromString(listJson, listType, null);
    }

    /**
     * Minimal {@link JavaType} for the benchmark: only the two accessors the
     * format mapper consults (mirrors the jjq-jakarta test helper).
     */
    private static final class BenchJavaType<T> implements JavaType<T> {
        private final Class<T> clazz;
        private final Type genericType;

        BenchJavaType(Class<T> clazz) {
            this(clazz, clazz);
        }

        @SuppressWarnings("unchecked")
        BenchJavaType(Class<?> clazz, Type genericType) {
            this.clazz = (Class<T>) clazz;
            this.genericType = genericType;
        }

        @Override
        public Class<T> getJavaTypeClass() {
            return clazz;
        }

        @Override
        public Type getJavaType() {
            return genericType;
        }

        @Override
        public org.hibernate.type.descriptor.jdbc.JdbcType getRecommendedJdbcType(
                org.hibernate.type.descriptor.jdbc.JdbcTypeIndicators indicators) {
            throw new UnsupportedOperationException();
        }

        @Override
        public T fromString(CharSequence string) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <X> X unwrap(T value, Class<X> type, org.hibernate.type.descriptor.WrapperOptions options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <X> T wrap(X value, org.hibernate.type.descriptor.WrapperOptions options) {
            throw new UnsupportedOperationException();
        }
    }
}

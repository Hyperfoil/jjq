package io.hyperfoil.tools.jjq.quarkus.deployment;

import io.hyperfoil.tools.jjq.jsonb.JjqJsonb;
import io.hyperfoil.tools.jjq.jsonb.JjqJsonbBuilder;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.GeneratedMapping;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.quarkus.gizmo2.ClassOutput;
import jakarta.json.bind.annotation.JsonbNillable;
import jakarta.json.bind.annotation.JsonbProperty;
import org.junit.jupiter.api.Test;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Direct unit tests for {@link JsonbBytecodeGenerator}: verifies generated
 * {@code *_JjqJsonbMapping}, {@code *_JsonbDirectReader}, list/array direct
 * readers, key-packing widths, JSON-B {@code NON_NULL}/{@code @JsonbNillable},
 * {@code .0} float/double preservation, inherited public fields, setter-over-field
 * precedence (§3.7.1), and document-order POJO setter binding (both packed-long
 * &lt;=16 fields and byte-array &gt;16 fields).
 */
class JsonbBytecodeGeneratorTest {

    public static class BaseEntity {
        public Long id;
    }

    public static class InheritedHero extends BaseEntity {
        private String name;
        private Integer level;

        public InheritedHero() {}

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public Integer getLevel() { return level; }
        public void setLevel(Integer level) { this.level = level; }
    }

    public static class RichDto {
        private String a;
        private int count;
        private long total;
        private short small;
        private byte tiny;
        private boolean flag;
        private double ratio;
        private float score;
        private char grade;
        private LocalDate date;
        private LocalTime time;
        private LocalDateTime dateTime;
        private Instant instant;
        private OffsetDateTime offsetDateTime;
        private ZonedDateTime zonedDateTime;
        private Duration duration;
        private UUID uuid;
        private BigDecimal amount;
        private BigInteger bigCount;
        private Optional<String> maybe;
        private List<String> tags;
        private Map<String, Integer> counts;
        private ByteBuffer buffer;
        @JsonbProperty("veryLongJsonPropertyNameExceedingSixteenBytes")
        private String longKey;

        public RichDto() {}

        public String getA() { return a; }
        public void setA(String a) { this.a = a; }
        public int getCount() { return count; }
        public void setCount(int count) { this.count = count; }
        public long getTotal() { return total; }
        public void setTotal(long total) { this.total = total; }
        public short getSmall() { return small; }
        public void setSmall(short small) { this.small = small; }
        public byte getTiny() { return tiny; }
        public void setTiny(byte tiny) { this.tiny = tiny; }
        public boolean isFlag() { return flag; }
        public void setFlag(boolean flag) { this.flag = flag; }
        public double getRatio() { return ratio; }
        public void setRatio(double ratio) { this.ratio = ratio; }
        public float getScore() { return score; }
        public void setScore(float score) { this.score = score; }
        public char getGrade() { return grade; }
        public void setGrade(char grade) { this.grade = grade; }
        public LocalDate getDate() { return date; }
        public void setDate(LocalDate date) { this.date = date; }
        public LocalTime getTime() { return time; }
        public void setTime(LocalTime time) { this.time = time; }
        public LocalDateTime getDateTime() { return dateTime; }
        public void setDateTime(LocalDateTime dateTime) { this.dateTime = dateTime; }
        public Instant getInstant() { return instant; }
        public void setInstant(Instant instant) { this.instant = instant; }
        public OffsetDateTime getOffsetDateTime() { return offsetDateTime; }
        public void setOffsetDateTime(OffsetDateTime offsetDateTime) { this.offsetDateTime = offsetDateTime; }
        public ZonedDateTime getZonedDateTime() { return zonedDateTime; }
        public void setZonedDateTime(ZonedDateTime zonedDateTime) { this.zonedDateTime = zonedDateTime; }
        public Duration getDuration() { return duration; }
        public void setDuration(Duration duration) { this.duration = duration; }
        public UUID getUuid() { return uuid; }
        public void setUuid(UUID uuid) { this.uuid = uuid; }
        public BigDecimal getAmount() { return amount; }
        public void setAmount(BigDecimal amount) { this.amount = amount; }
        public BigInteger getBigCount() { return bigCount; }
        public void setBigCount(BigInteger bigCount) { this.bigCount = bigCount; }
        public Optional<String> getMaybe() { return maybe; }
        public void setMaybe(Optional<String> maybe) { this.maybe = maybe; }
        public List<String> getTags() { return tags; }
        public void setTags(List<String> tags) { this.tags = tags; }
        public Map<String, Integer> getCounts() { return counts; }
        public void setCounts(Map<String, Integer> counts) { this.counts = counts; }
        public ByteBuffer getBuffer() { return buffer; }
        public void setBuffer(ByteBuffer buffer) { this.buffer = buffer; }
        public String getLongKey() { return longKey; }
        public void setLongKey(String longKey) { this.longKey = longKey; }
    }

    @JsonbNillable
    public static class NillableDto {
        private String alpha;
        private String beta;

        public NillableDto() {}

        public NillableDto(String alpha, String beta) {
            this.alpha = alpha;
            this.beta = beta;
        }

        public String getAlpha() { return alpha; }
        public void setAlpha(String alpha) { this.alpha = alpha; }
        public String getBeta() { return beta; }
        public void setBeta(String beta) { this.beta = beta; }
    }

    public static class OrderTrackingPojo {
        final List<String> order = new ArrayList<>();
        public String publicWithSetter;
        private int alpha;
        private int beta;
        private int gamma;

        public OrderTrackingPojo() {}

        public String getPublicWithSetter() { return publicWithSetter; }
        public void setPublicWithSetter(String v) {
            order.add("publicWithSetter");
            this.publicWithSetter = "via-setter:" + v;
        }
        public int getAlpha() { return alpha; }
        public void setAlpha(int alpha) { order.add("alpha"); this.alpha = alpha; }
        public int getBeta() { return beta; }
        public void setBeta(int beta) { order.add("beta"); this.beta = beta; }
        public int getGamma() { return gamma; }
        public void setGamma(int gamma) { order.add("gamma"); this.gamma = gamma; }
    }

    /** 18 fields (&gt;16): exercises the byte[] docOrderArr path in DirectReader. */
    public static class WideOrderPojo {
        final List<String> order = new ArrayList<>();
        private int f01, f02, f03, f04, f05, f06, f07, f08, f09;
        private int f10, f11, f12, f13, f14, f15, f16, f17, f18;

        public WideOrderPojo() {}

        public int getF01() { return f01; } public void setF01(int v) { order.add("f01"); f01 = v; }
        public int getF02() { return f02; } public void setF02(int v) { order.add("f02"); f02 = v; }
        public int getF03() { return f03; } public void setF03(int v) { order.add("f03"); f03 = v; }
        public int getF04() { return f04; } public void setF04(int v) { order.add("f04"); f04 = v; }
        public int getF05() { return f05; } public void setF05(int v) { order.add("f05"); f05 = v; }
        public int getF06() { return f06; } public void setF06(int v) { order.add("f06"); f06 = v; }
        public int getF07() { return f07; } public void setF07(int v) { order.add("f07"); f07 = v; }
        public int getF08() { return f08; } public void setF08(int v) { order.add("f08"); f08 = v; }
        public int getF09() { return f09; } public void setF09(int v) { order.add("f09"); f09 = v; }
        public int getF10() { return f10; } public void setF10(int v) { order.add("f10"); f10 = v; }
        public int getF11() { return f11; } public void setF11(int v) { order.add("f11"); f11 = v; }
        public int getF12() { return f12; } public void setF12(int v) { order.add("f12"); f12 = v; }
        public int getF13() { return f13; } public void setF13(int v) { order.add("f13"); f13 = v; }
        public int getF14() { return f14; } public void setF14(int v) { order.add("f14"); f14 = v; }
        public int getF15() { return f15; } public void setF15(int v) { order.add("f15"); f15 = v; }
        public int getF16() { return f16; } public void setF16(int v) { order.add("f16"); f16 = v; }
        public int getF17() { return f17; } public void setF17(int v) { order.add("f17"); f17 = v; }
        public int getF18() { return f18; } public void setF18(int v) { order.add("f18"); f18 = v; }
    }

    public static class BinaryDto {
        private ByteBuffer buffer;

        public BinaryDto() {}

        public ByteBuffer getBuffer() { return buffer; }
        public void setBuffer(ByteBuffer buffer) { this.buffer = buffer; }
    }

    private static final class MemoryClassLoader extends ClassLoader {
        private final Map<String, byte[]> classes = new LinkedHashMap<>();

        MemoryClassLoader(ClassLoader parent) {
            super(parent);
        }

        ClassOutput output() {
            return (path, bytes) -> {
                String name = path.substring(0, path.length() - ".class".length()).replace('/', '.');
                classes.put(name, bytes);
            };
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] bytes = classes.get(name);
            if (bytes == null) throw new ClassNotFoundException(name);
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    void generatesWorkingMappingsAndDocumentOrderReaders() throws Exception {
        MemoryClassLoader mcl = new MemoryClassLoader(getClass().getClassLoader());
        Set<String> all = Set.of(
                InheritedHero.class.getName(),
                RichDto.class.getName(),
                NillableDto.class.getName(),
                OrderTrackingPojo.class.getName(),
                WideOrderPojo.class.getName(),
                BinaryDto.class.getName());
        RestModelDiscovery.Result discovered = new RestModelDiscovery.Result(
                all,
                Set.of(InheritedHero.class.getName()),
                Set.of(InheritedHero.class.getName()),
                all);

        assertTrue(JsonbBytecodeGenerator.generate(discovered, mcl.output(), getClass().getClassLoader()));

        // Load generated classes via in-memory loader.
        GeneratedMapping<?> heroMap = (GeneratedMapping<?>) mcl.loadClass(
                JsonbBytecodeGenerator.mappingClassNameFor(InheritedHero.class.getName()))
                .getDeclaredConstructor().newInstance();
        GeneratedMapping<?> richMap = (GeneratedMapping<?>) mcl.loadClass(
                JsonbBytecodeGenerator.mappingClassNameFor(RichDto.class.getName()))
                .getDeclaredConstructor().newInstance();
        GeneratedMapping<?> nillableMap = (GeneratedMapping<?>) mcl.loadClass(
                JsonbBytecodeGenerator.mappingClassNameFor(NillableDto.class.getName()))
                .getDeclaredConstructor().newInstance();
        GeneratedMapping<?> binaryMap = (GeneratedMapping<?>) mcl.loadClass(
                JsonbBytecodeGenerator.mappingClassNameFor(BinaryDto.class.getName()))
                .getDeclaredConstructor().newInstance();

        assertTrue(heroMap.isFlatScalar(), "InheritedHero has only flat scalar fields");
        assertFalse(richMap.isFlatScalar(), "RichDto has List/Map/Optional fields");
        assertTrue(nillableMap.isFlatScalar(), "NillableDto has only String fields");
        assertTrue(binaryMap.isFlatScalar(), "BinaryDto has only flat scalar fields");

        DirectReader<?> heroReader = (DirectReader<?>) mcl.loadClass(
                JsonbBytecodeGenerator.directReaderClassNameFor(InheritedHero.class.getName()))
                .getDeclaredConstructor().newInstance();
        DirectReader<?> heroListReader = (DirectReader<?>) mcl.loadClass(
                JsonbBytecodeGenerator.directListReaderClassNameFor(InheritedHero.class.getName()))
                .getDeclaredConstructor().newInstance();
        DirectReader<?> heroArrayReader = (DirectReader<?>) mcl.loadClass(
                JsonbBytecodeGenerator.directArrayReaderClassNameFor(InheritedHero.class.getName()))
                .getDeclaredConstructor().newInstance();
        DirectReader<?> orderReader = (DirectReader<?>) mcl.loadClass(
                JsonbBytecodeGenerator.directReaderClassNameFor(OrderTrackingPojo.class.getName()))
                .getDeclaredConstructor().newInstance();
        DirectReader<?> wideReader = (DirectReader<?>) mcl.loadClass(
                JsonbBytecodeGenerator.directReaderClassNameFor(WideOrderPojo.class.getName()))
                .getDeclaredConstructor().newInstance();
        DirectReader<?> binaryReader = (DirectReader<?>) mcl.loadClass(
                JsonbBytecodeGenerator.directReaderClassNameFor(BinaryDto.class.getName()))
                .getDeclaredConstructor().newInstance();

        try (JjqJsonb jsonb = (JjqJsonb) new JjqJsonbBuilder()
                .withGeneratedFastPaths(
                        List.of(heroMap, richMap, nillableMap, binaryMap),
                        List.of(heroReader, orderReader, wideReader, binaryReader),
                        Map.of(InheritedHero.class, heroListReader),
                        Map.of(InheritedHero.class, heroArrayReader))
                .build();
             JjqJsonb reflective = (JjqJsonb) new JjqJsonbBuilder().build()) {

            // 1. Inherited public field + getters/setters round-trip (bytes, String, List, Array)
            InheritedHero h = new InheritedHero();
            h.id = 7L;
            h.setName("Chewbacca");
            h.setLevel(5);
            ByteOutput out = new ByteOutput(128);
            jsonb.writeToBuffer(h, out);
            assertEquals(reflective.toJson(h), new String(out.toByteArray(), StandardCharsets.UTF_8));
            assertEquals(reflective.toJson(h), jsonb.toJson(h));

            byte[] listBytes = "  [{\"name\":\"A\",\"id\":1,\"level\":2},{\"id\":3,\"name\":\"B\"}]  "
                    .getBytes(StandardCharsets.UTF_8);
            Type listType = new ParameterizedType() {
                @Override public Type[] getActualTypeArguments() { return new Type[]{InheritedHero.class}; }
                @Override public Type getRawType() { return List.class; }
                @Override public Type getOwnerType() { return null; }
            };
            List<InheritedHero> heroes = jsonb.fromJsonBytes(
                    listBytes, 2, listBytes.length - 4, listType, true);
            assertEquals(2, heroes.size());
            assertEquals(1L, heroes.get(0).id);
            assertEquals("A", heroes.get(0).getName());
            assertEquals(3L, heroes.get(1).id);
            assertNull(heroes.get(1).getLevel());

            InheritedHero[] heroArr = jsonb.fromJsonBytes(
                    listBytes, 2, listBytes.length - 4, InheritedHero[].class, true);
            assertEquals(2, heroArr.length);
            assertEquals("B", heroArr[1].getName());

            // 2. RichDto: every scalar kind + .0 float/double + Optional + List + Map + >16-byte key
            RichDto rich = new RichDto();
            rich.setA("x");
            rich.setCount(10);
            rich.setTotal(1000L);
            rich.setSmall((short) 3);
            rich.setTiny((byte) 2);
            rich.setFlag(true);
            rich.setRatio(1.0);
            rich.setScore(2.0f);
            rich.setGrade('A');
            rich.setDate(LocalDate.of(2026, 12, 17));
            rich.setTime(LocalTime.of(14, 30));
            rich.setDateTime(LocalDateTime.of(2026, 12, 17, 14, 30, 5, 123_000_000));
            rich.setInstant(Instant.parse("2026-12-17T14:30:05.123456Z"));
            rich.setOffsetDateTime(OffsetDateTime.of(2026, 12, 17, 14, 30, 0, 0, ZoneOffset.ofHours(2)));
            rich.setZonedDateTime(ZonedDateTime.of(2026, 12, 17, 14, 30, 5, 1, ZoneId.of("Europe/Oslo")));
            rich.setDuration(Duration.ofSeconds(-61, 500_000_000));
            rich.setUuid(UUID.fromString("123e4567-e89b-12d3-a456-426614174000"));
            rich.setAmount(new BigDecimal("12.50"));
            rich.setBigCount(new BigInteger("1234567890123456789012345"));
            rich.setMaybe(Optional.of("present"));
            rich.setTags(List.of("t1", "t2"));
            rich.setCounts(Map.of("k", 9));
            rich.setBuffer(ByteBuffer.wrap(new byte[]{1, 2, 3, 4, 5}));
            rich.setLongKey("long-val");

            out.reset();
            jsonb.writeToBuffer(rich, out);
            String richBytesJson = new String(out.toByteArray(), StandardCharsets.UTF_8);
            String expectedRich = reflective.toJson(rich);
            assertEquals(expectedRich, richBytesJson);
            assertEquals(expectedRich, jsonb.toJson(rich));
            assertTrue(richBytesJson.contains("\"ratio\":1.0"));
            assertTrue(richBytesJson.contains("\"score\":2.0"));
            assertTrue(richBytesJson.contains("\"amount\":12.50"));
            assertTrue(richBytesJson.contains("\"bigCount\":1234567890123456789012345"));
            assertTrue(richBytesJson.contains("\"veryLongJsonPropertyNameExceedingSixteenBytes\":\"long-val\""));

            // Absent Optional omitted in NON_NULL mode
            rich.setMaybe(Optional.empty());
            out.reset();
            jsonb.writeToBuffer(rich, out);
            assertEquals(reflective.toJson(rich), new String(out.toByteArray(), StandardCharsets.UTF_8));
            assertFalse(new String(out.toByteArray(), StandardCharsets.UTF_8).contains("\"maybe\""));

            // 3. @JsonbNillable (fused ALWAYS keys)
            NillableDto nil = new NillableDto("a", null);
            out.reset();
            jsonb.writeToBuffer(nil, out);
            assertEquals("{\"alpha\":\"a\",\"beta\":null}",
                    new String(out.toByteArray(), StandardCharsets.UTF_8));
            assertEquals("{\"alpha\":\"a\",\"beta\":null}", jsonb.toJson(nil));

            // 4. Document-order POJO setter invocation + setter-over-public-field (§3.7.1)
            byte[] orderBytes = "{\"gamma\":3,\"publicWithSetter\":\"hi\",\"alpha\":1,\"beta\":2}"
                    .getBytes(StandardCharsets.UTF_8);
            OrderTrackingPojo tracked = jsonb.fromJsonBytes(
                    orderBytes, 0, orderBytes.length, OrderTrackingPojo.class, true);
            assertEquals(List.of("gamma", "publicWithSetter", "alpha", "beta"), tracked.order);
            assertEquals("via-setter:hi", tracked.publicWithSetter);

            // 5. Wide POJO (>16 fields) document-order setter invocation (byte[] path)
            byte[] wideBytes = ("{\"f18\":18,\"f01\":1,\"f17\":17,\"f05\":5,\"f10\":10}")
                    .getBytes(StandardCharsets.UTF_8);
            WideOrderPojo wide = jsonb.fromJsonBytes(
                    wideBytes, 0, wideBytes.length, WideOrderPojo.class, true);
            assertEquals(List.of("f18", "f01", "f17", "f05", "f10"), wide.order);
            assertEquals(18, wide.getF18());
            assertEquals(1, wide.getF01());

            // 6. BinaryDto: ByteBuffer byte-direct serialize + DirectReader round-trip
            // (byte[] uses JSON-B BinaryDataStrategy.BYTE via bridge converter by default)
            BinaryDto bin = new BinaryDto();
            ByteBuffer directBuf = ByteBuffer.allocateDirect(6);
            directBuf.put(new byte[]{10, 20, 30, 40, 50, 60}).flip();
            bin.setBuffer(directBuf);
            out.reset();
            jsonb.writeToBuffer(bin, out);
            byte[] binBytes = out.toByteArray();
            assertEquals(reflective.toJson(bin), new String(binBytes, StandardCharsets.UTF_8));
            assertEquals(0, directBuf.position());
            BinaryDto decodedBin = jsonb.fromJsonBytes(binBytes, 0, binBytes.length, BinaryDto.class, true);
            assertEquals(ByteBuffer.wrap(new byte[]{10, 20, 30, 40, 50, 60}), decodedBin.getBuffer());
        }
    }
}

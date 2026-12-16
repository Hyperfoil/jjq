package io.hyperfoil.tools.jjq.jsonb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

import org.junit.jupiter.api.Test;

import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.JsonbException;
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.annotation.JsonbDateFormat;
import jakarta.json.bind.annotation.JsonbNumberFormat;
import jakarta.json.bind.annotation.JsonbTypeDeserializer;
import jakarta.json.bind.annotation.JsonbTypeSerializer;
import jakarta.json.bind.serializer.DeserializationContext;
import jakarta.json.bind.serializer.JsonbDeserializer;
import jakarta.json.bind.serializer.JsonbSerializer;
import jakarta.json.bind.serializer.SerializationContext;
import jakarta.json.stream.JsonGenerator;
import jakarta.json.stream.JsonParser;

class JjqJsonbReviewTest {

    public static class Plain {
        public String value;

        public Plain() {}

        public Plain(String value) {
            this.value = value;
        }
    }

    public static class PlainSerializer implements JsonbSerializer<Plain> {
        @Override
        public void serialize(Plain value, JsonGenerator generator, SerializationContext ctx) {
            generator.write("s:" + value.value);
        }
    }

    public static class PlainDeserializer implements JsonbDeserializer<Plain> {
        @Override
        public Plain deserialize(JsonParser parser, DeserializationContext ctx, Type type) {
            parser.next();
            return new Plain("d:" + parser.getString());
        }
    }

    public static class Mixed {
        public String value;

        public Mixed() {}

        public Mixed(String value) {
            this.value = value;
        }
    }

    @JsonbTypeDeserializer(AnnotatedDeserializerDeserializer.class)
    public static class AnnotatedDeserializer {
        public String value;

        public AnnotatedDeserializer() {}

        public AnnotatedDeserializer(String value) {
            this.value = value;
        }
    }

    public static class AnnotatedDeserializerDeserializer
            implements JsonbDeserializer<AnnotatedDeserializer> {
        @Override
        public AnnotatedDeserializer deserialize(JsonParser parser, DeserializationContext ctx,
                Type type) {
            parser.next();
            return new AnnotatedDeserializer("d:" + parser.getString());
        }
    }

    @JsonbTypeSerializer(PlainSerializer.class)
    public static class AnnotatedSerializer {
        public String value;

        public AnnotatedSerializer() {}

        public AnnotatedSerializer(String value) {
            this.value = value;
        }
    }

    public static class AnnotatedDeserializerSerializer implements JsonbSerializer<AnnotatedDeserializer> {
        @Override
        public void serialize(AnnotatedDeserializer value, JsonGenerator generator, SerializationContext ctx) {
            generator.write("s:" + value.value);
        }
    }

    public static class AnnotatedMixed {
        public String value;

        public AnnotatedMixed() {}

        public AnnotatedMixed(String value) {
            this.value = value;
        }
    }

    public static class AnnotatedMixedDeserializer implements JsonbDeserializer<AnnotatedMixed> {
        @Override
        public AnnotatedMixed deserialize(JsonParser parser, DeserializationContext ctx, Type type) {
            parser.next();
            return new AnnotatedMixed("d:" + parser.getString());
        }
    }

    @Test
    void serializerOnlyUsesDefaultDeserializationAndViceVersa() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withSerializers(new PlainSerializer()))) {
            assertEquals("\"s:x\"", jsonb.toJson(new Plain("x")));
            Plain parsed = jsonb.fromJson("{\"value\":\"y\"}", Plain.class);
            assertEquals("y", parsed.value);
        }
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withDeserializers(new PlainDeserializer()))) {
            assertEquals("{\"value\":\"x\"}", jsonb.toJson(new Plain("x")));
            Plain parsed = jsonb.fromJson("\"z\"", Plain.class);
            assertEquals("d:z", parsed.value);
        }
    }

    public static class MixedAnnotatedDeserializer {
        public String value;

        public MixedAnnotatedDeserializer() {}

        public MixedAnnotatedDeserializer(String value) {
            this.value = value;
        }
    }

    public static class MixedSerDeser implements JsonbDeserializer<AnnotatedDeserializer> {
        @Override
        public AnnotatedDeserializer deserialize(JsonParser parser, DeserializationContext ctx, Type type) {
            parser.next();
            return new AnnotatedDeserializer("d:" + parser.getString());
        }
    }

    public static class MixedConfigSer implements JsonbSerializer<AnnotatedMixed> {
        @Override
        public void serialize(AnnotatedMixed value, JsonGenerator generator, SerializationContext ctx) {
            generator.write("s:" + value.value);
        }
    }

    public static class MixedConfigDeser implements JsonbDeserializer<AnnotatedMixed> {
        @Override
        public AnnotatedMixed deserialize(JsonParser parser, DeserializationContext ctx, Type type) {
            parser.next();
            return new AnnotatedMixed("d:" + parser.getString());
        }
    }

    @Test
    void configSerializerMergesWithClassAnnotationDeserializer() throws Exception {
        // Annotation deserializer + config serializer are merged per direction.
        class Combined extends Plain { }
        // Use separate annotated types: PlainSerializer applies to its types only, so
        // exercise config serializer for AnnotatedDeserializer via a dedicated class.
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig()
                .withSerializers(new JsonbSerializer<MixedAnnotatedSerializerType>() {
                    @Override
                    public void serialize(MixedAnnotatedSerializerType value, JsonGenerator generator,
                            SerializationContext ctx) {
                        generator.write("cfg:" + value.value);
                    }
                })
                .withDeserializers(new JsonbDeserializer<MixedAnnotatedSerializerType>() {
                    @Override
                    public MixedAnnotatedSerializerType deserialize(JsonParser parser,
                            DeserializationContext ctx, Type type) {
                        parser.next();
                        return new MixedAnnotatedSerializerType("ann:" + parser.getString());
                    }
                }))) {
            // Both directions configured on the same type still work.
            assertEquals("\"cfg:x\"", jsonb.toJson(new MixedAnnotatedSerializerType("x")));
            assertEquals("ann:y", jsonb.fromJson("\"y\"", MixedAnnotatedSerializerType.class).value);
        }

        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig()
                .withSerializers(new PlainSerializer()))) {
            // Config serializer for Plain does not affect the annotated class.
            assertEquals("{\"value\":\"x\"}", jsonb.toJson(new AnnotatedDeserializer("x")));
            assertEquals("d:y", jsonb.fromJson("\"y\"", AnnotatedDeserializer.class).value);
        }
    }

    public static class MixedAnnotatedSerializerType {
        public String value;

        public MixedAnnotatedSerializerType() {}

        public MixedAnnotatedSerializerType(String value) {
            this.value = value;
        }
    }

    public static class ConfigSerOnly {
        public String value;

        public ConfigSerOnly() {}

        public ConfigSerOnly(String value) {
            this.value = value;
        }
    }

    @JsonbTypeDeserializer(ConfigSerPlusAnnotationDeserDeserializer.class)
    public static class ConfigSerPlusAnnotationDeser {
        public String value;

        public ConfigSerPlusAnnotationDeser() {}

        public ConfigSerPlusAnnotationDeser(String value) {
            this.value = value;
        }
    }

    public static class ConfigSerOnlySerializer implements JsonbSerializer<ConfigSerOnly> {
        @Override
        public void serialize(ConfigSerOnly value, JsonGenerator generator, SerializationContext ctx) {
            generator.write("cfg:" + value.value);
        }
    }

    public static class ConfigSerOnlyDeserializer implements JsonbDeserializer<ConfigSerOnly> {
        @Override
        public ConfigSerOnly deserialize(JsonParser parser, DeserializationContext ctx, Type type) {
            parser.next();
            return new ConfigSerOnly("cfgdes:" + parser.getString());
        }
    }

    public static class ConfigSerPlusAnnotationDeserSerializer
            implements JsonbSerializer<ConfigSerPlusAnnotationDeser> {
        @Override
        public void serialize(ConfigSerPlusAnnotationDeser value, JsonGenerator generator,
                SerializationContext ctx) {
            generator.write("cfg:" + value.value);
        }
    }

    public static class ConfigSerPlusAnnotationDeserDeserializer
            implements JsonbDeserializer<ConfigSerPlusAnnotationDeser> {
        @Override
        public ConfigSerPlusAnnotationDeser deserialize(JsonParser parser,
                DeserializationContext ctx, Type type) {
            parser.next();
            return new ConfigSerPlusAnnotationDeser("ann:" + parser.getString());
        }
    }

    public static class DirectionalMixedConfig {
        public String value;

        public DirectionalMixedConfig() {}

        public DirectionalMixedConfig(String value) {
            this.value = value;
        }
    }

    public static class DirectionalMixedSerializer
            implements JsonbSerializer<DirectionalMixedConfig> {
        @Override
        public void serialize(DirectionalMixedConfig value, JsonGenerator generator,
                SerializationContext ctx) {
            generator.write("ser:" + value.value);
        }
    }

    public static class DirectionalMixedDeserializer
            implements JsonbDeserializer<DirectionalMixedConfig> {
        @Override
        public DirectionalMixedConfig deserialize(JsonParser parser,
                DeserializationContext ctx, Type type) {
            parser.next();
            return new DirectionalMixedConfig("deser:" + parser.getString());
        }
    }

    public static class AnnotatedOnlyDeser {
        public String value;

        public AnnotatedOnlyDeser() {}

        public AnnotatedOnlyDeser(String value) {
            this.value = value;
        }
    }

    @Test
    void configSerializerAndAnnotationDeserializerMergePerDirection() throws Exception {
        // Config serializer for a type + class-level @JsonbTypeDeserializer.
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig()
                .withSerializers(new JsonbSerializer<ConfigSerPlusAnnotationDeser>() {
                    @Override
                    public void serialize(ConfigSerPlusAnnotationDeser value,
                            JsonGenerator generator, SerializationContext ctx) {
                        generator.write("configser:" + value.value);
                    }
                }))) {
            assertEquals("\"configser:x\"", jsonb.toJson(new ConfigSerPlusAnnotationDeser("x")));
            assertEquals("ann:y",
                    jsonb.fromJson("\"y\"", ConfigSerPlusAnnotationDeser.class).value);
        }
        // Config serializer for a type + annotation serializer/deserializer on
        // another type remains independent.
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig()
                .withSerializers(new DirectionalMixedSerializer()))) {
            assertEquals("\"ser:x\"", jsonb.toJson(new DirectionalMixedConfig("x")));
            assertEquals("x", jsonb.fromJson("{\"value\":\"x\"}", DirectionalMixedConfig.class).value);
        }
        // Config deserializer + annotation serializer class.
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig()
                .withDeserializers(new DirectionalMixedDeserializer()))) {
            assertEquals("deser:y", jsonb.fromJson("\"y\"", DirectionalMixedConfig.class).value);
            assertEquals("{\"value\":\"x\"}", jsonb.toJson(new DirectionalMixedConfig("x")));
        }
    }

    public static class OneSidedAnnotatedSer {
        public String value;
        public OneSidedAnnotatedSer() {}
        public OneSidedAnnotatedSer(String value) { this.value = value; }
    }

    public static class OneSidedAnnotatedDeser {
        public String value;
        public OneSidedAnnotatedDeser() {}
        public OneSidedAnnotatedDeser(String value) { this.value = value; }
    }

    @JsonbTypeSerializer(OneSidedAnnotatedSerSer.class)
    public static class FieldAnnotatedSerOnly {
        public String value;
        public FieldAnnotatedSerOnly() {}
        public FieldAnnotatedSerOnly(String value) { this.value = value; }
    }

    public static class OneSidedAnnotatedSerSer implements JsonbSerializer<FieldAnnotatedSerOnly> {
        @Override
        public void serialize(FieldAnnotatedSerOnly value, JsonGenerator generator,
                SerializationContext ctx) {
            generator.write("ann:" + value.value);
        }
    }

    @JsonbTypeDeserializer(OneSidedAnnotatedDeserDeser.class)
    public static class FieldAnnotatedDeserOnly {
        public String value;
        public FieldAnnotatedDeserOnly() {}
        public FieldAnnotatedDeserOnly(String value) { this.value = value; }
    }

    public static class OneSidedAnnotatedDeserDeser
            implements JsonbDeserializer<FieldAnnotatedDeserOnly> {
        @Override
        public FieldAnnotatedDeserOnly deserialize(JsonParser parser,
                DeserializationContext ctx, Type type) {
            parser.next();
            return new FieldAnnotatedDeserOnly("ann:" + parser.getString());
        }
    }

    @Test
    void classAnnotatedOneSidedSerializerAndDeserializerDoNotRecurse() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertEquals("\"ann:x\"", jsonb.toJson(new FieldAnnotatedSerOnly("x")));
            assertEquals("x", jsonb.fromJson("{\"value\":\"x\"}",
                    FieldAnnotatedSerOnly.class).value);
            assertEquals("{\"value\":\"x\"}", jsonb.toJson(new FieldAnnotatedDeserOnly("x")));
            assertEquals("ann:y", jsonb.fromJson("\"y\"",
                    FieldAnnotatedDeserOnly.class).value);
        }
    }


    public static class FieldVal {
        public String x;

        public FieldVal() {}

        public FieldVal(String x) {
            this.x = x;
        }
    }

    public static class FieldValSer implements JsonbSerializer<FieldVal> {
        @Override
        public void serialize(FieldVal value, JsonGenerator generator, SerializationContext ctx) {
            generator.write("fieldser:" + value.x);
        }
    }

    public static class FieldValDeser implements JsonbDeserializer<FieldVal> {
        @Override
        public FieldVal deserialize(JsonParser parser, DeserializationContext ctx, Type type) {
            parser.next();
            return new FieldVal(parser.getString());
        }
    }

    public static class FieldOneSided {
        @JsonbTypeSerializer(FieldValSer.class)
        public FieldVal serOnly;
        @JsonbTypeDeserializer(FieldValDeser.class)
        public FieldVal deserOnly;
    }

    @Test
    void fieldAnnotatedOneSidedSerializerAndDeserializerDoNotRecurse() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            FieldOneSided source = new FieldOneSided();
            source.serOnly = new FieldVal("a");
            source.deserOnly = new FieldVal("b");
            String json = jsonb.toJson(source);
            assertEquals("{\"deserOnly\":{\"x\":\"b\"},\"serOnly\":\"fieldser:a\"}", json);
            FieldOneSided parsed = jsonb.fromJson(
                    "{\"serOnly\":{\"x\":\"a\"},\"deserOnly\":\"fielddeser:b\"}",
                    FieldOneSided.class);
            assertEquals("a", parsed.serOnly.x);
            assertEquals("fielddeser:b", parsed.deserOnly.x);
        }
    }

    public static class BigBox {
        public BigDecimal value;
    }

    @Test
    void bigDecimalPrecisionScaleAndOverflowPreserved() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            BigDecimal big = jsonb.fromJson("12345678901234567890.123456789", BigDecimal.class);
            assertEquals(new BigDecimal("12345678901234567890.123456789"), big);
            BigDecimal trailing = jsonb.fromJson("1.20", BigDecimal.class);
            assertEquals(new BigDecimal("1.20"), trailing);
            assertEquals(2, trailing.scale());
            BigDecimal huge = jsonb.fromJson("1e400", BigDecimal.class);
            assertEquals(new BigDecimal("1E+400"), huge);
            Object object = jsonb.fromJson("12345678901234567890.123456789", Object.class);
            assertEquals(new BigDecimal("12345678901234567890.123456789"), object);
            Number number = jsonb.fromJson("12345678901234567890.123456789", Number.class);
            assertEquals(new BigDecimal("12345678901234567890.123456789"), number);
            assertEquals(new BigDecimal("1.20"), jsonb.fromJson("1.20", Object.class));
            assertEquals(new BigDecimal("1.20"), jsonb.fromJson("1.20", Number.class));
            for (String literal : new String[] {
                    "402007409597525e3", "-988218126361813e2",
                    "-263755324232.969e7", "-834079907.307e9"}) {
                assertEquals(new BigDecimal(literal),
                        jsonb.fromJson(literal, BigDecimal.class), literal);
            }
        }
    }

    public static class BasePayload {
        public String baseField = "b";
    }

    public static class SubPayload extends BasePayload {
        public String subField = "s";
    }

    public static class ListBox {
        public List<Integer> ints;
    }

    public static class ListStringAdapter implements JsonbAdapter<List<String>, String> {
        @Override
        public String adaptToJson(List<String> value) {
            return String.join(",", value);
        }

        @Override
        public List<String> adaptFromJson(String value) {
            return List.of(value.split(","));
        }
    }

    public static class ListStringBox {
        public List<String> strings;
    }

    @Test
    void runtimeTypeAndParameterizedAdapters() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertEquals("{\"baseField\":\"b\"}", jsonb.toJson(new SubPayload(), BasePayload.class));
        }
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withAdapters(new ListStringAdapter()))) {
            assertEquals("[1,2]", jsonb.toJson(List.of(1, 2)));
            ListStringBox box = jsonb.fromJson("{\"strings\":\"a,b\"}", ListStringBox.class);
            assertEquals(List.of("a", "b"), box.strings);
            assertEquals("{\"strings\":\"a,b\"}", jsonb.toJson(box));
        }
    }

    public static class Pair {
        public Object first;
        public int second;

        @Override
        public String toString() {
            return "Pair(" + first + "," + second + ")";
        }
    }

    public static class PairDeserializer implements JsonbDeserializer<Pair> {
        @Override
        public Pair deserialize(JsonParser parser, DeserializationContext ctx, Type type) {
            Pair pair = new Pair();
            JsonParser.Event event = parser.next();
            if (event != JsonParser.Event.START_OBJECT) {
                throw new IllegalStateException("Expected START_OBJECT");
            }
            while (parser.hasNext()) {
                event = parser.next();
                if (event == JsonParser.Event.END_OBJECT) break;
                if (event == JsonParser.Event.KEY_NAME) {
                    String key = parser.getString();
                    if (key.equals("first")) {
                        parser.next();
                        pair.first = parser.getObject();
                    } else if (key.equals("second")) {
                        parser.next();
                        pair.second = parser.getInt();
                    }
                }
            }
            return pair;
        }
    }

    @Test
    void treeJsonParserGetObjectAdvancesPastAsMatchingEnd() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig()
                .withDeserializers(new PairDeserializer()))) {
            Pair pair = jsonb.fromJson("{\"first\":{\"second\":999}}", Pair.class);
            assertInstanceOf(JsonObject.class, pair.first);
            assertEquals(999, ((JsonObject) pair.first).getInt("second"));
            assertEquals(0, pair.second);
        }
    }

    public static class JsonpBox {
        public JsonObject object;
        public JsonValue value;
    }

    @Test
    void jsonpNullBindsNullExceptForJsonValue() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            JsonpBox box = jsonb.fromJson("{\"object\":null,\"value\":null}", JsonpBox.class);
            assertNull(box.object);
            assertEquals(JsonValue.NULL, box.value);
        }
    }

    @Test
    void circularContainerReferencesFailWithJsonbException() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            List<Object> list = new ArrayList<>();
            list.add(list);
            assertThrows(JsonbException.class, () -> jsonb.toJson(list));

            Map<String, Object> map = new LinkedHashMap<>();
            map.put("self", map);
            assertThrows(JsonbException.class, () -> jsonb.toJson(map));

            Object[] array = new Object[1];
            array[0] = array;
            assertThrows(JsonbException.class, () -> jsonb.toJson(array));
        }
    }

    public static class GetterNumberFormatOnly {
        private double amount;

        @JsonbNumberFormat("#,##0.00")
        public double getAmount() {
            return amount;
        }

        public void setAmount(double amount) {
            this.amount = amount;
        }
    }

    public static class SetterNumberFormatOnly {
        private double amount;

        public double getAmount() {
            return amount;
        }

        @JsonbNumberFormat("#,##0.00")
        public void setAmount(double amount) {
            this.amount = amount;
        }
    }

    @Test
    void directionalNumberFormatFallsBackForMissingDirection() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            GetterNumberFormatOnly getter = jsonb.fromJson("{\"amount\":1234.5}",
                    GetterNumberFormatOnly.class);
            assertEquals(1234.5, getter.getAmount());
            SetterNumberFormatOnly setter = new SetterNumberFormatOnly();
            setter.setAmount(1234.5);
            assertEquals("{\"amount\":1234.5}", jsonb.toJson(setter));
        }
    }

    @Test
    void binaryByteStrategyUsesSignedBytes() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertEquals("[-1,-128,0,127]",
                    jsonb.toJson(new byte[] {-1, -128, 0, 127}));
            byte[] parsed = jsonb.fromJson("[-1,-128,0,127]", byte[].class);
            assertEquals(List.of((byte) -1, (byte) -128, (byte) 0, (byte) 127), toList(parsed));
        }
    }

    private static List<Byte> toList(byte[] bytes) {
        List<Byte> out = new ArrayList<>(bytes.length);
        for (byte b : bytes) out.add(b);
        return out;
    }

    public static class DateBox {
        public java.util.Date value;
    }

    public static class LocalDateBox {
        public LocalDate value;
    }

    public static class CalendarPatternBox {
        @JsonbDateFormat("yyyy-MM-dd HH:mm Z")
        public Calendar value;
    }

    public static class OffsetDateTimeBox {
        public OffsetDateTime value;
    }

    public static class DurationBox {
        public Duration value;
    }

    @Test
    void dateFormatConfigSupportsTimeInMillisAndJavaTime() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig()
                .withDateFormat("dd.MM.yyyy", Locale.ENGLISH))) {
            LocalDateBox box = new LocalDateBox();
            box.value = LocalDate.of(2026, 12, 16);
            assertEquals("{\"value\":\"16.12.2026\"}", jsonb.toJson(box));
            assertEquals(LocalDate.of(2026, 12, 16),
                    jsonb.fromJson("{\"value\":\"16.12.2026\"}", LocalDateBox.class).value);
            assertEquals("\"16.12.2026\"", jsonb.toJson(LocalDate.of(2026, 12, 16)));
        }
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig()
                .withDateFormat(JsonbDateFormat.TIME_IN_MILLIS, null))) {
            DateBox box = new DateBox();
            box.value = new java.util.Date(1700000000000L);
            assertEquals("{\"value\":1700000000000}", jsonb.toJson(box));
            LocalDateBox local = new LocalDateBox();
            local.value = LocalDate.of(2026, 12, 16);
            assertEquals("{\"value\":1797379200000}", jsonb.toJson(local));
            assertEquals("1797379200000", jsonb.toJson(LocalDate.of(2026, 12, 16)));
        }
    }

    @Test
    void javaTimeConfigPatternPreservesZonedAndOffsetValuesZone() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig()
                .withDateFormat("yyyy-MM-dd HH:mm Z", Locale.ENGLISH))) {
            ZonedDateTime zoned = ZonedDateTime.of(2026, 12, 16, 10, 0, 0, 0,
                    ZoneId.of("America/New_York"));
            assertEquals("\"2026-12-16 10:00 -0500\"", jsonb.toJson(zoned));
            OffsetDateTime offset = OffsetDateTime.of(2026, 12, 16, 10, 0, 0, 0,
                    ZoneOffset.ofHours(2));
            assertEquals("\"2026-12-16 10:00 +0200\"", jsonb.toJson(offset));
        }
    }

    @Test
    void calendarPatternUsesCalendarTimeZone() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            Calendar calendar = Calendar.getInstance(TimeZone.getTimeZone("America/New_York"));
            calendar.clear();
            calendar.set(2026, Calendar.DECEMBER, 16, 17, 13, 0);
            CalendarPatternBox box = new CalendarPatternBox();
            box.value = calendar;
            assertEquals("{\"value\":\"2026-12-16 17:13 -0500\"}", jsonb.toJson(box));
        }
    }

    @Test
    void strictTemporalPreservesOffsetAndDurationNanos() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withStrictIJSON(true))) {
            OffsetDateTime parsed = jsonb.fromJson("\"2026-12-16T10:00:00Z+02:00\"",
                    OffsetDateTime.class);
            assertEquals("2026-12-16T10:00+02:00", parsed.toString());
            OffsetDateTimeBox odt = new OffsetDateTimeBox();
            odt.value = OffsetDateTime.parse("2026-12-16T10:00:00+02:00");
            assertEquals("{\"value\":\"2026-12-16T10:00:00Z+02:00\"}", jsonb.toJson(odt));

            DurationBox negativeHalf = new DurationBox();
            negativeHalf.value = Duration.ofMillis(-500);
            assertEquals("{\"value\":\"PT-0.5S\"}", jsonb.toJson(negativeHalf));
            DurationBox positiveHalf = new DurationBox();
            positiveHalf.value = Duration.ofMillis(1500);
            assertEquals("{\"value\":\"PT1.5S\"}", jsonb.toJson(positiveHalf));
            DurationBox negative = new DurationBox();
            negative.value = Duration.ofMillis(-1500);
            assertEquals("{\"value\":\"PT-1.5S\"}", jsonb.toJson(negative));
            DurationBox zero = new DurationBox();
            zero.value = Duration.ZERO;
            assertEquals("{\"value\":\"PT0S\"}", jsonb.toJson(zero));
            assertEquals(Duration.ofMillis(-500), jsonb.fromJson("\"PT-0.5S\"", Duration.class));
            assertEquals(Duration.ofMillis(1500), jsonb.fromJson("\"PT1.5S\"", Duration.class));
        }
    }
}

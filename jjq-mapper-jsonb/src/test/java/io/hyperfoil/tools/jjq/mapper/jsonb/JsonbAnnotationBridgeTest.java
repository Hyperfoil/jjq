package io.hyperfoil.tools.jjq.mapper.jsonb;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.mapper.jsonb.datepkg.OverrideDated;
import io.hyperfoil.tools.jjq.mapper.jsonb.datepkg.PackageDated;
import io.hyperfoil.tools.jjq.mapper.jsonb.nillpkg.PackageNillable;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.annotation.JsonbCreator;
import jakarta.json.bind.annotation.JsonbDateFormat;
import jakarta.json.bind.annotation.JsonbNillable;
import jakarta.json.bind.annotation.JsonbNumberFormat;
import jakarta.json.bind.annotation.JsonbProperty;
import jakarta.json.bind.annotation.JsonbPropertyOrder;
import jakarta.json.bind.annotation.JsonbSubtype;
import jakarta.json.bind.annotation.JsonbTransient;
import jakarta.json.bind.annotation.JsonbTypeAdapter;
import jakarta.json.bind.annotation.JsonbTypeInfo;
import jakarta.json.bind.annotation.JsonbVisibility;
import jakarta.json.bind.config.PropertyVisibilityStrategy;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for the JSON-B annotation bridge.
 */
class JsonbAnnotationBridgeTest {

    private final JqMapper mapper = JqMapper.builder()
            .bridge(new JsonbAnnotationBridge())
            .build();

    // ---- @JsonbProperty ----

    record RenamedRecord(
            @JsonbProperty("full_name") String name,
            int age
    ) {}

    @Test
    void jsonbProperty_renamesField() {
        JqValue json = JqValues.parse("{\"full_name\":\"Alice\",\"age\":30}");
        RenamedRecord r = mapper.fromJqValue(json, RenamedRecord.class);
        assertEquals("Alice", r.name());
        assertEquals(30, r.age());
    }

    @Test
    void jsonbProperty_serializesWithRenamedKey() {
        JqValue result = mapper.toJqValue(new RenamedRecord("Alice", 30));
        String json = result.toJsonString();
        assertTrue(json.contains("\"full_name\""), "Should use @JsonbProperty name: " + json);
        assertFalse(json.contains("\"name\""), "Should not use Java name: " + json);
    }

    // ---- JSON-B annotations on accessors (#1) ----

    static class GetterPlaced {
        private String name;

        public GetterPlaced() {}

        @JsonbProperty("full_name")
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
    }

    @Test
    void jsonbPropertyOnGetter_renamesBothDirections() {
        GetterPlaced p = mapper.fromJqValue(
                JqValues.parse("{\"full_name\":\"Ann\"}"), GetterPlaced.class);
        assertEquals("Ann", p.getName());
        assertEquals("{\"full_name\":\"Ann\"}", mapper.toJqValue(p).toJsonString());
    }

    // ---- @JsonbTransient ----

    record TransientRecord(
            String name,
            @JsonbTransient String secret,
            int value
    ) {}

    @Test
    void jsonbTransient_excludesField() {
        JqValue json = JqValues.parse("{\"name\":\"Alice\",\"secret\":\"hidden\",\"value\":42}");
        TransientRecord r = mapper.fromJqValue(json, TransientRecord.class);
        assertEquals("Alice", r.name());
        assertNull(r.secret());
        assertEquals(42, r.value());
    }

    // ---- @JsonbCreator ----

    record JsonbUserId(String value) {
        @JsonbCreator
        public static JsonbUserId parse(String value) {
            return new JsonbUserId(value);
        }
    }

    record JsonbUser(String name, int age) {
        @JsonbCreator
        public static JsonbUser create(@JsonbProperty("user_name") String name,
                                       @JsonbProperty("age") int age) {
            return new JsonbUser(name, age);
        }
    }

    @Test
    void jsonbCreatorDelegatingBindsScalar() {
        assertEquals(new JsonbUserId("abc"),
                mapper.fromJqValue(JqValues.parse("\"abc\""), JsonbUserId.class));
    }

    @Test
    void jsonbCreatorPropertiesBindRenamed() {
        assertEquals(new JsonbUser("Ann", 3), mapper.fromJqValue(
                JqValues.parse("{\"user_name\":\"Ann\",\"age\":3}"), JsonbUser.class));
    }

    @Test
    void jsonbTransient_excludesFromSerialization() {
        JqValue result = mapper.toJqValue(new TransientRecord("Alice", "hidden", 42));
        String json = result.toJsonString();
        assertFalse(json.contains("\"secret\""), "Should exclude @JsonbTransient field: " + json);
    }

    // ---- Combined ----

    record CombinedRecord(
            @JsonbProperty("user_name") String name,
            @JsonbTransient String internal,
            int score
    ) {}

    @Test
    void combined_renameAndTransient() {
        JqValue json = JqValues.parse("{\"user_name\":\"Alice\",\"internal\":\"x\",\"score\":95}");
        CombinedRecord r = mapper.fromJqValue(json, CombinedRecord.class);
        assertEquals("Alice", r.name());
        assertNull(r.internal());
        assertEquals(95, r.score());
    }

    // ---- Round-trip ----

    @Test
    void roundTrip_withJsonbAnnotations() {
        RenamedRecord original = new RenamedRecord("Alice", 30);
        JqValue json = mapper.toJqValue(original);
        RenamedRecord restored = mapper.fromJqValue(json, RenamedRecord.class);
        assertEquals(original, restored);
    }

    // ---- @JsonbProperty nillable + explicit opt-in ----

    @JsonbNillable(false)
    record NillableRecord(
            @JsonbProperty(nillable = true) String included,
            @JsonbProperty("renamed") String renamed,
            @JsonbNillable(true) String marked) {}

    @Test
    void jsonbPropertyNillableTrueAndFalse() {
        assertEquals("{\"included\":null,\"marked\":null}",
                mapper.toJqValue(new NillableRecord(null, null, null)).toJsonString());
    }

    @JsonbNillable(true)
    record NillableRenamed(@JsonbProperty("full_name") String name) {}

    record DefaultRenamed(@JsonbProperty("full_name") String name) {}

    static class GetterNillablePojo {
        @JsonbProperty("wire")
        private String value;

        public GetterNillablePojo() {}

        @JsonbNillable(true)
        public String getValue() { return value; }

        public void setValue(String value) { this.value = value; }
    }

    @Test
    void jsonbPropertyRenameDoesNotOverrideNillableOrDefaultInclusion() {
        assertEquals("{\"full_name\":null}",
                mapper.toJqValue(new NillableRenamed(null)).toJsonString());
        assertEquals("{\"full_name\":null}",
                mapper.toJqValue(new DefaultRenamed(null)).toJsonString());
        GetterNillablePojo p = new GetterNillablePojo();
        assertEquals("{\"wire\":null}", mapper.toJqValue(p).toJsonString());
    }

    static class BarePropertyPojo {
        private String hidden = "x";
        @JsonbProperty
        private String value;

        public BarePropertyPojo() {}
    }

    @Test
    void bareJsonbPropertyOptsNonPublicAccessorlessFieldIn() throws Exception {
        BarePropertyPojo p = mapper.fromJqValue(
                JqValues.parse("{\"value\":\"y\"}"), BarePropertyPojo.class);
        var field = BarePropertyPojo.class.getDeclaredField("value");
        field.setAccessible(true);
        assertEquals("y", field.get(p));
        String out = mapper.toJqValue(p).toJsonString();
        assertEquals("{\"value\":\"y\"}", out);
        assertFalse(out.contains("hidden"));
    }

    // ---- @JsonbNillable hierarchy and package inheritance ----

    @JsonbNillable(false)
    static class NillableBase {
        public String value;

        public NillableBase() {}
    }

    static class NillableChild extends NillableBase {
        public NillableChild() {}
    }

    @Test
    void jsonbNillableInheritedFromSuperclass() {
        NillableChild c = new NillableChild();
        assertEquals("{}", mapper.toJqValue(c).toJsonString());
    }

    @Test
    void jsonbNillablePackageDefaultAndClassOverride() {
        assertEquals("{\"present\":\"x\"}",
                mapper.toJqValue(new PackageNillable("x", null)).toJsonString());
        assertEquals("{\"absent\":null}",
                mapper.toJqValue(new PackageNillable.ClassOverride(null)).toJsonString());
    }

    // ---- @JsonbTransient accessor split ----

    static class GetterTransientPojo {
        private String value;

        public GetterTransientPojo() {}

        @JsonbTransient
        public String getValue() { return value; }

        public void setValue(String value) { this.value = value; }
    }

    static class SetterTransientPojo {
        private String value = "init";

        public SetterTransientPojo() {}

        public String getValue() { return value; }

        @JsonbTransient
        public void setValue(String value) { this.value = value; }
    }

    @Test
    void getterTransientSkipsSerializationOnly() {
        GetterTransientPojo p = mapper.fromJqValue(
                JqValues.parse("{\"value\":\"x\"}"), GetterTransientPojo.class);
        assertEquals("x", p.getValue());
        assertEquals("{}", mapper.toJqValue(p).toJsonString());
    }

    @Test
    void setterTransientSkipsDeserializationOnly() {
        SetterTransientPojo p = mapper.fromJqValue(
                JqValues.parse("{\"value\":\"x\"}"), SetterTransientPojo.class);
        assertEquals("init", p.getValue());
        assertEquals("{\"value\":\"init\"}", mapper.toJqValue(p).toJsonString());
    }

    // ---- @JsonbTypeInfo / @JsonbSubtype ----

    @JsonbTypeInfo(key = "type", value = {
            @JsonbSubtype(alias = "dog", type = JsonbDog.class),
            @JsonbSubtype(alias = "cat", type = JsonbCat.class)
    })
    interface JsonbAnimal {}

    record JsonbDog(String name, int bark) implements JsonbAnimal {}
    record JsonbCat(String name, boolean indoor) implements JsonbAnimal {}

    @Test
    void jsonbTypeInfoSelectsSubtypeAndSerializesDiscriminator() {
        JsonbAnimal animal = mapper.fromJqValue(
                JqValues.parse("{\"type\":\"dog\",\"name\":\"Rex\",\"bark\":3}"),
                JsonbAnimal.class);
        assertEquals(new JsonbDog("Rex", 3), animal);
        String out = mapper.toJqValue(new JsonbCat("Mia", true)).toJsonString();
        assertTrue(out.contains("\"type\":\"cat\""), out);
        assertTrue(out.contains("\"name\":\"Mia\""), out);
        assertEquals(new JsonbCat("Mia", true),
                mapper.fromJqValue(mapper.toJqValue(new JsonbCat("Mia", true)), JsonbAnimal.class));
    }

    @Test
    void jsonbTypeInfoUnknownAliasFails() {
        assertThrows(JqMapperException.class, () -> mapper.fromJqValue(
                JqValues.parse("{\"type\":\"bird\"}"), JsonbAnimal.class));
    }

    // ---- @JsonbPropertyOrder ----

    @JsonbPropertyOrder({"name", "id"})
    record OrderedRecord(
            String id,
            @JsonbProperty("user_name") String name,
            int age) {}

    @JsonbPropertyOrder({"name", "id"})
    static class OrderedBase {
        public String id;
        public String name;

        public OrderedBase() {}
    }

    static class OrderedChild extends OrderedBase {
        public int age;

        public OrderedChild() {}
    }

    @Test
    void jsonbPropertyOrderUsesJavaNamesTranslatedToWireNames() {
        assertEquals("{\"user_name\":\"Ann\",\"id\":\"1\",\"age\":3}",
                mapper.toJqValue(new OrderedRecord("1", "Ann", 3)).toJsonString());
    }

    @Test
    void jsonbPropertyOrderInheritedFromSuperclass() {
        OrderedChild c = new OrderedChild();
        c.id = "1";
        c.name = "Ann";
        c.age = 3;
        assertEquals("{\"name\":\"Ann\",\"id\":\"1\",\"age\":3}",
                mapper.toJqValue(c).toJsonString());
    }

    // ---- @JsonbDateFormat ----

    record FieldDated(@JsonbDateFormat("dd/MM/yyyy") LocalDate day) {}

    @JsonbDateFormat("dd/MM/yyyy")
    record ClassDated(LocalDate day, String label) {}

    @JsonbDateFormat("dd/MM/yyyy")
    record DefaultOverrideDated(@JsonbDateFormat("##default") LocalDate day) {}

    static class AccessorDated {
        private LocalDate day;

        public AccessorDated() {}

        @JsonbDateFormat("dd/MM/yyyy")
        public LocalDate getDay() { return day; }

        public void setDay(LocalDate day) { this.day = day; }
    }

    record FrenchDated(@JsonbDateFormat(value = "yyyy MMMM dd", locale = "fr") LocalDate day) {}

    record MillisDated(
            @JsonbDateFormat(JsonbDateFormat.TIME_IN_MILLIS) LocalDate day) {}

    @Test
    void jsonbDateFormatOnFieldAndAccessor() {
        LocalDate date = LocalDate.of(2026, 10, 14);
        assertEquals("{\"day\":\"14/10/2026\"}",
                mapper.toJqValue(new FieldDated(date)).toJsonString());
        assertEquals(new FieldDated(date), mapper.fromJqValue(
                JqValues.parse("{\"day\":\"14/10/2026\"}"), FieldDated.class));

        AccessorDated p = mapper.fromJqValue(
                JqValues.parse("{\"day\":\"14/10/2026\"}"), AccessorDated.class);
        assertEquals(date, p.getDay());
        assertEquals("{\"day\":\"14/10/2026\"}", mapper.toJqValue(p).toJsonString());
    }

    @Test
    void jsonbDateFormatClassPackageAndDefaultOverride() {
        LocalDate date = LocalDate.of(2026, 10, 14);
        assertEquals("{\"day\":\"14/10/2026\",\"label\":\"x\"}",
                mapper.toJqValue(new ClassDated(date, "x")).toJsonString());
        assertEquals("{\"day\":\"2026-10-14\"}",
                mapper.toJqValue(new DefaultOverrideDated(date)).toJsonString());
        assertEquals("{\"day\":\"14/10/2026\",\"label\":\"l\"}",
                mapper.toJqValue(new PackageDated(date, "l")).toJsonString());
        assertEquals("{\"day\":\"2026-10-14\"}",
                mapper.toJqValue(new OverrideDated(date)).toJsonString());
        assertEquals("{\"day\":\"2026 octobre 14\"}",
                mapper.toJqValue(new FrenchDated(date)).toJsonString());
        assertEquals(new FrenchDated(date), mapper.fromJqValue(
                JqValues.parse("{\"day\":\"2026 octobre 14\"}"), FrenchDated.class));
    }

    @Test
    void jsonbDateFormatTimeInMillisFailsFast() {
        assertThrows(JqMapperException.class,
                () -> mapper.toJqValue(new MillisDated(LocalDate.of(2026, 10, 14))));
    }

    // ---- Tier 2: @JsonbTypeAdapter ----

    record Money(int cents) {}

    public static class MoneyAdapter implements JsonbAdapter<Money, String> {
        @Override
        public String adaptToJson(Money value) {
            return value.cents() + "c";
        }

        @Override
        public Money adaptFromJson(String value) {
            return new Money(Integer.parseInt(value.substring(0, value.length() - 1)));
        }
    }

    record Wallet(@JsonbTypeAdapter(MoneyAdapter.class) Money balance) {}

    public static class AdaptedMoneyAdapter implements JsonbAdapter<AdaptedMoney, String> {
        @Override
        public String adaptToJson(AdaptedMoney value) {
            return value.cents() + "c";
        }

        @Override
        public AdaptedMoney adaptFromJson(String value) {
            return new AdaptedMoney(Integer.parseInt(value.substring(0, value.length() - 1)));
        }
    }

    @JsonbTypeAdapter(AdaptedMoneyAdapter.class)
    record AdaptedMoney(int cents) {}

    record AdaptedWallet(AdaptedMoney price) {}

    @Test
    void jsonbTypeAdapterOnFieldRoundTrips() {
        assertEquals("{\"balance\":\"150c\"}",
                mapper.toJqValue(new Wallet(new Money(150))).toJsonString());
        assertEquals(new Wallet(new Money(42)), mapper.fromJqValue(
                JqValues.parse("{\"balance\":\"42c\"}"), Wallet.class));
    }

    @Test
    void jsonbTypeAdapterOnClassConvertsWholeType() {
        assertEquals("\"7c\"", mapper.toJqValue(new AdaptedMoney(7)).toJsonString());
        assertEquals(new AdaptedMoney(7),
                mapper.fromJqValue(JqValues.parse("\"7c\""), AdaptedMoney.class));
        assertEquals("{\"price\":\"9c\"}",
                mapper.toJqValue(new AdaptedWallet(new AdaptedMoney(9))).toJsonString());
        assertEquals(new AdaptedWallet(new AdaptedMoney(9)), mapper.fromJqValue(
                JqValues.parse("{\"price\":\"9c\"}"), AdaptedWallet.class));
    }

    public static class ColorAdapter implements JsonbAdapter<Color, String> {
        @Override public String adaptToJson(Color value) {
            return value == Color.RED ? "r" : "b";
        }
        @Override public Color adaptFromJson(String value) {
            return "r".equals(value) ? Color.RED : Color.BLUE;
        }
    }

    @JsonbTypeAdapter(ColorAdapter.class)
    enum Color { RED, BLUE }

    public static class ShapeAdapter implements JsonbAdapter<Shape, String> {
        @Override public String adaptToJson(Shape value) {
            return "circle:" + ((Circle) value).radius();
        }
        @Override public Shape adaptFromJson(String value) {
            return new Circle(value.substring("circle:".length()));
        }
    }

    @JsonbTypeAdapter(ShapeAdapter.class)
    interface Shape {}

    record Circle(String radius) implements Shape {}

    record Palette(java.util.List<Color> colors,
                   java.util.Map<String, Color> byName,
                   java.util.Optional<Color> favorite,
                   java.util.List<Shape> shapes) {}

    @Test
    void jsonbTypeAdapterOnEnumAndInterfaceWorksInContainers() {
        Palette palette = new Palette(
                java.util.List.of(Color.RED, Color.BLUE),
                new java.util.LinkedHashMap<>(java.util.Map.of("primary", Color.RED)),
                java.util.Optional.of(Color.BLUE),
                java.util.List.of(new Circle("2")));
        String json = mapper.toJqValue(palette).toJsonString();
        assertEquals("{\"colors\":[\"r\",\"b\"],\"byName\":{\"primary\":\"r\"},"
                + "\"favorite\":\"b\",\"shapes\":[\"circle:2\"]}", json);
        assertEquals(palette, mapper.fromJqValue(JqValues.parse(json), Palette.class));
    }

    @Test
    void bridgeTypeConverterAndVisibilityTypesAreNotDirectReaderEligible() {
        assertFalse(mapper.bindingSchemaFor(AdaptedMoney.class).eligibleForDirectReader());
        assertFalse(mapper.bindingSchemaFor(MethodsOnlyPojo.class).eligibleForDirectReader());
        assertFalse(mapper.bindingSchemaFor(FieldsOnlyPojo.class).eligibleForDirectReader());
    }

    // ---- Tier 2: @JsonbVisibility ----

    public static class FieldsOnlyStrategy implements PropertyVisibilityStrategy {
        @Override public boolean isVisible(Field field) { return true; }
        @Override public boolean isVisible(Method method) { return false; }
    }

    public static class MethodsOnlyStrategy implements PropertyVisibilityStrategy {
        @Override public boolean isVisible(Field field) { return false; }
        @Override public boolean isVisible(Method method) { return true; }
    }

    @JsonbVisibility(FieldsOnlyStrategy.class)
    static class FieldsOnlyPojo {
        private String value = "field";

        public FieldsOnlyPojo() {}

        public String getValue() { return "getter:" + value; }
        public void setValue(String value) { this.value = "setter:" + value; }
    }

    @JsonbVisibility(MethodsOnlyStrategy.class)
    static class MethodsOnlyPojo {
        private String value = "field";

        public MethodsOnlyPojo() {}

        public String getValue() { return "getter:" + value; }
        public void setValue(String value) { this.value = value; }
    }

    @Test
    void jsonbVisibilityFieldsOnlyUsesFields() throws Exception {
        FieldsOnlyPojo p = mapper.fromJqValue(
                JqValues.parse("{\"value\":\"next\"}"), FieldsOnlyPojo.class);
        assertEquals("getter:next", p.getValue());
        assertEquals("{\"value\":\"next\"}",
                mapper.toJqValue(p).toJsonString());
    }

    @Test
    void jsonbVisibilityMethodsOnlyUsesAccessors() {
        MethodsOnlyPojo p = mapper.fromJqValue(
                JqValues.parse("{\"value\":\"next\"}"), MethodsOnlyPojo.class);
        assertEquals("getter:next", p.getValue());
        assertEquals("{\"value\":\"getter:next\"}",
                mapper.toJqValue(p).toJsonString());
    }

    public static class HideAllStrategy implements PropertyVisibilityStrategy {
        @Override public boolean isVisible(Field field) { return false; }
        @Override public boolean isVisible(Method method) { return false; }
    }

    @JsonbVisibility(FieldsOnlyStrategy.class)
    record FieldsOnlyRecord(String value) {}

    @JsonbVisibility(MethodsOnlyStrategy.class)
    record MethodsOnlyRecord(String value) {}

    @JsonbVisibility(HideAllStrategy.class)
    record HiddenRecord(String value) {}

    @Test
    void jsonbVisibilityAppliesToRecordComponents() {
        assertEquals(new FieldsOnlyRecord("x"), mapper.fromJqValue(
                JqValues.parse("{\"value\":\"x\"}"), FieldsOnlyRecord.class));
        assertEquals("{\"value\":\"x\"}",
                mapper.toJqValue(new FieldsOnlyRecord("x")).toJsonString());
        assertEquals(new MethodsOnlyRecord("y"), mapper.fromJqValue(
                JqValues.parse("{\"value\":\"y\"}"), MethodsOnlyRecord.class));
        HiddenRecord hidden = mapper.fromJqValue(
                JqValues.parse("{\"value\":\"z\"}"), HiddenRecord.class);
        assertNull(hidden.value());
        assertEquals("{}", mapper.toJqValue(hidden).toJsonString());
    }

    // ---- Tier 2: @JsonbNumberFormat ----

    record FormattedNumbers(
            @JsonbNumberFormat("#0.00") BigDecimal amount,
            @JsonbNumberFormat(value = "#,##0.00", locale = "de-DE") double localized) {}

    @JsonbNumberFormat("#0.00")
    record ClassFormatted(String label, BigDecimal amount) {}

    @Test
    void jsonbNumberFormatFormatsAndParsesStrings() {
        FormattedNumbers n = new FormattedNumbers(new BigDecimal("1234.5"), 1234.5);
        assertEquals("{\"amount\":\"1234.50\",\"localized\":\"1.234,50\"}",
                mapper.toJqValue(n).toJsonString());
        assertEquals(new FormattedNumbers(new BigDecimal("1234.50"), 1234.5),
                mapper.fromJqValue(
                JqValues.parse("{\"amount\":\"1234.50\",\"localized\":\"1.234,50\"}"),
                FormattedNumbers.class));
    }

    @Test
    void jsonbNumberFormatClassLevelAppliesToNumbersOnly() {
        ClassFormatted c = new ClassFormatted("x", new BigDecimal("12.3"));
        assertEquals("{\"label\":\"x\",\"amount\":\"12.30\"}",
                mapper.toJqValue(c).toJsonString());
        assertEquals(new ClassFormatted("x", new BigDecimal("12.30")), mapper.fromJqValue(
                JqValues.parse("{\"label\":\"x\",\"amount\":\"12.30\"}"),
                ClassFormatted.class));
    }

    record DefaultLocaleNumber(@JsonbNumberFormat(locale = "de-DE") BigDecimal amount) {}

    @Test
    void jsonbNumberFormatDefaultPatternKeepsBigDecimalPrecision() {
        BigDecimal large = new BigDecimal("12345678901234567890.123");
        DefaultLocaleNumber n = new DefaultLocaleNumber(large);
        String json = mapper.toJqValue(n).toJsonString();
        DefaultLocaleNumber parsed = mapper.fromJqValue(
                JqValues.parse(json), DefaultLocaleNumber.class);
        assertEquals(0, large.compareTo(parsed.amount()));
    }

    record DateFormatOnNumber(@JsonbDateFormat("yyyy") int day) {}

    @Test
    void jsonbDateFormatOnNumberFailsFast() {
        assertThrows(JqMapperException.class, () -> mapper.toJqValue(new DateFormatOnNumber(1)));
    }

    // ---- annotationNames ----

    @Test
    void annotationNamesCoverTier1Annotations() {
        assertTrue(new JsonbAnnotationBridge().annotationNames().containsAll(Set.of(
                "jakarta.json.bind.annotation.JsonbCreator",
                "jakarta.json.bind.annotation.JsonbDateFormat",
                "jakarta.json.bind.annotation.JsonbNillable",
                "jakarta.json.bind.annotation.JsonbNumberFormat",
                "jakarta.json.bind.annotation.JsonbProperty",
                "jakarta.json.bind.annotation.JsonbPropertyOrder",
                "jakarta.json.bind.annotation.JsonbSubtype",
                "jakarta.json.bind.annotation.JsonbTransient",
                "jakarta.json.bind.annotation.JsonbTypeAdapter",
                "jakarta.json.bind.annotation.JsonbTypeInfo",
                "jakarta.json.bind.annotation.JsonbVisibility")));
    }

    static class PackagePrivateCreatorBean {
        final String label;
        private PackagePrivateCreatorBean(String label) { this.label = label; }

        @JsonbCreator
        static PackagePrivateCreatorBean create(@JsonbProperty("label") String label) {
            return new PackagePrivateCreatorBean("pkg:" + label);
        }
    }

    @Test
    void jsonbCreatorFindsPackagePrivateStaticFactory() {
        PackagePrivateCreatorBean bean = mapper.fromJson("{\"label\":\"ok\"}", PackagePrivateCreatorBean.class);
        assertEquals("pkg:ok", bean.label);
    }
}

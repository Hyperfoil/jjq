package io.hyperfoil.tools.jjq.jsonb;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.annotation.JsonbDateFormat;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.StringWriter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for pre-0.3.1 JSON-B fixes:
 * <ul>
 *   <li>Field-level and directional getter/setter {@code @JsonbDateFormat} under default {@code JsonbConfig}</li>
 *   <li>Streaming {@code toJson(..., Writer)} via {@code JqMapper.writeJson}</li>
 *   <li>Explicit {@code Objects.requireNonNull(runtimeType)} on {@code toJson(Object, Type, OutputStream|Writer)}</li>
 *   <li>Explicit transport charset &amp; compact NDJSON mode on {@code fromJsonBytes} / {@code writeToBuffer}</li>
 * </ul>
 */
class JjqJsonbPreReleaseFixesTest {

    public static class EpochMillisBean {
        @JsonbDateFormat(JsonbDateFormat.TIME_IN_MILLIS)
        public Date legacyDate;

        @JsonbDateFormat(JsonbDateFormat.TIME_IN_MILLIS)
        public Instant instant;

        @JsonbDateFormat(value = "dd.MM.yyyy", locale = "de")
        public LocalDate germanDate;
    }

    public static class DirectionalDateBean {
        private LocalDate date;

        @JsonbDateFormat("yyyy/MM/dd")
        public LocalDate getDate() {
            return date;
        }

        @JsonbDateFormat("dd-MM-yyyy")
        public void setDate(LocalDate date) {
            this.date = date;
        }
    }

    public static class SimpleItem {
        public String name;
        public int value;

        public SimpleItem() {}

        public SimpleItem(String name, int value) {
            this.name = name;
            this.value = value;
        }
    }

    private static final Type LIST_OF_ITEM = new ParameterizedType() {
        @Override public Type[] getActualTypeArguments() { return new Type[]{SimpleItem.class}; }
        @Override public Type getRawType() { return List.class; }
        @Override public Type getOwnerType() { return null; }
    };

    @Test
    void fieldLevelDateFormatTimeInMillisAndLocaleWorkUnderDefaultConfig() throws Exception {
        try (Jsonb jsonb = new JjqJsonbBuilder().build()) {
            EpochMillisBean bean = new EpochMillisBean();
            bean.legacyDate = new Date(1_700_000_000_123L);
            bean.instant = Instant.ofEpochMilli(1_700_000_000_456L);
            bean.germanDate = LocalDate.of(2026, 12, 17);

            String json = jsonb.toJson(bean);
            assertTrue(json.contains("\"legacyDate\":\"1700000000123\"")
                    || json.contains("\"legacyDate\":1700000000123"), json);
            assertTrue(json.contains("\"instant\":\"1700000000456\"")
                    || json.contains("\"instant\":1700000000456"), json);
            assertTrue(json.contains("\"germanDate\":\"17.12.2026\""), json);

            EpochMillisBean back = jsonb.fromJson(json, EpochMillisBean.class);
            assertEquals(bean.legacyDate, back.legacyDate);
            assertEquals(bean.instant, back.instant);
            assertEquals(bean.germanDate, back.germanDate);
        }
    }

    @Test
    void directionalGetterSetterDateFormatWorksUnderDefaultConfig() throws Exception {
        try (Jsonb jsonb = new JjqJsonbBuilder().build()) {
            DirectionalDateBean parsed = jsonb.fromJson(
                    "{\"date\":\"17-12-2026\"}", DirectionalDateBean.class);
            assertEquals(LocalDate.of(2026, 12, 17), parsed.getDate());

            String json = jsonb.toJson(parsed);
            assertEquals("{\"date\":\"2026/12/17\"}", json);
        }
    }

    @Test
    void toJsonWriterStreamsCompactDeclaredAndPretty() throws Exception {
        try (Jsonb jsonb = new JjqJsonbBuilder().build()) {
            StringWriter sw = new StringWriter();
            jsonb.toJson(new SimpleItem("Ada", 7), sw);
            assertEquals("{\"name\":\"Ada\",\"value\":7}", sw.toString());

            StringWriter swList = new StringWriter();
            jsonb.toJson(List.of(new SimpleItem("Ada", 7)), LIST_OF_ITEM, swList);
            assertEquals("[{\"name\":\"Ada\",\"value\":7}]", swList.toString());
        }

        try (Jsonb pretty = new JjqJsonbBuilder()
                .withConfig(new JsonbConfig().withFormatting(true)).build()) {
            StringWriter sw = new StringWriter();
            pretty.toJson(new SimpleItem("Ada", 7), sw);
            assertTrue(sw.toString().contains("\n"), sw.toString());
        }
    }

    @Test
    void toJsonRejectsNullRuntimeTypeForStreamAndWriter() throws Exception {
        try (Jsonb jsonb = new JjqJsonbBuilder().build()) {
            assertThrows(NullPointerException.class,
                    () -> jsonb.toJson(new SimpleItem("a", 1), (Type) null, new ByteArrayOutputStream()));
            assertThrows(NullPointerException.class,
                    () -> jsonb.toJson(new SimpleItem("a", 1), (Type) null, new StringWriter()));
            assertThrows(NullPointerException.class,
                    () -> jsonb.toJson(new SimpleItem("a", 1), (Type) null));
        }
    }

    @Test
    void fromJsonBytesHonorsExplicitTransportCharsetWithoutDoubleDecoding() throws Exception {
        // Instance configured for UTF-16, but transport supplies ISO-8859-1 bytes.
        try (JjqJsonb jsonb = (JjqJsonb) new JjqJsonbBuilder()
                .withConfig(new JsonbConfig().withEncoding("UTF-16")).build()) {
            byte[] latin1 = "{\"name\":\"caf\u00e9\",\"value\":9}".getBytes(StandardCharsets.ISO_8859_1);
            SimpleItem item = jsonb.fromJsonBytes(latin1, 0, latin1.length,
                    SimpleItem.class, StandardCharsets.ISO_8859_1, false);
            assertEquals("caf\u00e9", item.name);
            assertEquals(9, item.value);
        }
    }

    @Test
    void writeToBufferHonorsExplicitCharsetAndCompactOverride() throws Exception {
        try (JjqJsonb pretty = (JjqJsonb) new JjqJsonbBuilder()
                .withConfig(new JsonbConfig().withFormatting(true)).build()) {
            ByteOutput out = new ByteOutput(64);
            pretty.writeToBuffer(new SimpleItem("caf\u00e9", 3), SimpleItem.class, out,
                    StandardCharsets.ISO_8859_1, true);
            String rendered = new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
            assertFalse(rendered.contains("\n"), "compact mode must suppress pretty-printing: " + rendered);
            assertEquals("{\"name\":\"caf\u00e9\",\"value\":3}", rendered);

            out.reset();
            pretty.writeToBuffer(new SimpleItem("Ada", 3), SimpleItem.class, out,
                    StandardCharsets.UTF_8, false);
            String prettyRendered = new String(out.toByteArray(), StandardCharsets.UTF_8);
            assertTrue(prettyRendered.contains("\n"), prettyRendered);
        }
    }
}

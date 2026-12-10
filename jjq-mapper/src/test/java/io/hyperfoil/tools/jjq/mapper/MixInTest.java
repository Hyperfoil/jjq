package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.YearMonth;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;

/**
 * Mix-in support (issue #288): {@code JqMapper.Builder.addMixIn} attaches
 * metadata to classes whose source you cannot annotate. Target-first: the
 * target's own annotations win, the mix-in supplements what it lacks.
 * Jackson-bridge annotation coverage lives in jjq-mapper-jackson; this
 * suite pins the native annotation surface.
 */
class MixInTest {

    // ---- third-party-style targets: no jjq annotations ----

    public static class ExternalPojo {
        private String userName;
        private String internalSecret;
        private String renameMe;
        private String leaveAlone;

        public ExternalPojo() {}

        public String getUserName() { return userName; }
        public void setUserName(String userName) { this.userName = userName; }
        public String getInternalSecret() { return internalSecret; }
        public void setInternalSecret(String internalSecret) { this.internalSecret = internalSecret; }
        public String getRenameMe() { return renameMe; }
        public void setRenameMe(String renameMe) { this.renameMe = renameMe; }
        public String getLeaveAlone() { return leaveAlone; }
        public void setLeaveAlone(String leaveAlone) { this.leaveAlone = leaveAlone; }
    }

    public static abstract class ExternalPojoMixin {
        @JqName("user-name")
        private String userName;

        @JqIgnore
        private String internalSecret;

        @JqName("renamed-ok")
        private String renameMe;
    }

    public record ExternalRecord(String accountName, long amountMinor, String hiddenDetail) {}

    public static abstract class ExternalRecordMixin {
        @JqName("account_name")
        private String accountName;

        @JqIgnore
        private String hiddenDetail;
    }

    // ---- target-first precedence fixtures ----

    public static class AnnotatedTarget {
        @JqName("target-won")
        public String prop;

        public AnnotatedTarget() {}
    }

    public static abstract class LosingMixin {
        @JqName("mixin-loses")
        private String prop;
    }

    // ---- class-level fixtures ----

    public static class SnakeTarget {
        public String accountName;
        public String balanceUnit;
        public String emptyValue;

        public SnakeTarget() {}
    }

    @JqNaming(JqNaming.Strategy.SNAKE_CASE)
    @JqInclude(JqInclude.Include.NON_NULL)
    public static abstract class SnakeMixin {
    }

    @Test
    void pojoRenamedAndIgnoredViaMixin() {
        JqMapper mapper = JqMapper.builder()
                .addMixIn(ExternalPojo.class, ExternalPojoMixin.class)
                .build();
        ExternalPojo p = mapper.fromJson(
                "{\"user-name\":\"ann\",\"renamed-ok\":\"r\",\"leaveAlone\":\"l\","
                        + "\"internalSecret\":\"leak\"}",
                ExternalPojo.class);
        assertEquals("ann", p.getUserName());
        assertEquals("r", p.getRenameMe());
        assertEquals("l", p.getLeaveAlone());
        assertNull(p.getInternalSecret()); // @JqIgnore via the mix-in
        assertEquals("{\"user-name\":\"ann\",\"renamed-ok\":\"r\",\"leaveAlone\":\"l\"}",
                mapper.toJson(p));
    }

    @Test
    void recordRenamedAndIgnoredViaMixin() {
        JqMapper mapper = JqMapper.builder()
                .addMixIn(ExternalRecord.class, ExternalRecordMixin.class)
                .build();
        ExternalRecord r = mapper.fromJson(
                "{\"account_name\":\"acc\",\"amountMinor\":5,\"hiddenDetail\":\"h\"}",
                ExternalRecord.class);
        assertEquals("acc", r.accountName());
        assertEquals(5, r.amountMinor());
        assertNull(r.hiddenDetail());
        assertEquals("{\"account_name\":\"acc\",\"amountMinor\":5}", mapper.toJson(r));
    }

    @Test
    void targetAnnotationsBeatMixin() {
        JqMapper mapper = JqMapper.builder()
                .addMixIn(AnnotatedTarget.class, LosingMixin.class)
                .build();
        AnnotatedTarget t = mapper.fromJson("{\"target-won\":\"v\"}", AnnotatedTarget.class);
        assertEquals("v", t.prop);
        assertEquals("{\"target-won\":\"v\"}", mapper.toJson(t));
    }

    @Test
    void classLevelNamingAndInclusionViaMixin() {
        JqMapper mapper = JqMapper.builder()
                .addMixIn(SnakeTarget.class, SnakeMixin.class)
                .build();
        SnakeTarget t = mapper.fromJson(
                "{\"account_name\":\"a\",\"balance_unit\":\"b\"}", SnakeTarget.class);
        assertEquals("a", t.accountName);
        assertEquals("b", t.balanceUnit);
        // @JqInclude(NON_NULL) from the mix-in drops the null property.
        assertEquals("{\"account_name\":\"a\",\"balance_unit\":\"b\"}", mapper.toJson(t));
    }

    @Test
    void mapperWithoutMixinKeepsDefaults() {
        JqMapper plain = JqMapper.create();
        ExternalPojo p = plain.fromJson(
                "{\"userName\":\"u\",\"internalSecret\":\"s\",\"renameMe\":\"r\",\"leaveAlone\":\"l\"}",
                ExternalPojo.class);
        assertEquals("u", p.getUserName());
        assertEquals("s", p.getInternalSecret());
        assertEquals("{\"userName\":\"u\",\"internalSecret\":\"s\",\"renameMe\":\"r\","
                + "\"leaveAlone\":\"l\"}", plain.toJson(p));
    }


    // ---- #288 review: member-walk completeness and determinism ----

    public static class ClosedTarget {
        private String stash;

        public ClosedTarget() {}
    }

    public static abstract class ClosedMixin {
        @JqField(".\"stash-key\"")
        private String stash;
    }

    @Test
    void mixinJqFieldOptsInAccessorlessPrivateField() {
        JqMapper mapper = JqMapper.builder()
                .addMixIn(ClosedTarget.class, ClosedMixin.class)
                .build();
        ClosedTarget t = mapper.fromJson("{\"stash-key\":\"s\"}", ClosedTarget.class);
        try {
            var f = ClosedTarget.class.getDeclaredField("stash");
            f.setAccessible(true);
            assertEquals("s", f.get(t));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        // @JqField programs extract on deserialization; serialization
        // keeps the plain bean name by design.
        assertEquals("{\"stash\":\"s\"}", mapper.toJson(t));
    }

    // ---- JqModule bundling (issue #288) ----

    static final class Quarter {
        final int year;
        final int quarter;

        Quarter(int year, int quarter) {
            this.year = year;
            this.quarter = quarter;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Quarter q && q.year == year && q.quarter == quarter;
        }

        @Override
        public int hashCode() {
            return year * 10 + quarter;
        }
    }

    static final class SharedModule implements JqModule {
        @Override
        public String name() {
            return "shared";
        }

        @Override
        public void configure(JqMapper.Builder builder) {
            builder.registerConverter(Quarter.class, new ValueConverter<Quarter>() {
                @Override
                public Quarter fromJqValue(JqValue value) {
                    if (value == null || value instanceof JqNull) return null;
                    String wire = value.stringValue();
                    return new Quarter(Integer.parseInt(wire.substring(0, 4)),
                            Integer.parseInt(wire.substring(6)));
                }

                @Override
                public JqValue toJqValue(Quarter quarter) {
                    return quarter == null ? JqNull.NULL
                            : JqString.of(quarter.year + "-Q" + quarter.quarter);
                }
            }).addMixIn(ExternalPojo.class, ExternalPojoMixin.class);
        }
    }

    record Budget(Quarter quarter, Map<Quarter, Integer> amounts) {}

    @Test
    void moduleBundlesConverterAndMixin() {
        JqMapper mapper = JqMapper.builder()
                .registerModule(new SharedModule())
                .build();
        // Converter from the module: field, whole-type and map-key paths.
        Budget b = mapper.fromJson(
                "{\"quarter\":\"2026-Q3\",\"amounts\":{\"2026-Q3\":10}}", Budget.class);
        assertEquals(new Quarter(2026, 3), b.quarter());
        assertEquals(Map.of(new Quarter(2026, 3), 10), b.amounts());
        assertEquals("{\"quarter\":\"2026-Q3\",\"amounts\":{\"2026-Q3\":10}}",
                mapper.toJson(b));
        // Mix-in from the same module.
        ExternalPojo p = mapper.fromJson("{\"user-name\":\"ann\",\"leaveAlone\":\"l\"}",
                ExternalPojo.class);
        assertEquals("ann", p.getUserName());
    }

    @Test
    void moduleIdentity() {
        assertEquals("shared", new SharedModule().name());
        JqModule anonymous = builder -> {
        };
        assertEquals(anonymous.getClass().getName(), anonymous.name());
    }
}

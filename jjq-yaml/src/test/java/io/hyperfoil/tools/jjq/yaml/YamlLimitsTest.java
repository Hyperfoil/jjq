package io.hyperfoil.tools.jjq.yaml;

import io.hyperfoil.tools.jjq.value.JqValue;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * YAML parser hardening (issue #308): configurable nesting-depth limit and
 * alias-expansion budget preventing StackOverflowError and billions-laughs OOM.
 */
class YamlLimitsTest {

    private static String nestedBlockMaps(int depth) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < depth - 1; i++) {
            sb.append("  ".repeat(i)).append("k:\n");
        }
        sb.append("  ".repeat(depth - 1)).append("k: v\n");
        return sb.toString();
    }

    private static String nestedBlockSeqs(int depth) {
        return "- ".repeat(depth) + "x\n";
    }

    private static String nestedFlowSeqs(int depth) {
        return "[".repeat(depth) + "x" + "]".repeat(depth);
    }

    private static String nestedFlowMaps(int depth) {
        return "{a: ".repeat(depth) + "1" + "}".repeat(depth);
    }

    private static String billionLaughs(int levels) {
        StringBuilder sb = new StringBuilder("a0: &a0 [x, x]\n");
        for (int i = 1; i <= levels; i++) {
            sb.append('a').append(i).append(": &a").append(i)
                    .append(" [*a").append(i - 1).append(", *a").append(i - 1).append("]\n");
        }
        return sb.toString();
    }

    @Test
    void optionsDefaultsValidationAndWithMethods() {
        assertTrue(YamlOptions.LENIENT.allowDuplicateKeys());
        assertFalse(YamlOptions.STRICT.allowDuplicateKeys());
        assertEquals(YamlOptions.DEFAULT_MAX_DEPTH, YamlOptions.LENIENT.maxDepth());
        assertEquals(YamlOptions.DEFAULT_MAX_ALIAS_EXPANSION,
                YamlOptions.LENIENT.maxAliasExpansion());

        // Backwards-compatible constructors keep defaults.
        assertEquals(YamlOptions.DEFAULT_MAX_DEPTH, new YamlOptions(true).maxDepth());
        assertEquals(YamlOptions.DEFAULT_MAX_ALIAS_EXPANSION,
                new YamlOptions(false, 7).maxAliasExpansion());
        assertEquals(7, new YamlOptions(false, 7).maxDepth());

        YamlOptions custom = YamlOptions.STRICT.withMaxDepth(12).withMaxAliasExpansion(9);
        assertEquals(12, custom.maxDepth());
        assertEquals(9, custom.maxAliasExpansion());
        assertSame(custom, custom.withMaxDepth(12));
        assertSame(custom, custom.withMaxAliasExpansion(9));
        assertEquals(custom, new YamlOptions(false, 12, 9));
        assertEquals(custom, new YamlOptions(true).withAllowDuplicateKeys(false)
                .withMaxDepth(12).withMaxAliasExpansion(9));
        assertSame(custom, custom.withAllowDuplicateKeys(false));

        assertThrows(IllegalArgumentException.class, () -> new YamlOptions(true, 0, 50));
        assertThrows(IllegalArgumentException.class, () -> new YamlOptions(true, 50, -1));
        assertThrows(IllegalArgumentException.class, () -> YamlOptions.LENIENT.withMaxDepth(0));
        assertThrows(IllegalArgumentException.class,
                () -> YamlOptions.LENIENT.withMaxAliasExpansion(-1));
    }

    @Test
    void nullOptionsDefaultToLenient() {
        assertEquals("v", JqYaml.parse("k: v", (YamlOptions) null).getField("k").stringValue());
        assertEquals("v", JqYaml.parse("k: v", (YamlOptions) null,
                YamlTagConstructors.EMPTY).getField("k").stringValue());
    }

    @Test
    void bareTagPrefixCyclesHitDepthLimitNotStackOverflow() {
        YamlOptions shallow = new YamlOptions(true, 5, 50);
        String[] docs = new String[4];
        StringBuilder a = new StringBuilder();
        StringBuilder b = new StringBuilder("k: !\n");
        StringBuilder c = new StringBuilder();
        StringBuilder d = new StringBuilder("? !\n");
        for (int i = 0; i < 100; i++) {
            a.append(" ".repeat(i)).append("!\n");
            if (i > 0) b.append(" ".repeat(i)).append("!\n");
            c.append(" ".repeat(i)).append("!foo !\n");
            if (i > 0) d.append(" ".repeat(i)).append("!\n");
        }
        docs[0] = a.toString();
        docs[1] = b.toString();
        docs[2] = c.toString();
        docs[3] = d.toString();
        for (String doc : docs) {
            JqYamlException e = assertThrows(JqYamlException.class,
                    () -> JqYaml.parse(doc, shallow));
            assertTrue(e.getMessage().contains("depth"), e.getMessage());
        }
    }

    @Test
    void implicitFlowSequenceMappingsCountTowardDepth() {
        YamlOptions depth1 = new YamlOptions(true, 1, 50);
        assertThrows(JqYamlException.class, () -> JqYaml.parse("[a: 1]", depth1));
        YamlOptions depth2 = new YamlOptions(true, 2, 50);
        assertEquals("[{\"a\":1}]", JqYaml.parse("[a: 1]", depth2).toJsonString());
        YamlOptions depth3 = new YamlOptions(true, 3, 50);
        assertThrows(JqYamlException.class, () -> JqYaml.parse("[a: [a: 1]]", depth3));
        YamlOptions depth4 = new YamlOptions(true, 4, 50);
        assertEquals("[{\"a\":[{\"a\":1}]}]",
                JqYaml.parse("[a: [a: 1]]", depth4).toJsonString());
    }

    @Test
    void multilineFlowPendingEscapeDoesNotSwallowClosingQuote() {
        // A trailing backslash escape at the end of a multi-line flow line
        // must be consumed by the folding separator space, just like the
        // previous full-text flow scan did (issue #308 review regression).
        assertEquals("[\"foo \"]",
                JqYaml.parse("[\"foo\\\n\"]\n").toJsonString());
        assertEquals("[\"afoo \"]",
                JqYaml.parse("[\"a\n  foo\\\\\n  \"]\n").toJsonString());
    }

    @Test
    void multilineFlowDepthRejectedEarly() {
        String deep = "[\n".repeat(1000) + "1" + "\n]".repeat(1000);
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            JqYamlException e = assertThrows(JqYamlException.class, () -> JqYaml.parse(deep));
            assertTrue(e.getMessage().contains("depth"), e.getMessage());
        });
    }

    @Test
    void configurableDepthBoundaryForAllCollectionForms() {
        YamlOptions opts = new YamlOptions(true, 6, 50);
        for (String ok : new String[]{
                nestedBlockMaps(6), nestedBlockSeqs(6), nestedFlowSeqs(6), nestedFlowMaps(6)}) {
            assertNotNull(JqYaml.parse(ok, opts));
        }
        for (String tooDeep : new String[]{
                nestedBlockMaps(7), nestedBlockSeqs(7), nestedFlowSeqs(7), nestedFlowMaps(7)}) {
            JqYamlException e = assertThrows(JqYamlException.class,
                    () -> JqYaml.parse(tooDeep, opts));
            assertTrue(e.getMessage().contains("depth"), e.getMessage());
            assertTrue(e.getMessage().contains("6"), e.getMessage());
            assertNull(e.key());
            assertTrue(e.line() >= 1);
        }
    }

    @Test
    void defaultDepthRejectsDeepInputsWithoutStackOverflow() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            String[] deep = {
                    nestedBlockMaps(YamlOptions.DEFAULT_MAX_DEPTH + 100),
                    nestedBlockSeqs(YamlOptions.DEFAULT_MAX_DEPTH + 100),
                    nestedFlowSeqs(YamlOptions.DEFAULT_MAX_DEPTH + 100),
                    nestedFlowMaps(YamlOptions.DEFAULT_MAX_DEPTH + 100)
            };
            for (String doc : deep) {
                JqYamlException e = assertThrows(JqYamlException.class, () -> JqYaml.parse(doc));
                assertTrue(e.getMessage().contains("depth"), e.getMessage());
            }
        });
    }

    @Test
    void aliasChainBillionLaughsRejectedFast() {
        String doc = billionLaughs(10);
        assertTrue(doc.length() < 1000, "fixture should stay compact: " + doc.length());
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            JqYamlException e = assertThrows(JqYamlException.class, () -> JqYaml.parse(doc));
            assertTrue(e.getMessage().contains("alias"), e.getMessage());
            assertTrue(e.getMessage().contains("50"), e.getMessage());
            assertNull(e.key());
        });
    }

    @Test
    void aliasBudgetIsConfigurableAndResetsPerDocument() {
        // Small alias expansion is allowed by default.
        JqValue small = JqYaml.parse("a: &a [1, 2]\nb: *a\n");
        assertEquals("[1,2]", small.getField("b").toJsonString());
        assertEquals("[1,2]", small.getField("a").toJsonString());

        // Scalar aliases do not consume collection-expansion budget.
        StringBuilder scalars = new StringBuilder("s: &s hello\n");
        for (int i = 0; i < 100; i++) {
            scalars.append("k").append(i).append(": *s\n");
        }
        assertEquals("hello", JqYaml.parse(scalars.toString()).getField("k99").stringValue());

        YamlOptions one = new YamlOptions(true, 100, 1);
        assertEquals("[1]", JqYaml.parse("a: &a [1]\nb: *a\n", one)
                .getField("b").toJsonString());
        JqYamlException e = assertThrows(JqYamlException.class,
                () -> JqYaml.parse("a: &a [1]\nb: *a\nc: *a\n", one));
        assertTrue(e.getMessage().contains("alias"), e.getMessage());

        // The budget resets for each document in a multi-document stream.
        List<JqValue> docs = JqYaml.parseAll(
                "a: &a [1]\nb: *a\n---\na: &a [1]\nb: *a\n", one);
        assertEquals(2, docs.size());
        assertEquals("[1]", docs.get(0).getField("b").toJsonString());
        assertEquals("[1]", docs.get(1).getField("b").toJsonString());

        // Raising the budget lets a moderate chain parse and emit.
        YamlOptions raised = YamlOptions.LENIENT.withMaxAliasExpansion(10_000);
        JqValue chain = JqYaml.parse(billionLaughs(6), raised);
        assertNotNull(JqYaml.toYaml(chain));
    }

    @Test
    void wideScalarAnchorAmplificationAndExtremeExponentsBounded() {
        // Wide flat anchor (10,000 scalar entries) referenced 10 times has collection cost 10 <= 50,
        // but expanded scalar entries (100,010) exceed the entry budget (50,000).
        StringBuilder wide = new StringBuilder("a: &a [");
        for (int i = 0; i < 10_000; i++) {
            if (i > 0) wide.append(',');
            wide.append(1);
        }
        wide.append("]\n");
        for (int i = 0; i < 10; i++) {
            wide.append("r").append(i).append(": *a\n");
        }
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            JqYamlException e = assertThrows(JqYamlException.class, () -> JqYaml.parse(wide.toString()));
            assertTrue(e.getMessage().contains("alias"), e.getMessage());
        });

        // Extreme exponents and huge digit runs do not hang BigDecimal construction
        String hugeNums = "a: 1e99999999\nb: 1e-99999999\nc: " + "9".repeat(5_000) + "\n";
        JqValue parsed = assertTimeoutPreemptively(Duration.ofSeconds(1), () -> JqYaml.parse(hugeNums));
        assertTrue(Double.isInfinite(parsed.getField("a").doubleValue()));
        assertEquals(0.0, parsed.getField("b").doubleValue());
        assertTrue(Double.isInfinite(parsed.getField("c").doubleValue()));
    }
}

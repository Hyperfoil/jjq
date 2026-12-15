package io.hyperfoil.tools.jjq.schema;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqBoolean;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class JqSchemaTest {

    @Test
    void booleanTrueAcceptsEverything() {
        JqSchema schema = JqSchema.compile(JqBoolean.TRUE);
        assertTrue(schema.isValid(JqNumber.of(1)));
        assertTrue(schema.isValid(JqNull.NULL));
        assertEquals(0, schema.validate(JqString.of("x")).size());
    }

    @Test
    void booleanFalseRejectsEverything() {
        JqSchema schema = JqSchema.compile(JqBoolean.FALSE);
        assertFalse(schema.isValid(JqNumber.of(1)));
        JqArray errors = schema.validate(JqNumber.of(1));
        assertEquals(1, errors.size());
        JqObject first = (JqObject) errors.get(0);
        assertEquals("", first.getField("instanceLocation").stringValue());
    }

    @Test
    void emptyObjectAcceptsEverything() {
        JqSchema schema = JqSchema.compile(JqObject.builder(0).build());
        assertTrue(schema.isValid(JqString.of("x")));
        assertEquals(0, schema.validate(JqNumber.of(1)).size());
    }

    @Test
    void hyperfoilFixturesParse() throws Exception {
        // Vendored acceptance fixtures (see resources/hyperfoil/README.md):
        // valid JSON objects today; compilation + validation once keywords land.
        for (String name : new String[]{"hyperfoil/schema.json", "hyperfoil/run-schema.json"}) {
            try (var in = getClass().getClassLoader().getResourceAsStream(name)) {
                assertNotNull(in, "missing fixture " + name);
                JqValue schema = JqValues.parse(new String(in.readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8));
                assertTrue(schema.isObject(), name + " must be an object");
            }
        }
    }

    // ---- Scalar slice: type, enum, const (issue #167) ----

    private static JqObject schemaOf(String json) {
        return (JqObject) JqValues.parse(json);
    }

    @Test
    void typeString() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"type\":\"string\"}"));
        assertTrue(schema.isValid(JqString.of("a")));
        assertFalse(schema.isValid(JqNumber.of(1)));
        JqArray errors = schema.validate(JqNumber.of(1));
        assertEquals(1, errors.size());
        assertEquals("type", ((JqObject) errors.get(0)).getField("keyword").stringValue());
    }

    @Test
    void typeArray() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"type\":[\"string\",\"null\"]}"));
        assertTrue(schema.isValid(JqNull.NULL));
        assertTrue(schema.isValid(JqString.of("a")));
        assertFalse(schema.isValid(JqBoolean.FALSE));
    }

    @Test
    void typeIntegerIsZeroFractionalPart() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"type\":\"integer\"}"));
        assertTrue(schema.isValid(JqNumber.of(1)));
        assertTrue(schema.isValid(JqValues.parse("1.0")));
        assertTrue(schema.isValid(JqValues.parse("18446744073709551615")));
        assertTrue(schema.isValid(JqValues.parse("1e20")));
        assertFalse(schema.isValid(JqValues.parse("1.5")));
        assertFalse(schema.isValid(JqString.of("1")));
    }

    @Test
    void typeRejectsBadOperands() {
        assertThrows(JqSchemaException.class,
                () -> JqSchema.compile(schemaOf("{\"type\":\"strnig\"}")));
        assertThrows(JqSchemaException.class,
                () -> JqSchema.compile(schemaOf("{\"type\":1}")));
    }

    @Test
    void enumMatchesSchemaEquality() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"enum\":[\"a\",1,null]}"));
        assertTrue(schema.isValid(JqString.of("a")));
        assertTrue(schema.isValid(JqValues.parse("1.0")));
        assertTrue(schema.isValid(JqNull.NULL));
        assertFalse(schema.isValid(JqString.of("b")));
        assertFalse(schema.isValid(JqNumber.of(2)));
        assertFalse(schema.isValid(JqBoolean.FALSE));
    }

    @Test
    void enumDistinguishesLargeIntegers() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"enum\":[18446744073709551615]}"));
        assertTrue(schema.isValid(JqValues.parse("18446744073709551615")));
        assertFalse(schema.isValid(JqValues.parse("18446744073709551616")));
    }

    @Test
    void enumRequiresArray() {
        assertThrows(JqSchemaException.class,
                () -> JqSchema.compile(schemaOf("{\"enum\":\"a\"}")));
    }

    @Test
    void constMatchesStructurally() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"const\":{\"a\":1,\"b\":[1,2]}}"));
        assertTrue(schema.isValid(JqValues.parse("{\"b\":[1,2],\"a\":1.0}")));
        assertFalse(schema.isValid(JqValues.parse("{\"a\":2,\"b\":[1,2]}")));
    }

    @Test
    void enumSnapshotsSuppliedValues() {
        java.util.Map<String, JqValue> backing = new java.util.LinkedHashMap<>();
        backing.put("enum", JqArray.of(JqString.of("a")));
        JqSchema schema = JqSchema.compile(JqObject.ofTrusted(backing));
        backing.put("enum", JqArray.of(JqString.of("b")));
        assertTrue(schema.isValid(JqString.of("a")));
    }

    @Test
    void annotationsIgnored() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"title\":\"t\",\"description\":\"d\",\"default\":1,\"deprecated\":false,"
                + "\"readOnly\":false,\"writeOnly\":false,\"examples\":[],"
                + "\"$comment\":\"c\",\"$id\":\"https://example.com/s\",\"type\":\"string\"}"));
        assertTrue(schema.isValid(JqString.of("a")));
        assertFalse(schema.isValid(JqNumber.of(1)));
    }

    @Test
    void schemaHashAgreesWithEquality() {
        assertEquals(JsonSemantics.schemaHash(JqValues.parse("1")),
                JsonSemantics.schemaHash(JqValues.parse("1.0")));
        assertEquals(JsonSemantics.schemaHash(JqValues.parse("18446744073709551615")),
                JsonSemantics.schemaHash(JqValues.parse("18446744073709551615.0")));
        assertEquals(JsonSemantics.schemaHash(JqValues.parse("{\"a\":1,\"b\":2}")),
                JsonSemantics.schemaHash(JqValues.parse("{\"b\":2,\"a\":1}")));
        assertEquals(JsonSemantics.schemaHash(JqValues.parse("1e20")),
                JsonSemantics.schemaHash(JqValues.parse("100000000000000000000")));
    }

    // ---- Numbers and strings (issue #167) ----

    @Test
    void numericBoundsInclusive() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"minimum\":1,\"maximum\":10}"));
        assertTrue(schema.isValid(JqNumber.of(1)));
        assertTrue(schema.isValid(JqNumber.of(10)));
        assertFalse(schema.isValid(JqNumber.of(0)));
        assertFalse(schema.isValid(JqNumber.of(11)));
    }

    @Test
    void numericBoundsExclusive() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"exclusiveMinimum\":1,\"exclusiveMaximum\":10}"));
        assertFalse(schema.isValid(JqNumber.of(1)));
        assertFalse(schema.isValid(JqNumber.of(10)));
        assertTrue(schema.isValid(JqValues.parse("1.5")));
    }

    @Test
    void numericBoundsExactBeyondLong() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"minimum\":18446744073709551615}"));
        assertTrue(schema.isValid(JqValues.parse("18446744073709551615")));
        assertTrue(schema.isValid(JqValues.parse("18446744073709551616")));
        assertFalse(schema.isValid(JqValues.parse("18446744073709551614")));
    }

    @Test
    void multipleOfExact() {
        JqSchema intSchema = JqSchema.compile(schemaOf("{\"multipleOf\":3}"));
        assertTrue(intSchema.isValid(JqNumber.of(9)));
        assertFalse(intSchema.isValid(JqNumber.of(10)));
        JqSchema decSchema = JqSchema.compile(schemaOf("{\"multipleOf\":0.5}"));
        assertTrue(decSchema.isValid(JqNumber.of(2)));
        assertFalse(decSchema.isValid(JqValues.parse("2.1")));
    }

    @Test
    void multipleOfGuardsHugeScaleFast() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"multipleOf\":3}"));
        JqNumber huge = assertInstanceOf(JqNumber.class, JqValues.parse("1e100000000"));
        JqNumber tiny = assertInstanceOf(JqNumber.class, JqValues.parse("1e-100000000"));
        JqNumber direct = JqNumber.of(new java.math.BigDecimal("1e100000000"));
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(2), () -> {
            assertFalse(schema.isValid(huge));
            assertFalse(schema.isValid(tiny));
            assertFalse(schema.isValid(direct));
            assertTrue(schema.isValid(JqValues.parse("0e100000000")));
            assertTrue(schema.isValid(JqNumber.of(new java.math.BigDecimal("0e-100000000"))));
            JqArray errors = schema.validate(huge);
            assertEquals(1, errors.size());
            assertEquals("multipleOf",
                    ((JqObject) errors.get(0)).getField("keyword").stringValue());
        });
        // A huge-scale divisor is guarded symmetrically.
        JqSchema hugeDivisor = JqSchema.compile(schemaOf("{\"multipleOf\":1e100000000}"));
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(2), () ->
                assertFalse(hugeDivisor.isValid(JqNumber.of(3))));
    }

    @Test
    void multipleOfRejectsBadOperands() {
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(schemaOf("{\"multipleOf\":0}")));
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(schemaOf("{\"multipleOf\":-2}")));
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(schemaOf("{\"multipleOf\":\"3\"}")));
    }

    @Test
    void stringLengthCountsCodePoints() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"minLength\":2,\"maxLength\":2}"));
        assertTrue(schema.isValid(JqString.of("ab")));
        assertTrue(schema.isValid(JqString.of("a\ud83d\ude00")));
        assertFalse(schema.isValid(JqString.of("a")));
        assertFalse(schema.isValid(JqString.of("abc")));
    }

    @Test
    void patternIsUnanchoredSearch() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"pattern\":\"es\"}"));
        assertTrue(schema.isValid(JqString.of("expression")));
        assertFalse(schema.isValid(JqString.of("xyz")));
    }

    @Test
    void patternRejectsBadOperands() {
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(schemaOf("{\"pattern\":1}")));
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(schemaOf("{\"pattern\":\"([\"}")));
    }

    @Test
    void typedKeywordsIgnoreOtherTypes() {
        assertTrue(JqSchema.compile(schemaOf("{\"minimum\":5}")).isValid(JqString.of("hi")));
        assertTrue(JqSchema.compile(schemaOf("{\"minLength\":5}")).isValid(JqNumber.of(42)));
        assertTrue(JqSchema.compile(schemaOf("{\"multipleOf\":3}")).isValid(JqBoolean.TRUE));
        assertTrue(JqSchema.compile(schemaOf("{\"pattern\":\"x\"}")).isValid(JqNull.NULL));
    }

    // ---- Objects and arrays (issue #167) ----

    @Test
    void propertiesValidatePresentOnly() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"properties\":{\"a\":{\"type\":\"string\"}}}"));
        assertTrue(schema.isValid(JqValues.parse("{\"a\":\"x\"}")));
        assertTrue(schema.isValid(JqValues.parse("{}")));
        assertTrue(schema.isValid(JqValues.parse("{\"b\":1}")));
        assertFalse(schema.isValid(JqValues.parse("{\"a\":1}")));
    }

    @Test
    void requiredNeedsPresenceNotNull() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"required\":[\"a\"]}"));
        assertTrue(schema.isValid(JqValues.parse("{\"a\":null}")));
        assertFalse(schema.isValid(JqValues.parse("{}")));
        assertFalse(schema.isValid(JqValues.parse("{\"b\":1}")));
        JqArray errors = schema.validate(JqValues.parse("{}"));
        assertEquals("required", ((JqObject) errors.get(0)).getField("keyword").stringValue());
    }

    @Test
    void requiredRejectsBadOperands() {
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(schemaOf("{\"required\":\"a\"}")));
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(schemaOf("{\"required\":[1]}")));
    }

    @Test
    void additionalPropertiesBoolean() {
        JqSchema schema = JqSchema.compile(
                schemaOf("{\"properties\":{\"a\":{}},\"additionalProperties\":false}"));
        assertTrue(schema.isValid(JqValues.parse("{\"a\":1}")));
        assertFalse(schema.isValid(JqValues.parse("{\"a\":1,\"b\":2}")));
    }

    @Test
    void additionalPropertiesSchema() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"properties\":{\"a\":{}},\"additionalProperties\":{\"type\":\"string\"}}"));
        assertTrue(schema.isValid(JqValues.parse("{\"a\":1,\"b\":\"x\"}")));
        assertFalse(schema.isValid(JqValues.parse("{\"b\":1}")));
    }

    @Test
    void patternPropertiesApplyAlongsideNamed() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"properties\":{\"x-a\":{\"type\":\"string\"}},"
                + "\"patternProperties\":{\"^x-\":{\"minLength\":5}}}"));
        assertTrue(schema.isValid(JqValues.parse("{\"x-a\":\"abcde\"}")));
        assertFalse(schema.isValid(JqValues.parse("{\"x-a\":1}")));
        assertFalse(schema.isValid(JqValues.parse("{\"x-a\":\"ab\"}")));
        assertFalse(schema.isValid(JqValues.parse("{\"x-b\":\"ab\"}")));
        assertTrue(schema.isValid(JqValues.parse("{\"x-b\":1}")));
    }

    @Test
    void propertyCounts() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"minProperties\":1,\"maxProperties\":2}"));
        assertFalse(schema.isValid(JqValues.parse("{}")));
        assertTrue(schema.isValid(JqValues.parse("{\"a\":1}")));
        assertFalse(schema.isValid(JqValues.parse("{\"a\":1,\"b\":2,\"c\":3}")));
    }

    @Test
    void mapBackedInstancesValidate() {
        java.util.Map<String, JqValue> backing = new java.util.LinkedHashMap<>();
        backing.put("a", JqString.of("x"));
        backing.put("b", JqNumber.of(1));
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"properties\":{\"a\":{\"type\":\"string\"}},\"required\":[\"b\"]}"));
        assertTrue(schema.isValid(JqObject.ofTrusted(backing)));
        backing.put("a", JqNumber.of(9));
        assertFalse(schema.isValid(JqObject.ofTrusted(backing)));
    }

    @Test
    void itemsAppliesToAllElements() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"items\":{\"type\":\"integer\"}}"));
        assertTrue(schema.isValid(JqValues.parse("[1,2]")));
        assertTrue(schema.isValid(JqValues.parse("[]")));
        assertFalse(schema.isValid(JqValues.parse("[1,\"a\"]")));
        JqArray errors = schema.validate(JqValues.parse("[1,\"a\"]"));
        assertEquals("/1", ((JqObject) errors.get(0)).getField("instanceLocation").stringValue());
    }

    @Test
    void prefixItemsAllowsTail() {
        JqSchema schema = JqSchema.compile(
                schemaOf("{\"prefixItems\":[{\"type\":\"string\"},{\"type\":\"integer\"}]}"));
        assertTrue(schema.isValid(JqValues.parse("[\"a\",1,\"extra\"]")));
        assertTrue(schema.isValid(JqValues.parse("[\"a\"]")));
        assertFalse(schema.isValid(JqValues.parse("[1,\"a\"]")));
    }

    @Test
    void draft07TupleWithAdditionalItems() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"$schema\":\"http://json-schema.org/draft-07/schema\","
                + "\"items\":[{\"type\":\"string\"}],\"additionalItems\":false}"));
        assertTrue(schema.isValid(JqValues.parse("[\"a\"]")));
        assertFalse(schema.isValid(JqValues.parse("[\"a\",\"b\"]")));
    }

    @Test
    void draft07TupleTailSchema() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"$schema\":\"http://json-schema.org/draft-07/schema\","
                + "\"items\":[{\"type\":\"string\"}],\"additionalItems\":{\"type\":\"integer\"}}"));
        assertTrue(schema.isValid(JqValues.parse("[\"a\",1]")));
        assertFalse(schema.isValid(JqValues.parse("[\"a\",\"b\"]")));
    }

    @Test
    void tupleItemsRejectedIn202012() {
        assertThrows(JqSchemaException.class,
                () -> JqSchema.compile(schemaOf("{\"items\":[{\"type\":\"string\"}]}")));
    }

    @Test
    void arrayCounts() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"minItems\":1,\"maxItems\":2}"));
        assertFalse(schema.isValid(JqValues.parse("[]")));
        assertTrue(schema.isValid(JqValues.parse("[1,2]")));
        assertFalse(schema.isValid(JqValues.parse("[1,2,3]")));
    }

    @Test
    void containsCountsMatches() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"contains\":{\"type\":\"string\"}}"));
        assertTrue(schema.isValid(JqValues.parse("[1,\"a\"]")));
        assertFalse(schema.isValid(JqValues.parse("[1,2]")));
        JqSchema atLeastTwo = JqSchema.compile(
                schemaOf("{\"contains\":{\"type\":\"string\"},\"minContains\":2}"));
        assertFalse(atLeastTwo.isValid(JqValues.parse("[1,\"a\"]")));
        assertTrue(atLeastTwo.isValid(JqValues.parse("[\"a\",\"b\",1]")));
        JqSchema atMostOne = JqSchema.compile(
                schemaOf("{\"contains\":{\"type\":\"string\"},\"maxContains\":1}"));
        assertFalse(atMostOne.isValid(JqValues.parse("[\"a\",\"b\"]")));
    }

    @Test
    void uniqueItemsStructural() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"uniqueItems\":true}"));
        assertTrue(schema.isValid(JqValues.parse("[1,2]")));
        assertFalse(schema.isValid(JqValues.parse("[1,1]")));
        assertFalse(schema.isValid(JqValues.parse("[1,1.0]")));
        assertFalse(schema.isValid(
                JqValues.parse("[{\"b\":1,\"a\":2},{\"a\":2,\"b\":1}]")));
    }

    // ---- Local references (issue #167) ----

    @Test
    void localRefSharesDefinition() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"$defs\":{\"name\":{\"type\":\"string\"}},"
                + "\"properties\":{\"a\":{\"$ref\":\"#/$defs/name\"}}}"));
        assertTrue(schema.isValid(JqValues.parse("{\"a\":\"x\"}")));
        assertFalse(schema.isValid(JqValues.parse("{\"a\":1}")));
        JqArray errors = schema.validate(JqValues.parse("{\"a\":1}"));
        assertEquals("#/$defs/name/type",
                ((JqObject) errors.get(0)).getField("keywordLocation").stringValue());
        assertEquals("/a",
                ((JqObject) errors.get(0)).getField("instanceLocation").stringValue());
    }

    @Test
    void draft07RefIgnoresSiblings() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"$schema\":\"http://json-schema.org/draft-07/schema\","
                + "\"$ref\":\"#/$defs/x\",\"type\":\"string\","
                + "\"$defs\":{\"x\":{\"type\":\"integer\"}}}"));
        assertFalse(schema.isValid(JqString.of("a")));
        assertTrue(schema.isValid(JqNumber.of(1)));
    }

    @Test
    void refEvaluatesSiblingsIn202012() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"$ref\":\"#/$defs/x\",\"type\":\"string\","
                + "\"$defs\":{\"x\":{\"type\":\"integer\"}}}"));
        assertFalse(schema.isValid(JqString.of("a")));
        assertFalse(schema.isValid(JqNumber.of(1)));
    }

    @Test
    void recursiveRefDescends() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"type\":\"object\",\"properties\":{\"child\":{\"$ref\":\"#\"}}}"));
        assertTrue(schema.isValid(JqValues.parse("{\"child\":{}}")));
        assertTrue(schema.isValid(JqValues.parse("{\"child\":{\"child\":{}}}")));
        assertFalse(schema.isValid(JqValues.parse("{\"child\":1}")));
    }

    @Test
    void cyclicRefWithoutDescentFailsCompilation() {
        assertThrows(JqSchemaException.class,
                () -> JqSchema.compile(schemaOf("{\"$ref\":\"#\"}")));
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(schemaOf(
                "{\"$defs\":{\"a\":{\"$ref\":\"#/$defs/b\"},\"b\":{\"$ref\":\"#/$defs/a\"}},"
                + "\"$ref\":\"#/$defs/a\"}")));
    }

    @Test
    void unresolvableRefFailsCompilation() {
        assertThrows(JqSchemaException.class,
                () -> JqSchema.compile(schemaOf("{\"$ref\":\"#/definitions/missing\"}")));
        assertThrows(JqSchemaException.class,
                () -> JqSchema.compile(schemaOf("{\"$ref\":\"https://example.com/s\"}")));
        assertThrows(JqSchemaException.class,
                () -> JqSchema.compile(schemaOf("{\"$ref\":\"#anchor\"}")));
    }

    @Test
    void refPointerUnescapesTokens() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"$defs\":{\"a/b\":{\"type\":\"string\"}},"
                + "\"properties\":{\"x\":{\"$ref\":\"#/$defs/a~1b\"}}}"));
        assertTrue(schema.isValid(JqValues.parse("{\"x\":\"v\"}")));
        assertFalse(schema.isValid(JqValues.parse("{\"x\":1}")));
    }

    @Test
    void definitionsAliasWorksInDraft07() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"$schema\":\"http://json-schema.org/draft-07/schema\","
                + "\"$ref\":\"#/definitions/p\","
                + "\"definitions\":{\"p\":{\"type\":\"integer\"}}}"));
        assertTrue(schema.isValid(JqNumber.of(1)));
        assertFalse(schema.isValid(JqString.of("a")));
    }

    @Test
    void nestedIdFailsCompilation() {
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(schemaOf(
                "{\"properties\":{\"a\":{\"$id\":\"https://example.com/x\",\"type\":\"string\"}}}")));
    }

    // ---- Applicators (issue #167) ----

    @Test
    void allOfNeedsEveryBranch() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"allOf\":[{\"type\":\"string\"},{\"minLength\":2}]}"));
        assertTrue(schema.isValid(JqString.of("ab")));
        assertFalse(schema.isValid(JqString.of("a")));
        assertFalse(schema.isValid(JqNumber.of(1)));
    }

    @Test
    void anyOfNeedsOneBranch() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"anyOf\":[{\"type\":\"string\"},{\"type\":\"integer\"}]}"));
        assertTrue(schema.isValid(JqString.of("a")));
        assertTrue(schema.isValid(JqNumber.of(1)));
        assertFalse(schema.isValid(JqBoolean.TRUE));
    }

    @Test
    void oneOfNeedsExactlyOne() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"oneOf\":[{\"type\":\"string\"},{\"type\":\"string\",\"minLength\":5}]}"));
        assertTrue(schema.isValid(JqString.of("abc")));
        assertFalse(schema.isValid(JqString.of("abcdef")));
        assertFalse(schema.isValid(JqNumber.of(1)));
        JqArray errors = schema.validate(JqString.of("abcdef"));
        assertFalse(errors.size() == 0);
        assertEquals("oneOf", ((JqObject) errors.get(0)).getField("keyword").stringValue());
    }

    @Test
    void notInverts() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"not\":{\"type\":\"string\"}}"));
        assertTrue(schema.isValid(JqNumber.of(1)));
        assertFalse(schema.isValid(JqString.of("a")));
        JqArray errors = schema.validate(JqString.of("a"));
        assertEquals("not", ((JqObject) errors.get(0)).getField("keyword").stringValue());
    }

    @Test
    void ifThenElseSelectsBranch() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"if\":{\"type\":\"string\"},\"then\":{\"minLength\":2},"
                + "\"else\":{\"type\":\"integer\"}}"));
        assertTrue(schema.isValid(JqString.of("ab")));
        assertFalse(schema.isValid(JqString.of("a")));
        assertTrue(schema.isValid(JqNumber.of(1)));
        assertFalse(schema.isValid(JqBoolean.TRUE));
    }

    @Test
    void thenElseIgnoredWithoutIf() {
        JqSchema schema = JqSchema.compile(schemaOf("{\"then\":{\"type\":\"string\"}}"));
        assertTrue(schema.isValid(JqNumber.of(1)));
        assertTrue(JqSchema.compile(schemaOf("{\"then\":42,\"else\":43}}")).isValid(JqNull.NULL));
    }

    @Test
    void emptyBranchesRejected() {
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(schemaOf("{\"allOf\":[]}")));
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(schemaOf("{\"anyOf\":[]}")));
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(schemaOf("{\"oneOf\":[]}")));
    }

    @Test
    void nonProgressRefThroughApplicatorFailsCompilation() {
        assertThrows(JqSchemaException.class,
                () -> JqSchema.compile(schemaOf("{\"allOf\":[{\"$ref\":\"#\"}]}")));
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(schemaOf(
                "{\"$defs\":{\"x\":{\"not\":{\"$ref\":\"#/$defs/x\"}}},\"$ref\":\"#/$defs/x\"}")));
    }

    // ---- Real-schema fixtures (issue #167) ----

    private static JqValue fixture(String name) throws Exception {
        try (var in = JqSchemaTest.class.getClassLoader().getResourceAsStream(name)) {
            assertNotNull(in, "missing fixture " + name);
            return JqValues.parse(new String(in.readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    @Test
    void unknownKeywordsAreAnnotations() {
        JqSchema schema = JqSchema.compile(schemaOf(
                "{\"x-foo\":1,\"desription\":\"typo\",\"format\":\"email\",\"type\":\"string\"}"));
        assertTrue(schema.isValid(JqString.of("a")));
        assertFalse(schema.isValid(JqNumber.of(1)));
    }

    @Test
    void recognizedUnsupportedKeywordsRejected() {
        assertThrows(JqSchemaException.class,
                () -> JqSchema.compile(schemaOf("{\"propertyNames\":{\"type\":\"string\"}}")));
        assertThrows(JqSchemaException.class,
                () -> JqSchema.compile(schemaOf("{\"dependentRequired\":{\"a\":[\"b\"]}}")));
        assertThrows(JqSchemaException.class,
                () -> JqSchema.compile(schemaOf("{\"unevaluatedProperties\":false}")));
    }

    @Test
    void hyperfoilSchemasCompile() throws Exception {
        JqSchema.compile(fixture("hyperfoil/schema.json"));
        JqSchema.compile(fixture("hyperfoil/run-schema.json"));
    }

    @Test
    void hyperfoilRunSchemaValidates() throws Exception {
        JqSchema schema = JqSchema.compile(fixture("hyperfoil/run-schema.json"));
        JqValue valid = JqValues.parse("{\"info\":{\"id\":\"ABCD\",\"benchmark\":\"b\","
                + "\"startTime\":1,\"terminateTime\":2},\"total\":[],\"phase\":{}}");
        assertTrue(schema.isValid(valid));
        assertEquals(0, schema.validate(valid).size());
        assertFalse(schema.isValid(JqValues.parse("{}")));
        assertFalse(schema.isValid(JqValues.parse(
                "{\"info\":{\"id\":\"ABCD\",\"benchmark\":\"b\",\"startTime\":1,"
                + "\"terminateTime\":2},\"total\":[],\"phase\":{},\"zzz\":1}")));
        assertFalse(schema.isValid(JqValues.parse(
                "{\"info\":{\"id\":1,\"benchmark\":\"b\",\"startTime\":1,"
                + "\"terminateTime\":2},\"total\":[],\"phase\":{}}")));
    }

    @Test
    void hyperfoilSchemaValidates() throws Exception {
        JqSchema schema = JqSchema.compile(fixture("hyperfoil/schema.json"));
        JqValue valid = JqValues.parse("{\"name\":\"bench\",\"http\":[]}");
        assertTrue(schema.isValid(valid));
        assertEquals(0, schema.validate(valid).size());
        assertFalse(schema.isValid(JqValues.parse("{}")));
        assertFalse(schema.isValid(JqValues.parse("{\"name\":\"b\",\"http\":[],\"zzz\":1}")));
        assertFalse(schema.isValid(JqValues.parse("{\"name\":1,\"http\":[]}")));
    }

    @Test
    void nonSchemaInputFailsCompilation() {        assertThrows(JqSchemaException.class, () -> JqSchema.compile(JqNumber.of(1)));
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(JqNull.NULL));
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(JqString.of("x")));
        assertThrows(JqSchemaException.class, () -> JqSchema.compile(JqArray.of()));
    }
}

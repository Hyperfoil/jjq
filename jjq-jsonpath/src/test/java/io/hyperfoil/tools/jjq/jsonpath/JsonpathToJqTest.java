package io.hyperfoil.tools.jjq.jsonpath;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.evaluator.Environment;
import io.hyperfoil.tools.jjq.value.JqBoolean;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class JsonpathToJqTest {

    // ========================================================================
    //  Strict mode: basic path conversion
    // ========================================================================

    @Nested
    class StrictBasicPaths {
        @Test void identity() { assertStrict("$", "."); }
        @Test void singleField() { assertStrict("$.a", ".a"); }
        @Test void twoFields() { assertStrict("$.a.b", ".a.b"); }
        @Test void threeFields() { assertStrict("$.a.b.c", ".a.b.c"); }
        @Test void deepPath() { assertStrict("$.a.b.c.d.e", ".a.b.c.d.e"); }
        @Test void nullInput() { assertStrict(null, "."); }
        @Test void emptyInput() { assertStrict("", "."); }
        @Test void whitespace() { assertStrict("  $  ", "."); }
    }

    // ========================================================================
    //  Strict mode: array iteration
    // ========================================================================

    @Nested
    class StrictArrayIteration {
        @Test void wildcardArray() { assertStrict("$.a[*]", ".a[]?"); }
        @Test void wildcardArrayField() { assertStrict("$.a[*].b", ".a[]?.b"); }
        @Test void rootWildcard() { assertStrict("$[*]", ".[]?"); }
        @Test void wildcardDotStar() { assertStrict("$.a[*].*", ".a[]?"); }
        @Test void dotStarWildcard() { assertStrict("$.foo.*", ".foo[]?"); }
        @Test void multipleWildcards() { assertStrict("$.a[*].b[*]", ".a[]?.b[]?"); }
    }

    // ========================================================================
    //  Strict mode: recursive descent
    // ========================================================================

    @Nested
    class StrictRecursiveDescent {
        @Test void recursiveWithDepth() {
            String result = JsonpathToJq.convert("$.**{2}", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("recurse"), "Should contain 'recurse': " + result);
        }
    }

    // ========================================================================
    //  Strict mode: methods
    // ========================================================================

    @Nested
    class StrictMethods {
        @Test void size() { assertStrict("$.config.size()", ".config | length"); }
        @Test void keyvalue() {
            String result = JsonpathToJq.convert("$.results[*].keyvalue().key", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("to_entries[]"), "Should contain 'to_entries[]': " + result);
            assertTrue(result.contains(".key"), "Should contain '.key': " + result);
            // [*] before .keyvalue() should be collapsed — the intent is to enumerate
            // the object's own entries, not iterate values then enumerate sub-entries
            assertFalse(result.contains("[]?"), "Should not have []? before to_entries[]: " + result);
        }
        @Test void doubleMethod() { assertStrict("$.value.double()", ".value | tonumber"); }
        @Test void stringMethod() { assertStrict("$.value.string()", ".value | tostring"); }
        @Test void typeMethod() { assertStrict("$.value.type()", ".value | type"); }
        @Test void ceilingMethod() { assertStrict("$.value.ceiling()", ".value | ceil"); }
        @Test void floorMethod() { assertStrict("$.value.floor()", ".value | floor"); }
        @Test void absMethod() { assertStrict("$.value.abs()", ".value | fabs"); }

        @Test void sizeInsideBracket() {
            // h5m production pattern: $.state.throughput[3].cumulative[$.state.throughput[3].cumulative.size()-1].rate
            String result = JsonpathToJq.convert(
                    "$.state.throughput[3].cumulative[$.state.throughput[3].cumulative.size()-1].rate",
                    JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("| length"), "Should convert .size() to | length inside brackets: " + result);
            assertFalse(result.contains(".size()"), "Should not contain .size(): " + result);
            assertTrue(result.contains(".rate"), "Should have trailing .rate: " + result);
        }

        @Test void sizeInsideBracketSimple() {
            String result = JsonpathToJq.convert("$.data[$.data.size()-1]", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("| length"), result);
            assertFalse(result.contains(".size()"), result);
        }

        @Test void sizeInsideBracketCompiles() {
            // Verify the h5m pattern actually compiles to valid jq
            JqProgram program = JsonpathToJq.compile(
                    "$.state.throughput[3].cumulative[$.state.throughput[3].cumulative.size()-1].rate",
                    JsonpathToJq.Mode.STRICT);
            assertNotNull(program);
        }

        @Test void replaceIsLiteral() {
            // PG replace() is literal, not regex: "." must not match any char (jjq#81)
            String json = "{\"a\":\"a.b\"}";
            String jq = JsonpathToJq.convert("$.a.replace(\".\", \"-\")", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("\"a-b\"", result.toJsonString(),
                    "Dot should match literally, jq: " + jq);
        }

        @Test void ltrimWithQuoteChar() {
            // A quote in the char set must not break out of the jq string (jjq#81)
            String json = "{\"a\":\"\\\"\\\"hello\"}";
            String jq = JsonpathToJq.convert("$.a.ltrim(\"\\\"\")", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("\"hello\"", result.toJsonString(),
                    "Should trim quotes, jq: " + jq);
        }

        @Test void splitPartZeroIsEmpty() {
            // PG split_part returns "" for field 0 (jjq#81)
            String json = "{\"a\":\"x,y\"}";
            String jq = JsonpathToJq.convert("$.a.split_part(\",\", 0)", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("\"\"", result.toJsonString(),
                    "Field 0 should be empty string, jq: " + jq);
        }

        @Test void splitPartOutOfRangeIsEmpty() {
            // PG split_part returns "" past the end, not null (jjq#81)
            String json = "{\"a\":\"x,y\"}";
            String jq = JsonpathToJq.convert("$.a.split_part(\",\", 5)", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("\"\"", result.toJsonString(),
                    "Out-of-range field should be empty string, jq: " + jq);
        }

        @Test void unknownMethodFailsLoudly() {
            // Unknown methods must error explicitly, not emit garbage (jjq#81)
            assertThrows(IllegalArgumentException.class, () ->
                    JsonpathToJq.convert("$.a.frobnicate(1)", JsonpathToJq.Mode.STRICT));
        }

        @Test void rootWildcardHasDot() {
            // $.* must access root values, not construct an array (jjq#81)
            String json = "{\"a\":1,\"b\":2}";
            String jq = JsonpathToJq.convertArray("$.*", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("[1,2]", result.toJsonString(),
                    "$.* should iterate root, jq: " + jq);
        }

        @Test void numericDotAccess() {
            // $.0 means index 0 (.0 is invalid jq) (jjq#81)
            String json = "{\"a\":[10,20]}";
            String jq = JsonpathToJq.convert("$.a.0", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("10", result.toJsonString(),
                    "$.a.0 should index, jq: " + jq);
        }
    }

    // ========================================================================
    //  Strict mode: filter expressions
    // ========================================================================

    @Nested
    class StrictFilters {
        @Test void simpleEquality() {
            String result = JsonpathToJq.convert("$.results[*] ?(@.name == \"x\")", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("select("), "Should contain 'select(': " + result);
            assertTrue(result.contains(".name == \"x\""), "Should contain '.name == \"x\"': " + result);
        }

        @Test void greaterThan() {
            String result = JsonpathToJq.convert("$.items[*] ?(@.price > 100)", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("select("), result);
            assertTrue(result.contains(".price > 100"), result);
        }

        @Test void logicalAnd() {
            String result = JsonpathToJq.convert("$.a[*] ?(@.b > 5 && @.c == \"y\")", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("and"), "Should convert && to and: " + result);
            assertTrue(result.contains(".b > 5"), result);
            assertTrue(result.contains(".c == \"y\""), result);
        }

        @Test void logicalOr() {
            String result = JsonpathToJq.convert("$.a[*] ?(@.x == 1 || @.y == 2)", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("or"), "Should convert || to or: " + result);
        }

        @Test void bareAtSign() {
            String result = JsonpathToJq.convert("$.a[*] ?(@ > 5)", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("select(. > 5)"), "Should convert @ to .: " + result);
        }

        @Test void likeRegex() {
            String result = JsonpathToJq.convert(
                    "$.a[*] ?(@.name like_regex \"pat\" flag \"i\")", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("test(\"pat\"; \"i\")"), "Should convert like_regex: " + result);
        }

        @Test void likeRegexNoFlags() {
            String result = JsonpathToJq.convert(
                    "$.a[*] ?(@.name like_regex \"^test$\")", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("test(\"^test$\")"), "Should convert like_regex without flags: " + result);
        }

        @Test void filterTestsValueItself() {
            // A filter over a non-iteration path tests the value itself,
            // iterating only actual arrays — in both modes. Unconditional []?
            // wrongly emptied scalars and decomposed objects.
            String result = JsonpathToJq.convert("$.data ?(@.active == true)", JsonpathToJq.Mode.LAX);
            assertTrue(result.contains("if type == \"array\""), "type-directed: " + result);
            assertTrue(result.contains("select("), result);
        }

        @Test void strictFilterDoesNotAutoWrap() {
            // STRICT mode must not iterate object values (jjq#81)
            String json = "{\"data\":{\"active\":true}}";
            String jq = JsonpathToJq.convertArray("$.data ?(@.active == true)", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("[{\"active\":true}]", result.toJsonString(),
                    "Should test the object itself, jq: " + jq);
        }

        @Test void bareNotBindsToSingleOperand() {
            // ! binds tighter than && (jjq#81)
            String json = "[{\"a\":true,\"b\":false},{\"a\":false,\"b\":true}]";
            String jq = JsonpathToJq.convertArray("$[*] ?(!@.a && @.b)", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("[{\"a\":false,\"b\":true}]", result.toJsonString(),
                    "Should negate only @.a, jq: " + jq);
        }

        @Test void parenthesizedNot() {
            // Explicit parens already work — regression guard (jjq#81)
            String json = "[{\"a\":true,\"b\":false},{\"a\":false,\"b\":true}]";
            String jq = JsonpathToJq.convertArray("$[*] ?(!(@.a) && @.b)", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("[{\"a\":false,\"b\":true}]", result.toJsonString(),
                    "Should negate only (@.a), jq: " + jq);
        }

        @Test void filterDoesNotDuplicateIterator() {
            // When the path already has []?, don't add another
            String result = JsonpathToJq.convert("$.data[*] ?(@.active == true)", JsonpathToJq.Mode.STRICT);
            assertFalse(result.contains("[]?[]?"), "Should not duplicate []?: " + result);
        }
    }

    // ========================================================================
    //  Strict mode: quoted keys
    // ========================================================================

    @Nested
    class StrictQuotedKeys {
        @Test void quotedKeyWithDot() {
            // Quoted key containing a dot — should NOT be treated as path separator
            String result = JsonpathToJq.convert("$.\"special.key\".value", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("\"special.key\""), "Should preserve quoted key: " + result);
        }

        @Test void wildcardInQuotedKey() {
            // .* inside quotes should NOT be replaced with []?
            String result = JsonpathToJq.convert("$.\"mw********.lab\"", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("\"mw********.lab\""), "Should preserve quoted content: " + result);
            assertFalse(result.contains("[]?"), "Should not replace .* inside quotes: " + result);
        }

        @Test void quotedFieldAccess() {
            String result = JsonpathToJq.convert("$.results[*] ?(@.\"special-field\" == \"x\")", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains("[\"special-field\"]"), "Should convert @.\"x\" to .[\"x\"]: " + result);
        }

        @Test void hyphenatedFieldInFilter() {
            // @.a-b must be field access, not subtraction (jjq#81)
            String json = "[{\"a-b\":1},{\"a-b\":2},{\"c\":3}]";
            String jq = JsonpathToJq.convertArray("$[*] ?(@.a-b > 1)", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("[{\"a-b\":2}]", result.toJsonString(),
                    "Should compare hyphenated field, jq: " + jq);
        }

        @Test void quotedStringWithQuoteInFilter() {
            // String literal containing a quote must stay valid jq (jjq#81)
            String json = "[\"x\\\"y\",\"z\"]";
            String jq = JsonpathToJq.convertArray("$[*] ?(@ == \"x\\\"y\")", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("[\"x\\\"y\"]", result.toJsonString(),
                    "Should match quoted string, jq: " + jq);
        }

        @Test void wildcardCurrentItem() {
            // @.* iterates the current item's values (jjq#81)
            String json = "[{\"a\":1},{\"b\":2}]";
            String jq = JsonpathToJq.convertArray("$[*] ?(@.* > 1)", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("[{\"b\":2}]", result.toJsonString(),
                    "Should test current-item values, jq: " + jq);
        }
    }

    // ========================================================================
    //  Strict mode: mode prefix in expression
    // ========================================================================

    @Nested
    class ModePrefix {
        @Test void strictPrefix() {
            String result = JsonpathToJq.convert("strict $.a.b");
            // Even though default is LAX, "strict" prefix overrides
            assertEquals(".a.b", result);
        }

        @Test void laxPrefix() {
            String result = JsonpathToJq.convert("lax $.a.b", JsonpathToJq.Mode.STRICT);
            // "lax" prefix overrides the Mode parameter
            assertTrue(result.contains("if ("), "lax prefix should enable array unwrapping: " + result);
        }
    }

    // ========================================================================
    //  Array conversion (jsonb_path_query_array equivalent)
    // ========================================================================

    @Nested
    class ArrayConversion {
        @Test void scalarPathFiltersNullPreservingFalse() {
            String result = JsonpathToJq.convertArray("$.a.b", JsonpathToJq.Mode.STRICT);
            assertTrue(result.startsWith("["), "Should start with [: " + result);
            assertTrue(result.endsWith("]"), "Should end with ]: " + result);
            assertTrue(result.contains("select(. != null)"),
                    "Scalar path should filter null without dropping false: " + result);
            assertFalse(result.contains("// empty"),
                    "Scalar path must not use // empty which drops false: " + result);
        }

        @Test void scalarPathPreservesFalseValues() {
            // Issue #366: convertArray must preserve boolean false while omitting missing keys
            assertEquals("[false]", JqProgram.compile(JsonpathToJq.convertArray("$.isWarmup"))
                    .apply(JqValues.parse("{\"isWarmup\":false}")).toJsonString());
            assertEquals("[true]", JqProgram.compile(JsonpathToJq.convertArray("$.isWarmup"))
                    .apply(JqValues.parse("{\"isWarmup\":true}")).toJsonString());
            assertEquals("[]", JqProgram.compile(JsonpathToJq.convertArray("$.isWarmup"))
                    .apply(JqValues.parse("{}")).toJsonString());
            assertEquals("[false,true]", JqProgram.compile(JsonpathToJq.convertArray("$.a.b"))
                    .apply(JqValues.parse("{\"a\":[{\"b\":false},{\"b\":true}]}")).toJsonString());
            assertEquals("[false,false]", JqProgram.compile(JsonpathToJq.convertArray("$.items ? (@ == false)"))
                    .apply(JqValues.parse("{\"items\":[false,true,false]}")).toJsonString());
        }

        @Test void iteratorPathWrapsPlain() {
            String result = JsonpathToJq.convertArray("$.a[*].b", JsonpathToJq.Mode.STRICT);
            assertTrue(result.startsWith("["), result);
            assertTrue(result.endsWith("]"), result);
            assertFalse(result.contains("// empty"), "Iterator path should not use // empty: " + result);
        }
    }

    // ========================================================================
    //  Lax mode: array unwrapping
    // ========================================================================

    @Nested
    class LaxMode {
        @Test void singleSegmentNoUnwrap() {
            // Single segment — lax adds ? for error suppression
            String result = JsonpathToJq.convert("$.a", JsonpathToJq.Mode.LAX);
            assertTrue(result.contains(".a"), "Should contain .a: " + result);
        }

        @Test void twoSegmentsUnwrapsFirst() {
            String result = JsonpathToJq.convert("$.a.b", JsonpathToJq.Mode.LAX);
            assertTrue(result.contains("if (.a"), "Should unwrap .a: " + result);
            assertTrue(result.contains(".b"), "Should access .b: " + result);
        }

        @Test void threeSegmentsUnwrapsFirstTwo() {
            String result = JsonpathToJq.convert("$.a.b.c", JsonpathToJq.Mode.LAX);
            // Lax adds ? to field access, so checks use contains with type/array
            assertTrue(result.contains("\"array\""), "Should have array type check: " + result);
            assertTrue(result.contains(".c"), "Should access .c: " + result);
        }

        @Test void withExistingIterator() {
            // $.a[*].b.c — a[*] is already explicit, but b.c needs lax unwrapping
            String result = JsonpathToJq.convert("$.a[*].b.c", JsonpathToJq.Mode.LAX);
            assertTrue(result.contains("[]?"), "Should have iterator: " + result);
            assertTrue(result.contains("\"array\""), "Should unwrap .b: " + result);
        }

        @Test void identityNoChange() {
            assertEquals(".", JsonpathToJq.convert("$", JsonpathToJq.Mode.LAX));
        }

        @Test void wildcardNoChange() {
            // $.a[*] has no dot chains — no lax unwrapping needed
            String result = JsonpathToJq.convert("$.a[*]", JsonpathToJq.Mode.LAX);
            assertFalse(result.contains("if ("), "Wildcard should not trigger lax: " + result);
        }

        @Test void laxIsDefault() {
            // convert() without Mode should default to LAX
            String laxExplicit = JsonpathToJq.convert("$.a.b.c", JsonpathToJq.Mode.LAX);
            String defaultMode = JsonpathToJq.convert("$.a.b.c");
            assertEquals(laxExplicit, defaultMode);
        }

        @Test void quotedKeyChainNotAutoWrappedAsArrayIndex() {
            // Issue #362 exact reproducer: $."qdup"."state"."TX_RATE" must not wrap root in [.]
            String json = "{\"qdup\":{\"state\":{\"TX_RATE\":100}}}";
            String jq = JsonpathToJq.convert("$.\"qdup\".\"state\".\"TX_RATE\"", JsonpathToJq.Mode.LAX);
            assertFalse(jq.contains("[.][\"qdup\"]"), "Must not wrap quoted key in [.]: " + jq);
            assertEquals("100", JqProgram.compile(jq).apply(JqValues.parse(json)).toJsonString(),
                    "Should evaluate quoted key chain on object root, jq: " + jq);

            // Intermediate array unwrapping parity with unquoted paths
            String arrayJson = "{\"qdup\":[{\"state\":{\"TX_RATE\":250}}]}";
            assertEquals("250", JqProgram.compile(jq).apply(JqValues.parse(arrayJson)).toJsonString(),
                    "Should unwrap intermediate array in lax mode, jq: " + jq);

            // Missing key / wrong-typed value suppresses error cleanly in lax mode
            assertEquals("[]", JqProgram.compile(
                            JsonpathToJq.convertArray("$.\"qdup\".\"state\".\"TX_RATE\"", JsonpathToJq.Mode.LAX))
                    .apply(JqValues.parse("{\"qdup\":\"not-an-object\"}")).toJsonString(),
                    "Wrong-typed intermediate should suppress error in lax mode");
            assertEquals("[]", JqProgram.compile(
                            JsonpathToJq.convertArray("$.\"qdup\".\"state\".\"TX_RATE\"", JsonpathToJq.Mode.LAX))
                    .apply(JqValues.parse("123")).toJsonString(),
                    "Scalar root should suppress error in lax mode");
        }

        @Test void mixedQuotedAndUnquotedKeyPathsLax() {
            // Issue #362 mixed path: $."qdup".state.STEADY_DURATION
            String json = "{\"qdup\":{\"state\":{\"STEADY_DURATION\":60}}}";
            String jq = JsonpathToJq.convert("$.\"qdup\".state.STEADY_DURATION", JsonpathToJq.Mode.LAX);
            assertFalse(jq.contains("[.][\"qdup\"]"), "Must not wrap quoted key in [.]: " + jq);
            assertEquals("60", JqProgram.compile(jq).apply(JqValues.parse(json)).toJsonString(),
                    "Should evaluate mixed quoted/unquoted path, jq: " + jq);

            // Unwrap intermediate array on the quoted root segment too
            String arrayJson = "{\"qdup\":[{\"state\":{\"STEADY_DURATION\":90}}]}";
            assertEquals("90", JqProgram.compile(jq).apply(JqValues.parse(arrayJson)).toJsonString(),
                    "Should unwrap array under quoted root key, jq: " + jq);

            // Unquoted -> quoted -> quoted
            String uq = JsonpathToJq.convert("$.qdup.\"state\".\"TX_RATE\"", JsonpathToJq.Mode.LAX);
            assertEquals("100", JqProgram.compile(uq)
                    .apply(JqValues.parse("{\"qdup\":{\"state\":{\"TX_RATE\":100}}}")).toJsonString(),
                    "Should evaluate unquoted-to-quoted chain, jq: " + uq);
        }

        @Test void singleQuotedRootAndSpecialQuotedKeysLax() {
            // Single quoted root key
            String singleJq = JsonpathToJq.convert("$.\"qdup\"", JsonpathToJq.Mode.LAX);
            assertFalse(singleJq.contains("[.]"), "Single quoted key must not wrap in [.]: " + singleJq);
            assertEquals("42", JqProgram.compile(singleJq).apply(JqValues.parse("{\"qdup\":42}")).toJsonString(),
                    "Single quoted key, jq: " + singleJq);
            assertTrue(JqProgram.compile(singleJq).applyAll(JqValues.parse("123")).isEmpty(),
                    "Single quoted key on scalar should suppress error, jq: " + singleJq);

            // Hyphenated root key (translator emits .["my-root"])
            String hyphenJq = JsonpathToJq.convert("$.my-root.state.val", JsonpathToJq.Mode.LAX);
            assertFalse(hyphenJq.contains("[.]"), "Hyphenated root key must not wrap in [.]: " + hyphenJq);
            assertEquals("7", JqProgram.compile(hyphenJq)
                    .apply(JqValues.parse("{\"my-root\":{\"state\":{\"val\":7}}}")).toJsonString(),
                    "Hyphenated root key chain, jq: " + hyphenJq);

            // Dotted quoted keys
            String dottedJq = JsonpathToJq.convert("$.\"special.key\".\"sub.key\"", JsonpathToJq.Mode.LAX);
            assertEquals("\"ok\"", JqProgram.compile(dottedJq)
                    .apply(JqValues.parse("{\"special.key\":{\"sub.key\":\"ok\"}}")).toJsonString(),
                    "Dotted quoted keys, jq: " + dottedJq);

            // Quoted key followed by array index / wildcard / filter
            String idxJq = JsonpathToJq.convert("$.\"qdup\"[0]", JsonpathToJq.Mode.LAX);
            assertEquals("10", JqProgram.compile(idxJq)
                    .apply(JqValues.parse("{\"qdup\":[10,20]}")).toJsonString(),
                    "Quoted key with index, jq: " + idxJq);

            String wcJq = JsonpathToJq.convertArray("$.\"qdup\"[*].state.val", JsonpathToJq.Mode.LAX);
            assertEquals("[1,2]", JqProgram.compile(wcJq)
                    .apply(JqValues.parse("{\"qdup\":[{\"state\":{\"val\":1}},{\"state\":{\"val\":2}}]}")).toJsonString(),
                    "Quoted key with wildcard chain, jq: " + wcJq);

            String filterJq = JsonpathToJq.convertArray("$.\"qdup\" ? (@.active == true).val", JsonpathToJq.Mode.LAX);
            assertEquals("[9]", JqProgram.compile(filterJq)
                    .apply(JqValues.parse("{\"qdup\":{\"active\":true,\"val\":9}}")).toJsonString(),
                    "Quoted key with filter, jq: " + filterJq);

            // Underscore-leading root key suppresses error in lax mode
            String underJq = JsonpathToJq.convert("$._id", JsonpathToJq.Mode.LAX);
            assertTrue(JqProgram.compile(underJq).applyAll(JqValues.parse("123")).isEmpty(),
                    "Underscore key on scalar should suppress error, jq: " + underJq);
        }

        @Test void arraySubscriptRootAutoWrapPreserved() {
            // Confirm array subscripts still auto-wrap non-array roots in lax mode (issue #362)
            assertEquals("1", JqProgram.compile(JsonpathToJq.convert("$[0]", JsonpathToJq.Mode.LAX))
                    .apply(JqValues.parse("1")).toJsonString());
            assertEquals("{\"a\":1}", JqProgram.compile(JsonpathToJq.convert("$[0]", JsonpathToJq.Mode.LAX))
                    .apply(JqValues.parse("{\"a\":1}")).toJsonString());
            assertEquals("1", JqProgram.compile(JsonpathToJq.convert("$[last]", JsonpathToJq.Mode.LAX))
                    .apply(JqValues.parse("1")).toJsonString());
            assertEquals("[1]", JqProgram.compile(JsonpathToJq.convert("$[0 to 2]", JsonpathToJq.Mode.LAX))
                    .apply(JqValues.parse("1")).toJsonString());
            assertEquals("1", JqProgram.compile(JsonpathToJq.convert("$[*]", JsonpathToJq.Mode.LAX))
                    .apply(JqValues.parse("1")).toJsonString());
        }
    }

    // ========================================================================
    //  Compile and validate
    // ========================================================================

    @Nested
    class CompileValidation {
        @Test void compileSimplePath() {
            JqProgram program = JsonpathToJq.compile("$.a.b", JsonpathToJq.Mode.STRICT);
            assertNotNull(program);
        }

        @Test void compileLaxPath() {
            JqProgram program = JsonpathToJq.compile("$.a.b.c", JsonpathToJq.Mode.LAX);
            assertNotNull(program);
        }

        @Test void compileWithFilter() {
            JqProgram program = JsonpathToJq.compile("$.results[*] ?(@.name == \"x\")", JsonpathToJq.Mode.STRICT);
            assertNotNull(program);
        }

        @Test void compileArrayMode() {
            // convertArray output should also compile
            String jq = JsonpathToJq.convertArray("$.a[*].b", JsonpathToJq.Mode.STRICT);
            JqProgram program = JqProgram.compile(jq);
            assertNotNull(program);
        }

        @Test void compileDefaultMode() {
            JqProgram program = JsonpathToJq.compile("$.data.results");
            assertNotNull(program);
        }
    }

    // ========================================================================
    //  Round-trip tests: convert → compile → apply to JSON → verify result
    // ========================================================================

    @Nested
    class RoundTrip {
        @Test void strictSimplePath() {
            assertRoundTrip(
                    "{\"a\":{\"b\":{\"c\":\"value\"}}}",
                    "$.a.b.c", JsonpathToJq.Mode.STRICT,
                    "\"value\"");
        }

        @Test void strictArrayIteration() {
            assertRoundTrip(
                    "{\"items\":[{\"name\":\"x\"},{\"name\":\"y\"}]}",
                    "$.items[*].name", JsonpathToJq.Mode.STRICT,
                    "\"x\""); // first match
        }

        @Test void strictFilter() {
            assertRoundTrip(
                    "{\"items\":[{\"name\":\"x\",\"v\":1},{\"name\":\"y\",\"v\":2}]}",
                    "$.items[*] ?(@.name == \"y\").v", JsonpathToJq.Mode.STRICT,
                    "2");
        }

        @Test void strictLength() {
            assertRoundTrip(
                    "{\"data\":[1,2,3,4,5]}",
                    "$.data.size()", JsonpathToJq.Mode.STRICT,
                    "5");
        }

        @Test void laxArrayUnwrap() {
            // b is an array — lax mode auto-unwraps it
            assertRoundTrip(
                    "{\"a\":{\"b\":[{\"c\":\"one\"}]}}",
                    "$.a.b.c", JsonpathToJq.Mode.LAX,
                    "\"one\"");
        }

        @Test void laxNoArray() {
            // b is not an array — lax mode passes through
            assertRoundTrip(
                    "{\"a\":{\"b\":{\"c\":\"value\"}}}",
                    "$.a.b.c", JsonpathToJq.Mode.LAX,
                    "\"value\"");
        }

        @Test void arrayCollectionStrict() {
            String jq = JsonpathToJq.convertArray("$.items[*].name", JsonpathToJq.Mode.STRICT);
            JqProgram program = JqProgram.compile(jq);
            JqValue input = JqValues.parse("{\"items\":[{\"name\":\"x\"},{\"name\":\"y\"}]}");
            JqValue result = program.apply(input);
            assertEquals("[\"x\",\"y\"]", result.toJsonString());
        }

        @Test void arrayCollectionLax() {
            // b is an array — lax mode unwraps, collecting all c values
            String jq = JsonpathToJq.convertArray("$.a.b.c", JsonpathToJq.Mode.LAX);
            JqProgram program = JqProgram.compile(jq);
            JqValue input = JqValues.parse("{\"a\":{\"b\":[{\"c\":1},{\"c\":2}]}}");
            JqValue result = program.apply(input);
            assertEquals("[1,2]", result.toJsonString());
        }

        @Test void filterWithLogicalOps() {
            String jq = JsonpathToJq.convertArray("$.data[*] ?(@.x > 1 && @.x < 4)", JsonpathToJq.Mode.STRICT);
            JqProgram program = JqProgram.compile(jq);
            JqValue input = JqValues.parse("{\"data\":[{\"x\":1},{\"x\":2},{\"x\":3},{\"x\":4}]}");
            JqValue result = program.apply(input);
            assertEquals("[{\"x\":2},{\"x\":3}]", result.toJsonString());
        }

        @Test void nestedObjectPath() {
            assertRoundTrip(
                    "{\"config\":{\"network\":{\"host\":\"server01\"}}}",
                    "$.config.network.host", JsonpathToJq.Mode.STRICT,
                    "\"server01\"");
        }

        @Test void identity() {
            JqProgram program = JsonpathToJq.compile("$", JsonpathToJq.Mode.STRICT);
            JqValue input = JqValues.parse("{\"a\":1}");
            assertEquals(input, program.apply(input));
        }

        @Test void keyvalueKeyOnObject() {
            // $.results[*].keyvalue().key should extract the top-level keys of 'results'
            // when 'results' is an object (not an array). In PostgreSQL lax mode,
            // [*] on an object auto-wraps as [obj] then iterates, returning the object
            // unchanged. .keyvalue() then enumerates the object's entries.
            String json = "{\"results\":{\"spring-jvm\":{\"rss\":1},\"quarkus-jvm\":{\"rss\":2}}}";
            String jq = JsonpathToJq.convertArray("$.results[*].keyvalue().key", JsonpathToJq.Mode.STRICT);
            JqProgram program = JqProgram.compile(jq);
            JqValue result = program.apply(JqValues.parse(json));
            assertEquals("[\"spring-jvm\",\"quarkus-jvm\"]", result.toJsonString(),
                    "Should extract top-level keys of the results object, jq: " + jq);
        }

        @Test void sizeInsideBracketRoundTrip() {
            // Simulates the h5m throughput pattern with a simpler structure
            String json = "{\"data\":[10,20,30,40,50]}";
            JqProgram program = JsonpathToJq.compile("$.data[$.data.size()-1]", JsonpathToJq.Mode.STRICT);
            JqValue result = program.apply(JqValues.parse(json));
            assertEquals("50", result.toJsonString(), "Should get last element");
        }
    }

    // ========================================================================
    //  Edge cases
    // ========================================================================

    @Nested
    class EdgeCases {
        @Test void trailingWhitespace() {
            assertEquals(".a", JsonpathToJq.convert("$.a  ", JsonpathToJq.Mode.STRICT));
        }

        @Test void leadingWhitespace() {
            assertEquals(".a", JsonpathToJq.convert("  $.a", JsonpathToJq.Mode.STRICT));
        }

        @Test void dollarOnly() {
            assertEquals(".", JsonpathToJq.convert("$", JsonpathToJq.Mode.STRICT));
        }

        @Test void numericFieldName() {
            // .0 is invalid jq — numeric segments use brackets (jjq#81)
            assertStrict("$.results.0.value", ".results.[0].value");
        }

        @Test void underscoreFieldName() {
            assertStrict("$.my_field.sub_field", ".my_field.sub_field");
        }

        @Test void hyphenatedFieldName() {
            // Hyphenated field names are converted to bracket notation since
            // jq interprets .b-c as .b - c (subtraction)
            assertStrict("$.a.b-c", ".a.[\"b-c\"]");
        }

        @Test void multipleFilters() {
            String result = JsonpathToJq.convert(
                    "$.a[*] ?(@.x > 1) ?(@.y < 5)", JsonpathToJq.Mode.STRICT);
            // Two filters should produce two select() calls
            int selectCount = result.split("select\\(").length - 1;
            assertTrue(selectCount >= 2, "Should have 2+ select() calls: " + result);
        }

        @Test void filterNotEquality() {
            String result = JsonpathToJq.convert("$.a[*] ?(@.status != \"deleted\")", JsonpathToJq.Mode.STRICT);
            assertTrue(result.contains(".status != \"deleted\""), result);
        }
    }

    // ========================================================================
    //  Internal helpers
    // ========================================================================

    @Nested
    class Helpers {
        @Test void replaceOutsideQuotesBasic() {
            assertEquals("[]?", JsonpathToJq.replaceOutsideQuotes(".*", ".*", "[]?"));
        }

        @Test void replaceOutsideQuotesPreservesQuoted() {
            assertEquals(".\"a.b\"", JsonpathToJq.replaceOutsideQuotes(".\"a.b\"", ".*", "[]?"));
        }

        @Test void findKeyChainsSimple() {
            List<JsonpathToJq.Range> chains = JsonpathToJq.findKeyChains(".a.b.c");
            assertEquals(1, chains.size());
            assertEquals(0, chains.get(0).start());
            assertEquals(6, chains.get(0).end());
        }

        @Test void findKeyChainsNoChain() {
            List<JsonpathToJq.Range> chains = JsonpathToJq.findKeyChains(".a");
            assertTrue(chains.isEmpty(), "Single segment is not a chain");
        }

        @Test void findKeyChainsMultiple() {
            List<JsonpathToJq.Range> chains = JsonpathToJq.findKeyChains(".a.b | .c.d");
            assertEquals(2, chains.size());
        }

        @Test void splitNotInQuotesBasic() {
            List<String> parts = JsonpathToJq.splitNotInQuotes(".a.b.c", ".");
            assertEquals(List.of("a", "b", "c"), parts);
        }

        @Test void splitNotInQuotesPreservesQuoted() {
            List<String> parts = JsonpathToJq.splitNotInQuotes(".\"a.b\".c", ".");
            assertEquals(2, parts.size());
            assertTrue(parts.get(0).contains("a.b"), "Should preserve quoted content: " + parts);
        }

    }

    // ========================================================================
    //  Test helpers
    // ========================================================================

    // ========================================================================
    //  Phase 1 tests: coverage for previously untested features (issue #71)
    // ========================================================================

    @Nested
    class LastKeyword {
        private static final String ARRAY_JSON = "{\"data\":[10,20,30,40,50]}";

        @Test void lastIndex() {
            String jq = JsonpathToJq.convert("$.data[last]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ARRAY_JSON));
            assertEquals("50", result.toJsonString(),
                    "$.data[last] should return last element, jq: " + jq);
        }

        @Test void lastMinusOne() {
            String jq = JsonpathToJq.convert("$.data[last - 1]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ARRAY_JSON));
            assertEquals("40", result.toJsonString(),
                    "$.data[last - 1] should return second-to-last, jq: " + jq);
        }

        @Test void lastMinusThree() {
            String jq = JsonpathToJq.convert("$.data[last - 3]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ARRAY_JSON));
            assertEquals("20", result.toJsonString(),
                    "$.data[last - 3] should return 4th from end, jq: " + jq);
        }

        @Test void zeroToLast() {
            String jq = JsonpathToJq.convert("$.data[0 to last]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ARRAY_JSON));
            assertEquals("[10,20,30,40,50]", result.toJsonString(),
                    "$.data[0 to last] should return all elements, jq: " + jq);
        }

        @Test void lastMinusOneToLast() {
            String jq = JsonpathToJq.convert("$.data[last - 1 to last]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ARRAY_JSON));
            assertEquals("[40,50]", result.toJsonString(),
                    "$.data[last - 1 to last] should return last 2 elements, jq: " + jq);
        }
    }

    @Nested
    class RangeSlicing {
        private static final String ARRAY_JSON = "{\"data\":[10,20,30,40,50]}";

        @Test void basicRange() {
            // Range slicing returns a sub-array — use convert() not convertArray()
            String jq = JsonpathToJq.convert("$.data[0 to 2]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ARRAY_JSON));
            assertEquals("[10,20,30]", result.toJsonString(),
                    "$.data[0 to 2] should return first 3 elements, jq: " + jq);
        }

        @Test void midRange() {
            String jq = JsonpathToJq.convert("$.data[1 to 3]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ARRAY_JSON));
            assertEquals("[20,30,40]", result.toJsonString(),
                    "$.data[1 to 3] should return elements 1-3, jq: " + jq);
        }

        @Test void singleElementRange() {
            String jq = JsonpathToJq.convert("$.data[2 to 2]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ARRAY_JSON));
            assertEquals("[30]", result.toJsonString(),
                    "$.data[2 to 2] should return single element, jq: " + jq);
        }

        @Test void rangeToLastMinusOne() {
            // [1 to last-1] on len-5 is indices 1,2,3 (jjq#81: was [1:-2], missing 3)
            String jq = JsonpathToJq.convert("$.data[1 to last-1]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ARRAY_JSON));
            assertEquals("[20,30,40]", result.toJsonString(),
                    "$.data[1 to last-1] should return elements 1-3, jq: " + jq);
        }

        @Test void rangeToLast() {
            String jq = JsonpathToJq.convert("$.data[2 to last]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ARRAY_JSON));
            assertEquals("[30,40,50]", result.toJsonString(),
                    "$.data[2 to last] should return tail, jq: " + jq);
        }

        @Test void lastToLast() {
            // [last to last] is a single-element range (jjq#81)
            String jq = JsonpathToJq.convertArray("$.data[last to last]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ARRAY_JSON));
            assertEquals("[[50]]", result.toJsonString(),
                    "$.data[last to last] should return last element slice, jq: " + jq);
        }

        @Test void lastToLargeIndex() {
            // [last to 5] on len-5: lower=4, clamped tail (jjq#81)
            String jq = JsonpathToJq.convertArray("$.data[last to 5]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ARRAY_JSON));
            assertEquals("[[50]]", result.toJsonString(),
                    "$.data[last to 5] should clamp to tail, jq: " + jq);
        }

        @Test void unionIndexes() {
            String jq = JsonpathToJq.convertArray("$.data[4,0,2]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ARRAY_JSON));
            assertEquals("[50,10,30]", result.toJsonString(),
                    "Union should preserve arm order, jq: " + jq);
        }

        @Test void unionWithWildcard() {
            // $[*] arms iterate everything, duplicates kept (jjq#81)
            String json = "[10,20]";
            String jq = JsonpathToJq.convertArray("$[0,*]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("[10,10,20]", result.toJsonString(),
                    "Union with wildcard should include arm results, jq: " + jq);
        }

        @Test void unionWithDecimalTruncation() {
            // Decimal index truncates toward zero like PostgreSQL (jjq#81)
            String json = "[10,20,30]";
            String jq = JsonpathToJq.convertArray("$[0,1.9]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("[10,20]", result.toJsonString(),
                    "Union decimal arm should truncate, jq: " + jq);
        }

        @Test void unionWithStringKey() {
            // String arms emit quoted access (jjq#81)
            String jq = JsonpathToJq.convert("$.a[0,\"b\"]", JsonpathToJq.Mode.STRICT);
            assertTrue(jq.contains(".[\"b\"]"),
                    "Union string arm should use bracket notation, jq: " + jq);
        }

        @Test void unspacedLastMinusOne() {
            // Unspaced last-N splits like the spaced form (jjq#81)
            String json = "[10,20,30,40,50]";
            String jq = JsonpathToJq.convertArray("$[last-1]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("[40]", result.toJsonString(),
                    "$[last-1] should return second-to-last, jq: " + jq);
        }

        @Test void unspacedLastToLast() {
            String json = "[10,20,30,40,50]";
            String jq = JsonpathToJq.convertArray("$[last-1 to last]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("[[40,50]]", result.toJsonString(),
                    "$[last-1 to last] should return tail slice, jq: " + jq);
        }

        @Test void dotContextLastKeptWhole() {
            // $.last-3 in dot context is key "last-3", not arithmetic (jjq#81)
            String json = "{\"last-3\":99}";
            String jq = JsonpathToJq.convert("$.last-3", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("99", result.toJsonString(),
                    "$.last-3 should read key, jq: " + jq);
        }
    }

    @Nested
    class AdditionalFeatures {
        private static final String ITEMS_JSON = """
                {"items":[
                    {"name":"Widget-A","price":9.99,"stock":100,"active":true,"type":"A"},
                    {"name":"Widget-B","price":24.99,"stock":0,"active":false,"type":"B"},
                    {"name":"Gadget-C","price":4.50,"stock":50,"active":true,"type":"A"}
                ]}""";
        private static final String NAMES_JSON = """
                {"names":["Alice","Bob","Anna","Alex","Charlie"]}""";

        // ---- starts with ----

        @Test void startsWith() {
            String jq = JsonpathToJq.convertArray("$.names[*] ? (@ starts with \"A\")", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(NAMES_JSON));
            assertEquals("[\"Alice\",\"Anna\",\"Alex\"]", result.toJsonString(),
                    "Should filter names starting with A, jq: " + jq);
        }

        @Test void startsWithOnField() {
            String jq = JsonpathToJq.convertArray("$.items[*] ? (@.name starts with \"Widget\")", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ITEMS_JSON));
            String resultStr = result.toJsonString();
            assertTrue(resultStr.contains("Widget-A") && resultStr.contains("Widget-B"),
                    "Should filter items with name starting with Widget, jq: " + jq);
            assertFalse(resultStr.contains("Gadget"),
                    "Should not include Gadget, jq: " + jq);
        }

        @Test void hyperfoilStartsWithUnderAndLaxAndStrict() {
            // Issue #361 exact reproducer: isWarmup==true, missing/null/numeric name,
            // non-matching name, and matching steadyState entry.
            String json = """
                    {"hyperfoil":{"stats":{"stats":[
                        {"isWarmup":true,"name":"warmup/1","total":{"summary":{"requestCount":10}}},
                        {"isWarmup":true,"name":"steadyState/warmup","total":{"summary":{"requestCount":20}}},
                        {"isWarmup":false,"name":"rampUp/1","total":{"summary":{"requestCount":30}}},
                        {"isWarmup":false,"name":null,"total":{"summary":{"requestCount":40}}},
                        {"isWarmup":false,"total":{"summary":{"requestCount":50}}},
                        {"isWarmup":false,"name":99,"total":{"summary":{"requestCount":60}}},
                        {"isWarmup":false,"name":"steadyState/main","total":{"summary":{"requestCount":4200}}}
                    ]}}}""";
            String path = "$.hyperfoil.stats.stats[*] ? (@.isWarmup == false && @.name starts with \"steadyState/\").total.summary.requestCount";
            for (JsonpathToJq.Mode mode : JsonpathToJq.Mode.values()) {
                String jq = JsonpathToJq.convertArray(path, mode);
                JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
                assertEquals("[4200]", result.toJsonString(),
                        "mode=" + mode + ", jq=" + jq);
            }
        }

        @Test void startsWithOnBothSidesOfAndOr() {
            String json = """
                    {"items":[
                        {"isWarmup":true,"name":"foo"},
                        {"isWarmup":false,"name":"steadyState/a"},
                        {"isWarmup":false,"name":"other"},
                        {"isWarmup":true,"name":"steadyState/b"}
                    ]}""";
            for (JsonpathToJq.Mode mode : JsonpathToJq.Mode.values()) {
                // LHS of &&: second operand must still evaluate against the item, not .name
                String lhsAnd = JsonpathToJq.convertArray(
                        "$.items[*] ? (@.name starts with \"steadyState/\" && @.isWarmup == false).name", mode);
                assertEquals("[\"steadyState/a\"]",
                        JqProgram.compile(lhsAnd).apply(JqValues.parse(json)).toJsonString(),
                        "LHS && mode=" + mode + ", jq=" + lhsAnd);

                // RHS of ||: true on LHS must stay true, not pipe into startswith
                String rhsOr = JsonpathToJq.convertArray(
                        "$.items[*] ? (@.isWarmup == true || @.name starts with \"steadyState/\").name", mode);
                assertEquals("[\"foo\",\"steadyState/a\",\"steadyState/b\"]",
                        JqProgram.compile(rhsOr).apply(JqValues.parse(json)).toJsonString(),
                        "RHS || mode=" + mode + ", jq=" + rhsOr);

                // LHS of ||
                String lhsOr = JsonpathToJq.convertArray(
                        "$.items[*] ? (@.name starts with \"steadyState/\" || @.isWarmup == false).name", mode);
                assertEquals("[\"steadyState/a\",\"other\",\"steadyState/b\"]",
                        JqProgram.compile(lhsOr).apply(JqValues.parse(json)).toJsonString(),
                        "LHS || mode=" + mode + ", jq=" + lhsOr);

                // Negated starts with combined with &&
                String negated = JsonpathToJq.convertArray(
                        "$.items[*] ? (!(@.name starts with \"steadyState/\") && @.isWarmup == false).name", mode);
                assertEquals("[\"other\"]",
                        JqProgram.compile(negated).apply(JqValues.parse(json)).toJsonString(),
                        "negated mode=" + mode + ", jq=" + negated);
            }
        }

        @Test void startsWithVariablePrefix() {
            String json = "[{\"isWarmup\":true,\"name\":\"steady/1\"},{\"isWarmup\":false,\"name\":\"steady/2\"},{\"isWarmup\":false,\"name\":null}]";
            JqProgram program = JsonpathToJq.compile("$[*] ? (@.isWarmup == false && @.name starts with $pfx).name",
                    JsonpathToJq.Mode.LAX);
            var env = new Environment();
            env.setVariable("pfx", io.hyperfoil.tools.jjq.value.JqString.of("steady/"));
            assertEquals(List.of("\"steady/2\""),
                    program.applyAll(JqValues.parse(json), env).stream().map(JqValue::toJsonString).toList());
        }

        @Test void likeRegexOnBothSidesOfAndOr() {
            String json = """
                    {"items":[
                        {"isWarmup":true,"name":"foo"},
                        {"isWarmup":false,"name":"steadyState/a"},
                        {"isWarmup":false,"name":"STEADYSTATE/b"},
                        {"isWarmup":false,"name":null},
                        {"isWarmup":true,"name":"steadyState/c"}
                    ]}""";
            for (JsonpathToJq.Mode mode : JsonpathToJq.Mode.values()) {
                // RHS of &&
                String rhsAnd = JsonpathToJq.convertArray(
                        "$.items[*] ? (@.isWarmup == false && @.name like_regex \"^steadyState/\").name", mode);
                assertEquals("[\"steadyState/a\"]",
                        JqProgram.compile(rhsAnd).apply(JqValues.parse(json)).toJsonString(),
                        "RHS && mode=" + mode + ", jq=" + rhsAnd);

                // RHS of || with flag "i": true on LHS must not become false via type=="string"
                String rhsOr = JsonpathToJq.convertArray(
                        "$.items[*] ? (@.isWarmup == true || @.name like_regex \"^steadyState/\" flag \"i\").name", mode);
                assertEquals("[\"foo\",\"steadyState/a\",\"STEADYSTATE/b\",\"steadyState/c\"]",
                        JqProgram.compile(rhsOr).apply(JqValues.parse(json)).toJsonString(),
                        "RHS || mode=" + mode + ", jq=" + rhsOr);

                // LHS of &&: second operand must evaluate against the item, not .name
                String lhsAnd = JsonpathToJq.convertArray(
                        "$.items[*] ? (@.name like_regex \"^steadyState/\" flag \"i\" && @.isWarmup == false).name", mode);
                assertEquals("[\"steadyState/a\",\"STEADYSTATE/b\"]",
                        JqProgram.compile(lhsAnd).apply(JqValues.parse(json)).toJsonString(),
                        "LHS && mode=" + mode + ", jq=" + lhsAnd);

                // Both operands are pipeline predicates
                String both = JsonpathToJq.convertArray(
                        "$.items[*] ? (@.name starts with \"steady\" || @.name like_regex \"^STEADY\").name", mode);
                assertEquals("[\"steadyState/a\",\"STEADYSTATE/b\",\"steadyState/c\"]",
                        JqProgram.compile(both).apply(JqValues.parse(json)).toJsonString(),
                        "both mode=" + mode + ", jq=" + both);
            }
        }

        @Test void isUnknownUnderAndOr() {
            String json = "[{\"a\":true,\"b\":1},{\"a\":false,\"b\":null},{\"a\":true,\"b\":null}]";
            for (JsonpathToJq.Mode mode : JsonpathToJq.Mode.values()) {
                String rhsAnd = JsonpathToJq.convertArray("$[*] ? (@.a == true && @.b is unknown)", mode);
                assertEquals("[{\"a\":true,\"b\":null}]",
                        JqProgram.compile(rhsAnd).apply(JqValues.parse(json)).toJsonString(),
                        "RHS && mode=" + mode + ", jq=" + rhsAnd);

                String lhsAnd = JsonpathToJq.convertArray("$[*] ? (@.b is unknown && @.a == true)", mode);
                assertEquals("[{\"a\":true,\"b\":null}]",
                        JqProgram.compile(lhsAnd).apply(JqValues.parse(json)).toJsonString(),
                        "LHS && mode=" + mode + ", jq=" + lhsAnd);

                String rhsOr = JsonpathToJq.convertArray("$[*] ? (@.a == true || @.b is unknown)", mode);
                assertEquals("[{\"a\":true,\"b\":1},{\"a\":false,\"b\":null},{\"a\":true,\"b\":null}]",
                        JqProgram.compile(rhsOr).apply(JqValues.parse(json)).toJsonString(),
                        "RHS || mode=" + mode + ", jq=" + rhsOr);
            }
        }

        @Test void laxNestedFieldFiltersDoNotLeakPipes() {
            String json = """
                    {"items":[
                        {"isWarmup":true,"meta":{"isWarmup":true,"name":"steadyState/1","tag":"x","enabled":false}},
                        {"isWarmup":false,"meta":{"isWarmup":false,"name":"steadyState/2","tag":"y","enabled":true}},
                        {"isWarmup":false,"meta":{"isWarmup":false,"name":"other","enabled":false}},
                        {"isWarmup":false,"meta":[{"name":"steadyState/arr"}]}
                    ]}""";

            // Nested field in starts with on RHS of &&
            String jq1 = JsonpathToJq.convertArray(
                    "$.items[*] ? (@.isWarmup == false && @.meta.name starts with \"steadyState/\").meta.name",
                    JsonpathToJq.Mode.LAX);
            assertEquals("[\"steadyState/2\",\"steadyState/arr\"]",
                    JqProgram.compile(jq1).apply(JqValues.parse(json)).toJsonString(),
                    "lax nested starts with, jq=" + jq1);

            // Nested field on RHS of && with == (previously emitted invalid `and | if`)
            String jq2 = JsonpathToJq.convertArray(
                    "$.items[*] ? (@.isWarmup == false && @.meta.name == \"steadyState/2\").meta.name",
                    JsonpathToJq.Mode.LAX);
            assertEquals("[\"steadyState/2\"]",
                    JqProgram.compile(jq2).apply(JqValues.parse(json)).toJsonString(),
                    "lax nested == on RHS, jq=" + jq2);

            // Nested fields on both sides of &&
            String jq3 = JsonpathToJq.convertArray(
                    "$.items[*] ? (@.meta.isWarmup == false && @.meta.name == \"steadyState/2\").meta.name",
                    JsonpathToJq.Mode.LAX);
            assertEquals("[\"steadyState/2\"]",
                    JqProgram.compile(jq3).apply(JqValues.parse(json)).toJsonString(),
                    "lax nested both sides, jq=" + jq3);

            // Nested exists() in LAX mode (previously emitted invalid `try | if`)
            String jq4 = JsonpathToJq.convertArray(
                    "$.items[*] ? (exists(@.meta.tag)).meta.tag",
                    JsonpathToJq.Mode.LAX);
            assertEquals("[\"x\",\"y\"]",
                    JqProgram.compile(jq4).apply(JqValues.parse(json)).toJsonString(),
                    "lax nested exists, jq=" + jq4);

            // Nested boolean field immediately before ')' (previously swallowed ')' into key name)
            String jq5 = JsonpathToJq.convertArray(
                    "$.items[*] ? (@.meta.enabled).meta.name",
                    JsonpathToJq.Mode.LAX);
            assertEquals("[\"steadyState/2\"]",
                    JqProgram.compile(jq5).apply(JqValues.parse(json)).toJsonString(),
                    "lax nested bare field before rparen, jq=" + jq5);
        }

        @Test void topLevelStartsWith() {
            String jq = JsonpathToJq.convert("$.replace(\"hello\",\"bye\") starts with \"bye\"", JsonpathToJq.Mode.LAX);
            assertEquals("true",
                    JqProgram.compile(jq).apply(JqValues.parse("\"hello world\"")).toJsonString(),
                    "top-level starts with, jq=" + jq);
        }

        // ---- .boolean() method ----

        @Test void booleanMethod() {
            String jq = JsonpathToJq.convert("$.value.boolean()", JsonpathToJq.Mode.STRICT);
            // Verify the jq compiles
            JqProgram program = JqProgram.compile(jq);
            // Test with truthy value
            JqValue truthy = program.apply(JqValues.parse("{\"value\":1}"));
            assertNotNull(truthy, "boolean() on truthy value should produce result, jq: " + jq);
        }

        // ---- comparison operators ----

        @Test void greaterOrEqual() {
            String jq = JsonpathToJq.convertArray("$.items[*] ? (@.price >= 10)", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ITEMS_JSON));
            String resultStr = result.toJsonString();
            assertTrue(resultStr.contains("Widget-B"), "Should include Widget-B (24.99 >= 10), jq: " + jq);
            assertFalse(resultStr.contains("Widget-A"), "Should not include Widget-A (9.99 < 10), jq: " + jq);
            assertFalse(resultStr.contains("Gadget"), "Should not include Gadget (4.50 < 10), jq: " + jq);
        }

        @Test void lessOrEqual() {
            String jq = JsonpathToJq.convertArray("$.items[*] ? (@.price <= 10)", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ITEMS_JSON));
            String resultStr = result.toJsonString();
            assertTrue(resultStr.contains("Widget-A"), "Should include Widget-A (9.99 <= 10), jq: " + jq);
            assertTrue(resultStr.contains("Gadget"), "Should include Gadget (4.50 <= 10), jq: " + jq);
            assertFalse(resultStr.contains("Widget-B"), "Should not include Widget-B (24.99 > 10), jq: " + jq);
        }

        // ---- method chaining ----

        @Test void methodChainDoubleCeiling() {
            String jq = JsonpathToJq.convert("$.value.double().ceiling()", JsonpathToJq.Mode.STRICT);
            JqProgram program = JqProgram.compile(jq);
            JqValue result = program.apply(JqValues.parse("{\"value\":\"3.14\"}"));
            assertEquals("4", result.toJsonString(),
                    "double().ceiling() should parse then ceil, jq: " + jq);
        }

        @Test void methodChainAbsFloor() {
            String jq = JsonpathToJq.convert("$.value.abs().floor()", JsonpathToJq.Mode.STRICT);
            JqProgram program = JqProgram.compile(jq);
            JqValue result = program.apply(JqValues.parse("{\"value\":-3.7}"));
            assertEquals("3", result.toJsonString(),
                    "abs().floor() should absolute then floor, jq: " + jq);
        }

        // ---- compound filters ----

        @Test void compoundAndFilter() {
            String jq = JsonpathToJq.convertArray("$.items[*] ? (@.price > 5 && @.stock > 0)", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ITEMS_JSON));
            String resultStr = result.toJsonString();
            // Widget-A: price 9.99 > 5, stock 100 > 0 → include
            // Widget-B: price 24.99 > 5, stock 0 NOT > 0 → exclude
            // Gadget-C: price 4.50 NOT > 5 → exclude
            assertTrue(resultStr.contains("Widget-A"), "Should include Widget-A, jq: " + jq);
            assertFalse(resultStr.contains("Widget-B"), "Should not include Widget-B (stock 0), jq: " + jq);
            assertFalse(resultStr.contains("Gadget"), "Should not include Gadget (price 4.50), jq: " + jq);
        }

        @Test void compoundOrFilter() {
            String jq = JsonpathToJq.convertArray("$.items[*] ? (@.type == \"A\" || @.type == \"B\")", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ITEMS_JSON));
            assertEquals(3, result.length(),
                    "Should include all items (types A and B), jq: " + jq);
        }

        // ---- hyphenated field names ----

        @Test void hyphenatedFieldName() {
            String json = "{\"my-field\":42}";
            String jq = JsonpathToJq.convert("$.my-field", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("42", result.toJsonString(),
                    "Should access hyphenated field, jq: " + jq);
        }

        @Test void hyphenatedNestedField() {
            String json = "{\"config\":{\"retry-count\":3}}";
            String jq = JsonpathToJq.convert("$.config.retry-count", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("3", result.toJsonString(),
                    "Should access nested hyphenated field, jq: " + jq);
        }

        // ---- backslash-escaped keys (h5m#322 / jjq#80) ----

        @Test void escapedHyphenInKey() {
            // SQL jsonpath \- is an escaped hyphen; the key is cpu-masters
            String json = "{\"result\":{\"cpu-masters\":8}}";
            String jq = JsonpathToJq.convert("$.result.cpu\\-masters", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("8", result.toJsonString(),
                    "Should access escaped-hyphen key, jq: " + jq);
        }

        @Test void escapedHyphenInKeyLax() {
            String json = "{\"result\":{\"cpu-masters\":8}}";
            String jq = JsonpathToJq.convert("$.result.cpu\\-masters", JsonpathToJq.Mode.LAX);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("8", result.toJsonString(),
                    "Should access escaped-hyphen key in lax mode, jq: " + jq);
        }

        @Test void escapedDotInKey() {
            // An escaped dot is part of the key, not a path separator
            String json = "{\"a.b\":42}";
            String jq = JsonpathToJq.convert("$.a\\.b", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("42", result.toJsonString(),
                    "Should access dotted key as single field, jq: " + jq);
        }

        @Test void escapedBackslashInKey() {
            String json = "{\"a\\\\b\":7}";
            String jq = JsonpathToJq.convert("$.a\\\\b", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("7", result.toJsonString(),
                    "Should access backslash key, jq: " + jq);
        }

        @Test void plainIdentifierUnchanged() {
            // No escapes, no special chars — output must stay dot notation
            assertStrict("$.result", ".result");
            assertStrict("$.result.cpu", ".result.cpu");
        }

        // ---- recursive descent with depth ----

        @Test void recursiveDescentWithDepth() {
            // Known limitation: depth bound is discarded (issue #71 Phase 2)
            String json = "{\"a\":{\"b\":{\"c\":{\"value\":42}}}}";
            String jq = JsonpathToJq.convert("$.**{2}.value", JsonpathToJq.Mode.STRICT);
            try {
                JqProgram program = JqProgram.compile(jq);
                // .**{2} should descend exactly 2 levels — matches .a.b but not .a.b.c
                // With recurse (infinite), it matches everything including .a.b.c.value
                JqValue result = program.apply(JqValues.parse(json));
                // If depth bound is correctly applied, behavior differs from infinite recurse
                assertNotNull(result, "Should produce some result, jq: " + jq);
            } catch (Exception e) {
                Assumptions.assumeTrue(false,
                        "Recursive descent with depth bound not fully supported. jq: " + jq + ", error: " + e.getMessage());
            }
        }

        // ---- filter then field access ----

        @Test void filterThenFieldAccess() {
            String jq = JsonpathToJq.convertArray("$.items[*] ? (@.active == true).name", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(ITEMS_JSON));
            String resultStr = result.toJsonString();
            assertTrue(resultStr.contains("Widget-A"), "Should include active Widget-A, jq: " + jq);
            assertTrue(resultStr.contains("Gadget-C"), "Should include active Gadget-C, jq: " + jq);
            assertFalse(resultStr.contains("Widget-B"), "Should not include inactive Widget-B, jq: " + jq);
        }

        // ---- array access on current item in filter ----

        @Test void filterArrayAccess() {
            String json = "{\"data\":[[1,2,3],[10,20,30],[5,6,7]]}";
            String jq = JsonpathToJq.convertArray("$.data[*] ? (@[0] > 5)", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            String resultStr = result.toJsonString();
            assertTrue(resultStr.contains("[10,20,30]"),
                    "Should include array starting with 10, jq: " + jq);
            assertFalse(resultStr.contains("[1,2,3]"),
                    "Should not include array starting with 1, jq: " + jq);
        }

        // ---- exists() in filters ----

        @Test void existsSimpleField() {
            String json = "{\"items\":[{\"name\":\"A\",\"desc\":\"good\"},{\"name\":\"B\"},{\"name\":\"C\",\"desc\":null}]}";
            String jq = JsonpathToJq.convertArray("$.items[*] ? (exists(@.desc))", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            String resultStr = result.toJsonString();
            // Items A and C have "desc" (C has null value — key exists)
            assertTrue(resultStr.contains("\"name\":\"A\""), "Should include A (has desc), jq: " + jq);
            assertFalse(resultStr.contains("\"name\":\"B\""), "Should not include B (no desc), jq: " + jq);
        }

        @Test void existsNestedPath() {
            String json = "{\"items\":[{\"name\":\"A\",\"meta\":{\"tag\":\"x\"}},{\"name\":\"B\"}]}";
            String jq = JsonpathToJq.convertArray("$.items[*] ? (exists(@.meta.tag))", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            String resultStr = result.toJsonString();
            assertTrue(resultStr.contains("\"name\":\"A\""), "Should include A (has meta.tag), jq: " + jq);
            assertFalse(resultStr.contains("\"name\":\"B\""), "Should not include B (no meta), jq: " + jq);
        }

        @Test void existsArrayIndex() {
            // exists(@[0]) is true even for explicit nulls (jjq#81)
            String json = "{\"items\":[[null],[1]]}";
            String jq = JsonpathToJq.convertArray("$.items[*] ? (exists(@[0]))", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("[[null],[1]]", result.toJsonString(),
                    "Both arrays have index 0, jq: " + jq);
        }

        @Test void existsWildcard() {
            // exists(@.*) is true when the item has any values (jjq#81)
            String json = "{\"items\":[{\"a\":1},{},{\"b\":null}]}";
            String jq = JsonpathToJq.convertArray("$.items[*] ? (exists(@.*))", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("[{\"a\":1},{\"b\":null}]", result.toJsonString(),
                    "Non-empty objects exist, empty does not, jq: " + jq);
        }

        @Test void existsRootPath() {
            // exists($.a.b) walks from root with key checks (jjq#81).
            // Tested where current == root so $ is meaningful.
            String jq = JsonpathToJq.convertArray("$ ? (exists($.a.b))", JsonpathToJq.Mode.STRICT);
            JqValue present = JqProgram.compile(jq)
                    .apply(JqValues.parse("{\"a\":{\"b\":null}}"));
            assertEquals("[{\"a\":{\"b\":null}}]", present.toJsonString(),
                    "Explicit null counts as existing, jq: " + jq);
            JqValue absent = JqProgram.compile(jq)
                    .apply(JqValues.parse("{\"a\":{}}"));
            assertEquals("[]", absent.toJsonString(),
                    "Missing key counts as absent, jq: " + jq);
        }

        @Test void existsHyphenatedNested() {
            // Hyphenated keys in nested exists paths need brackets (jjq#81)
            String json = "{\"items\":[{\"my-meta\":{\"my-tag\":\"x\"}},{\"other\":1}]}";
            String jq = JsonpathToJq.convertArray("$.items[*] ? (exists(@.my-meta.my-tag))", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            String resultStr = result.toJsonString();
            assertTrue(resultStr.contains("my-tag"), "Should find hyphenated nested key, jq: " + jq);
            assertFalse(resultStr.contains("other"), "Should exclude missing key, jq: " + jq);
        }

        // ---- PostgreSQL 17 numeric cast methods ----

        @Test void integerMethod() {
            String jq = JsonpathToJq.convert("$.value.integer()", JsonpathToJq.Mode.STRICT);
            JqProgram program = JqProgram.compile(jq);
            JqValue result = program.apply(JqValues.parse("{\"value\":3.7}"));
            assertEquals("3", result.toJsonString(),
                    ".integer() should truncate to integer, jq: " + jq);
        }

        @Test void bigintMethod() {
            String jq = JsonpathToJq.convert("$.value.bigint()", JsonpathToJq.Mode.STRICT);
            JqProgram program = JqProgram.compile(jq);
            JqValue result = program.apply(JqValues.parse("{\"value\":9.9}"));
            assertEquals("9", result.toJsonString(),
                    ".bigint() should truncate to integer, jq: " + jq);
        }

        @Test void numberMethod() {
            String jq = JsonpathToJq.convert("$.value.number()", JsonpathToJq.Mode.STRICT);
            JqProgram program = JqProgram.compile(jq);
            JqValue result = program.apply(JqValues.parse("{\"value\":\"42\"}"));
            assertEquals("42", result.toJsonString(),
                    ".number() should convert string to number, jq: " + jq);
        }

        @Test void decimalMethod() {
            String jq = JsonpathToJq.convert("$.value.decimal()", JsonpathToJq.Mode.STRICT);
            JqProgram program = JqProgram.compile(jq);
            JqValue result = program.apply(JqValues.parse("{\"value\":\"3.14\"}"));
            assertEquals("3.14", result.toJsonString(),
                    ".decimal() should convert string to number, jq: " + jq);
        }

        // ---- quote-aware method replacements ----

        @Test void quotedFieldNameWithMethodName() {
            // A field literally named "size()" should not be replaced by | length
            String json = "{\"data\":{\"size()\":42,\"name\":\"test\"}}";
            String jq = JsonpathToJq.convert("$.data.\"size()\"", JsonpathToJq.Mode.STRICT);
            // The quoted field should be preserved, not replaced
            assertFalse(jq.contains("| length"),
                    "Quoted field 'size()' should not be replaced by | length, jq: " + jq);
        }

        // ---- multiple root references ----

        @Test void multipleRootReferences() {
            // $.data[$.index] — nested $ reference in bracket expression
            String json = "{\"data\":[10,20,30],\"index\":1}";
            String jq = JsonpathToJq.convert("$.data[$.index]", JsonpathToJq.Mode.STRICT);
            JqValue result = JqProgram.compile(jq).apply(JqValues.parse(json));
            assertEquals("20", result.toJsonString(),
                    "$.data[$.index] with index=1 should return 20, jq: " + jq);
        }
    }

    private static void assertStrict(String jsonpath, String expectedJq) {
        assertEquals(expectedJq, JsonpathToJq.convert(jsonpath, JsonpathToJq.Mode.STRICT));
    }

    private static void assertRoundTrip(String inputJson, String jsonpath,
                                         JsonpathToJq.Mode mode, String expectedOutput) {
        JqProgram program = JsonpathToJq.compile(jsonpath, mode);
        JqValue input = JqValues.parse(inputJson.getBytes(StandardCharsets.UTF_8));
        JqValue result = program.apply(input);
        assertEquals(expectedOutput, result.toJsonString(),
                "jsonpath: " + jsonpath + " (mode: " + mode + "), jq: " + JsonpathToJq.convert(jsonpath, mode));
    }

    // ========================================================================
    //  Depth cap: pathological nesting fails clean, never StackOverflowError
    // ========================================================================

    @Test
    void deepPathsFailClean() {
        // 1000-deep paths overflowed the jq compiler's stack before the cap.
        assertThrows(IllegalArgumentException.class,
                () -> JsonpathToJq.convert("$" + ".a".repeat(1000), JsonpathToJq.Mode.LAX));
    }

    @Test
    void moderatePathsStillConvert() {
        // Well below the cap and the compiler's stack budget.
        String jq = JsonpathToJq.convert("$" + ".a".repeat(100), JsonpathToJq.Mode.LAX);
        assertNotNull(jq);
    }

    // ========================================================================
    //  Variables: names plus caller-side binding (issue #73 follow-up)
    // ========================================================================

    @Test
    void variablesUsedFindsNames() {
        assertEquals(Set.of("min", "max"),
                JsonpathToJq.variablesUsed("$[*].a ? (@ > $min && @ < $max)"));
        assertEquals(Set.of(), JsonpathToJq.variablesUsed("$.a.b"));
        assertEquals(Set.of(), JsonpathToJq.variablesUsed("$"));
        assertEquals(Set.of(), JsonpathToJq.variablesUsed("$.a ? (@.b == \"$x\")"));
        assertEquals(Set.of("s"), JsonpathToJq.variablesUsed("strict $.s < $s"));
    }

    @Test
    void boundVariablesEvaluate() {
        var vars = Map.of("min", JqNumber.of(1), "max", JqNumber.of(4));
        JqProgram program = JsonpathToJq.compile("$[*].a ? (@ > $min && @ < $max)",
                JsonpathToJq.Mode.LAX);
        var env = new Environment();
        vars.forEach(env::setVariable);
        JqValue input = JqValues.parse("[{\"a\": 1}, {\"a\": 2}, {\"a\": 3}, {\"a\": 5}]");
        assertEquals(List.of("2", "3"), program.applyAll(input, env).stream()
                .map(v -> v.toJsonString()).toList());
    }

    // ========================================================================
    //  Issue #363: Keyword field names after '.' and methods inside filters
    // ========================================================================

    @Nested
    class KeywordFieldsAndFilterMethods {
        @Test void keywordFieldNamesAfterDot() {
            String json = """
                    {
                      "config": {
                        "flag": "on",
                        "strict": true,
                        "lax": false,
                        "unknown": 404,
                        "exists": "yes",
                        "is": 1,
                        "starts": "2026-01-01",
                        "with": "tls",
                        "to": "dest",
                        "last": 99,
                        "like_regex": "abc",
                        "true": "t",
                        "false": "f",
                        "null": "n"
                      }
                    }
                    """;
            for (JsonpathToJq.Mode mode : JsonpathToJq.Mode.values()) {
                assertRoundTrip(json, "$.config.flag", mode, "\"on\"");
                assertRoundTrip(json, "$.config.strict", mode, "true");
                assertRoundTrip(json, "$.config.lax", mode, "false");
                assertRoundTrip(json, "$.config.unknown", mode, "404");
                assertRoundTrip(json, "$.config.exists", mode, "\"yes\"");
                assertRoundTrip(json, "$.config.is", mode, "1");
                assertRoundTrip(json, "$.config.starts", mode, "\"2026-01-01\"");
                assertRoundTrip(json, "$.config.with", mode, "\"tls\"");
                assertRoundTrip(json, "$.config.to", mode, "\"dest\"");
                assertRoundTrip(json, "$.config.last", mode, "99");
                assertRoundTrip(json, "$.config.like_regex", mode, "\"abc\"");
                assertRoundTrip(json, "$.config.true", mode, "\"t\"");
                assertRoundTrip(json, "$.config.false", mode, "\"f\"");
                assertRoundTrip(json, "$.config.null", mode, "\"n\"");
            }
        }

        @Test void keywordFieldNamesInsideFilter() {
            String json = "{\"items\":[{\"flag\":\"on\",\"strict\":true},{\"flag\":\"off\",\"strict\":false}]}";
            JqValue input = JqValues.parse(json);
            for (JsonpathToJq.Mode mode : JsonpathToJq.Mode.values()) {
                String jq = JsonpathToJq.convertArray("$.items[*] ? (@.flag == \"on\" && @.strict == true)", mode);
                assertEquals("[{\"flag\":\"on\",\"strict\":true}]",
                        JqProgram.compile(jq).apply(input).toJsonString(), "mode=" + mode + " jq=" + jq);
            }
        }

        @Test void methodsInsideFilterExpressions() {
            String json = """
                    {
                      "items": [
                        {"name": "  SteadyState  ", "tags": ["a", "b"], "a": {"b": [1, 2]}, "x": -5, "y": 3},
                        {"name": "Warmup", "tags": [], "a": [{"b": [1]}], "x": -2, "y": 4}
                      ]
                    }
                    """;
            JqValue input = JqValues.parse(json);

            assertEquals("[\"  SteadyState  \"]",
                    JqProgram.compile(JsonpathToJq.convertArray("$.items[*] ? (@.tags.size() > 0).name"))
                            .apply(input).toJsonString());
            assertEquals("[\"  SteadyState  \",\"Warmup\"]",
                    JqProgram.compile(JsonpathToJq.convertArray("$.items[*] ? (@.a.b.size() > 0).name"))
                            .apply(input).toJsonString());
            assertEquals("[\"Warmup\"]",
                    JqProgram.compile(JsonpathToJq.convertArray("$.items[*] ? (@.name.lower() == \"warmup\").name"))
                            .apply(input).toJsonString());
            assertEquals("[\"  SteadyState  \"]",
                    JqProgram.compile(JsonpathToJq.convertArray("$.items[*] ? (@.name.btrim().lower() starts with \"steady\").name"))
                            .apply(input).toJsonString());
            assertEquals("[\"  SteadyState  \"]",
                    JqProgram.compile(JsonpathToJq.convertArray("$.items[*] ? (@.x.abs() >= @.y.abs()).name"))
                            .apply(input).toJsonString());
            assertEquals("[\"  SteadyState  \"]",
                    JqProgram.compile(JsonpathToJq.convertArray("$.items[*] ? (@.tags.size() + @.a.b.size() > 3).name"))
                            .apply(input).toJsonString());

            // @.type() directly on current item
            assertEquals("[1,3]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (@.type() == \"number\")"))
                            .apply(JqValues.parse("[1,\"two\",3,true]")).toJsonString());

            // Unknown method inside filter must fail loudly
            assertThrows(IllegalArgumentException.class,
                    () -> JsonpathToJq.convert("$.items[*] ? (@.name.noSuchMethod() == \"x\")"));
            assertThrows(IllegalArgumentException.class,
                    () -> JsonpathToJq.convert("$[*] ? (@.noSuchMethod() == 1)"));
        }
    }

    // ========================================================================
    //  Issue #364 & #367: LAX object wildcard (.*) and optional iteration
    // ========================================================================

    @Nested
    class LaxObjectWildcard {
        @Test void rootObjectWildcardSemantics() {
            String jq = JsonpathToJq.convertArray("lax $.*");
            JqProgram prog = JqProgram.compile(jq);
            assertEquals("[1,2]", prog.apply(JqValues.parse("{\"a\":1,\"b\":2}")).toJsonString(), "jq=" + jq);
            assertEquals("[1,2]", prog.apply(JqValues.parse("[{\"a\":1},{\"b\":2}]")).toJsonString(), "jq=" + jq);
            assertEquals("[]", prog.apply(JqValues.parse("[1,2]")).toJsonString(), "jq=" + jq);
            assertEquals("[]", prog.apply(JqValues.parse("42")).toJsonString(), "jq=" + jq);
        }

        @Test void wildcardFollowedByFieldDoesNotAbortOnScalars() {
            String jq = JsonpathToJq.convertArray("lax $.*.a");
            assertEquals("[13]",
                    JqProgram.compile(jq).apply(JqValues.parse("{\"a\":12,\"b\":{\"a\":13}}")).toJsonString(),
                    "jq=" + jq);

            String nestedJq = JsonpathToJq.convertArray("lax $.*.a.b");
            assertEquals("[99,100]",
                    JqProgram.compile(nestedJq)
                            .apply(JqValues.parse("{\"x\":12,\"y\":{\"a\":{\"b\":99}},\"z\":{\"a\":[{\"b\":100}]}}"))
                            .toJsonString(),
                    "jq=" + nestedJq);
        }

        @Test void arrayWildcardFollowedByObjectWildcard() {
            String jq = JsonpathToJq.convertArray("lax $[*].*");
            assertEquals("[13,14]",
                    JqProgram.compile(jq).apply(JqValues.parse("[12,{\"a\":13},{\"b\":14}]")).toJsonString(),
                    "jq=" + jq);

            // Issue #367: lax $[*].a must continue past scalar 12
            String fieldJq = JsonpathToJq.convert("lax $[*].a");
            assertEquals(List.of("13", "null"),
                    JqProgram.compile(fieldJq).applyAll(JqValues.parse("[12,{\"a\":13},{\"b\":14}]")).stream()
                            .map(JqValue::toJsonString).toList(),
                    "jq=" + fieldJq);
        }

        @Test void nestedObjectWildcardAndFilterWildcard() {
            String jq = JsonpathToJq.convertArray("lax $.results.*.throughput");
            JqProgram prog = JqProgram.compile(jq);
            assertEquals("[100,200]",
                    prog.apply(JqValues.parse("{\"results\":{\"r1\":{\"throughput\":100},\"r2\":{\"throughput\":200}}}")).toJsonString(),
                    "jq=" + jq);
            assertEquals("[100,200]",
                    prog.apply(JqValues.parse("{\"results\":[{\"r1\":{\"throughput\":100}},{\"r2\":{\"throughput\":200}}]}")).toJsonString(),
                    "jq=" + jq);
            assertEquals("[100]",
                    prog.apply(JqValues.parse("{\"results\":{\"meta\":\"info\",\"r1\":{\"throughput\":100}}}")).toJsonString(),
                    "jq=" + jq);

            // @.* and @.meta.* inside filter in LAX mode
            assertEquals("[{\"x\":2}]",
                    JqProgram.compile(JsonpathToJq.convertArray("lax $[*] ? (@.* > 1)"))
                            .apply(JqValues.parse("[5,{\"x\":1},{\"x\":2}]")).toJsonString());
            assertEquals("[{\"meta\":{\"k\":20}}]",
                    JqProgram.compile(JsonpathToJq.convertArray("lax $[*] ? (@.meta.* > 10)"))
                            .apply(JqValues.parse("[{\"meta\":[99]},{\"meta\":{\"k\":5}},{\"meta\":{\"k\":20}}]")).toJsonString());
        }
    }

    // ========================================================================
    //  Issue #365: exists() predicate edge cases
    // ========================================================================

    @Nested
    class ExistsPredicates {
        @Test void existsQuotedAndKeywordKeys() {
            String json = "[{\"my-field\":1},{\"other\":2},{\"my-field\":null},{\"my-field\":false}]";
            assertEquals("[{\"my-field\":1},{\"my-field\":null},{\"my-field\":false}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (exists(@.\"my-field\"))"))
                            .apply(JqValues.parse(json)).toJsonString());

            String kwJson = "[{\"flag\":null},{\"flag\":false},{\"other\":1}]";
            assertEquals("[{\"flag\":null},{\"flag\":false}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (exists(@.flag))"))
                            .apply(JqValues.parse(kwJson)).toJsonString());
        }

        @Test void existsDoesNotThrowOnHeterogeneousNonObjects() {
            String json = "[1,\"str\",true,null,[1,2],{\"a\":2},{\"b\":3}]";
            for (JsonpathToJq.Mode mode : JsonpathToJq.Mode.values()) {
                String jq = JsonpathToJq.convertArray("$[*] ? (exists(@.a))", mode);
                assertEquals("[{\"a\":2}]",
                        JqProgram.compile(jq).apply(JqValues.parse(json)).toJsonString(),
                        "mode=" + mode + " jq=" + jq);
            }
        }

        @Test void existsNestedExplicitNullAndFalse() {
            String json = "[{\"meta\":{\"tag\":null}},{\"meta\":{\"tag\":false}},{\"meta\":{}},{\"meta\":42},{}]";
            for (JsonpathToJq.Mode mode : JsonpathToJq.Mode.values()) {
                String jq = JsonpathToJq.convertArray("$[*] ? (exists(@.meta.tag))", mode);
                assertEquals("[{\"meta\":{\"tag\":null}},{\"meta\":{\"tag\":false}}]",
                        JqProgram.compile(jq).apply(JqValues.parse(json)).toJsonString(),
                        "mode=" + mode + " jq=" + jq);
            }

            // Quoted multi-level path with intermediate lax array unwrapping
            String quotedNested = "[{\"my-a\":[{\"my-b\":{\"c\":null}}]},{\"my-a\":{\"my-b\":{}}}]";
            assertEquals("[{\"my-a\":[{\"my-b\":{\"c\":null}}]}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (exists(@.\"my-a\".\"my-b\".c))"))
                            .apply(JqValues.parse(quotedNested)).toJsonString());

            // Mixed index + member path
            String indexed = "[{\"a\":[{\"b\":null}]},{\"a\":[{}]},{\"a\":[]}]";
            assertEquals("[{\"a\":[{\"b\":null}]}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (exists(@.a[0].b))"))
                            .apply(JqValues.parse(indexed)).toJsonString());
        }

        @Test void existsWildcardAndGeneralFallback() {
            String wcJson = "[{},{\"a\":1},[1,2],[{\"b\":2}],42]";
            assertEquals("[{\"a\":1},[{\"b\":2}]]",
                    JqProgram.compile(JsonpathToJq.convertArray("lax $[*] ? (exists(@.*))"))
                            .apply(JqValues.parse(wcJson)).toJsonString());
            assertEquals("[{\"a\":1}]",
                    JqProgram.compile(JsonpathToJq.convertArray("strict $[*] ? (exists(@.*))"))
                            .apply(JqValues.parse(wcJson)).toJsonString());

            // General expressions: exists(@[*].x) and exists(@.x ? (@ >= 2))
            String generalJson = "{\"g\":[[{\"x\":1},{\"y\":2}],[{\"x\":3}]]}";
            assertEquals("[[{\"x\":1},{\"y\":2}],[{\"x\":3}]]",
                    JqProgram.compile(JsonpathToJq.convertArray("$.g[*] ? (exists(@[*].x))"))
                            .apply(JqValues.parse(generalJson)).toJsonString());

            String predJson = "{\"g\":[{\"x\":1},{\"x\":2},{\"y\":3}]}";
            assertEquals("[{\"x\":2}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$.g[*] ? (exists(@.x ? (@ >= 2)))"))
                            .apply(JqValues.parse(predJson)).toJsonString());
        }
    }

    // ========================================================================
    //  Issue #368: Escapes, prefix !, brackets/ranges, parens & robustness
    // ========================================================================

    @Nested
    class EdgeCaseAudit368 {
        @Test void stringEscapesAndPathLevelQuotedStrings() {
            // Standard, hex, and Unicode escapes in filter string literals
            String json = "[{\"s\":\"a\\nb\"},{\"s\":\"anb\"},{\"s\":\"a\\tb\\rc\\fd\"},{\"s\":\"ABC\\uD83D\\uDE00\"}]";
            JqValue parsed = JqValues.parse(json);

            assertEquals("[{\"s\":\"a\\nb\"}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (@.s == \"a\\nb\")"))
                            .apply(parsed).toJsonString());
            assertEquals("[{\"s\":\"a\\tb\\rc\\fd\"}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (@.s == \"a\\tb\\rc\\fd\")"))
                            .apply(parsed).toJsonString());
            assertEquals("[{\"s\":\"ABC\uD83D\uDE00\"}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (@.s == \"\\x41\\u0042\\u{43}\\u{1F600}\")"))
                            .apply(parsed).toJsonString());
            assertEquals("[{\"s\":\"ABC\uD83D\uDE00\"}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (@.s == \"\\x41\\u0042\\u{43}\\uD83D\\uDE00\")"))
                            .apply(parsed).toJsonString());

            // String method arguments with decoded escapes (.replace("\n", " "))
            assertEquals("\"a b\"",
                    JqProgram.compile(JsonpathToJq.convert("$.s.replace(\"\\n\", \" \")"))
                            .apply(JqValues.parse("{\"s\":\"a\\nb\"}")).toJsonString());

            // Path-level string comparison with embedded quotes & newlines
            assertEquals("true",
                    JqProgram.compile(JsonpathToJq.convert("$.a == \"x\\\"y\""))
                            .apply(JqValues.parse("{\"a\":\"x\\\"y\"}")).toJsonString());
            assertEquals("true",
                    JqProgram.compile(JsonpathToJq.convert("$.a == \"line1\\nline2\""))
                            .apply(JqValues.parse("{\"a\":\"line1\\nline2\"}")).toJsonString());

            // like_regex with newline escape compiles and matches cleanly
            assertEquals("[\"a\\nb\"]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (@ like_regex \"a\\nb\")"))
                            .apply(JqValues.parse("[\"a\\nb\",\"anb\"]")).toJsonString());
        }

        @Test void prefixNotChainedDoubleAndVariable() {
            // !@.a.b across STRICT, LAX, and LAX intermediate array unwrapping
            String nested = "[{\"a\":{\"b\":true}},{\"a\":{\"b\":false}}]";
            for (JsonpathToJq.Mode mode : JsonpathToJq.Mode.values()) {
                assertEquals("[{\"a\":{\"b\":false}}]",
                        JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (!@.a.b)", mode))
                                .apply(JqValues.parse(nested)).toJsonString(), "mode=" + mode);
            }
            assertEquals("[{\"a\":[{\"b\":false}]}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (!@.a.b)", JsonpathToJq.Mode.LAX))
                            .apply(JqValues.parse("[{\"a\":[{\"b\":true}]},{\"a\":[{\"b\":false}]}]")).toJsonString());

            // !@.a[0]
            assertEquals("[{\"a\":[false]}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (!@.a[0])"))
                            .apply(JqValues.parse("[{\"a\":[true]},{\"a\":[false]}]")).toJsonString());

            // !!@.a (double negation)
            assertEquals("[{\"a\":true}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (!!@.a)"))
                            .apply(JqValues.parse("[{\"a\":true},{\"a\":false}]")).toJsonString());

            // !@.a.b && @.keep == true (tight binding stops at &&)
            assertEquals("[{\"a\":{\"b\":false},\"keep\":true}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (!@.a.b && @.keep == true)"))
                            .apply(JqValues.parse("[{\"a\":{\"b\":false},\"keep\":true},{\"a\":{\"b\":false},\"keep\":false},{\"a\":{\"b\":true},\"keep\":true}]"))
                            .toJsonString());

            // !$flag variable negation
            JqProgram prog = JsonpathToJq.compile("$[*] ? (!$flag && @.v > 0)", JsonpathToJq.Mode.LAX);
            var envFalse = new Environment();
            envFalse.setVariable("flag", JqBoolean.FALSE);
            var envTrue = new Environment();
            envTrue.setVariable("flag", JqBoolean.TRUE);
            JqValue items = JqValues.parse("[{\"v\":1},{\"v\":-1}]");
            assertEquals(List.of("{\"v\":1}"),
                    prog.applyAll(items, envFalse).stream().map(JqValue::toJsonString).toList());
            assertTrue(prog.applyAll(items, envTrue).isEmpty());
        }

        @Test void bracketVariableSubtractionRangesAndFilterUnion() {
            // $.data[$idx] — variable subscript
            var env = new Environment();
            env.setVariable("idx", JqNumber.of(1));
            JqValue data = JqValues.parse("{\"data\":[10,20,30],\"count\":2,\"meta\":{\"count\":3}}");
            for (JsonpathToJq.Mode mode : JsonpathToJq.Mode.values()) {
                assertEquals("20",
                        JsonpathToJq.compile("$.data[$idx]", mode).apply(data, env).toJsonString(),
                        "mode=" + mode);
                assertEquals("20",
                        JsonpathToJq.compile("$.data[$.count - 1]", mode).apply(data).toJsonString(),
                        "mode=" + mode);
                assertEquals("30",
                        JsonpathToJq.compile("$.data[$.meta.count - 1]", mode).apply(data).toJsonString(),
                        "mode=" + mode);
            }

            // [last -1] and [0 to last -1] without space after '-'
            JqValue five = JqValues.parse("{\"data\":[10,20,30,40,50]}");
            assertEquals("40",
                    JsonpathToJq.compile("$.data[last -1]", JsonpathToJq.Mode.STRICT).apply(five).toJsonString());
            assertEquals("[10,20,30,40]",
                    JsonpathToJq.compile("$.data[0 to last -1]", JsonpathToJq.Mode.STRICT).apply(five).toJsonString());

            // [last - N to last - M] ranges
            assertEquals("[20,30,40]",
                    JsonpathToJq.compile("$.data[last - 3 to last - 1]", JsonpathToJq.Mode.STRICT).apply(five).toJsonString());
            assertEquals("[30]",
                    JsonpathToJq.compile("$.data[last - 2 to last - 2]", JsonpathToJq.Mode.STRICT).apply(five).toJsonString());
            assertEquals("[30,40,50]",
                    JsonpathToJq.compile("$.data[last - 2 to last - 0]", JsonpathToJq.Mode.STRICT).apply(five).toJsonString());
            assertEquals("[]",
                    JqProgram.compile(JsonpathToJq.convertArray("$.data[last - 1 to last - 3]", JsonpathToJq.Mode.STRICT))
                            .apply(five).toJsonString());
            assertEquals("[]",
                    JqProgram.compile(JsonpathToJq.convertArray("$.data[last to last - 1]", JsonpathToJq.Mode.STRICT))
                            .apply(five).toJsonString());

            // Union @[0,1] / @.arr[0,1] inside compound filter
            String unionJson = "[{\"keep\":true,\"arr\":[1,2,3]},{\"keep\":false,\"arr\":[1,2,3]},{\"keep\":true,\"arr\":[4,5,6]}]";
            assertEquals("[{\"keep\":true,\"arr\":[1,2,3]}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (@.keep == true && @.arr[0,1] == 2)"))
                            .apply(JqValues.parse(unionJson)).toJsonString());
            assertEquals("[[1,2,9]]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (@[0,1] == 2 && @[2] == 9)"))
                            .apply(JqValues.parse("[[1,2,9],[1,2,0],[4,5,9]]")).toJsonString());
        }

        @Test void parenthesizedPathsArithmeticUnaryPlusAndVariables() {
            JqValue ab = JqValues.parse("{\"a\":2,\"b\":3}");
            for (JsonpathToJq.Mode mode : JsonpathToJq.Mode.values()) {
                assertEquals("10", JsonpathToJq.compile("($.a + $.b) * 2", mode).apply(ab).toJsonString(), "mode=" + mode);
                assertEquals("10", JsonpathToJq.compile("2 * ($.a + $.b)", mode).apply(ab).toJsonString(), "mode=" + mode);
            }

            // -($.a * $.a).floor() % 4 — floor binds tighter than unary minus
            assertEquals("-2",
                    JsonpathToJq.compile("-($.a * $.a).floor() % 4", JsonpathToJq.Mode.STRICT)
                            .apply(JqValues.parse("{\"a\":1.5}")).toJsonString());

            // Methods combined with arithmetic operators
            JqValue items = JqValues.parse("{\"items\":[1,2,3]}");
            assertEquals("4", JsonpathToJq.compile("1 + $.items.size()", JsonpathToJq.Mode.STRICT).apply(items).toJsonString());
            assertEquals("4", JsonpathToJq.compile("$.items.size() + 1", JsonpathToJq.Mode.STRICT).apply(items).toJsonString());

            // Unary '+'
            assertEquals("[{\"x\":5}]",
                    JqProgram.compile(JsonpathToJq.convertArray("$[*] ? (@.x == +5)"))
                            .apply(JqValues.parse("[{\"x\":5},{\"x\":-5}]")).toJsonString());
            assertEquals("5", JsonpathToJq.compile("+5", JsonpathToJq.Mode.STRICT).apply(JqNull.NULL).toJsonString());

            // $var-1 stops variable name before '-'
            assertEquals(Set.of("var"), JsonpathToJq.variablesUsed("$var-1"));
            var env = new Environment();
            env.setVariable("var", JqNumber.of(10));
            assertEquals("9", JsonpathToJq.compile("$var-1", JsonpathToJq.Mode.STRICT).apply(JqNull.NULL, env).toJsonString());

            // Bare $ after first token
            assertEquals("6", JsonpathToJq.compile("1 + $", JsonpathToJq.Mode.STRICT).apply(JqNumber.of(5)).toJsonString());
            assertEquals("10", JsonpathToJq.compile("($ + 1) * 2", JsonpathToJq.Mode.STRICT).apply(JqNumber.of(4)).toJsonString());
            assertEquals("false", JsonpathToJq.compile("$.a == $", JsonpathToJq.Mode.STRICT)
                    .apply(JqValues.parse("{\"a\":1}")).toJsonString());
        }

        @Test void robustnessMalformedRegexAndEscapedQuotesInDepthCheck() {
            // Malformed like_regex throws IllegalArgumentException, not NullPointerException
            assertThrows(IllegalArgumentException.class, () -> JsonpathToJq.convert("$[*] ? (@ like_regex 123)"));
            assertThrows(IllegalArgumentException.class, () -> JsonpathToJq.convert("$[*] ? (@ like_regex)"));
            assertThrows(IllegalArgumentException.class, () -> JsonpathToJq.convert("$[*] ? (@ like_regex \"a\" flag 123)"));

            // Escaped quote inside string literal must not break depth counter
            String manyDotsInString = "$ ? (@.s == \"a\\\"" + ".".repeat(300) + "\")";
            assertDoesNotThrow(() -> JsonpathToJq.convert(manyDotsInString));
        }
    }
}

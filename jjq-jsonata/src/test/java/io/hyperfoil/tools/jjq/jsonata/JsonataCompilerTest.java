package io.hyperfoil.tools.jjq.jsonata;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.value.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Nested;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for the JSONata-to-jq transpiler.
 * Each test verifies both the translation (toJq) and the execution result.
 */
class JsonataCompilerTest {

    private static final String SAMPLE_JSON = """
            {
              "FirstName": "Fred",
              "Surname": "Smith",
              "Age": 28,
              "Address": {
                "Street": "Hursley Park",
                "City": "Winchester",
                "Postcode": "SO21 2JN"
              },
              "Phone": [
                {"type": "home", "number": "0203 544 1234"},
                {"type": "office", "number": "01962 001234"},
                {"type": "office", "number": "01962 001235"},
                {"type": "mobile", "number": "077 7700 1234"}
              ],
              "Other": {
                "Over 18 ?": true,
                "Misc": null
              }
            }
            """;

    private JqValue sampleData() {
        return JqValues.parse(SAMPLE_JSON);
    }

    private JqValue eval(String jsonata, JqValue input) {
        JqProgram program = JsonataCompiler.compile(jsonata);
        return program.apply(input);
    }

    private JqValue eval(String jsonata) {
        return eval(jsonata, sampleData());
    }

    // ========================================================================
    //  Translation tests (toJq)
    // ========================================================================

    @Nested
    class TranslationTests {

        @Test
        void simpleField() {
            assertEquals(".Surname", JsonataCompiler.toJq("Surname"));
        }

        @Test
        void nestedField() {
            // Multi-step paths use auto-mapping with singleton unwrap
            String jq = JsonataCompiler.toJq("Address.City");
            assertTrue(jq.contains(".Address"));
            assertTrue(jq.contains(".City"));
        }

        @Test
        void deepPath() {
            String jq = JsonataCompiler.toJq("Address.Street");
            assertTrue(jq.contains(".Address"));
            assertTrue(jq.contains(".Street"));
        }

        @Test
        void arrayIndex() {
            assertEquals(".Phone[0]", JsonataCompiler.toJq("Phone[0]"));
        }

        @Test
        void negativeIndex() {
            // -1 is parsed as unary minus on 1, producing -(1) — functionally correct
            assertEquals(".Phone[-(1)]", JsonataCompiler.toJq("Phone[-1]"));
        }

        @Test
        void indexedFieldAccess() {
            // Complex paths use auto-mapping with singleton unwrap
            String jq = JsonataCompiler.toJq("Phone[0].number");
            assertTrue(jq.contains(".Phone"));
            assertTrue(jq.contains(".number"));
        }

        @Test
        void rootReference() {
            assertEquals(".", JsonataCompiler.toJq("$"));
        }

        @Test
        void emptyExpression() {
            assertEquals(".", JsonataCompiler.toJq(""));
        }

        @Test
        void backtickField() {
            String jq = JsonataCompiler.toJq("Other.`Over 18 ?`");
            assertTrue(jq.contains(".Other"));
            assertTrue(jq.contains("\"Over 18 ?\""));
        }

        @Test
        void stringConcat() {
            String jq = JsonataCompiler.toJq("FirstName & ' ' & Surname");
            assertTrue(jq.contains("tostring"));
            assertTrue(jq.contains("+"));
        }

        @Test
        void sumFunction() {
            String jq = JsonataCompiler.toJq("$sum(prices)");
            assertTrue(jq.contains("add"));
        }

        @Test
        void predicate() {
            String jq = JsonataCompiler.toJq("Phone[type='mobile']");
            assertTrue(jq.contains("select"));
            assertTrue(jq.contains("\"mobile\""));
        }

        @Test
        void ternary() {
            String jq = JsonataCompiler.toJq("Age > 18 ? 'adult' : 'minor'");
            assertTrue(jq.contains("if"));
            assertTrue(jq.contains("then"));
            assertTrue(jq.contains("else"));
            assertTrue(jq.contains("end"));
        }

        @Test
        void objectConstruction() {
            String jq = JsonataCompiler.toJq("{\"name\": Surname, \"age\": Age}");
            assertTrue(jq.contains("\"name\""));
            assertTrue(jq.contains(".Surname"));
        }

        @Test
        void arrayConstruction() {
            String jq = JsonataCompiler.toJq("[1, 2, 3]");
            assertEquals("[1, 2, 3]", jq);
        }
    }

    // ========================================================================
    //  Execution tests — simple navigation
    // ========================================================================

    @Nested
    class NavigationTests {

        @Test
        void simpleField() {
            assertEquals(JqString.of("Smith"), eval("Surname"));
        }

        @Test
        void nestedField() {
            assertEquals(JqString.of("Winchester"), eval("Address.City"));
        }

        @Test
        void numberField() {
            assertEquals(JqNumber.of(28), eval("Age"));
        }

        @Test
        void arrayIndex() {
            JqValue result = eval("Phone[0]");
            assertTrue(result.isObject());
            assertEquals(JqString.of("home"), result.getField("type"));
        }

        @Test
        void negativeIndex() {
            JqValue result = eval("Phone[-1]");
            assertTrue(result.isObject());
            assertEquals(JqString.of("mobile"), result.getField("type"));
        }

        @Test
        void indexThenField() {
            assertEquals(JqString.of("0203 544 1234"), eval("Phone[0].number"));
        }

        @Test
        void backtickField() {
            assertEquals(JqBoolean.TRUE, eval("Other.`Over 18 ?`"));
        }

        @Test
        void nullField() {
            assertEquals(JqNull.NULL, eval("Other.Misc"));
        }

        @Test
        void missingField() {
            assertEquals(JqNull.NULL, eval("Other.Nothing"));
        }

        @Test
        void rootReference() {
            JqValue result = eval("$");
            assertTrue(result.isObject());
        }
    }

    // ========================================================================
    //  Execution tests — operators
    // ========================================================================

    @Nested
    class OperatorTests {

        @Test
        void addition() {
            assertEquals(JqNumber.of(5),
                    eval("2 + 3", JqNull.NULL));
        }

        @Test
        void subtraction() {
            assertEquals(JqNumber.of(18),
                    eval("Age - 10"));
        }

        @Test
        void multiplication() {
            assertEquals(JqNumber.of(6),
                    eval("2 * 3", JqNull.NULL));
        }

        @Test
        void division() {
            assertEquals(JqNumber.of(14),
                    eval("Age / 2"));
        }

        @Test
        void stringConcat() {
            assertEquals(JqString.of("Fred Smith"),
                    eval("FirstName & ' ' & Surname"));
        }

        @Test
        void comparison() {
            assertEquals(JqBoolean.TRUE, eval("Age > 18"));
            assertEquals(JqBoolean.FALSE, eval("Age < 18"));
            assertEquals(JqBoolean.TRUE, eval("Age = 28"));
            assertEquals(JqBoolean.TRUE, eval("Age != 30"));
            assertEquals(JqBoolean.TRUE, eval("Age >= 28"));
            assertEquals(JqBoolean.TRUE, eval("Age <= 28"));
        }

        @Test
        void booleanOperators() {
            assertEquals(JqBoolean.TRUE, eval("Age > 18 and Age < 65"));
            assertEquals(JqBoolean.TRUE, eval("Age < 18 or Age > 25"));
        }

        @Test
        void ternary() {
            assertEquals(JqString.of("adult"),
                    eval("Age > 18 ? 'adult' : 'minor'"));
        }

        @Test
        void negation() {
            assertEquals(JqNumber.of(-28), eval("-Age"));
        }
    }

    // ========================================================================
    //  Execution tests — predicates
    // ========================================================================

    @Nested
    class PredicateTests {

        @Test
        void filterByField() {
            JqValue result = eval("Phone[type='mobile']");
            assertTrue(result.isArray());
            assertEquals(1, result.length());
            assertEquals(JqString.of("077 7700 1234"),
                    result.getElement(0).getField("number"));
        }

        @Test
        void filterMultipleResults() {
            JqValue result = eval("Phone[type='office']");
            assertTrue(result.isArray());
            assertEquals(2, result.length());
        }
    }

    // ========================================================================
    //  Execution tests — functions
    // ========================================================================

    @Nested
    class FunctionTests {

        @Test
        void sum() {
            JqValue data = JqValues.parse("{\"prices\": [10, 20, 30]}");
            assertEquals(JqNumber.of(60), eval("$sum(prices)", data));
        }

        @Test
        void count() {
            JqValue data = JqValues.parse("{\"items\": [1, 2, 3, 4, 5]}");
            assertEquals(JqNumber.of(5), eval("$count(items)", data));
        }

        @Test
        void max() {
            JqValue data = JqValues.parse("{\"values\": [5, 1, 3, 7, 4]}");
            assertEquals(JqNumber.of(7), eval("$max(values)", data));
        }

        @Test
        void min() {
            JqValue data = JqValues.parse("{\"values\": [5, 1, 3, 7, 4]}");
            assertEquals(JqNumber.of(1), eval("$min(values)", data));
        }

        @Test
        void average() {
            JqValue data = JqValues.parse("{\"values\": [5, 1, 3, 7, 4]}");
            assertEquals(JqNumber.of(4), eval("$average(values)", data));
        }

        @Test
        void stringFunction() {
            assertEquals(JqString.of("28"), eval("$string(Age)"));
        }

        @Test
        void lengthFunction() {
            assertEquals(JqNumber.of(5), eval("$length(Surname)"));
        }

        @Test
        void uppercase() {
            assertEquals(JqString.of("SMITH"), eval("$uppercase(Surname)"));
        }

        @Test
        void lowercase() {
            assertEquals(JqString.of("smith"), eval("$lowercase(Surname)"));
        }

        @Test
        void typeFunction() {
            assertEquals(JqString.of("number"), eval("$type(Age)"));
            assertEquals(JqString.of("string"), eval("$type(Surname)"));
        }

        @Test
        void containsFunction() {
            JqValue data = JqValues.parse("{\"text\": \"hello world\"}");
            assertEquals(JqBoolean.TRUE, eval("$contains(text, 'world')", data));
            assertEquals(JqBoolean.FALSE, eval("$contains(text, 'xyz')", data));
        }

        @Test
        void splitFunction() {
            JqValue data = JqValues.parse("{\"text\": \"a,b,c\"}");
            JqValue result = eval("$split(text, ',')", data);
            assertTrue(result.isArray());
            assertEquals(3, result.length());
        }

        @Test
        void joinFunction() {
            JqValue data = JqValues.parse("{\"items\": [\"a\", \"b\", \"c\"]}");
            assertEquals(JqString.of("a-b-c"), eval("$join(items, '-')", data));
        }

        @Test
        void keysFunction() {
            JqValue result = eval("$keys(Address)");
            assertTrue(result.isArray());
            assertEquals(3, result.length());
        }

        @Test
        void sortFunction() {
            JqValue data = JqValues.parse("{\"nums\": [3, 1, 4, 1, 5]}");
            JqValue result = eval("$sort(nums)", data);
            assertEquals("[1,1,3,4,5]", result.toJsonString());
        }

        @Test
        void reverseFunction() {
            JqValue data = JqValues.parse("{\"items\": [1, 2, 3]}");
            assertEquals("[3,2,1]", eval("$reverse(items)", data).toJsonString());
        }

        @Test
        void distinctFunction() {
            JqValue data = JqValues.parse("{\"items\": [1, 2, 2, 3, 3, 3]}");
            assertEquals("[1,2,3]", eval("$distinct(items)", data).toJsonString());
        }

        @Test
        void appendFunction() {
            JqValue data = JqValues.parse("{\"a\": [1, 2], \"b\": [3, 4]}");
            assertEquals("[1,2,3,4]", eval("$append(a, b)", data).toJsonString());
        }

        @Test
        void existsFunction() {
            assertEquals(JqBoolean.TRUE, eval("$exists(Surname)"));
            assertEquals(JqBoolean.FALSE, eval("$exists(Missing)"));
        }

        @Test
        void floorCeilRound() {
            JqValue data = JqValues.parse("{\"x\": 3.7}");
            assertEquals(JqNumber.of(3), eval("$floor(x)", data));
            assertEquals(JqNumber.of(4), eval("$ceil(x)", data));
            assertEquals(JqNumber.of(4), eval("$round(x)", data));
        }
    }

    // ========================================================================
    //  Execution tests — construction
    // ========================================================================

    @Nested
    class ConstructionTests {

        @Test
        void objectConstruction() {
            JqValue result = eval("{\"name\": Surname, \"age\": Age}");
            assertTrue(result.isObject());
            assertEquals(JqString.of("Smith"), result.getField("name"));
            assertEquals(JqNumber.of(28), result.getField("age"));
        }

        @Test
        void arrayConstruction() {
            JqValue result = eval("[1, 2, 3]", JqNull.NULL);
            assertTrue(result.isArray());
            assertEquals(3, result.length());
        }
    }

    // ========================================================================
    //  Error handling
    // ========================================================================

    @Nested
    class ErrorTests {

        @Test
        void unsupportedFunction() {
            // Use a function that's genuinely unsupported
            assertThrows(JsonataException.class,
                    () -> JsonataCompiler.compile("$formatInteger(1234, 'w')"));
        }

        @Test
        void unterminatedString() {
            assertThrows(JsonataException.class,
                    () -> JsonataCompiler.compile("'unterminated"));
        }

        @Test
        void descendantOperator() {
            // ** (recursive descent) is now supported
            String jq = JsonataCompiler.toJq("**.name");
            assertTrue(jq.contains(".."));
        }
    }

    // ========================================================================
    //  Complex expressions (h5m patterns)
    // ========================================================================

    @Nested
    class H5mPatterns {

        @Test
        void sumOfField() {
            JqValue data = JqValues.parse("""
                    {"orders": [
                        {"price": 10, "qty": 2},
                        {"price": 20, "qty": 1},
                        {"price": 5, "qty": 4}
                    ]}
                    """);
            assertEquals(JqNumber.of(35), eval("$sum(orders.price)", data));
        }

        @Test
        void arithmeticExpression() {
            JqValue data = JqValues.parse("{\"x\": 10, \"y\": 3}");
            assertEquals(JqNumber.of(7), eval("x - y", data));
            assertEquals(JqNumber.of(30), eval("x * y", data));
        }

        @Test
        void conditionalExtraction() {
            assertEquals(JqString.of("adult"),
                    eval("Age >= 18 ? 'adult' : 'minor'"));
        }
    }

    // ========================================================================
    //  Regression tests — #373 (lexer)
    // ========================================================================

    @Nested
    class LexerRegressionTests {

        @Test
        void integerRanges() {
            assertEquals(JqValues.parse("[0,1,2,3,4]"), eval("[0..4]", JqNull.NULL));
            assertEquals(JqValues.parse("[1,2,3,4,5]"), eval("[1..5]", JqNull.NULL));
            assertEquals(JqValues.parse("[-2,-1,0,1]"), eval("[-2..1]", JqNull.NULL));
        }

        @Test
        void nonAsciiIdentifiers() {
            JqValue data = JqValues.parse("{\"Español\": \"hola\", \"敷\": 42}");
            assertEquals(JqString.of("hola"), eval("Español", data));
            assertEquals(JqNumber.of(42), eval("敷", data));
        }

        @Test
        void malformedUnicodeEscapeThrowsJsonataException() {
            assertThrows(JsonataException.class, () -> JsonataCompiler.compile("'\\uZZZZ'"));
            assertThrows(JsonataException.class, () -> JsonataCompiler.compile("'\\u12'"));
            assertThrows(JsonataException.class, () -> JsonataCompiler.compile("\"\\u123\""));
        }

        @Test
        void defaultOperator() {
            assertEquals(JqString.of("fallback"), eval("Missing // 'fallback'"));
            assertEquals(JqString.of("Smith"), eval("Surname // 'fallback'"));
        }
    }

    // ========================================================================
    //  Regression tests — #371 (paths, wildcards, predicates, blocks)
    // ========================================================================

    @Nested
    class PathWildcardPredicateBlockTests {

        @Test
        void multiStepPathsInsideConstructors() {
            JqValue data = JqValues.parse("{\"foo\": {\"blah\": {\"baz\": 7}}}");
            assertEquals(JqValues.parse("[\"x\",7]"), eval("['x', foo.blah.baz]", data));
            assertEquals(JqValues.parse("{\"city\":\"Winchester\",\"first\":\"home\"}"),
                    eval("{\"city\": Address.City, \"first\": Phone[0].type}"));
        }

        @Test
        void booleanFalsePreservedInMultiStepPaths() {
            JqValue data = JqValues.parse("{\"a\": {\"b\": {\"enabled\": false}}}");
            assertEquals(JqBoolean.FALSE, eval("a.b.enabled", data));
            assertEquals(JqBoolean.FALSE, eval("a.b.enabled", data));
            JqValue listData = JqValues.parse("{\"items\": [{\"flag\": false}, {\"flag\": true}]}");
            assertEquals(JqValues.parse("[false,true]"), eval("items.flag", listData));
        }

        @Test
        void deepNestedArrayAutoMapping() {
            JqValue data = JqValues.parse("""
                    {
                      "Account": {
                        "Order": [
                          {"Product": [{"Price": 10, "Quantity": 2}, {"Price": 20, "Quantity": 1}]},
                          {"Product": [{"Price": 5, "Quantity": 4}]}
                        ]
                      }
                    }
                    """);
            assertEquals(JqValues.parse("[10,20,5]"), eval("Account.Order.Product.Price", data));
            assertEquals(JqValues.parse("[40,20]"), eval("Account.Order.$sum(Product.(Price * Quantity))", data));
            JqValue deep = JqValues.parse("{\"a\": [{\"b\": [{\"c\": [{\"d\": 1}, {\"d\": 2}]}]}]}");
            assertEquals(JqValues.parse("[1,2]"), eval("a.b.c.d", deep));
        }

        @Test
        void wildcardDescendantAndDollarInPaths() {
            JqValue data = JqValues.parse("{\"foo\": {\"a\": {\"blah\": 1}, \"b\": {\"c\": {\"blah\": 2}}}}");
            assertEquals(JqValues.parse("[1,2]"), eval("foo.**.blah", data));
            assertEquals(JqValues.parse("[1,2,3]"), eval("[1,2,3].$", JqNull.NULL));
            JqValue wild = JqValues.parse("{\"foo\": {\"x\": {\"baz\": {\"k\": 10}}, \"y\": {\"baz\": {\"m\": 20}}}}");
            assertEquals(JqValues.parse("[10,20]"), eval("foo.*.baz.*", wild));
            assertEquals(JqValues.parse("[\"Hursley Park\",\"Winchester\",\"SO21 2JN\"]"), eval("Address.*"));
            assertEquals(JqValues.parse("[1,2]"), eval("*", JqValues.parse("{\"a\": 1, \"b\": 2}")));
        }

        @Test
        void predicateExpressionsAndNestedArrayBase() {
            JqValue books = JqValues.parse("""
                    {"books": [
                      {"title": "Compilers", "authors": ["Aho", "Lam"]},
                      {"title": "SICP", "authors": ["Abelson", "Sussman"]}
                    ]}
                    """);
            assertEquals(JqString.of("Compilers"), eval("books['Aho' in authors].title", books));

            JqValue items = JqValues.parse("{\"items\": [{\"name\": \"a\", \"active\": true}, {\"name\": \"b\", \"active\": false}]}");
            assertEquals(JqString.of("a"), eval("items[active].name", items));
            assertEquals(JqString.of("b"), eval("items[not active].name", items));

            assertEquals(JqString.of("077 7700 1234"), eval("Phone[type & '' = 'mobile'].number"));
            assertEquals(JqNull.NULL, eval("Missing[type='mobile']"));

            JqValue orders = JqValues.parse("""
                    {"Order": [
                      {"Product": [{"Price": 15}, {"Price": 40}]},
                      {"Product": [{"Price": 50}]}
                    ]}
                    """);
            assertEquals(JqValues.parse("[40,50]"), eval("Order.Product[Price > 30].Price", orders));
        }

        @Test
        void blocksAndAssignments() {
            assertEquals(JqNumber.of(5), eval("$a := 5", JqNull.NULL));
            assertEquals(JqNumber.of(10), eval("($a := $b := 5; $a + $b)", JqNull.NULL));
            assertEquals(JqNumber.of(1), eval("($x := 1; ($x := 2); $x)", JqNull.NULL));
            assertEquals(JqString.of("Smith"), eval("(99; Surname)"));
        }
    }

    // ========================================================================
    //  Regression tests — #372 (builtins and operators)
    // ========================================================================

    @Nested
    class BuiltinAndOperatorRegressionTests {

        @Test
        void chainOperator() {
            assertEquals(JqString.of("home, office, office, mobile"),
                    eval("Phone.type ~> $join(', ')"));
            assertEquals(JqString.of("HI"),
                    eval("'  hi  ' ~> $trim ~> $uppercase", JqNull.NULL));
            assertEquals(JqNumber.of(10),
                    eval("5 ~> function($x) { $x * 2 }", JqNull.NULL));
        }

        @Test
        void multiArgOuterScopeResolution() {
            JqValue data = JqValues.parse("""
                    {
                      "items": ["a", "b", "c"],
                      "sep": "-",
                      "text": "hello world",
                      "needle": "world",
                      "delim": " ",
                      "lim": 1,
                      "pat": "world",
                      "rep": "jjq",
                      "obj": {"k": 42},
                      "key": "k"
                    }
                    """);
            assertEquals(JqString.of("a-b-c"), eval("$join(items, sep)", data));
            assertEquals(JqBoolean.TRUE, eval("$contains(text, needle)", data));
            assertEquals(JqValues.parse("[\"hello\"]"), eval("$split(text, delim, lim)", data));
            assertEquals(JqString.of("hello jjq"), eval("$replace(text, pat, rep)", data));
            assertEquals(JqNumber.of(42), eval("$lookup(obj, key)", data));
        }

        @Test
        void notTypeAndBooleanSemantics() {
            assertEquals(JqBoolean.TRUE, eval("$not(null)", JqNull.NULL));
            assertEquals(JqBoolean.TRUE, eval("$not(Missing)"));
            assertEquals(JqString.of("null"), eval("$type(null)", JqNull.NULL));

            assertEquals(JqBoolean.FALSE, eval("$boolean(null)", JqNull.NULL));
            assertEquals(JqBoolean.FALSE, eval("$boolean(0)", JqNull.NULL));
            assertEquals(JqBoolean.FALSE, eval("$boolean('')", JqNull.NULL));
            assertEquals(JqBoolean.FALSE, eval("$boolean([])", JqNull.NULL));
            assertEquals(JqBoolean.FALSE, eval("$boolean({})", JqNull.NULL));
            assertEquals(JqBoolean.FALSE, eval("$boolean([false])", JqNull.NULL));
            assertEquals(JqBoolean.TRUE, eval("$boolean([1])", JqNull.NULL));
            assertEquals(JqBoolean.TRUE, eval("$boolean([0, 1])", JqNull.NULL));
            assertEquals(JqBoolean.TRUE, eval("$boolean({'a': 0})", JqNull.NULL));
        }

        @Test
        void formatBaseSemantics() {
            assertEquals(JqString.of("-1100100"), eval("$formatBase(-100, 2)", JqNull.NULL));
            assertEquals(JqString.of("2s"), eval("$formatBase(100, 36)", JqNull.NULL));
            assertEquals(JqString.of("1100100"), eval("$formatBase(99.5, 2.5)", JqNull.NULL));
            assertEquals(JqNull.NULL, eval("$formatBase(Missing)"));
        }

        @Test
        void existsSemantics() {
            assertEquals(JqBoolean.FALSE, eval("$exists(Missing.Nested)"));
            assertEquals(JqBoolean.TRUE, eval("$exists(Other.Misc)"));
            assertEquals(JqBoolean.TRUE, eval("$exists(Other.`Over 18 ?`)"));
        }

        @Test
        void concatWithNullAndMissing() {
            assertEquals(JqString.of("hello"), eval("'hello' & Missing"));
            assertEquals(JqString.of(""), eval("Missing & AlsoMissing"));
        }

        @Test
        void replacePadAndSubstringSemantics() {
            assertEquals(JqString.of("a-b-c"), eval("$replace('a.b.c', '.', '-')", JqNull.NULL));
            assertEquals(JqString.of("the cat sat on the mat"),
                    eval("$replace('the cat sat on the mat', 'at', 'it', 0)", JqNull.NULL));
            assertEquals(JqString.of("the cit sit on the mat"),
                    eval("$replace('the cat sat on the mat', 'at', 'it', 2)", JqNull.NULL));

            assertEquals(JqString.of("foo-+-+-"), eval("$pad('foo', 8, '-+')", JqNull.NULL));
            assertEquals(JqString.of("foo  "), eval("$pad('foo', 5, '')", JqNull.NULL));
            assertEquals(JqNull.NULL, eval("$pad(Missing, 5)"));

            assertEquals(JqString.of(""), eval("$substringBefore('Hola', '')", JqNull.NULL));
            assertEquals(JqString.of("Hola"), eval("$substringAfter('Hola', '')", JqNull.NULL));
            assertEquals(JqString.of(" Worl"), eval("$substring('Hello World', 5.5, 5)", JqNull.NULL));
        }

        @Test
        void splitRoundMathKeysAndLookupSemantics() {
            assertEquals(JqValues.parse("[\"a\",\"b\"]"),
                    eval("$split('a, b, c, d', ', ', 2.5)", JqNull.NULL));
            assertEquals("0", eval("$round(-0.5)", JqNull.NULL).toJsonString());
            assertEquals(JqNumber.of(2), eval("$round(2.5)", JqNull.NULL));
            assertEquals(JqNumber.of(4), eval("$round(3.5)", JqNull.NULL));

            assertEquals(JqNull.NULL, eval("$power(Missing, 2)"));
            assertEquals(JqNull.NULL, eval("$sqrt(Missing)"));

            assertEquals(JqNull.NULL, eval("$keys({})", JqNull.NULL));
            assertEquals(JqString.of("a"), eval("$keys({'a': 1})", JqNull.NULL));
            assertEquals(JqValues.parse("[\"a\",\"b\"]"),
                    eval("$keys([{'a': 1}, {'b': 2, 'a': 3}])", JqNull.NULL));
            assertEquals(JqValues.parse("[1,2]"),
                    eval("$lookup([{'a': 1}, {'a': 2}], 'a')", JqNull.NULL));
        }
    }

    // ========================================================================
    //  Regression tests — #370 (HOF lambdas and fail-fast stubs)
    // ========================================================================

    @Nested
    class HigherOrderFunctionTests {

        @Test
        void mapWithComplexLambdasAndBuiltinRef() {
            assertEquals(JqValues.parse("[\"HOME\",\"OFFICE\",\"OFFICE\",\"MOBILE\"]"),
                    eval("$map(Phone.type, function($v) { $uppercase($v) })"));
            assertEquals(JqValues.parse("[\"HOME\",\"OFFICE\",\"OFFICE\",\"MOBILE\"]"),
                    eval("$map(Phone.type, $uppercase)"));
            assertEquals(JqValues.parse("[{\"n\":\"0203 544 1234\"},{\"n\":\"01962 001234\"},{\"n\":\"01962 001235\"},{\"n\":\"077 7700 1234\"}]"),
                    eval("$map(Phone, function($v) { {'n': $v.number} })"));
            assertEquals(JqValues.parse("[\"0:home\",\"1:office\",\"2:office\",\"3:mobile\"]"),
                    eval("$map(Phone.type, λ($v, $i) { $i & ':' & $v })"));
            assertEquals(JqValues.parse("[\"SMITH\"]"),
                    eval("$map(Surname, $uppercase)"));
            assertEquals(JqNull.NULL, eval("$map(Missing, $uppercase)"));
        }

        @Test
        void filterWithIndexArrayAndChain() {
            assertEquals(JqValues.parse("[10,30]"),
                    eval("$filter([10, 20, 30], λ($v, $i, $a) { $i != 1 and $count($a) = 3 })", JqNull.NULL));
            assertEquals(JqValues.parse("[2,4]"),
                    eval("[1, 2, 3, 4] ~> $filter(function($v) { $v % 2 = 0 })", JqNull.NULL));
            assertEquals(JqNull.NULL, eval("$filter(Missing, function($v) { true })"));
        }

        @Test
        void reduceTwoAndThreeArg() {
            assertEquals(JqNumber.of(10),
                    eval("$reduce([1, 2, 3, 4], function($acc, $v) { $acc + $v })", JqNull.NULL));
            assertEquals(JqNumber.of(110),
                    eval("$reduce([1, 2, 3, 4], function($acc, $v) { $acc + $v }, 100)", JqNull.NULL));
            assertEquals(JqString.of("a-b-c"),
                    eval("$reduce(['a', 'b', 'c'], λ($acc, $v) { $acc & '-' & $v })", JqNull.NULL));
        }

        @Test
        void eachExecutesLambda() {
            assertEquals(JqValues.parse("[\"Street: Hursley Park\",\"City: Winchester\",\"Postcode: SO21 2JN\"]"),
                    eval("$each(Address, λ($v, $k) { $k & ': ' & $v })"));
        }

        @Test
        void sortComparators() {
            JqValue products = JqValues.parse("""
                    {"Product": [
                      {"name": "b", "Price": 20, "Quantity": 2},
                      {"name": "a", "Price": 50, "Quantity": 1},
                      {"name": "c", "Price": 10, "Quantity": 3}
                    ]}
                    """);
            assertEquals(JqValues.parse("[\"c\",\"b\",\"a\"]"),
                    eval("$sort(Product, function($a, $b) { $a.Price > $b.Price }).name", products));
            assertEquals(JqValues.parse("[\"a\",\"b\",\"c\"]"),
                    eval("$sort(Product, function($a, $b) { $a.Price < $b.Price }).name", products));
            assertEquals(JqValues.parse("[\"c\",\"b\",\"a\"]"),
                    eval("$sort(Product, function($a, $b) { $a.(Price * Quantity) > $b.(Price * Quantity) }).name", products));
            assertThrows(JsonataException.class,
                    () -> JsonataCompiler.compile("$sort(Product, function($a, $b) { $a.Price > $b.Quantity })"));
        }

        @Test
        void unsupportedStubsFailFast() {
            assertThrows(JsonataException.class,
                    () -> JsonataCompiler.compile("$formatNumber(123, '#0.00')"));
            assertThrows(JsonataException.class,
                    () -> JsonataCompiler.compile("$shuffle([1, 2, 3])"));
        }
    }

    // ========================================================================
    //  Regression tests — #374 (object keys/grouping, depth cap, syntax, escaping, Unicode)
    // ========================================================================

    @Nested
    class MediumAudit374Tests {

        private static final String ORDERS_JSON = """
                {
                  "Account": {
                    "Order": [
                      {
                        "OrderID": "order103",
                        "Product": [
                          {"Product Name": "Bowler Hat", "ProductID": 858383, "SKU": "0406654608", "Price": 34.45},
                          {"Product Name": "Trilby hat", "ProductID": 858236, "SKU": "0406634348", "Price": 21.67}
                        ]
                      },
                      {
                        "OrderID": "order104",
                        "Product": [
                          {"Product Name": "Bowler Hat", "ProductID": 858383, "SKU": "040657863", "Price": 34.45},
                          {"Product Name": "Cloak", "ProductID": 345664, "SKU": "0406654603", "Price": 107.99}
                        ]
                      }
                    ]
                  }
                }
                """;

        @Test
        void objectConstructorDynamicKeysAndGrouping() {
            JqValue orders = JqValues.parse(ORDERS_JSON);

            // Backtick and dynamic unquoted keys with multi-entry grouping
            JqValue grouped = eval("Account.Order.Product{`Product Name`: Price, SKU: Price}", orders);
            assertEquals(JqValues.parse("""
                    {
                      "Bowler Hat": [34.45, 34.45],
                      "Trilby hat": 21.67,
                      "Cloak": 107.99,
                      "0406654608": 34.45,
                      "0406634348": 21.67,
                      "040657863": 34.45,
                      "0406654603": 107.99
                    }
                    """), grouped);

            // Grouping vs mapping (.{...})
            assertEquals(JqValues.parse("""
                    {"order103": ["Bowler Hat", "Trilby hat"], "order104": ["Bowler Hat", "Cloak"]}
                    """), eval("Account.Order{OrderID: Product.\"Product Name\"}", orders));
            assertEquals(JqValues.parse("""
                    [{"order103": ["Bowler Hat", "Trilby hat"]}, {"order104": ["Bowler Hat", "Cloak"]}]
                    """), eval("Account.Order.{OrderID: Product.\"Product Name\"}", orders));

            // Indexing scalar vs grouped array inside grouping value
            assertEquals(JqValues.parse("""
                    {"858383": 34.45, "858236": 21.67, "345664": 107.99}
                    """), eval("Account.Order.Product{$string(ProductID): (Price)[0]}", orders));

            // Phone grouping with $join over auto-mapped field
            assertEquals(JqValues.parse("""
                    {
                      "home": "0203 544 1234",
                      "office": "01962 001234, 01962 001235",
                      "mobile": "077 7700 1234",
                      "phone": ["0203 544 1234", "01962 001234", "01962 001235", "077 7700 1234"]
                    }
                    """), eval("Phone{type: $join(number, ', '), 'phone': number}"));

            // Non-string key and duplicate key errors
            assertThrows(RuntimeException.class,
                    () -> eval("Account.Order.Product{ProductID: 'x'}", orders));
            assertThrows(RuntimeException.class,
                    () -> eval("Account.Order.Product{$.\"Product Name\": Price, $.\"Product Name\": Price}", orders));

            // Empty block entry omitted; missing base .{...} returns null
            assertEquals(JqValues.parse("{}"), eval("{\"test\": ()}", JqNull.NULL));
            assertEquals(JqNull.NULL, eval("Missing.{}"));
        }

        @Test
        void parseDepthLimitPreventsStackOverflow() {
            String deepParens = "(".repeat(300) + "1" + ")".repeat(300);
            assertThrows(JsonataException.class, () -> JsonataCompiler.compile(deepParens));

            String deepPath = "a" + ".b".repeat(300);
            assertThrows(JsonataException.class, () -> JsonataCompiler.compile(deepPath));

            String deepUnary = "-".repeat(300) + "1";
            assertThrows(JsonataException.class, () -> JsonataCompiler.compile(deepUnary));
        }

        @Test
        void commentsEmptyBlockUnaryPlusAndKeywordFields() {
            // /* ... */ block comments
            assertEquals(JqNumber.of(3), eval("/* lead */ 1 + /* multi\nline */ 2 /**/", JqNull.NULL));
            assertEquals(JqNull.NULL, eval("/* comment only */", JqNull.NULL));
            assertThrows(JsonataException.class, () -> JsonataCompiler.compile("/* unterminated"));
            assertThrows(JsonataException.class, () -> JsonataCompiler.compile("/*/"));

            // Empty block ()
            assertEquals(JqNull.NULL, eval("()", JqNull.NULL));

            // Unary +
            assertEquals(JqNumber.of(5), eval("+5", JqNull.NULL));
            assertEquals(JqNumber.of(28), eval("+Age"));
            assertEquals(JqNull.NULL, eval("+Missing"));
            assertEquals(JqString.of("home"), eval("Phone[+0].type"));

            // Keyword field names after '.'
            JqValue kw = JqValues.parse("""
                    {"obj": {"in": 1, "not": 2, "true": 3, "false": 4, "null": 5, "and": 6, "or": 7}}
                    """);
            assertEquals(JqNumber.of(1), eval("obj.in", kw));
            assertEquals(JqNumber.of(2), eval("obj.not", kw));
            assertEquals(JqNumber.of(3), eval("obj.true", kw));
            assertEquals(JqNumber.of(4), eval("obj.false", kw));
            assertEquals(JqNumber.of(5), eval("obj.null", kw));
            assertEquals(JqNumber.of(6), eval("obj.and", kw));
            assertEquals(JqNumber.of(7), eval("obj.or", kw));
        }

        @Test
        void mappedArrayStepsKeepArrayAndLeadingQuotedSelectors() {
            JqValue nested = JqValues.parse("""
                    {"foo": {"blah": [{"baz": {"fud": "hello"}}, {"baz": {"fud": "world"}}]}}
                    """);
            assertEquals(JqValues.parse("[[\"hello\",\"hello\"],[\"world\",\"world\"]]"),
                    eval("foo.blah.baz.[fud, fud]", nested));
            assertEquals(JqValues.parse("[\"hello\",\"world\"]"),
                    eval("\"foo\".\"blah\".\"baz\".\"fud\"", nested));
            assertEquals(JqValues.parse("[\"hello\",\"world\"]"),
                    eval("\"foo\".**.fud", nested));

            // Keep-array [] postfix prevents singleton unwrap
            JqValue single = JqValues.parse("[{\"value\": 3, \"ts\": 100}]");
            assertEquals(JqValues.parse("[3,100]"), eval("$.[value, ts]", single));
            assertEquals(JqValues.parse("[[3,100]]"), eval("$.[value, ts][]", single));
        }

        @Test
        void controlCharEscapingInStringLiterals() {
            assertEquals(JqString.of("a\bb\fc\u0000\u0001\u001f"),
                    eval("'a\\bb\\fc\\u0000\\u0001\\u001f'", JqNull.NULL));
            assertEquals(JqNumber.of(6),
                    eval("$length('a\\bb\\fc\\u0001')", JqNull.NULL));
        }

        @Test
        void unicodeCodePointStringFunctions() {
            // $length counts Unicode code points, not UTF-16 code units
            assertEquals(JqNumber.of(1), eval("$length('𝄞')", JqNull.NULL));
            assertEquals(JqNumber.of(1), eval("$length('\\uD834\\uDD1E')", JqNull.NULL));
            assertEquals(JqNumber.of(2), eval("$length('𝄞💩')", JqNull.NULL));

            // $substring slices by Unicode code points
            assertEquals(JqString.of("𝄞"), eval("$substring('𝄞💩', 0, 1)", JqNull.NULL));
            assertEquals(JqString.of("💩"), eval("$substring('𝄞💩', 1, 1)", JqNull.NULL));
            assertEquals(JqString.of("😁"), eval("$substring('😂😁😀', -2, 1)", JqNull.NULL));

            // $pad measures and slices by Unicode code points
            assertEquals(JqString.of("a𝄞💩    "), eval("$pad('a𝄞💩', 7)", JqNull.NULL));
            assertEquals(JqString.of("     𝄞💩"), eval("$pad('𝄞💩', -7)", JqNull.NULL));
            assertEquals(JqString.of("a𝄞💩💩💩💩💩"), eval("$pad('a𝄞💩', 7, '💩')", JqNull.NULL));
            assertEquals(JqString.of("foo𝄞+𝄞+𝄞"), eval("$pad('foo', 8, '𝄞+')", JqNull.NULL));
        }
    }
}

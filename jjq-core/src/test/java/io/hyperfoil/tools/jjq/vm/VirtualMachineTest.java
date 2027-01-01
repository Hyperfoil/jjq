package io.hyperfoil.tools.jjq.vm;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.value.*;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VirtualMachineTest {

    private List<JqValue> vm(String filter, String inputJson) {
        JqProgram program = JqProgram.compile(filter);
        return program.applyAll(JqValues.parse(inputJson));
    }

    private JqValue vmOne(String filter, String inputJson) {
        List<JqValue> results = vm(filter, inputJson);
        assertEquals(1, results.size(), "Expected 1 result for '%s' on '%s', got %d".formatted(filter, inputJson, results.size()));
        return results.getFirst();
    }

    @Nested
    class Identity {
        @Test void identity() { assertEquals(JqNumber.of(42), vmOne(".", "42")); }
        @Test void identityNull() { assertEquals(JqNull.NULL, vmOne(".", "null")); }
        @Test void identityString() { assertEquals(JqString.of("hello"), vmOne(".", "\"hello\"")); }
    }

    @Nested
    class FieldAccess {
        @Test void simpleField() { assertEquals(JqNumber.of(1), vmOne(".a", "{\"a\":1,\"b\":2}")); }
        @Test void chainedField() { assertEquals(JqNumber.of(3), vmOne(".a.b", "{\"a\":{\"b\":3}}")); }
        @Test void missingField() { assertEquals(JqNull.NULL, vmOne(".missing", "{\"a\":1}")); }
    }

    @Nested
    class Pipe {
        @Test void simplePipe() { assertEquals(JqNumber.of(3), vmOne(".a | . + 1", "{\"a\":2}")); }

        @Test void pipeWithIteration() {
            List<JqValue> results = vm(".[] | . * 2", "[1,2,3]");
            assertEquals(3, results.size());
            assertEquals(JqNumber.of(2), results.get(0));
            assertEquals(JqNumber.of(4), results.get(1));
            assertEquals(JqNumber.of(6), results.get(2));
        }
    }

    @Nested
    class Comma {
        @Test void commaExpr() {
            List<JqValue> results = vm(".a, .b", "{\"a\":1,\"b\":2}");
            assertEquals(2, results.size());
            assertEquals(JqNumber.of(1), results.get(0));
            assertEquals(JqNumber.of(2), results.get(1));
        }
    }

    @Nested
    class Iteration {
        @Test void arrayIteration() {
            List<JqValue> results = vm(".[]", "[1,2,3]");
            assertEquals(3, results.size());
            assertEquals(JqNumber.of(1), results.get(0));
            assertEquals(JqNumber.of(2), results.get(1));
            assertEquals(JqNumber.of(3), results.get(2));
        }

        @Test void objectIteration() {
            List<JqValue> results = vm(".[]", "{\"a\":1,\"b\":2}");
            assertEquals(2, results.size());
            assertEquals(JqNumber.of(1), results.get(0));
            assertEquals(JqNumber.of(2), results.get(1));
        }
    }

    @Nested
    class Arithmetic {
        @Test void add() { assertEquals(JqNumber.of(3), vmOne(". + 1", "2")); }
        @Test void sub() { assertEquals(JqNumber.of(4), vmOne(". - 1", "5")); }
        @Test void mul() { assertEquals(JqNumber.of(12), vmOne(". * 3", "4")); }
        @Test void div() { assertEquals(JqNumber.of(5), vmOne(". / 2", "10")); }
        @Test void mod() { assertEquals(JqNumber.of(1), vmOne(". % 3", "7")); }
        @Test void negate() { assertEquals(JqNumber.of(-5), vmOne("-.", "5")); }
    }

    @Nested
    class Comparison {
        @Test void eq() { assertEquals(JqBoolean.TRUE, vmOne(". == 1", "1")); }
        @Test void neq() { assertEquals(JqBoolean.TRUE, vmOne(". != 1", "2")); }
        @Test void lt() { assertEquals(JqBoolean.TRUE, vmOne(". < 2", "1")); }
        @Test void gt() { assertEquals(JqBoolean.FALSE, vmOne(". > 2", "1")); }
    }

    @Nested
    class ArrayConstruction {
        @Test void emptyArray() { assertEquals(JqArray.EMPTY, vmOne("[]", "null")); }

        @Test void arrayConstruct() {
            JqValue result = vmOne("[.a, .b]", "{\"a\":1,\"b\":2}");
            assertEquals(JqValues.parse("[1,2]"), result);
        }

        @Test void arrayWithIteration() {
            JqValue result = vmOne("[.[] | . * 2]", "[1,2,3]");
            assertEquals(JqValues.parse("[2,4,6]"), result);
        }

        @Test void arrayWithSelectAndMap() {
            JqValue result = vmOne("[.[] | select(. > 5) | . * 2]", "[1,3,6,8,10]");
            assertEquals(JqValues.parse("[12,16,20]"), result);
        }
    }

    @Nested
    class IfThenElse {
        @Test void ifTrue() { assertEquals(JqString.of("yes"), vmOne("if true then \"yes\" else \"no\" end", "null")); }
        @Test void ifFalse() { assertEquals(JqString.of("no"), vmOne("if false then \"yes\" else \"no\" end", "null")); }
        @Test void elif() { assertEquals(JqString.of("two"), vmOne("if . == 1 then \"one\" elif . == 2 then \"two\" else \"other\" end", "2")); }

        @Test void elifWithGeneratorInArrayCollect() {
            assertEquals(JqValues.parse("[10,20,21,30]"),
                    vmOne("[.[] | if . == 1 then 10 elif . == 2 then (20, 21) else 30 end]", "[1,2,3]"));
        }
    }

    @Nested
    class Variables {
        @Test void variableBinding() {
            assertEquals(JqNumber.of(2), vmOne(". as $x | $x + 1", "1"));
        }

        @Test void variableUsedInElifTreeWalker() {
            String filter = ". as $x | if $x == null then \"n\" elif ($x | type) == \"string\" then $x elif ($x | type) == \"array\" then ($x | join(\",\")) else \"other\" end";
            assertEquals(JqString.of("a,b"), vmOne(filter, "[\"a\",\"b\"]"));
            assertEquals(JqString.of("hi"), vmOne(filter, "\"hi\""));
            assertEquals(JqString.of("n"), vmOne(filter, "null"));
            assertEquals(JqString.of("other"), vmOne(filter, "42"));
        }

        @Test void variableUsedInAlternativeTreeWalker() {
            assertEquals(JqString.of("a,b"), vmOne(". as $x | (null // ($x | join(\",\")))", "[\"a\",\"b\"]"));
        }

        @Test void variableUsedInIndexWithGenerator() {
            assertEquals(List.of(JqNumber.of(10), JqNumber.of(20)),
                    vm(". as $x | [10, 20, 30][($x, $x + 1)]", "0"));
        }

        @Test void shadowedVariablePreservesOuterScope() {
            assertEquals(JqNumber.of(1), vmOne("1 as $x | (2 as $x | $x) as $_ | $x", "null"));
            assertEquals(JqValues.parse("[2,1]"), vmOne("[1 as $x | ((2 as $x | $x), $x)]", "null"));
            assertEquals(JqNumber.of(2), vmOne("1 as $x | ($x + 1) as $x | $x", "null"));
        }

        @Test void nestedReducePreservesOuterAccumulatorAndVariable() {
            assertEquals(JqNumber.of(63),
                    vmOne("reduce ([1, 2][]) as $x (0; . + (reduce ([10, 20][]) as $x (0; . + $x)) + $x)", "null"));
            assertEquals(JqNumber.of(16),
                    vmOne("5 as $x | reduce ([$x, $x + 1][]) as $x ($x; . + $x)", "null"));
        }
    }

    @Nested
    class ReduceExpr {
        @Test void reduceSum() {
            assertEquals(JqNumber.of(6), vmOne("reduce .[] as $x (0; . + $x)", "[1,2,3]"));
        }

        @Test void reduceConcat() {
            assertEquals(JqString.of("abc"), vmOne("reduce .[] as $x (\"\"; . + $x)", "[\"a\",\"b\",\"c\"]"));
        }
    }

    @Nested
    class TryCatch {
        @Test void tryCatchError() {
            assertEquals(JqString.of("caught"), vmOne("try error catch \"caught\"", "null"));
        }
    }

    @Nested
    class Builtins {
        @Test void length() { assertEquals(JqNumber.of(3), vmOne("length", "[1,2,3]")); }
        @Test void type() { assertEquals(JqString.of("number"), vmOne("type", "1")); }
        @Test void keys() { assertEquals(JqValues.parse("[\"a\",\"b\"]"), vmOne("keys", "{\"b\":2,\"a\":1}")); }
        @Test void add() { assertEquals(JqNumber.of(6), vmOne("add", "[1,2,3]")); }
        @Test void map() { assertEquals(JqValues.parse("[2,3,4]"), vmOne("map(. + 1)", "[1,2,3]")); }
        @Test void select() { assertEquals(JqValues.parse("[3,4]"), vmOne("[.[] | select(. > 2)]", "[1,2,3,4]")); }
        @Test void sort() { assertEquals(JqValues.parse("[1,2,3]"), vmOne("sort", "[3,1,2]")); }
        @Test void reverse() { assertEquals(JqValues.parse("[3,2,1]"), vmOne("reverse", "[1,2,3]")); }
        @Test void tostring() { assertEquals(JqString.of("42"), vmOne("tostring", "42")); }
        @Test void values() { assertEquals(JqValues.parse("{\"a\":1,\"b\":2}"), vmOne("values", "{\"a\":1,\"b\":2}")); }
        @Test void notTrue() { assertEquals(JqBoolean.FALSE, vmOne("not", "true")); }
        @Test void notFalse() { assertEquals(JqBoolean.TRUE, vmOne("not", "false")); }
        @Test void tonumber() { assertEquals(JqNumber.of(42), vmOne("tonumber", "\"42\"")); }
        @Test void min() { assertEquals(JqNumber.of(1), vmOne("min", "[3,1,2]")); }
        @Test void max() { assertEquals(JqNumber.of(3), vmOne("max", "[3,1,2]")); }
        @Test void flatten() { assertEquals(JqValues.parse("[1,2,3,4]"), vmOne("flatten", "[[1,2],[3,[4]]]")); }
        @Test void unique() { assertEquals(JqValues.parse("[1,2,3]"), vmOne("unique", "[3,1,2,1,3]")); }
        @Test void floor() { assertEquals(JqNumber.of(3), vmOne("floor", "3.7")); }
        @Test void ceil() { assertEquals(JqNumber.of(4), vmOne("ceil", "3.2")); }
        @Test void round() { assertEquals(JqNumber.of(4), vmOne("round", "3.5")); }
        @Test void abs() { assertEquals(JqNumber.of(5), vmOne("abs", "-5")); }
        @Test void tojson() { assertEquals(JqString.of("[1,2]"), vmOne("tojson", "[1,2]")); }
        @Test void fromjson() { assertEquals(JqValues.parse("[1,2]"), vmOne("fromjson", "\"[1,2]\"")); }
    }

    @Nested
    class SignedZero {
        // Genuine -0.0 enters through input documents (program literals
        // cannot spell it). jq 1.8.1 behaviors pinned here.
        @Test void passthrough() {
            assertEquals("-0", vmOne(".neg", "{\"neg\":-0}").toJsonString());
        }

        @Test void equalsZero() {
            assertEquals(JqBoolean.TRUE, vmOne(".neg == 0", "{\"neg\":-0}"));
            assertEquals(JqBoolean.TRUE, vmOne("0 == .neg", "{\"neg\":-0}"));
        }

        @Test void uniqueDedupes() {
            assertEquals(JqValues.parse("[-0]"), vmOne("unique", "[-0,0,0]"));
        }

        @Test void sortKeepsOrder() {
            assertEquals(JqValues.parse("[-0,0]"), vmOne("sort", "[-0,0]"));
            assertEquals(JqValues.parse("[0,-0]"), vmOne("sort", "[0,-0]"));
        }

        @Test void groupBySingle() {
            assertEquals(JqValues.parse("[[-0,0]]"), vmOne("group_by(.)", "[-0,0]"));
        }

        @Test void minMax() {
            assertEquals(JqValues.parse("-0"), vmOne("min", "[-0,0]"));
            assertEquals(JqValues.parse("0"), vmOne("max", "[-0,0]"));
        }

        @Test void tostringPreserves() {
            assertEquals(JqString.of("-0"), vmOne("tostring", "-0"));
        }

        @Test void interpolationPreserves() {
            assertEquals(JqString.of("-0"), vmOne("\"\\(.a)\"", "{\"a\":-0}"));
        }

        @Test void tonumberPreserves() {
            assertEquals(JqValues.parse("-0"), vmOne("tonumber", "\"-0\""));
            assertEquals(JqValues.parse("-0"), vmOne("tonumber", "\"-0.0\""));
        }

        @Test void floorCeilPreserve() {
            assertEquals(JqValues.parse("-0"), vmOne("floor", "-0"));
            assertEquals(JqValues.parse("-0"), vmOne("ceil", "-0"));
        }

        @Test void roundPreserves() {
            assertEquals(JqValues.parse("-0"), vmOne("round", "-0"));
            assertEquals(JqValues.parse("-0"), vmOne("round", "-0.4"));
        }

        @Test void absPreserves() {
            assertEquals(JqValues.parse("-0"), vmOne("abs", "-0"));
        }

        @Test void sqrtPreserves() {
            assertEquals(JqValues.parse("-0"), vmOne("sqrt", "-0"));
        }

        @Test void negateNormalizes() {
            assertEquals(JqValues.parse("0"), vmOne("-.", "-0"));
        }

        @Test void arithmeticPreserves() {
            assertEquals(JqValues.parse("-0"), vmOne(". * -1", "0"));
            assertEquals(JqValues.parse("-0"), vmOne(". * 2", "-0"));
        }
    }

    @Nested
    class CompoundFieldAccess {
        @Test void dotField2() {
            assertEquals(JqNumber.of(3), vmOne(".a.b", "{\"a\":{\"b\":3}}"));
        }

        @Test void dotField2Missing() {
            assertEquals(JqNull.NULL, vmOne(".a.b", "{\"a\":{\"c\":1}}"));
        }

        @Test void dotField2NullIntermediate() {
            assertEquals(JqNull.NULL, vmOne(".a.b", "{\"x\":1}"));
        }

        @Test void dotField2UsesOptimizedOpcode() {
            JqProgram program = JqProgram.compile(".a.b");
            String asm = program.getBytecode().disassemble();
            assertTrue(asm.contains("DOT_FIELD2"), "Should use DOT_FIELD2 opcode: " + asm);
        }
    }

    @Nested
    class InlinedBuiltinOpcodes {
        @Test void lengthUsesInlinedOpcode() {
            JqProgram program = JqProgram.compile("length");
            String asm = program.getBytecode().disassemble();
            assertTrue(asm.contains("BUILTIN_LENGTH"), "Should use BUILTIN_LENGTH: " + asm);
        }

        @Test void typeUsesInlinedOpcode() {
            JqProgram program = JqProgram.compile("type");
            String asm = program.getBytecode().disassemble();
            assertTrue(asm.contains("BUILTIN_TYPE"), "Should use BUILTIN_TYPE: " + asm);
        }

        @Test void sortUsesInlinedOpcode() {
            JqProgram program = JqProgram.compile("sort");
            String asm = program.getBytecode().disassemble();
            assertTrue(asm.contains("BUILTIN_SORT"), "Should use BUILTIN_SORT: " + asm);
        }

        @Test void emptyProducesNoOutput() {
            List<JqValue> results = vm("empty", "null");
            assertTrue(results.isEmpty());
        }
    }

    @Nested
    class Disassembly {
        @Test void disassemble() {
            JqProgram program = JqProgram.compile(".a | . + 1");
            Bytecode bc = program.getBytecode();
            String asm = bc.disassemble();
            assertNotNull(asm);
            assertTrue(asm.contains("DOT_FIELD"));
            assertTrue(asm.contains("SET_INPUT"));
            assertTrue(asm.contains("ADD"));
            assertTrue(asm.contains("OUTPUT"));
        }
    }

    @Nested
    class CollectField {
        private String asm(String filter) {
            return JqProgram.compile(filter).getBytecode().disassemble();
        }

        private List<JqValue> nums(String filter, String inputJson) {
            return vm(filter, inputJson);
        }

        private void assertCollect(String filter, String inputJson, JqValue... expected) {
            assertEquals(JqArray.of(java.util.List.of(expected)), vmOne(filter, inputJson));
        }

        @Test void emitsForDotBody() {
            String dis = asm("[.[] | .b]");
            assertTrue(dis.contains("COLLECT_FIELD"), "expected COLLECT_FIELD in:\n" + dis);
        }

        @Test void emitsForBracketStringBody() {
            String dis = asm("[.[] | .[\"b\"]]");
            assertTrue(dis.contains("COLLECT_FIELD"), "expected COLLECT_FIELD in:\n" + dis);
        }

        @Test void emitsForNestedSource() {
            String dis = asm("[.a[] | .b]");
            assertTrue(dis.contains("COLLECT_FIELD"), "expected COLLECT_FIELD in:\n" + dis);
        }

        @Test void keepsGeneralForChainedBody() {
            String dis = asm("[.[] | .a.b]");
            assertFalse(dis.contains("COLLECT_FIELD"), "chained body must stay general:\n" + dis);
            assertTrue(dis.contains("COLLECT_ITERATE"), "expected COLLECT_ITERATE in:\n" + dis);
        }

        @Test void keepsGeneralForArithBody() {
            String dis = asm("[.[] | . + 1]");
            assertFalse(dis.contains("COLLECT_FIELD"), "arith body must stay general:\n" + dis);
            assertTrue(dis.contains("COLLECT_ITERATE"), "expected COLLECT_ITERATE in:\n" + dis);
        }

        @Test void keepsGeneralForVariableIndex() {
            String dis = asm("[.[] | .[$k]]");
            assertFalse(dis.contains("COLLECT_FIELD"), "variable index must stay general:\n" + dis);
        }

        @Test void dotUniform() {
            assertCollect("[.[] | .b]", "[{\"a\":1,\"b\":2},{\"a\":3,\"b\":4}]",
                    JqNumber.of(2), JqNumber.of(4));
        }

        @Test void bracketUniform() {
            assertCollect("[.[] | .[\"b\"]]", "[{\"a\":1,\"b\":2},{\"a\":3,\"b\":4}]",
                    JqNumber.of(2), JqNumber.of(4));
        }

        @Test void nestedSource() {
            assertCollect("[.a[] | .b]", "{\"a\":[{\"b\":1},{\"b\":2}]}",
                    JqNumber.of(1), JqNumber.of(2));
        }

        @Test void heterogeneousMissingKeys() {
            assertCollect("[.[] | .a]", "[{\"a\":1},{\"b\":2},{\"a\":3}]",
                    JqNumber.of(1), JqNull.NULL, JqNumber.of(3));
            assertCollect("[.[] | .[\"a\"]]", "[{\"a\":1},{\"b\":2},{\"a\":3}]",
                    JqNumber.of(1), JqNull.NULL, JqNumber.of(3));
        }

        @Test void alternatingLayouts() {
            // Exercises layout-cache replacement: A,B,A with disjoint keys.
            String in = "[{\"a\":1,\"x\":0},{\"b\":2,\"y\":0},{\"a\":3,\"x\":1}]";
            assertCollect("[.[] | .a]", in, JqNumber.of(1), JqNull.NULL, JqNumber.of(3));
            assertCollect("[.[] | .b]", in, JqNull.NULL, JqNumber.of(2), JqNull.NULL);
        }

        @Test void nullElements() {
            assertCollect("[.[] | .a]", "[{\"a\":1},null,{\"a\":2}]",
                    JqNumber.of(1), JqNull.NULL, JqNumber.of(2));
        }

        @Test void emptyAndNullSource() {
            assertEquals(JqArray.EMPTY, vmOne("[.[] | .a]", "[]"));
            assertEquals(JqArray.EMPTY, vmOne("[.[] | .a]", "null"));
        }

        @Test void wideObjects() {
            // > HASH_THRESHOLD (32): exercises hash-based positional resolution.
            var sb = new StringBuilder("[");
            for (int o = 0; o < 3; o++) {
                if (o > 0) sb.append(',');
                sb.append('{');
                for (int k = 0; k < 40; k++) {
                    if (k > 0) sb.append(',');
                    sb.append("\"k%02d\":%d".formatted(k, o * 100 + k));
                }
                sb.append('}');
            }
            sb.append(']');
            assertCollect("[.[] | .[\"k39\"]]", sb.toString(),
                    JqNumber.of(39), JqNumber.of(139), JqNumber.of(239));
            assertCollect("[.[] | .k00]", sb.toString(),
                    JqNumber.of(0), JqNumber.of(100), JqNumber.of(200));
        }

        @Test void mapBackedElements() {
            // Adapter-wrapped (map-backed) objects take the slow path — must stay correct.
            // Note: plain Map (not LinkedHashMap) forces external-map mode.
            var arr = JqArray.of(java.util.List.of(
                    JqObject.ofTrusted(java.util.Map.of("a", JqNumber.of(1))),
                    JqObject.ofTrusted(java.util.Map.of("b", JqNumber.of(2)))));
            var prog = JqProgram.compile("[.[] | .a]");
            assertEquals(List.of(JqArray.of(java.util.List.of(JqNumber.of(1), JqNull.NULL))),
                    prog.applyAll((JqValue) arr));
            var prog2 = JqProgram.compile("[.[] | .[\"b\"]]");
            assertEquals(List.of(JqArray.of(java.util.List.of(JqNull.NULL, JqNumber.of(2)))),
                    prog2.applyAll((JqValue) arr));
        }

        @Test void errorParityDot() {
            RuntimeException unfused = assertThrows(RuntimeException.class, () -> vm(".b", "1"));
            RuntimeException fused = assertThrows(RuntimeException.class, () -> vm("[.[] | .b]", "[1]"));
            assertEquals(unfused.getClass(), fused.getClass());
            assertEquals(unfused.getMessage(), fused.getMessage());
        }

        @Test void errorParityBracket() {
            RuntimeException unfused = assertThrows(RuntimeException.class, () -> vm(".[\"b\"]", "1"));
            RuntimeException fused = assertThrows(RuntimeException.class, () -> vm("[.[] | .[\"b\"]]", "[1]"));
            assertEquals(unfused.getClass(), fused.getClass());
            assertEquals(unfused.getMessage(), fused.getMessage());
        }

        @Test void errorParityNonArray() {
            RuntimeException each = assertThrows(RuntimeException.class, () -> vm(".[]", "1"));
            RuntimeException fused = assertThrows(RuntimeException.class, () -> vm("[.[] | .a]", "1"));
            assertEquals(each.getClass(), fused.getClass());
            assertEquals(each.getMessage(), fused.getMessage());
        }

        @Test void uniformSingleElementPresentAndAbsent() {
            assertCollect("[.[] | .a]", "[{\"a\":42,\"b\":1}]", JqNumber.of(42));
            assertCollect("[.[] | .missing]", "[{\"a\":42,\"b\":1}]", JqNull.NULL);
            assertCollect("[.[] | .[\"missing\"]]", "[{\"a\":42,\"b\":1}]", JqNull.NULL);
        }

        @Test void uniformSharedKeysLargePresentAndAbsent() {
            int count = 64;
            String[] sharedKeys = {"id", "metric", "tag"};
            var items = new java.util.ArrayList<JqValue>(count);
            var expectedMetrics = new JqValue[count];
            var expectedMissing = new JqValue[count];
            for (int i = 0; i < count; i++) {
                items.add(JqObject.ofArrays(sharedKeys,
                        new JqValue[]{JqNumber.of(i), JqNumber.of(i * 10), JqString.of("t")}, 3));
                expectedMetrics[i] = JqNumber.of(i * 10);
                expectedMissing[i] = JqNull.NULL;
            }
            JqValue arr = JqArray.of(items);
            assertEquals(List.of(JqArray.of(List.of(expectedMetrics))),
                    JqProgram.compile("[.[] | .metric]").applyAll(arr));
            assertEquals(List.of(JqArray.of(List.of(expectedMissing))),
                    JqProgram.compile("[.[] | .absent]").applyAll(arr));
        }

        @Test void midArrayDivergenceAfterUniformPrefix() {
            String[] keysA = {"a", "b"};
            String[] keysB = {"b", "a"};
            JqObject a1 = JqObject.ofArrays(keysA, new JqValue[]{JqNumber.of(1), JqNumber.of(10)}, 2);
            JqObject a2 = JqObject.ofArrays(keysA, new JqValue[]{JqNumber.of(2), JqNumber.of(20)}, 2);
            JqObject a3 = JqObject.ofArrays(keysA, new JqValue[]{JqNumber.of(3), JqNumber.of(30)}, 2);
            JqObject b1 = JqObject.ofArrays(keysB, new JqValue[]{JqNumber.of(40), JqNumber.of(4)}, 2);
            JqObject mapElem = JqObject.ofTrusted(java.util.Map.of("a", JqNumber.of(5), "x", JqNumber.of(50)));

            // Uniform prefix -> different schema -> null -> map-backed -> back to shared keys
            JqValue mixed = JqArray.of(List.of(a1, a2, b1, JqNull.NULL, mapElem, a3));

            // Present on element 0 (idx >= 0 fast path hands off at index 2)
            assertEquals(List.of(JqArray.of(List.of(
                    JqNumber.of(1), JqNumber.of(2), JqNumber.of(4), JqNull.NULL, JqNumber.of(5), JqNumber.of(3)))),
                    JqProgram.compile("[.[] | .a]").applyAll(mixed));

            // Absent on element 0 (idx < 0 fast path hands off at index 2, hits mapElem at index 4)
            assertEquals(List.of(JqArray.of(List.of(
                    JqNull.NULL, JqNull.NULL, JqNull.NULL, JqNull.NULL, JqNumber.of(50), JqNull.NULL))),
                    JqProgram.compile("[.[] | .x]").applyAll(mixed));

            // Uniform prefix followed by non-object error preserves exact dot vs bracket error semantics
            JqValue withError = JqArray.of(List.of(a1, a2, JqNumber.of(99)));
            RuntimeException unfusedDot = assertThrows(RuntimeException.class, () -> vm(".a", "99"));
            RuntimeException fusedDotPresent = assertThrows(RuntimeException.class,
                    () -> JqProgram.compile("[.[] | .a]").applyAll(withError));
            assertEquals(unfusedDot.getClass(), fusedDotPresent.getClass());
            assertEquals(unfusedDot.getMessage(), fusedDotPresent.getMessage());

            RuntimeException unfusedDotMissing = assertThrows(RuntimeException.class, () -> vm(".x", "99"));
            RuntimeException fusedDotMissing = assertThrows(RuntimeException.class,
                    () -> JqProgram.compile("[.[] | .x]").applyAll(withError));
            assertEquals(unfusedDotMissing.getClass(), fusedDotMissing.getClass());
            assertEquals(unfusedDotMissing.getMessage(), fusedDotMissing.getMessage());

            RuntimeException unfusedBracket = assertThrows(RuntimeException.class, () -> vm(".[\"x\"]", "99"));
            RuntimeException fusedBracketMissing = assertThrows(RuntimeException.class,
                    () -> JqProgram.compile("[.[] | .[\"x\"]]").applyAll(withError));
            assertEquals(unfusedBracket.getClass(), fusedBracketMissing.getClass());
            assertEquals(unfusedBracket.getMessage(), fusedBracketMissing.getMessage());
        }
    }

    @Nested
    class ConstantFolding {
        @Test void foldArithmetic() {
            // 2 + 3 should be folded to 5 at compile time
            JqProgram program = JqProgram.compile("2 + 3");
            Bytecode bc = program.getBytecode();
            String asm = bc.disassemble();
            // Should have PUSH_CONST 5, not PUSH_CONST 2, PUSH_CONST 3, ADD
            assertFalse(asm.contains("ADD"), "ADD should be folded away: " + asm);
            assertEquals(JqNumber.of(5), vmOne("2 + 3", "null"));
        }

        @Test void foldComparison() {
            // 1 < 2 should be folded to true
            JqProgram program = JqProgram.compile("1 < 2");
            Bytecode bc = program.getBytecode();
            String asm = bc.disassemble();
            // Verify no LT opcode in output (careful: "HALT" contains "LT")
            assertFalse(asm.lines().anyMatch(l -> l.trim().startsWith(l.trim().split(":")[0] + ":") && l.contains(": LT ")),
                    "LT opcode should be folded away");
            // Simpler: just verify the bytecode is small (3 instructions: PUSH_TRUE, OUTPUT, HALT)
            assertEquals(3, program.getBytecode().size(), "Should have 3 instructions after folding");
            assertEquals(JqBoolean.TRUE, vmOne("1 < 2", "null"));
        }

        @Test void noFoldWithInput() {
            // . + 1 cannot be folded (depends on input)
            JqProgram program = JqProgram.compile(". + 1");
            Bytecode bc = program.getBytecode();
            String asm = bc.disassemble();
            assertTrue(asm.contains("ADD"), "ADD should NOT be folded: " + asm);
        }
    }

    @Nested
    class FusedIntegralOverflow {
        @Test void reduceAddOverflowFallsBack() {
            assertEquals("9223372036854775808",
                    vmOne("reduce .[] as $x (0; . + $x)", "[9223372036854775807, 1]").toJsonString());
        }

        @Test void reduceMulOverflowFallsBack() {
            assertEquals("18446744073709551614",
                    vmOne("reduce .[] as $x (1; . * $x)", "[9223372036854775807, 2]").toJsonString());
        }

        @Test void reduceBeyondLongIntegerDoesNotTruncate() {
            assertEquals("100000000000000000001",
                    vmOne("reduce .[] as $x (0; . + $x)", "[100000000000000000000, 1]").toJsonString());
        }

        @Test void collectIterateMulOverflowFallsBack() {
            assertEquals("[18446744073709551614]",
                    vmOne("[.[] | . * 2]", "[9223372036854775807]").toJsonString());
        }
    }

    @Nested
    class NativeFilterAndCallOptimizations {
        @Test void nativeHasStartsWithEndsWithOpcodesAndSemantics() {
            String hasAsm = JqProgram.compile(".a | has(\"k\")").getBytecode().disassemble();
            assertTrue(hasAsm.contains("BUILTIN_HAS"), hasAsm);
            assertFalse(hasAsm.contains("CALL_FUNC"), hasAsm);
            assertFalse(hasAsm.contains("SET_INPUT"), hasAsm);

            String swAsm = JqProgram.compile(".a | startswith(\"pre\")").getBytecode().disassemble();
            assertTrue(swAsm.contains("BUILTIN_STARTSWITH"), swAsm);
            assertFalse(swAsm.contains("CALL_FUNC"), swAsm);
            assertFalse(swAsm.contains("SET_INPUT"), swAsm);

            String ewAsm = JqProgram.compile(".a | endswith(\"suf\")").getBytecode().disassemble();
            assertTrue(ewAsm.contains("BUILTIN_ENDSWITH"), ewAsm);
            assertFalse(ewAsm.contains("CALL_FUNC"), ewAsm);
            assertFalse(ewAsm.contains("SET_INPUT"), ewAsm);

            assertEquals(JqBoolean.TRUE, vmOne("has(\"a\")", "{\"a\":null}"));
            assertEquals(JqBoolean.FALSE, vmOne("has(\"b\")", "{\"a\":null}"));
            assertEquals(JqBoolean.TRUE, vmOne("has(1)", "[10,20]"));
            assertEquals(JqBoolean.FALSE, vmOne("has(2)", "[10,20]"));
            assertEquals(JqBoolean.FALSE, vmOne("has(-1)", "[10,20]"));
            assertEquals(JqBoolean.FALSE, vmOne("has(4294967296)", "[10,20]"));
            assertEquals(List.of(JqBoolean.TRUE, JqBoolean.FALSE), vm("has(\"a\", \"z\")", "{\"a\":1}"));
            assertTrue(vm("has(empty)", "{\"a\":1}").isEmpty());
            assertThrows(RuntimeException.class, () -> vm("has(\"a\")", "42"));

            assertEquals(JqBoolean.TRUE, vmOne(".p as $p | .s | startswith($p)", "{\"s\":\"hello\",\"p\":\"he\"}"));
            assertEquals(JqBoolean.FALSE, vmOne(".p as $p | .s | endswith($p)", "{\"s\":\"hello\",\"p\":\"he\"}"));
            assertEquals(JqBoolean.TRUE, vmOne(".s | endswith(\"lo\")", "{\"s\":\"hello\"}"));
            assertThrows(RuntimeException.class, () -> vm("startswith(\"a\")", "42"));
            assertThrows(RuntimeException.class, () -> vm("endswith(\"a\")", "42"));
        }

        @Test void deferredJqStringStartsWithAndEndsWithEdgeCases() {
            String json = "{\"ascii\":\"cpu.util.avg\",\"utf8\":\"café-日本語-🚀\",\"esc\":\"a\\nb\\tc\",\"empty\":\"\"}";
            JqDocument doc = JqValues.parseDocument(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            assertEquals(JqBoolean.TRUE, JqProgram.compile(".ascii | startswith(\"cpu.\")").apply(doc));
            assertEquals(JqBoolean.FALSE, JqProgram.compile(".ascii | startswith(\"mem.\")").apply(doc));
            assertEquals(JqBoolean.TRUE, JqProgram.compile(".ascii | endswith(\".avg\")").apply(doc));
            assertEquals(JqBoolean.FALSE, JqProgram.compile(".ascii | endswith(\".p99\")").apply(doc));
            assertEquals(JqBoolean.TRUE, JqProgram.compile(".ascii | startswith(\"\")").apply(doc));
            assertEquals(JqBoolean.TRUE, JqProgram.compile(".ascii | endswith(\"\")").apply(doc));
            assertEquals(JqBoolean.FALSE, JqProgram.compile(".empty | startswith(\"a\")").apply(doc));
            assertEquals(JqBoolean.FALSE, JqProgram.compile(".empty | endswith(\"a\")").apply(doc));

            // Multi-byte UTF-8 and ASCII prefixes/suffixes on multi-byte deferred strings
            assertEquals(JqBoolean.TRUE, JqProgram.compile(".utf8 | startswith(\"caf\")").apply(doc));
            assertEquals(JqBoolean.TRUE, JqProgram.compile(".utf8 | startswith(\"café\")").apply(doc));
            assertEquals(JqBoolean.FALSE, JqProgram.compile(".utf8 | startswith(\"cafè\")").apply(doc));
            assertEquals(JqBoolean.TRUE, JqProgram.compile(".utf8 | endswith(\"🚀\")").apply(doc));
            assertEquals(JqBoolean.FALSE, JqProgram.compile(".utf8 | endswith(\"a\")").apply(doc));
            assertEquals(JqBoolean.FALSE, JqProgram.compile(".utf8 | endswith(\"é\")").apply(doc));

            // Escaped deferred string must decode before checking
            assertEquals(JqBoolean.TRUE, JqProgram.compile(".esc | startswith(\"a\\n\")").apply(doc));
            assertEquals(JqBoolean.TRUE, JqProgram.compile(".esc | endswith(\"\\tc\")").apply(doc));
            assertEquals(JqBoolean.FALSE, JqProgram.compile(".esc | startswith(\"a\\\\n\")").apply(doc));
        }

        @Test void selectWithInputModifyingAndGeneratorConditions() {
            // Generator inside input-modifying select condition + downstream stack reuse
            String data = "[{\"name\":\"hit\",\"arr\":[{\"v\":0},{\"v\":1},{\"v\":1}]},{\"name\":\"miss\",\"arr\":[{\"v\":0}]}]";
            assertEquals(List.of(JqString.of("hit"), JqString.of("hit")),
                    vm(".[] | select(.arr[] | .v == 1) | .name", data));

            // Nested select with input-modifying conditions
            String nested = "[{\"id\":1,\"a\":{\"b\":1,\"c\":2}},{\"id\":2,\"a\":{\"b\":0,\"c\":2}},{\"id\":3,\"a\":{\"b\":1,\"c\":3}}]";
            assertEquals(JqValues.parse("[1]"),
                    vmOne("[.[] | select((.a | select(.b == 1)) | .c == 2) | .id]", nested));

            // Collect-select-iterate fuses right-associative pipes (including modifiesInput cond & LOAD_VAR)
            String selAsm = JqProgram.compile("[.[] | select(.meta | .env == \"prod\" and .score > 40) | .id]")
                    .getBytecode().disassemble();
            assertTrue(selAsm.contains("COLLECT_SELECT_ITERATE"), selAsm);
            assertFalse(selAsm.contains("CALL_FUNC"), selAsm);

            String items = "[{\"id\":1,\"meta\":{\"env\":\"prod\",\"score\":50}},{\"id\":2,\"meta\":{\"env\":\"dev\",\"score\":90}}]";
            assertEquals(JqValues.parse("[1]"),
                    vmOne("[.[] | select(.meta | .env == \"prod\" and .score > 40) | .id]", items));

            // External variable in fused COLLECT_SELECT_ITERATE (LOAD_VAR inside collectIterateBody)
            var env = io.hyperfoil.tools.jjq.evaluator.Environment.withVariables(
                    java.util.Map.of("target", JqString.of("prod")));
            var progVar = JqProgram.compile("[.[] | select(.meta.env == $target) | .id]");
            assertEquals(JqValues.parse("[1]"), progVar.apply(JqValues.parse(items), env));

            // Object iteration in COLLECT_SELECT_ITERATE matches jq semantics
            assertEquals(JqValues.parse("[10]"),
                    vmOne("[.[] | select(.k == 1) | .v]", "{\"a\":{\"k\":1,\"v\":10},\"b\":{\"k\":2,\"v\":20}}"));
        }

        @Test void callFuncMultiOutputErrorRecoveryAndUserDefShadowing() {
            // Multi-output CALL_FUNC (exercises subExprFirst + subExprExtra backtracking)
            assertEquals(List.of(JqNumber.of(0), JqNumber.of(1), JqNumber.of(2)),
                    vm("range(3)", "null"));
            assertEquals(JqValues.parse("[10,11,12]"),
                    vmOne("[range(3) | . + 10]", "null"));

            // Partial output followed by error inside try-catch must not leak stale subExpr state
            assertEquals(JqValues.parse("[0,\"caught\",[0,1]]"),
                    vmOne("[(try (range(2) | if . == 1 then error(\"boom\") else . end) catch \"caught\"), [range(2)]]", "null"));

            // User-defined functions (singleFunction slot and multi-function HashMap promotion)
            assertEquals(JqValues.parse("[4,6]"),
                    vmOne("def dbl: . * 2; def keep: select(. > 1); [.[] | keep | dbl]", "[1,2,3]"));
            // User-defined function shadowing a builtin inside Environment
            var customEnv = new io.hyperfoil.tools.jjq.evaluator.Environment();
            customEnv.defineFunction("ltrimstr", 1, new io.hyperfoil.tools.jjq.evaluator.Environment.FuncDef(
                    "ltrimstr", List.of("x"), new io.hyperfoil.tools.jjq.ast.JqExpr.LiteralExpr(JqString.of("shadowed")), customEnv));
            var prog = JqProgram.compile("ltrimstr(\"a\")");
            assertEquals(JqString.of("bc"), prog.apply(JqString.of("abc")));
            assertEquals(JqString.of("shadowed"), prog.apply(JqString.of("abc"), customEnv));
            // Subsequent call without shadowing still works
            assertEquals(JqString.of("bc"), prog.apply(JqString.of("abc")));
        }
    }
}

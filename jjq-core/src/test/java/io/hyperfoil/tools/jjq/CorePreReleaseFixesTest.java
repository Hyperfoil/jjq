package io.hyperfoil.tools.jjq;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqDocument;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CorePreReleaseFixesTest {

    @Test
    void parseAllByteSliceStripsLeadingUtf8Bom() {
        byte[] payload = "\uFEFF{\"a\":1}\n{\"a\":2}\n".getBytes(StandardCharsets.UTF_8);
        byte[] padded = new byte[payload.length + 4];
        System.arraycopy(payload, 0, padded, 2, payload.length);

        List<JqValue> values = JqValues.parseAll(padded, 2, payload.length);
        assertEquals(2, values.size());
        assertEquals("{\"a\":1}", values.get(0).toJsonString());
        assertEquals("{\"a\":2}", values.get(1).toJsonString());
    }

    @Test
    void strictAndDocumentConvenienceOverloadsWork() throws Exception {
        byte[] sliceSource = "xx{\"k\":1}yy".getBytes(StandardCharsets.UTF_8);
        assertEquals("{\"k\":1}", JqValues.parseStrict(sliceSource, 2, 7).toJsonString());

        byte[] dupKeys = "{\"a\":1,\"a\":2}".getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(new ByteArrayInputStream(dupKeys),
                        ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.REJECT)));

        assertEquals(42, ((JqNumber) JqValues.parseStrict(
                new ByteArrayInputStream("42".getBytes(StandardCharsets.UTF_8)))).intValue());

        JqDocument docStream = JqValues.parseDocument(
                new ByteArrayInputStream("{\"x\":true}".getBytes(StandardCharsets.UTF_8)));
        assertEquals("{\"x\":true}", docStream.toJsonString());

        JqDocument strictDoc = JqValues.parseDocumentStrict("{\"x\":1}");
        assertEquals("{\"x\":1}", strictDoc.toJsonString());
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict("{\"x\":1} trailing"));

        JqDocument strictDocStream = JqValues.parseDocumentStrict(
                new ByteArrayInputStream("{\"x\":2}".getBytes(StandardCharsets.UTF_8)));
        assertEquals("{\"x\":2}", strictDocStream.toJsonString());
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict(
                        new ByteArrayInputStream(dupKeys),
                        ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.REJECT)));
    }

    @Test
    void absAndLengthHandleLongMinValueBigIntegerNegativeZeroAndNonNumbers() {
        BigInteger absMinLong = BigInteger.valueOf(Long.MIN_VALUE).abs();
        String minLongJson = Long.toString(Long.MIN_VALUE);

        // Direct builtins
        assertEquals(absMinLong.toString(), JqProgram.compile("abs").apply(JqValues.parse(minLongJson)).toJsonString());
        assertEquals(absMinLong.toString(), JqProgram.compile("length").apply(JqValues.parse(minLongJson)).toJsonString());
        assertTrue(((JqNumber) JqProgram.compile("abs").apply(JqValues.parse("-0.0"))).isNegativeZero(),
                "abs(-0.0) preserves -0.0 in jq");
        assertFalse(((JqNumber) JqProgram.compile("length").apply(JqValues.parse("-0.0"))).isNegativeZero(),
                "length(-0.0) normalizes to +0 in jq");

        // Fast-path map(abs) / map(length)
        JqValue mappedAbs = JqProgram.compile("map(abs)").apply(
                JqValues.parse("[" + minLongJson + ", -0.0, null, \"hi\", -99999999999999999999999999999]"));
        JqArray absArr = assertInstanceOf(JqArray.class, mappedAbs);
        assertEquals(absMinLong.toString(), absArr.get(0).toJsonString());
        assertTrue(((JqNumber) absArr.get(1)).isNegativeZero(),
                "map(abs) on -0.0 must preserve -0.0 like direct abs");
        assertTrue(absArr.get(2).isNull(), "abs(null) returns null unchanged");
        assertEquals("\"hi\"", absArr.get(3).toJsonString(), "abs(string) returns string unchanged");
        assertEquals("99999999999999999999999999999", absArr.get(4).toJsonString());

        JqValue mappedLen = JqProgram.compile("map(length)").apply(
                JqValues.parse("[" + minLongJson + ", -0.0, -99999999999999999999999999999]"));
        JqArray lenArr = assertInstanceOf(JqArray.class, mappedLen);
        assertEquals(absMinLong.toString(), lenArr.get(0).toJsonString());
        assertEquals(0, Double.compare(0.0, ((JqNumber) lenArr.get(1)).doubleValue()),
                "length(-0.0) must normalize to +0.0");
        assertEquals("99999999999999999999999999999", lenArr.get(2).toJsonString());
    }

    @Test
    void byteOutputToByteArrayDoesNotAliasBackingBufferOnReset() {
        ByteOutput out = new ByteOutput(4);
        out.writeBytes("abcd".getBytes(StandardCharsets.UTF_8));
        byte[] first = out.toByteArray();
        assertArrayEquals("abcd".getBytes(StandardCharsets.UTF_8), first);

        out.reset();
        out.writeBytes("wxyz".getBytes(StandardCharsets.UTF_8));
        assertArrayEquals("abcd".getBytes(StandardCharsets.UTF_8), first,
                "Reusing ByteOutput must not mutate previously returned toByteArray()");
        assertArrayEquals("wxyz".getBytes(StandardCharsets.UTF_8), out.toByteArray());
    }
}

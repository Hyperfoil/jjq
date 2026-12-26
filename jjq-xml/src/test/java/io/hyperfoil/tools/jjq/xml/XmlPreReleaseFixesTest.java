package io.hyperfoil.tools.jjq.xml;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class XmlPreReleaseFixesTest {

    @Test
    void coerceNumbersRoundTripsAttributesTextAndLargeExponents() {
        String xml = "<item id=\"42\" active=\"true\">100</item>";
        JqValue coerced = JqXml.parse(xml, XmlOptions.COERCE_NUMBERS);
        assertEquals(42L, coerced.getField("item").getField("@id").longValue());
        assertEquals(100L, coerced.getField("item").getField("#text").longValue());

        // Emitting numeric/boolean @attr and #text must succeed (not throw!)
        String emitted = JqXml.toXml(coerced);
        assertEquals(xml, emitted);
        assertEquals(xml, new String(JqXml.toXmlBytes(coerced), StandardCharsets.UTF_8));

        JqValue boolsAndNums = JqValues.parseStrict(
                "{\"cfg\":{\"@port\":8080,\"@tls\":true,\"#text\":3.5}}");
        assertEquals("<cfg port=\"8080\" tls=\"true\">3.5</cfg>", JqXml.toXml(boolsAndNums));
        assertEquals("<cfg port=\"8080\" tls=\"true\">3.5</cfg>",
                new String(JqXml.toXmlBytes(boolsAndNums), StandardCharsets.UTF_8));

        // Non-scalar @attr and #text still rejected
        assertThrows(JqXmlException.class,
                () -> JqXml.toXml(JqValues.parseStrict("{\"a\":{\"@x\":null}}")));
        assertThrows(JqXmlException.class,
                () -> JqXml.toXml(JqValues.parseStrict("{\"a\":{\"#text\":null}}")));
        assertThrows(JqXmlException.class,
                () -> JqXml.toXml(JqValues.parseStrict("{\"a\":{\"#text\":[1]}}")));

        // Large exponent past Double.MAX_VALUE falls back to BigDecimal instead of Infinity -> null
        JqValue huge = JqXml.parse("<n>1e400</n>", XmlOptions.COERCE_NUMBERS);
        JqNumber num = assertInstanceOf(JqNumber.class, huge.getField("n"));
        assertFalse(num.isInfinite());
        assertEquals(new BigDecimal("1e400"), num.decimalValue());
    }

    @Test
    void rootArrayRejectedOnEmit() {
        assertThrows(JqXmlException.class, () -> JqXml.toXml(JqValues.parseStrict("{\"a\":[1,2]}")));
        assertThrows(JqXmlException.class, () -> JqXml.toXmlBytes(JqValues.parseStrict("{\"a\":[1,2]}")));
        assertThrows(JqXmlException.class, () -> JqXml.toXml(JqValues.parseStrict("{\"a\":[]}")));
    }

    @Test
    void escapesAttributeWhitespaceTextCrAndRejectsIllegalXmlChars() {
        JqValue tree = JqObject.builder()
                .put("a", JqObject.builder()
                        .put("@x", "t\t\n\r\"")
                        .put("#text", "line1\r\nline2\t!")
                        .build())
                .build();
        String xml = JqXml.toXml(tree);
        assertEquals("<a x=\"t&#x9;&#xA;&#xD;&quot;\">line1&#xD;\nline2\t!</a>", xml);
        assertEquals(xml, new String(JqXml.toXmlBytes(tree), StandardCharsets.UTF_8));
        // Round-trip preserves attribute whitespace and CR!
        assertEquals(tree.toJsonString(), JqXml.parse(xml).toJsonString());

        // Illegal XML 1.0 characters (C0 controls, 0xFFFE, 0xFFFF, lone surrogate) rejected in both paths
        for (String bad : new String[]{"a\u0000b", "a\u0008b", "a\u000Bb", "a\u001Fb", "a\uFFFEb", "a\uFFFFb", "a\uD800b"}) {
            JqValue inText = JqObject.builder().put("a", bad).build();
            JqValue inAttr = JqObject.builder().put("a", JqObject.builder().put("@x", bad).build()).build();
            assertThrows(JqXmlException.class, () -> JqXml.toXml(inText));
            assertThrows(JqXmlException.class, () -> JqXml.toXmlBytes(inText));
            assertThrows(JqXmlException.class, () -> JqXml.toXml(inAttr));
            assertThrows(JqXmlException.class, () -> JqXml.toXmlBytes(inAttr));
        }
    }

    @Test
    void stringBomReaderConfigurableMaxDepthAndIoCausePreserved() throws Exception {
        assertEquals("{\"a\":\"ok\"}", JqXml.parse("\uFEFF<a>ok</a>").toJsonString());
        assertTrue(JqXml.parse("\uFEFF   ").isNull());

        assertEquals("{\"a\":\"ok\"}", JqXml.parse(new StringReader("\uFEFF<a>ok</a>")).toJsonString());

        // Configurable maxDepth
        XmlOptions shallow = XmlOptions.DEFAULT.withMaxDepth(2);
        assertEquals("{\"a\":{\"b\":\"ok\"}}", JqXml.parse("<a><b>ok</b></a>", shallow).toJsonString());
        assertThrows(JqXmlException.class, () -> JqXml.parse("<a><b><c/></b></a>", shallow));

        // IOException cause preserved for InputStream and Reader
        IOException ioFailure = new IOException("simulated I/O error");
        InputStream failingStream = new InputStream() {
            @Override public int read() throws IOException { throw ioFailure; }
        };
        JqXmlException streamEx = assertThrows(JqXmlException.class, () -> JqXml.parse(failingStream));
        assertSame(ioFailure, streamEx.getCause());

        Reader failingReader = new Reader() {
            @Override public int read(char[] cbuf, int off, int len) throws IOException { throw ioFailure; }
            @Override public void close() {}
        };
        JqXmlException readerEx = assertThrows(JqXmlException.class, () -> JqXml.parse(failingReader));
        assertSame(ioFailure, readerEx.getCause());
    }

    @Test
    void xmlEmitOptionsPrettyDeclarationAndWriterWork() throws Exception {
        JqValue doc = JqValues.parseStrict(
                "{\"root\":{\"@id\":\"1\",\"item\":[{\"name\":\"a\"},{\"@k\":\"v\",\"#text\":\"b\"}],\"empty\":null}}");

        XmlEmitOptions opts = XmlEmitOptions.PRETTY.withXmlDeclaration(true);
        String expected = """
                <?xml version="1.0" encoding="UTF-8"?>
                <root id="1">
                  <item>
                    <name>a</name>
                  </item>
                  <item k="v">b</item>
                  <empty/>
                </root>""";

        assertEquals(expected, JqXml.toXml(doc, opts));
        assertEquals(expected, new String(JqXml.toXmlBytes(doc, opts), StandardCharsets.UTF_8));

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        JqXml.toXml(doc, baos, opts);
        assertEquals(expected, baos.toString(StandardCharsets.UTF_8));

        ByteOutput buf = new ByteOutput(64);
        JqXml.toXml(doc, buf, opts);
        assertEquals(expected, new String(buf.toByteArray(), StandardCharsets.UTF_8));

        StringWriter writer = new StringWriter();
        JqXml.toXml(doc, writer, opts);
        assertEquals(expected, writer.toString());

        // Round-trips back identically
        assertEquals(doc.toJsonString(), JqXml.parse(expected).toJsonString());
    }

    @Test
    void reusedFrameAfterWideElementCollapsesNonAdjacentDuplicateFirstChild() {
        // First child element exceeds KID_HASH_THRESHOLD (16 distinct child names), allocating kidHash.
        // Subsequent sibling reuses the same Frame at depth 2 with non-adjacent duplicates of child 0.
        StringBuilder xml = new StringBuilder("<root><wide>");
        for (int i = 0; i < 20; i++) {
            xml.append("<k").append(i).append('>').append(i).append("</k").append(i).append('>');
        }
        xml.append("</wide><small><a>1</a><b>2</b><a>3</a></small><wide2>");
        for (int i = 0; i < 18; i++) {
            xml.append("<m").append(i).append('>').append(i).append("</m").append(i).append('>');
        }
        xml.append("<m0>again</m0></wide2></root>");

        JqValue root = JqXml.parse(xml.toString()).getField("root");
        JqObject small = (JqObject) root.getField("small");
        assertEquals(2, small.size(), "must not emit duplicate 'a' key: " + small.toJsonString());
        assertEquals("{\"a\":[\"1\",\"3\"],\"b\":\"2\"}", small.toJsonString());

        JqObject wide2 = (JqObject) root.getField("wide2");
        assertEquals(18, wide2.size());
        assertEquals("[\"0\",\"again\"]", wide2.getField("m0").toJsonString());
    }

    @Test
    void wideAttributesHashDetectionReuseAndBoundedCoerceNumbers() {
        // 2,000 unique attributes parse fast via promoted Frame.attrHashKeys and reuse frame cleanly
        StringBuilder xml = new StringBuilder("<root><wide");
        for (int i = 0; i < 2_000; i++) {
            xml.append(" a").append(i).append("=\"").append(i).append('"');
        }
        xml.append("/><next a0=\"x\" a1=\"y\"/></root>");
        JqValue parsed = assertTimeoutPreemptively(java.time.Duration.ofSeconds(2),
                () -> JqXml.parse(xml.toString()));
        JqObject wide = (JqObject) parsed.getField("root").getField("wide");
        assertEquals(2_000, wide.size());
        assertEquals("1999", wide.get("@a1999").stringValue());
        JqObject next = (JqObject) parsed.getField("root").getField("next");
        assertEquals("x", next.get("@a0").stringValue());
        assertEquals("y", next.get("@a1").stringValue());

        // Duplicate attribute past promotion threshold is rejected
        StringBuilder dupXml = new StringBuilder("<wide");
        for (int i = 0; i < 40; i++) {
            dupXml.append(" a").append(i).append("=\"").append(i).append('"');
        }
        dupXml.append(" a0=\"dup\"/>");
        assertThrows(JqXmlException.class, () -> JqXml.parse(dupXml.toString()));

        // COERCE_NUMBERS bounds BigDecimal construction on extreme exponents / digit runs
        String huge = "<r><a v=\"1e99999999\">" + "9".repeat(5_000) + "</a></r>";
        JqValue coerced = assertTimeoutPreemptively(java.time.Duration.ofSeconds(1),
                () -> JqXml.parse(huge, XmlOptions.COERCE_NUMBERS));
        JqObject a = (JqObject) coerced.getField("r").getField("a");
        assertEquals("1e99999999", a.get("@v").stringValue());
        assertEquals(5_000, a.get("#text").stringValue().length());
    }

    @Test
    void safeMessageOmitsDocumentTokensForParserAndEmitterErrors() {
        JqXmlException unclosed = assertThrows(JqXmlException.class,
                () -> JqXml.parse("<secretTag>body"));
        assertTrue(unclosed.getMessage().contains("secretTag"));
        assertFalse(unclosed.safeMessage().contains("secretTag"));
        assertTrue(unclosed.safeMessage().startsWith("Unclosed element at line 1, column "));

        JqXmlException dupAttr = assertThrows(JqXmlException.class,
                () -> JqXml.parse("<r secretAttr=\"1\" secretAttr=\"2\"/>"));
        assertTrue(dupAttr.getMessage().contains("secretAttr"));
        assertFalse(dupAttr.safeMessage().contains("secretAttr"));
        assertTrue(dupAttr.safeMessage().startsWith("Duplicate attribute at line 1, column "));

        JqXmlException unbound = assertThrows(JqXmlException.class,
                () -> JqXml.parse("<secretNs:elem/>"));
        assertTrue(unbound.getMessage().contains("secretNs"));
        assertFalse(unbound.safeMessage().contains("secretNs"));
        assertTrue(unbound.safeMessage().startsWith("Unbound namespace prefix at line 1, column "));

        JqXmlException badEnc = assertThrows(JqXmlException.class,
                () -> JqXml.parse("<?xml version=\"1.0\" encoding=\"SECRET-ENC\"?><r/>"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertTrue(badEnc.getMessage().contains("SECRET-ENC"));
        assertEquals("Unsupported XML encoding at line 1, column 1", badEnc.safeMessage());

        JqXmlException badVer = assertThrows(JqXmlException.class,
                () -> JqXml.parse("<?xml version=\"9.9\"?><r/>"));
        assertTrue(badVer.getMessage().contains("9.9"));
        assertFalse(badVer.safeMessage().contains("9.9"));
        assertTrue(badVer.safeMessage().startsWith("Unsupported XML version at line 1, column "));

        JqXmlException badKey = assertThrows(JqXmlException.class,
                () -> JqXml.toXml(JqValues.parse("{\"root\":{\"@secretObj\":{\"a\":1}}}")));
        assertTrue(badKey.getMessage().contains("@secretObj"));
        assertEquals("Key is not representable in XML", badKey.safeMessage());

        JqXmlException badName = assertThrows(JqXmlException.class,
                () -> JqXml.toXml(JqValues.parse("{\"123secret\":\"x\"}")));
        assertTrue(badName.getMessage().contains("123secret"));
        assertEquals("Invalid XML element name", badName.safeMessage());

        JqXmlException badText = assertThrows(JqXmlException.class,
                () -> JqXml.toXml(JqValues.parse("{\"secretEl\":{\"#text\":{\"nested\":1}}}")));
        assertTrue(badText.getMessage().contains("secretEl"));
        assertEquals("Non-scalar #text", badText.safeMessage());

        JqXmlException illegalChar = assertThrows(JqXmlException.class,
                () -> JqXml.toXml(JqValues.parse("{\"r\":\"a\\u0007b\"}")));
        assertTrue(illegalChar.getMessage().contains("U+0007"));
        assertEquals("Illegal XML 1.0 character", illegalChar.safeMessage());
    }
}

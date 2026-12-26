package io.hyperfoil.tools.jjq.xml;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Differential and edge-case test suite comparing the native byte-based
 * {@link XmlParser} against JDK StAX (issue #321).
 */
class XmlDifferentialTest {

    // ========================================================================
    //  Reference JDK StAX implementation (test-only oracle)
    // ========================================================================

    private static final XMLInputFactory REF_FACTORY = newRefFactory();

    private static XMLInputFactory newRefFactory() {
        XMLInputFactory f = XMLInputFactory.newDefaultFactory();
        f.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        try {
            f.setProperty("http://www.oracle.com/xml/jaxp/properties/maxElementDepth", 10_001);
        } catch (IllegalArgumentException ignored) {}
        try {
            f.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        } catch (IllegalArgumentException ignored) {}
        f.setXMLResolver((pub, sys, base, ns) -> {
            throw new XMLStreamException("External entities are not supported");
        });
        return f;
    }

    private static final class RefFrame {
        final String name;
        final Map<String, JqValue> attrs = new LinkedHashMap<>();
        final Map<String, Object> kids = new LinkedHashMap<>();
        final StringBuilder text = new StringBuilder();
        RefFrame(String name) { this.name = name; }
    }

    @SuppressWarnings("unchecked")
    private static JqValue parseStaxRef(String xml, XmlOptions options) throws Exception {
        if (xml.isBlank()) return JqNull.NULL;
        XMLStreamReader r = REF_FACTORY.createXMLStreamReader(new StringReader(xml));
        Deque<RefFrame> stack = new ArrayDeque<>();
        JqValue root = null;
        try {
            while (r.hasNext()) {
                switch (r.next()) {
                    case XMLStreamConstants.START_ELEMENT -> {
                        String p = r.getPrefix();
                        String qname = (p == null || p.isEmpty()) ? r.getLocalName() : p + ":" + r.getLocalName();
                        RefFrame f = new RefFrame(qname);
                        for (int i = 0; i < r.getNamespaceCount(); i++) {
                            String np = r.getNamespacePrefix(i);
                            f.attrs.put(np == null ? "@xmlns" : "@xmlns:" + np, JqString.of(r.getNamespaceURI(i)));
                        }
                        for (int i = 0; i < r.getAttributeCount(); i++) {
                            String ap = r.getAttributePrefix(i);
                            String aq = (ap == null || ap.isEmpty()) ? r.getAttributeLocalName(i) : ap + ":" + r.getAttributeLocalName(i);
                            f.attrs.put("@" + aq, refScalar(r.getAttributeValue(i), options));
                        }
                        stack.push(f);
                    }
                    case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA, XMLStreamConstants.SPACE -> {
                        if (!stack.isEmpty()) stack.peek().text.append(r.getText());
                    }
                    case XMLStreamConstants.END_ELEMENT -> {
                        RefFrame done = stack.pop();
                        JqValue built = buildRef(done, options);
                        if (stack.isEmpty()) {
                            root = JqObject.of(done.name, built);
                        } else {
                            RefFrame parent = stack.peek();
                            Object ex = parent.kids.get(done.name);
                            if (ex == null) {
                                parent.kids.put(done.name, built);
                            } else if (ex instanceof List<?> l) {
                                ((List<JqValue>) l).add(built);
                            } else {
                                List<JqValue> list = new ArrayList<>();
                                list.add((JqValue) ex);
                                list.add(built);
                                parent.kids.put(done.name, list);
                            }
                        }
                    }
                    case XMLStreamConstants.DTD, XMLStreamConstants.ENTITY_REFERENCE ->
                            throw new IllegalStateException("Unsupported XML construct");
                    default -> {}
                }
            }
        } finally {
            r.close();
        }
        return root == null ? JqNull.NULL : root;
    }

    @SuppressWarnings("unchecked")
    private static JqValue buildRef(RefFrame f, XmlOptions options) {
        String txt = f.text.toString();
        boolean hasText = !txt.isBlank();
        if (f.attrs.isEmpty() && f.kids.isEmpty()) {
            return hasText ? refScalar(txt, options) : JqNull.NULL;
        }
        var b = JqObject.builder();
        f.attrs.forEach(b::putUnchecked);
        f.kids.forEach((k, v) -> b.putUnchecked(k, v instanceof List<?> l ? JqArray.of((List<JqValue>) l) : (JqValue) v));
        if (hasText) b.putUnchecked("#text", refScalar(txt, options));
        return b.build();
    }

    private static JqValue refScalar(String text, XmlOptions options) {
        if (!options.coerceNumbers()) return JqString.of(text);
        int n = text.length();
        int i = n > 0 && (text.charAt(0) == '-' || text.charAt(0) == '+') ? 1 : 0;
        int intStart = i;
        while (i < n && text.charAt(i) >= '0' && text.charAt(i) <= '9') i++;
        int intEnd = i;
        boolean frac = false;
        if (i < n && text.charAt(i) == '.') {
            int f = i + 1;
            while (f < n && text.charAt(f) >= '0' && text.charAt(f) <= '9') f++;
            if (f > i + 1) { frac = true; i = f; }
        }
        boolean exp = false;
        if (i < n && (text.charAt(i) == 'e' || text.charAt(i) == 'E')) {
            int e = i + 1;
            if (e < n && (text.charAt(e) == '-' || text.charAt(e) == '+')) e++;
            int d = e;
            while (d < n && text.charAt(d) >= '0' && text.charAt(d) <= '9') d++;
            if (d > e) { exp = true; i = d; }
        }
        if (intEnd == intStart || i != n) return JqString.of(text);
        if (intEnd - intStart > 1 && text.charAt(intStart) == '0') return JqString.of(text);
        if (text.charAt(0) == '+') return JqString.of(text);
        if (!frac && !exp) {
            try { return JqNumber.of(Long.parseLong(text)); }
            catch (NumberFormatException over) { return JqNumber.of(new BigDecimal(text)); }
        }
        return JqNumber.of(Double.parseDouble(text));
    }

    private static void assertMatchesStax(String xml) throws Exception {
        for (XmlOptions opt : new XmlOptions[]{XmlOptions.DEFAULT, XmlOptions.COERCE_NUMBERS}) {
            String expected = parseStaxRef(xml, opt).toJsonString();
            JqValue fromStr = JqXml.parse(xml, opt);
            assertEquals(expected, fromStr.toJsonString(), "String mismatch (coerce=" + opt.coerceNumbers() + "): " + xml);

            byte[] utf8 = xml.getBytes(StandardCharsets.UTF_8);
            JqValue fromBytes = JqXml.parse(utf8, opt);
            assertEquals(expected, fromBytes.toJsonString(), "byte[] mismatch (coerce=" + opt.coerceNumbers() + "): " + xml);

            // Slice with non-zero offset and trailing sentinel bytes
            byte[] padded = new byte[utf8.length + 10];
            padded[0] = '<'; padded[1] = '!'; padded[2] = 'X';
            System.arraycopy(utf8, 0, padded, 4, utf8.length);
            padded[4 + utf8.length] = '>';
            JqValue fromSlice = JqXml.parse(padded, 4, utf8.length, opt);
            assertEquals(expected, fromSlice.toJsonString(), "slice mismatch (coerce=" + opt.coerceNumbers() + "): " + xml);

            JqValue fromStream = JqXml.parse(new ByteArrayInputStream(utf8), opt);
            assertEquals(expected, fromStream.toJsonString(), "stream mismatch (coerce=" + opt.coerceNumbers() + "): " + xml);
        }
    }

    // ========================================================================
    //  Differential parity across valid XML constructs
    // ========================================================================

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   \t\r\n  ",
            "<a/>",
            "<a></a>",
            "<a>   \t\n\r  </a>",
            "<a>hello</a>",
            "<a>  hello  </a>",
            "<a>line1\r\nline2\rline3\n</a>",
            "<a x=\"1\" y='two' empty=\"\"/>",
            "<a q1=\"it's\" q2='say \"hi\"'/>",
            "<a ws=\"a\tb\nc\r\nd\re\" refs=\"&#10;&#x09;&#13;&amp;&lt;&gt;&quot;&apos;\"/>",
            "<a>&amp;&lt;&gt;&quot;&apos;&#65;&#x42;&#x1F600;</a>",
            "<a>hello \"quoted\" and \\backslash\\ and \ttab\nnewline</a>",
            "<a x=\"back\\slash\" y='has \"quotes\"'/>",
            "<a><![CDATA[hello <world> & \"friends\" \\path]]></a>",
            "<a><![CDATA[line1\r\nline2\rline3]]></a>",
            "<a><![CDATA[a]]b]c]]></a>",
            "<a><![CDATA[   \n\t ]]></a>",
            "<a>pre<![CDATA[mid]]>post</a>",
            "<a>one<!-- comment -->two<?pi target data?>three</a>",
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><!-- top --><?pi?><r><c>1</c></r><!-- bot -->",
            "<a><b>1</b><c>2</c><b>3</b><c>4</c><b>5</b></a>",
            "<p>one <b>x</b> two <i>y</i> three</p>",
            "<p>  <b>x</b> two</p>",
            "<root xmlns=\"urn:def\" xmlns:p=\"urn:p\" id=\"1\" p:a=\"2\"><p:child>ok</p:child></root>",
            "<root id=\"1\" xmlns:p=\"urn:p\" name=\"test\"><p:item>v</p:item></root>",
            "<r xml:lang=\"en\" xml:space=\"preserve\">hi</r>",
            "<r xmlns=\"urn:a\"><c xmlns=\"\">plain</c></r>",
            "<r xmlns:p=\"urn:1\"><p:a><p:b xmlns:p=\"urn:2\">inner</p:b></p:a></r>",
            "<caf\u00e9 \u00e9=\"\u4e2d\u6587\">\uD83D\uDE00</caf\u00e9>",
            "<a b=\"1\" ><c >val</c ></a>",
            "<nums a=\"0\" b=\"-0\" c=\"42\" d=\"-42\" e=\"9223372036854775807\" f=\"-9223372036854775808\" g=\"9223372036854775808\" h=\"-9223372036854775809\"/>",
            "<floats a=\"0.0\" b=\"-0.0\" c=\"3.5\" d=\"0.0001\" e=\"0.05\" f=\"1e3\" g=\"1.5e-2\" h=\"1E+5\" i=\"123456789012345.0\" j=\"0.1234567890123456789\"/>",
            "<nonnums a=\"001\" b=\"-01\" c=\"+1\" d=\".5\" e=\"1.\" f=\"1.2.3\" g=\"0x10\" h=\"NaN\" i=\"Infinity\" j=\"1e\" k=\"1e+\" l=\" 42\" m=\"42 \" n=\"-\"/>"
    })
    void validDocumentsMatchStax(String xml) throws Exception {
        assertMatchesStax(xml);
    }

    @Test
    void wideElementExceedingHashThresholdMatchesStax() throws Exception {
        StringBuilder sb = new StringBuilder("<wide>");
        for (int i = 0; i < 40; i++) {
            sb.append("<k").append(i).append(">v").append(i).append("</k").append(i).append(">");
        }
        // Repeat several keys after hash table is built
        for (int i = 0; i < 40; i += 5) {
            sb.append("<k").append(i).append(">v2_").append(i).append("</k").append(i).append(">");
        }
        sb.append("</wide>");
        assertMatchesStax(sb.toString());
    }

    @Test
    void nestedRepeatedSchemasShareKeysAtEveryDepth() throws Exception {
        StringBuilder sb = new StringBuilder("<builds xmlns:ns=\"urn:ci\">\n");
        for (int i = 0; i < 10; i++) {
            sb.append("  <ns:build id=\"").append(i).append("\">\n");
            sb.append("    <ns:meta><ns:user>dev").append(i).append("</ns:user><ns:branch>main</ns:branch></ns:meta>\n");
            sb.append("    <ns:steps>\n");
            sb.append("      <ns:step name=\"compile\"><ns:msg>ok &amp; clean</ns:msg><ns:ms>").append(120 + i).append("</ns:ms></ns:step>\n");
            sb.append("      <ns:step name=\"test\"><ns:msg><![CDATA[passed 100% <fast>]]></ns:msg><ns:ms>").append(450 + i).append("</ns:ms></ns:step>\n");
            sb.append("    </ns:steps>\n");
            sb.append("  </ns:build>\n");
        }
        sb.append("</builds>\n");
        String xml = sb.toString();
        assertMatchesStax(xml);

        JqValue doc = JqXml.parse(xml.getBytes(StandardCharsets.UTF_8));
        JqValue builds = doc.getField("builds").getField("ns:build");
        assertEquals(10, builds.size());
        JqObject b0 = (JqObject) builds.getElement(0);
        JqObject b1 = (JqObject) builds.getElement(1);
        assertTrue(b0.sharesKeysWith(b1), "outer <ns:build> should share keys across siblings");
        assertTrue(((JqObject) b0.getField("ns:meta")).sharesKeysWith((JqObject) b1.getField("ns:meta")),
                "nested <ns:meta> should share keys across outer siblings");
        assertTrue(((JqObject) b0.getField("ns:steps")).sharesKeysWith((JqObject) b1.getField("ns:steps")),
                "nested <ns:steps> should share keys across outer siblings");
        JqObject s0 = (JqObject) b0.getField("ns:steps").getField("ns:step").getElement(0);
        JqObject s1 = (JqObject) b1.getField("ns:steps").getField("ns:step").getElement(0);
        assertTrue(s0.sharesKeysWith(s1), "inner <ns:step> should share keys across outer siblings");
    }

    // ========================================================================
    //  BOM & Encoding handling on byte[] and InputStream
    // ========================================================================

    @Test
    void utf8BomAcceptedOnBytesAndStream() {
        byte[] body = "<r>caf\u00e9</r>".getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[body.length + 3];
        withBom[0] = (byte) 0xEF; withBom[1] = (byte) 0xBB; withBom[2] = (byte) 0xBF;
        System.arraycopy(body, 0, withBom, 3, body.length);
        assertEquals("{\"r\":\"caf\u00e9\"}", JqXml.parse(withBom).toJsonString());
        assertEquals("{\"r\":\"caf\u00e9\"}", JqXml.parse(new ByteArrayInputStream(withBom)).toJsonString());
    }

    @Test
    void utf16AndIso88591EncodingsSupportedOnBytesAndStream() {
        String utf16Xml = "<?xml version=\"1.0\" encoding=\"UTF-16\"?><r>caf\u00e9</r>";
        byte[] utf16Be = utf16Xml.getBytes(StandardCharsets.UTF_16BE);
        byte[] utf16Le = utf16Xml.getBytes(StandardCharsets.UTF_16LE);
        byte[] utf16Bom = utf16Xml.getBytes(StandardCharsets.UTF_16);
        assertEquals("{\"r\":\"caf\u00e9\"}", JqXml.parse(utf16Bom).toJsonString());
        assertEquals("{\"r\":\"caf\u00e9\"}", JqXml.parse(utf16Be).toJsonString());
        assertEquals("{\"r\":\"caf\u00e9\"}", JqXml.parse(utf16Le).toJsonString());

        String latin1Xml = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><r>caf\u00e9</r>";
        byte[] latin1 = latin1Xml.getBytes(StandardCharsets.ISO_8859_1);
        assertEquals("{\"r\":\"caf\u00e9\"}", JqXml.parse(latin1).toJsonString());
        assertEquals("{\"r\":\"caf\u00e9\"}", JqXml.parse(new ByteArrayInputStream(latin1)).toJsonString());
    }

    @Test
    void invalidUtf8BytesRejected() {
        byte[] bad = {'<', 'a', '>', (byte) 0xFF, (byte) 0xFE, '<', '/', 'a', '>'};
        JqXmlException e = assertThrows(JqXmlException.class, () -> JqXml.parse(bad));
        assertTrue(e.line() >= 1);
    }

    // ========================================================================
    //  Malformed XML & security rejections (with 1-based line/column)
    // ========================================================================

    @ParameterizedTest
    @ValueSource(strings = {
            "<!DOCTYPE r><r/>",
            "<!DOCTYPE r [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><r>&x;</r>",
            "<a><!DOCTYPE r></a>",
            "<a>&custom;</a>",
            "<a x=\"&custom;\"/>",
            "<a>&;</a>",
            "<a>&#;</a>",
            "<a>&#x;</a>",
            "<a>&#0;</a>",
            "<a>&#1;</a>",
            "<a>&#xD800;</a>",
            "<a>&#xFFFF;</a>",
            "<a>&#x110000;</a>",
            "<a>&amp</a>",
            "<a>",
            "<a></b>",
            "<a></a></b>",
            "</a>",
            "<a/><b/>",
            "<a/>trailing",
            "leading<a/>",
            "<?xml version=\"1.0\"?>",
            "<!-- only comment -->",
            "<?pi only?>",
            "<a x=\"1\" x=\"2\"/>",
            "<a xmlns=\"u1\" xmlns=\"u2\"/>",
            "<a xmlns:p=\"u1\" xmlns:p=\"u2\"/>",
            "<a x=\"1<2\"/>",
            "<a x=\"unterminated/>",
            "<a x \"1\"/>",
            "<a x=\"1\"y=\"2\"/>",
            "<a><!-- bad -- comment --></a>",
            "<a><!---></a>",
            "<a><!-- trailing ---></a>",
            "<a><!-- unterminated</a>",
            " <?xml version=\"1.0\"?><a/>",
            "<?XML version=\"1.0\"?><a/>",
            "<a><?xml version=\"1.0\"?></a>",
            "<?a:b?><a/>",
            "<a><?unterminated</a>",
            "<a>foo]]>bar</a>",
            "<a><![CDATA[unterminated</a>",
            "<a>\u0000</a>",
            "<a>\u000B</a>",
            "<a x=\"\u0001\"/>",
            "<a>\uFFFF</a>",
            "<a>\uFFFE</a>",
            "<:a/>",
            "<a:/>",
            "<a:b:c/>",
            "<xmlns:a/>",
            "<p:a/>",
            "<a p:x=\"1\"/>",
            "<r><a xmlns:p=\"urn:1\"><p:b/></a><p:c/></r>",
            "<a xmlns:p=\"\"/>",
            "<a xmlns:xmlns=\"urn:x\"/>",
            "<1a/>"
    })
    void malformedAndUnsafeXmlRejectedWithLocation(String badXml) {
        JqXmlException e = assertThrows(JqXmlException.class, () -> JqXml.parse(badXml),
                "Expected rejection for: " + badXml);
        assertTrue(e.line() >= 1, "Expected 1-based line for: " + badXml);
        assertTrue(e.column() >= 1, "Expected 1-based column for: " + badXml);
    }

    @Test
    void exactDepthLimitAcceptedAndExceededRejected() {
        String atLimit = "<a>".repeat(10_000) + "x" + "</a>".repeat(10_000);
        assertNotNull(JqXml.parse(atLimit));
        String overLimit = "<a>".repeat(10_001) + "x" + "</a>".repeat(10_001);
        JqXmlException e = assertThrows(JqXmlException.class, () -> JqXml.parse(overLimit));
        assertTrue(e.getMessage().contains("10000"), e.getMessage());
    }

    // ========================================================================
    //  Emitter parity across String / byte[] / OutputStream / ByteOutput
    // ========================================================================

    @Test
    void emitterByteAndStreamPathsMatchStringPath() throws Exception {
        String xml = "<catalog xmlns:ns=\"urn:ci\">"
                + "<item id=\"a1\" note=\"a&amp;&quot;b\"><name>x&lt;y&gt;z</name><val>42</val><ok>true</ok><empty/></item>"
                + "<item id=\"a2\" note=\"caf\u00e9\"><name>\uD83D\uDE00</name><val>3.5</val><ok>false</ok><empty/></item>"
                + "</catalog>";
        JqValue tree = JqXml.parse(xml.getBytes(StandardCharsets.UTF_8), XmlOptions.COERCE_NUMBERS);

        String asString = JqXml.toXml(tree);
        byte[] asBytes = JqXml.toXmlBytes(tree);
        assertEquals(asString, new String(asBytes, StandardCharsets.UTF_8));

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        JqXml.toXml(tree, baos);
        assertEquals(asString, baos.toString(StandardCharsets.UTF_8));

        ByteOutput buf = JqValues.acquireByteBuffer();
        try {
            JqXml.toXml(tree, buf);
            assertEquals(asString, new String(buf.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            JqValues.discardByteBuffer(buf);
        }

        // Round-trip emitted bytes back through parser
        assertEquals(tree.toJsonString(), JqXml.parse(asBytes, XmlOptions.COERCE_NUMBERS).toJsonString());
    }
}

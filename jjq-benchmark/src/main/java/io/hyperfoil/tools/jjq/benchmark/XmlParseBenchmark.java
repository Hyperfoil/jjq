package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.xml.JqXml;
import io.hyperfoil.tools.jjq.xml.XmlOptions;
import org.openjdk.jmh.annotations.*;
import org.w3c.dom.Document;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.xml.XmlMapper;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;

/**
 * XML parsing benchmark (issue #321): {@code jjq-xml} against Jackson 3 XML
 * (Woodstox), JDK DOM, and a raw JDK StAX cursor floor across four shapes.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 3, jvmArgs = {"-Xmx2g", "-Xms2g", "--enable-preview"})
@State(Scope.Benchmark)
public class XmlParseBenchmark {

    @Param({"small", "records", "attrs", "nested"})
    String fixture;

    private static final XmlMapper JACKSON_XML = new XmlMapper();

    private String xml;
    private byte[] xmlBytes;
    private XMLInputFactory staxFactory;
    private DocumentBuilder domBuilder;

    @Setup(Level.Trial)
    public void setup() throws Exception {
        xml = XmlBenchmarkFixtures.generate(fixture);
        xmlBytes = xml.getBytes(StandardCharsets.UTF_8);

        staxFactory = XMLInputFactory.newDefaultFactory();
        staxFactory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        staxFactory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);

        DocumentBuilderFactory dbf = DocumentBuilderFactory.newDefaultInstance();
        dbf.setNamespaceAware(true);
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        domBuilder = dbf.newDocumentBuilder();
    }

    @Benchmark
    public JqValue parse_jqxml_string() {
        return JqXml.parse(xml);
    }

    @Benchmark
    public JqValue parse_jqxml_bytes() {
        return JqXml.parse(xmlBytes);
    }

    @Benchmark
    public JqValue parse_jqxml_stream() {
        return JqXml.parse(new ByteArrayInputStream(xmlBytes));
    }

    @Benchmark
    public JqValue parse_jqxml_coerce() {
        return JqXml.parse(xml, XmlOptions.COERCE_NUMBERS);
    }

    @Benchmark
    public JqValue parse_jqxml_bytes_coerce() {
        return JqXml.parse(xmlBytes, XmlOptions.COERCE_NUMBERS);
    }

    @Benchmark
    public JsonNode parse_jackson_xml() {
        return JACKSON_XML.readTree(xml);
    }

    @Benchmark
    public JsonNode parse_jackson_xml_bytes() {
        return JACKSON_XML.readTree(xmlBytes);
    }

    @Benchmark
    public Document parse_jdk_dom() throws Exception {
        return domBuilder.parse(new ByteArrayInputStream(xmlBytes));
    }

    @Benchmark
    public int parse_jdk_stax_scan() throws Exception {
        XMLStreamReader r = staxFactory.createXMLStreamReader(new StringReader(xml));
        int sum = 0;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                sum += r.getLocalName().length();
                int ns = r.getNamespaceCount();
                for (int i = 0; i < ns; i++) sum += r.getNamespaceURI(i).length();
                int ac = r.getAttributeCount();
                for (int i = 0; i < ac; i++) {
                    sum += r.getAttributeLocalName(i).length() + r.getAttributeValue(i).length();
                }
            } else if (ev == XMLStreamConstants.CHARACTERS || ev == XMLStreamConstants.CDATA) {
                sum += r.getTextLength();
            }
        }
        r.close();
        return sum;
    }
}

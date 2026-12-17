package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.xml.JqXml;
import org.openjdk.jmh.annotations.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.dataformat.xml.XmlMapper;
import tools.jackson.dataformat.xml.XmlWriteFeature;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;

/**
 * XML emission benchmark (issue #321): {@code JqXml.toXml} vs Jackson 3 XML
 * across the same four shapes as {@link XmlParseBenchmark}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 3, jvmArgs = {"-Xmx2g", "-Xms2g", "--enable-preview"})
@State(Scope.Benchmark)
public class XmlEmitBenchmark {

    @Param({"small", "records", "attrs", "nested"})
    String fixture;

    private static final XmlMapper JACKSON_XML = XmlMapper.builder()
            .disable(XmlWriteFeature.UNWRAP_ROOT_OBJECT_NODE)
            .build();

    private JqValue tree;
    private JsonNode jacksonTree;
    private ObjectWriter jacksonWriter;
    private CountingOutputStream sink;

    @Setup(Level.Trial)
    public void setup() {
        String xml = XmlBenchmarkFixtures.generate(fixture);
        tree = JqXml.parse(xml);
        jacksonTree = JACKSON_XML.readTree(xml);
        String rootName = switch (fixture) {
            case "small", "records" -> "catalog";
            case "attrs" -> "testsuite";
            case "nested" -> "builds";
            default -> "root";
        };
        jacksonWriter = JACKSON_XML.writer().withRootName(rootName);
        sink = new CountingOutputStream();
    }

    @Benchmark
    public String emit_jqxml_string() {
        return JqXml.toXml(tree);
    }

    @Benchmark
    public byte[] emit_jqxml_bytes() {
        return JqXml.toXmlBytes(tree);
    }

    @Benchmark
    public long emit_jqxml_stream() throws IOException {
        sink.count = 0;
        JqXml.toXml(tree, sink);
        return sink.count;
    }

    @Benchmark
    public String emit_jackson_xml() {
        return jacksonWriter.writeValueAsString(jacksonTree);
    }

    private static final class CountingOutputStream extends OutputStream {
        long count;

        @Override
        public void write(int b) {
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) {
            count += len;
        }
    }
}

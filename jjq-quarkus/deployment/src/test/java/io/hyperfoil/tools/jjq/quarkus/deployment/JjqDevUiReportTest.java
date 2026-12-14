package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.value.JqObject;

/** Dev UI card data for the jjq extension (#300). */
class JjqDevUiReportTest {

    @Test
    void reportContainsMappingsEndpointsReadersAndBridges() {
        JqObject report = JjqProcessor.devUiReport(
                List.of(new JjqMappedTypeBuildItem("com.example.Foo",
                        "com.example.Foo_JqMapping")),
                List.of(new JjqPolyFamilyBuildItem("com.example.Shape")),
                List.of(new JjqDirectReaderBuildItem("com.example.Foo",
                        "com.example.Foo_DirectReader")),
                List.of(
                        new EndpointReport.Entry("GET", "/foo",
                                EndpointReport.Direction.OUT, "Foo",
                                EndpointReport.Verdict.SERVED, null),
                        new EndpointReport.Entry("POST", "/foo",
                                EndpointReport.Direction.IN, "Foo",
                                EndpointReport.Verdict.DECLINED, "not mapped")),
                List.of("io.hyperfoil.tools.jjq.mapper.jackson.JacksonAnnotationBridge"));

        assertEquals("com.example.Foo", report.get("mappedTypes")
                .arrayValue().get(0).stringValue());
        assertEquals("com.example.Shape", report.get("polymorphicFamilies")
                .arrayValue().get(0).stringValue());
        assertEquals("com.example.Foo", report.get("directReaders")
                .arrayValue().get(0).stringValue());
        assertEquals(1, report.get("served").longValue());
        assertEquals(1, report.get("declined").longValue());
        assertEquals(0, report.get("unknown").longValue());
        assertEquals("GET", report.get("endpoints").arrayValue().get(0)
                .objectValue().get("httpMethod").stringValue());
        assertEquals("not mapped", report.get("endpoints").arrayValue().get(1)
                .objectValue().get("reason").stringValue());
        assertTrue(report.toJsonString().contains("\"annotationBridges\""));
    }
}

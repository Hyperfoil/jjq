package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import io.quarkus.deployment.Capabilities;
import io.quarkus.deployment.annotations.BuildProducer;
import io.quarkus.deployment.annotations.Produce;
import io.quarkus.deployment.builditem.CombinedIndexBuildItem;
import io.quarkus.deployment.builditem.MainClassBuildItem;
import io.quarkus.deployment.pkg.builditem.CurateOutcomeBuildItem;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.value.JqObject;
import io.quarkus.devui.spi.buildtime.BuildTimeData;
import io.quarkus.devui.spi.page.CardPageBuildItem;

/** Dev UI card data for the jjq extension (#300). */
class JjqDevUiReportTest {

    private static final List<JjqMappedTypeBuildItem> MAPPED = List.of(
            new JjqMappedTypeBuildItem("com.example.Foo",
                    "com.example.Foo_JqMapping"));
    private static final List<JjqPolyFamilyBuildItem> POLY = List.of(
            new JjqPolyFamilyBuildItem("com.example.Shape"));
    private static final List<JjqDirectReaderBuildItem> READERS = List.of(
            new JjqDirectReaderBuildItem("com.example.Foo",
                    "com.example.Foo_DirectReader"));
    private static final List<EndpointReport.Entry> ENTRIES = List.of(
            new EndpointReport.Entry("GET", "/foo",
                    EndpointReport.Direction.OUT, "Foo",
                    EndpointReport.Verdict.SERVED, null),
            new EndpointReport.Entry("POST", "/foo",
                    EndpointReport.Direction.IN, "Foo",
                    EndpointReport.Verdict.DECLINED, "not mapped"));
    private static final List<String> BRIDGES = List.of(
            "io.hyperfoil.tools.jjq.mapper.jackson.JacksonAnnotationBridge");

    @Test
    void reportContainsMappingsEndpointsReadersAndBridges() {
        JqObject report = JjqProcessor.devUiReport(MAPPED, POLY, READERS,
                ENTRIES, BRIDGES);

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

    @Test
    void cardPassesStructuredBuildTimeDataNotAnEncodedString() {
        CardPageBuildItem card = JjqProcessor.createDevUiCard(MAPPED, POLY,
                READERS, ENTRIES, BRIDGES);

        BuildTimeData data = card.getBuildTimeData().get("jjq");
        assertTrue(data.getContent() instanceof Map,
                () -> "content should be plain Java data, was "
                        + data.getContent().getClass());
        assertEquals("jjq mapping report", data.getDescription());
        assertEquals(3, card.getCardTexts().size());
        assertEquals(1, card.getPages().size());
        assertFalse(card.getCardTexts().get(1).getStaticText().isEmpty());
    }

    @Test
    void devUiCardAcceptsOptionalEndpointReportForNonRestApps() throws Exception {
        // Non-REST apps do not produce JjqEndpointReportBuildItem; devUiCard must accept Optional.
        assertEquals(CardPageBuildItem.class,
                JjqProcessor.class.getDeclaredMethod("devUiCard",
                        CurateOutcomeBuildItem.class, List.class, List.class, List.class,
                        Optional.class).getReturnType());
        CardPageBuildItem card = JjqProcessor.createDevUiCard(MAPPED, POLY,
                READERS, List.of(), BRIDGES);
        assertEquals("0 served | 0 declined | 0 unverifiable",
                card.getCardTexts().get(1).getStaticText());
    }

    @Test
    void reportJsonEndpointsIsAnchoredAndSilentWithoutRestCapability() throws Exception {
        Method m = JjqProcessor.class.getDeclaredMethod("reportJsonEndpoints",
                JjqRestReplacementBuildItem.class,
                Capabilities.class,
                CurateOutcomeBuildItem.class,
                CombinedIndexBuildItem.class,
                List.class,
                List.class,
                BuildProducer.class);
        Produce produce = m.getAnnotation(Produce.class);
        assertTrue(produce != null && produce.value().equals(MainClassBuildItem.class),
                "reportJsonEndpoints must be anchored with @Produce(MainClassBuildItem.class)");

        List<JjqEndpointReportBuildItem> produced = new ArrayList<>();
        new JjqProcessor().reportJsonEndpoints(
                new JjqRestReplacementBuildItem(false),
                new Capabilities(Set.of()),
                null,
                null,
                List.of(),
                List.of(),
                produced::add);
        assertTrue(produced.isEmpty(),
                "Apps without Capability.REST must remain silent and produce no endpoint report");
    }
}

package io.hyperfoil.tools.jjq.benchmark;

/**
 * Deterministic XML benchmark fixtures covering four realistic shapes:
 * <ul>
 *   <li>{@code small} (~2.1 KB): 10 structured service records with attributes and children</li>
 *   <li>{@code records} (~96 KB): 450 structured service records (attributes + 5 scalar fields)</li>
 *   <li>{@code attrs} (~91 KB): 750 self-closing JUnit-style elements with 5 attributes each</li>
 *   <li>{@code nested} (~100 KB): 300 namespaced nested CI builds with prefixes, entities, and CDATA</li>
 * </ul>
 */
final class XmlBenchmarkFixtures {

    private XmlBenchmarkFixtures() {}

    static String generate(String fixture) {
        return switch (fixture) {
            case "small" -> records(10);
            case "records" -> records(450);
            case "attrs" -> attrHeavy(750);
            case "nested" -> nested(300);
            default -> throw new IllegalArgumentException("Unknown XML fixture: " + fixture);
        };
    }

    private static String records(int count) {
        StringBuilder sb = new StringBuilder(count * 220);
        sb.append("<catalog>\n");
        for (int i = 0; i < count; i++) {
            sb.append("  <item id=\"").append(i).append("\" status=\"active\" tier=\"gold\">\n");
            sb.append("    <name>Service Node ").append(i).append("</name>\n");
            sb.append("    <host>node-").append(i % 64).append(".cluster.internal</host>\n");
            sb.append("    <port>").append(8000 + (i % 1000)).append("</port>\n");
            sb.append("    <latency>").append(12.5 + (i % 100) * 0.25).append("</latency>\n");
            sb.append("    <region>us-east-").append((i % 4) + 1).append("</region>\n");
            sb.append("  </item>\n");
        }
        sb.append("</catalog>\n");
        return sb.toString();
    }

    private static String attrHeavy(int count) {
        StringBuilder sb = new StringBuilder(count * 130);
        sb.append("<testsuite name=\"unit\" tests=\"").append(count).append("\">\n");
        for (int i = 0; i < count; i++) {
            sb.append("  <testcase classname=\"io.hyperfoil.tools.jjq.Test").append(i % 50)
              .append("\" name=\"testCase").append(i)
              .append("\" time=\"0.0").append(10 + (i % 90))
              .append("\" status=\"passed\" thread=\"worker-").append(i % 8)
              .append("\"/>\n");
        }
        sb.append("</testsuite>\n");
        return sb.toString();
    }

    private static String nested(int count) {
        StringBuilder sb = new StringBuilder(count * 340);
        sb.append("<builds xmlns:ns=\"urn:ci\">\n");
        for (int i = 0; i < count; i++) {
            sb.append("  <ns:build id=\"").append(i).append("\">\n");
            sb.append("    <ns:meta><ns:user>dev").append(i % 20)
              .append("</ns:user><ns:branch>main</ns:branch></ns:meta>\n");
            sb.append("    <ns:steps>\n");
            sb.append("      <ns:step name=\"compile\"><ns:msg>ok &amp; clean</ns:msg><ns:ms>")
              .append(120 + i).append("</ns:ms></ns:step>\n");
            sb.append("      <ns:step name=\"test\"><ns:msg><![CDATA[passed 100% <fast>]]></ns:msg><ns:ms>")
              .append(450 + i).append("</ns:ms></ns:step>\n");
            sb.append("    </ns:steps>\n");
            sb.append("  </ns:build>\n");
        }
        sb.append("</builds>\n");
        return sb.toString();
    }
}

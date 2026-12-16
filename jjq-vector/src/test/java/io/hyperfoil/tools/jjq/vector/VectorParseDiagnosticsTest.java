package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #316: vector kernels decline invalid input and the scalar fallback
 * must produce identical line/column/expected-token diagnostics whether the
 * vector module is enabled or disabled.
 */
class VectorParseDiagnosticsTest {

    private static String error(boolean tree, byte[] bytes) {
        try {
            if (tree) JqValues.parseStrict(bytes);
            else JqValues.parseDocumentStrict(bytes);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    @Test
    void vectorFailureDiagnosticsMatchDisabledScalarPath() {
        String[] bad = {
                "{\"a\":1}\n trailing",
                "[\n  \"é😀\",\n  @\n]",
                "{\"a\":\"\\q\"}",
                "[1,2}",
                "{\"a\":1,\"b\":\"x\\uZZZZ\"}",
                "{\"a\":1,\"b\":\"x\\uD800\"}",
                "01",
                "1."
        };
        List<String> enabledTree = new ArrayList<>();
        List<String> enabledDoc = new ArrayList<>();
        for (String doc : bad) {
            byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
            String t = error(true, bytes);
            String d = error(false, bytes);
            assertNotNull(t, doc);
            assertNotNull(d, doc);
            assertTrue(t.contains("at line "), t);
            assertTrue(t.contains(", column "), t);
            assertTrue(t.contains("expected "), t);
            assertTrue(t.contains("found "), t);
            enabledTree.add(t);
            enabledDoc.add(d);
        }
        System.setProperty("jjq.vector.enabled", "false");
        VectorKernels.refreshEnabled();
        try {
            for (int i = 0; i < bad.length; i++) {
                byte[] bytes = bad[i].getBytes(StandardCharsets.UTF_8);
                assertEquals(enabledTree.get(i), error(true, bytes), "tree " + bad[i]);
                assertEquals(enabledDoc.get(i), error(false, bytes), "doc " + bad[i]);
            }
        } finally {
            System.clearProperty("jjq.vector.enabled");
            VectorKernels.refreshEnabled();
        }
    }
}

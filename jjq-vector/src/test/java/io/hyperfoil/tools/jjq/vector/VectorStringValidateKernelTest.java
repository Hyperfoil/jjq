package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.value.JsonStringValidateKernel;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Differential pin for the vector clean-string scanner (issue #211
 * Phase 4 follow-up): the kernel agrees with a scalar mirror of the
 * strict validator's string scan on every shape — clean, escaped,
 * unterminated, boundary lengths at every species residue — and the
 * ServiceLoader route resolves when the module is present.
 */
class VectorStringValidateKernelTest {

    private final VectorStringValidateKernel kernel = new VectorStringValidateKernel();

    // ------------------------------------------------------------------
    // Scalar oracle: mirrors StrictByteValidator.validateStringScalar's
    // clean-path decision — closing quote found with no backslash before
    // it (end), backslash first (decline), range end (unterminated).
    // ------------------------------------------------------------------

    private static int oracleFindCleanStringEnd(byte[] d, int pos, int end) {
        int p = pos + 1;
        while (p < end) {
            byte b = d[p];
            if (b == '"') return p + 1;
            if (b == '\\') return JsonStringValidateKernel.DECLINED;
            p++;
        }
        return -1;
    }

    private void assertKernelMatchesOracle(byte[] doc, int quotePos) {
        int expected = oracleFindCleanStringEnd(doc, quotePos, doc.length);
        int actual = kernel.findCleanStringEnd(doc, quotePos, doc.length);
        assertEquals(expected, actual,
                "at " + quotePos + " in [" + new String(doc, StandardCharsets.ISO_8859_1) + "]");
    }

    @Test
    void cleanStringsReturnTheClosingQuote() {
        assertKernelMatchesOracle(bytes("\"hello\""), 0);
        assertKernelMatchesOracle(bytes("\"\""), 0);
        assertKernelMatchesOracle(bytes("\"a\"trailing"), 0);
        // Structural bytes inside the string never terminate it.
        assertKernelMatchesOracle(bytes("\"a{b[c:d,e}f]\""), 0);
        // Multi-byte UTF-8 content (validated elsewhere; raw bytes here).
        assertKernelMatchesOracle("\"caf\u00e9 \ud83d\ude00\"".getBytes(StandardCharsets.UTF_8), 0);
        // Raw control characters are accepted like the strict parser.
        assertKernelMatchesOracle(bytes("\"a\nb\tc\""), 0);
    }

    @Test
    void escapedStringsDecline() {
        assertKernelMatchesOracle(bytes("\"a\\\"b\""), 0);
        assertKernelMatchesOracle(bytes("\"a\\\\b\""), 0);
        assertKernelMatchesOracle(bytes("\"\\u0041\""), 0);
        // A lone backslash at the range end.
        assertKernelMatchesOracle(bytes("\"abc\\"), 0);
    }

    @Test
    void unterminatedCleanStringsReturnMinusOne() {
        assertKernelMatchesOracle(bytes("\"unterminated"), 0);
        assertKernelMatchesOracle(bytes("\""), 0);
    }

    @Test
    void boundaryResiduesMatchAtEveryOffset() {
        // Documents sized across the species boundary with a closing
        // quote at every residue 0..STEP+2: the vector/tail split must
        // agree with the scalar oracle everywhere.
        int step = io.hyperfoil.tools.jjq.vector.VectorSupport.preferredSpecies().length();
        for (int lead = 0; lead <= step + 2; lead++) {
            for (int tail = 0; tail <= 3; tail++) {
                byte[] doc = new byte[1 + lead + 1 + tail];
                doc[0] = '"';
                for (int i = 1; i <= lead; i++) doc[i] = 'x';
                doc[1 + lead] = '"';
                for (int i = 0; i < tail; i++) doc[2 + lead + i] = ',';
                assertKernelMatchesOracle(doc, 0);
                // Same shape but unterminated (no closing quote).
                byte[] open = new byte[doc.length - 1 - tail];
                open[0] = '"';
                for (int i = 1; i < open.length; i++) open[i] = 'x';
                assertKernelMatchesOracle(open, 0);
            }
        }
    }

    @Test
    void stringsAtInteriorPositionsMatch() {
        // Strings not starting at offset 0 exercise unaligned vector
        // loads — the load from pos+1 may cross species boundaries.
        byte[] doc = bytes("   {\"key\" : \"value\", \"other\" : 12}");
        for (int i = 0; i < doc.length; i++) {
            if (doc[i] == '"') {
                assertKernelMatchesOracle(doc, i);
            }
        }
    }

    @Test
    void randomizedDifferentialFuzz() {
        Random rng = new Random(0x5EED5);
        String alphabet = "ab{}[]:,\\\"\u00e9\n ";
        for (int round = 0; round < 3000; round++) {
            int len = 1 + rng.nextInt(200);
            byte[] doc = new byte[len];
            for (int i = 0; i < len; i++) {
                doc[i] = (byte) alphabet.charAt(rng.nextInt(alphabet.length()));
            }
            int quotePos = rng.nextInt(len);
            doc[quotePos] = '"';
            assertKernelMatchesOracle(doc, quotePos);
        }
    }

    @Test
    void serviceLoaderRouteResolves() {
        var it = ServiceLoader.load(JsonStringValidateKernel.class).iterator();
        assertTrue(it.hasNext(), "jjq-vector must register the string kernel");
        JsonStringValidateKernel loaded = it.next();
        assertNotNull(loaded);
        assertTrue(loaded instanceof VectorStringValidateKernel);
    }

    @Test
    void disabledKernelIsReportedDisabled() {
        String previous = System.getProperty(VectorKernels.ENABLE_PROPERTY);
        try {
            System.setProperty(VectorKernels.ENABLE_PROPERTY, "false");
            VectorKernels.refreshEnabled();
            assertTrue(!kernel.isEnabled());
        } finally {
            if (previous == null) {
                System.clearProperty(VectorKernels.ENABLE_PROPERTY);
            } else {
                System.setProperty(VectorKernels.ENABLE_PROPERTY, previous);
            }
            VectorKernels.refreshEnabled();
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}

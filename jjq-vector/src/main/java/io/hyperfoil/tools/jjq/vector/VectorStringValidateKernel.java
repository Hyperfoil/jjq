package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.value.JsonStringValidateKernel;
import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * Vector API clean-string scanner for the strict validation gate
 * (issue #211 Phase 4 follow-up).
 *
 * <p>Processes one vector of bytes per iteration (64 bytes on AVX-512,
 * 32 on AVX2, 16 on SSE): classifies quotes and backslashes into a
 * bitmask and jumps straight to the first hit, versus the scalar SWAR
 * scanner's 8-byte steps. Only escape-free strings are served — the
 * first backslash before a closing quote declines to the caller's
 * scalar path, which owns all escape validation (profiles put the
 * clean-string scan at ~70% of the whole-document strict validation
 * walk on string-heavy input).</p>
 */
public final class VectorStringValidateKernel implements JsonStringValidateKernel {

    private static final VectorSpecies<Byte> SPECIES = blockSpecies();
    private static final int STEP = SPECIES.length();

    private static VectorSpecies<Byte> blockSpecies() {
        VectorSpecies<Byte> preferred = VectorSupport.preferredSpecies();
        return preferred.length() <= 64 ? preferred : ByteVector.SPECIES_512;
    }

    @Override
    public boolean isEnabled() {
        return VectorKernels.isSupported();
    }

    @Override
    public int findCleanStringEnd(byte[] d, int pos, int end) {
        int r = findQuoteOrBackslash(d, pos + 1, end);
        if (r >= 0) return r;
        return r == Integer.MIN_VALUE ? -1 : DECLINED;
    }

    @Override
    public int findQuoteOrBackslash(byte[] d, int start, int end) {
        int p = start;
        while (p + STEP <= end) {
            ByteVector v = ByteVector.fromArray(SPECIES, d, p);
            // One mask-level OR feeds a single toLong (the per-call
            // mask->long conversion dominates profiles of these loops).
            long hit = v.compare(VectorOperators.EQ, (byte) '"')
                    .or(v.compare(VectorOperators.EQ, (byte) '\\'))
                    .toLong();
            if (hit != 0) {
                int idx = Long.numberOfTrailingZeros(hit);
                int hitPos = p + idx;
                return d[hitPos] == '"' ? hitPos + 1 : ~hitPos;
            }
            p += STEP;
        }
        // Scalar tail: fewer than STEP bytes remain to the range end.
        while (p < end) {
            byte b = d[p];
            if (b == '"') return p + 1;
            if (b == '\\') return ~p;
            p++;
        }
        return Integer.MIN_VALUE; // unterminated, no escapes
    }
}

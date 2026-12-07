package io.hyperfoil.tools.jjq.mapper;

/**
 * Control-flow signal from a {@link DirectReader} to run the existing
 * strict parse-plus-map path over the complete original input instead of
 * completing the direct read (issue #170).
 *
 * <p>Thrown for every input outside the canonical fast path: unknown or
 * escaped field names, nested values, accepted-but-uncached coercions,
 * duplicates, malformed separators and trailing content. The fallback path
 * then reproduces today's exact behavior — accepted coercions, binding
 * errors and syntax errors alike — so catching this exception and
 * retrying generically can never weaken validation.</p>
 *
 * <p>Carries no stack trace: it is a routine outcome, not a failure.</p>
 */
public final class DirectReadFallbackException extends RuntimeException {

    /**
     * Shared stackless instance: the signal carries no state and no stack
     * trace, so throwing it repeatedly (including concurrently) is safe and
     * allocation-free. Generated readers throw it on every non-canonical
     * input, which is a routine outcome, not a failure.
     */
    public static final DirectReadFallbackException INSTANCE = new DirectReadFallbackException();

    private final java.util.List<?> partialElements;
    private final JqMapperException partialElementFailure;

    /** Creates a fallback signal. */
    public DirectReadFallbackException() {
        super(null, null, false, false);
        this.partialElements = null;
        this.partialElementFailure = null;
    }

    private DirectReadFallbackException(java.util.List<?> partialElements,
                                        JqMapperException partialElementFailure) {
        super(null, null, false, false);
        this.partialElements = partialElements;
        this.partialElementFailure = partialElementFailure;
    }

    /**
     * Signal fallback while preserving elements already constructed on a list/array
     * direct read so the caller binds only the remaining tail (issue #261).
     * Reuses {@link #INSTANCE} when no elements were constructed yet.
     */
    static DirectReadFallbackException partial(java.util.List<?> elements) {
        if (elements == null || elements.isEmpty()) return INSTANCE;
        return new DirectReadFallbackException(elements, null);
    }

    /**
     * Signal fallback while preserving both already-constructed elements and a
     * user constructor/setter failure on the next element so syntax validation
     * runs first without retrying any user constructor (issues #260, #261).
     */
    static DirectReadFallbackException partial(java.util.List<?> elements, JqMapperException failure) {
        if ((elements == null || elements.isEmpty()) && failure == null) return INSTANCE;
        return new DirectReadFallbackException(elements, failure);
    }

    boolean hasPartialState() {
        return (partialElements != null && !partialElements.isEmpty()) || partialElementFailure != null;
    }

    java.util.List<?> partialElements() {
        return partialElements;
    }

    JqMapperException partialElementFailure() {
        return partialElementFailure;
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}

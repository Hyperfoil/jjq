package io.hyperfoil.tools.jjq.mapper;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Registry mechanics for build-time generated direct readers (issue #173):
 * registration, lookup, duplicate rejection and the untouched default path.
 * Read semantics of generated readers are pinned in the deployment module,
 * where the bytecode is emitted.
 */
class DirectReaderRegistryTest {

    record Flat(String name, int age) {}

    static final class StubReader implements DirectReader<Flat> {
        @Override
        public Class<Flat> type() {
            return Flat.class;
        }

        @Override
        public Flat read(byte[] json, JqMapper mapper) {
            throw new DirectReadFallbackException();
        }
    }

    @Test
    void unregisteredTypeHasNoReader() {
        assertNull(JqMapper.create().directReaderFor(Flat.class));
    }

    @Test
    void registeredReaderIsShared() {
        StubReader reader = new StubReader();
        JqMapper mapper = JqMapper.builder().registerDirectReader(reader).build();
        assertSame(reader, mapper.directReaderFor(Flat.class));
    }

    @Test
    void duplicateRegistrationFailsFast() {
        assertThrows(JqMapperException.class, () -> JqMapper.builder()
                .registerDirectReader(new StubReader())
                .registerDirectReader(new StubReader())
                .build());
    }

    @Test
    void fallbackSignalCarriesNoStackTrace() {
        DirectReadFallbackException signal = assertThrows(DirectReadFallbackException.class,
                () -> new StubReader().read(new byte[0], JqMapper.create()));
        assertEquals(0, signal.getStackTrace().length);
    }

    // ------------------------------------------------------------------
    // Review round 3: registered readers must not pay (or crash on)
    // mapping resolution before running
    // ------------------------------------------------------------------

    /** Unmappable by ClassMapping: no no-arg constructor, no creator, no builder. */
    static final class NoArgless {
        final String value;
        NoArgless(String value) { this.value = value; }
    }

    static final class NoArglessReader implements DirectReader<NoArgless> {
        @Override
        public Class<NoArgless> type() { return NoArgless.class; }

        @Override
        public NoArgless read(byte[] json, JqMapper mapper) { return new NoArgless("stub"); }
    }

    @Test
    void registeredReaderForUnmappableTypeSkipsMappingResolution() {
        // The round-3 ordering bug hoisted getMapping above the reader
        // attempt: a registered reader for a class mapping resolution
        // cannot serve threw "requires a no-arg constructor" before the
        // reader ever ran. Registration must win untouched.
        JqMapper mapper = JqMapper.builder().registerDirectReader(new NoArglessReader()).build();
        NoArgless lenient = mapper.fromJson("{\"x\":1}", NoArgless.class);
        assertEquals("stub", lenient.value);
        NoArgless strict = mapper.fromJsonStrict("{\"x\":1}".getBytes(), NoArgless.class);
        assertEquals("stub", strict.value);
        // Without the registration the same target still reports the
        // mapping failure exactly as before.
        assertThrows(JqMapperException.class,
                () -> JqMapper.create().fromJson("{\"x\":1}", NoArgless.class));
    }

    record FallbackThenPlan(String name, int age) {}

    static final class FallingBackReader implements DirectReader<FallbackThenPlan> {
        @Override
        public Class<FallbackThenPlan> type() { return FallbackThenPlan.class; }

        @Override
        public FallbackThenPlan read(byte[] json, JqMapper mapper) {
            throw new DirectReadFallbackException();
        }
    }

    @Test
    void registeredReaderFallbackStillReachesTheReflectionPlan() {
        // A registered reader that falls back must hand off to the hooks
        // below (the reflection direct-read plan), which resolve the
        // mapping lazily at that point — not before the reader attempt.
        JqMapper mapper = JqMapper.builder().registerDirectReader(new FallingBackReader()).build();
        FallbackThenPlan strict = mapper.fromJsonStrict(
                "{\"name\":\"k\",\"age\":3}".getBytes(), FallbackThenPlan.class);
        assertEquals(new FallbackThenPlan("k", 3), strict);
        FallbackThenPlan lenient = mapper.fromJson("{\"name\":\"k\",\"age\":3}", FallbackThenPlan.class);
        assertEquals(new FallbackThenPlan("k", 3), lenient);
    }
}

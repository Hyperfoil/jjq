package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;
import com.fasterxml.jackson.annotation.JsonProperty;

import io.hyperfoil.tools.jjq.mapper.JqEnum;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.mapper.ShapeMismatchException;
import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * {@code @JsonEnumDefaultValue} parity (issue #292): unknown wire strings
 * bind the marked constant; known names always win; an explicit native
 * {@code @JqEnum(onUnknown = NULL)} policy wins over the bridge fallback;
 * non-string shapes are mismatches, never silent nulls.
 */
class JacksonEnumDefaultTest {

    private final JqMapper mapper = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .build();

    enum Status { ACTIVE, INACTIVE, @JsonEnumDefaultValue UNKNOWN }

    enum Renamed {
        @JsonProperty("on")
        ON,
        @JsonEnumDefaultValue
        OTHER
    }

    @JqEnum(onUnknown = JqEnum.OnUnknown.NULL)
    enum NativePolicy { A, @JsonEnumDefaultValue B }

    enum Ambiguous {
        @JsonEnumDefaultValue FIRST,
        @JsonEnumDefaultValue SECOND
    }

    enum Coded {
        LOW(1), HIGH(2), @JsonEnumDefaultValue UNKNOWN(0);

        private final int code;

        Coded(int code) { this.code = code; }

        @com.fasterxml.jackson.annotation.JsonValue
        public int code() { return code; }
    }

    @JqEnum(onUnknown = JqEnum.OnUnknown.NULL)
    enum CodedLenient {
        A(1);

        private final int code;

        CodedLenient(int code) { this.code = code; }

        @com.fasterxml.jackson.annotation.JsonValue
        public int code() { return code; }
    }

    enum Plain { A, B }

    record StatusHolder(Status status) {}

    record PlainHolder(Plain plain) {}

    @Test
    void unknownStringBindsDefaultConstant() {
        assertEquals(Status.UNKNOWN,
                mapper.fromJqValue(JqValues.parse("\"RETIRED\""), Status.class));
    }

    @Test
    void knownNameWinsOverDefault() {
        assertEquals(Status.ACTIVE,
                mapper.fromJqValue(JqValues.parse("\"ACTIVE\""), Status.class));
    }

    @Test
    void wireNameWinsOverDefault() {
        assertEquals(Renamed.ON,
                mapper.fromJqValue(JqValues.parse("\"on\""), Renamed.class));
        assertEquals(Renamed.OTHER,
                mapper.fromJqValue(JqValues.parse("\"nope\""), Renamed.class));
    }

    @Test
    void nativeLeniencyWinsOverBridgeDefault() {
        // @JqEnum(onUnknown = NULL) is an explicit native deser policy.
        assertNull(mapper.fromJqValue(JqValues.parse("\"nope\""), NativePolicy.class));
    }

    @Test
    void unmatchedNumberIsShapeMismatch() {
        assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJqValue(JqValues.parse("1"), Status.class));
    }

    @Test
    void booleanIsShapeMismatch() {
        assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJqValue(JqValues.parse("true"), Status.class));
    }

    @Test
    void knownNumericCodeBinds() {
        assertEquals(Coded.HIGH, mapper.fromJqValue(JqValues.parse("2"), Coded.class));
        assertEquals(Coded.UNKNOWN, mapper.fromJqValue(JqValues.parse("0"), Coded.class));
    }

    @Test
    void unknownNumericCodeBindsDefault() {
        // Numeric @JsonValue enum: unknown code is a value mismatch, not a
        // shape mismatch (review finding 2).
        assertEquals(Coded.UNKNOWN, mapper.fromJqValue(JqValues.parse("418"), Coded.class));
    }

    @Test
    void numericUnknownWithNativeNullPolicy() {
        assertNull(mapper.fromJqValue(JqValues.parse("9"), CodedLenient.class));
    }

    @Test
    void bindingSchemaDisqualifiesDefaultConstantEnums() {
        // Quarkus direct readers cannot express the fallback (review
        // finding 1): the holder stays on the tree path, while a plain enum
        // holder keeps its eligibility.
        assertTrue(mapper.bindingSchemaFor(PlainHolder.class).eligibleForDirectReader(),
                mapper.bindingSchemaFor(PlainHolder.class).ineligibilityReasons().toString());
        assertFalse(mapper.bindingSchemaFor(StatusHolder.class).eligibleForDirectReader());
    }

    @Test
    void duplicateDefaultsFailFast() {
        JqMapperException e = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("\"x\""), Ambiguous.class));
        assertTrue(e.getMessage().contains("ambiguous"), e.getMessage());
    }
}

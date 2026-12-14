package io.hyperfoil.tools.jjq.mapper;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Emit a {@code String}/{@code CharSequence} property verbatim as raw JSON
 * instead of quoting and escaping it: pre-serialized fragments (already
 * encoded JSON) pass through untouched.
 *
 * <pre>{@code
 * @JqMapped
 * record Event(
 *     @JqName("id") String id,
 *     @JqRawValue @JqName("payload") String payload
 * ) {}
 * }</pre>
 *
 * <p>With {@code payload = "{\"kind\":\"click\"}"} the output is
 * {@code {"id":"e1","payload":{"kind":"click"}}} — the fragment's bytes are
 * written as-is (no validation, no re-formatting), exactly like Jackson's
 * {@code @JsonRawValue}. A {@code null} value renders as {@code null}; an
 * empty string writes nothing after the key. Non-{@code CharSequence} values
 * serialize normally (Jackson parity: the annotation only changes string
 * content).</p>
 *
 * <p>Serialization only: deserialization binds the property normally (a JSON
 * string into the string field). The tree conversion
 * ({@code JqMapper#toJqValue}) parses the fragment so the result is a valid
 * {@code JqValue}; the JSON writers ({@code toJson}/{@code toJsonBytes})
 * emit the original text verbatim.</p>
 *
 * <p><strong>Security:</strong> the fragment is emitted without escaping or
 * validation. Never annotate a property populated from untrusted input: a
 * value that closes the enclosing object and injects a property (JSON
 * injection) is emitted as-is. Only use it for content that was already
 * serialized as JSON by a trusted component.</p>
 *
 * <p>Jackson equivalent: {@code @JsonRawValue} (same semantics and the
 * same injection caveat).</p>
 *
 * @see JqMapped
 */
@Target({ElementType.RECORD_COMPONENT, ElementType.FIELD})
@Retention(RetentionPolicy.RUNTIME)
public @interface JqRawValue {
}

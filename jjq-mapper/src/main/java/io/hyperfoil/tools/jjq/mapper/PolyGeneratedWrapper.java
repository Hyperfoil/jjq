package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * Wraps a {@link GeneratedMapping} for a polymorphic family member so
 * serialization injects the discriminator. Deserialization needs no
 * interception (the base {@link PolyMapping} delegates to the raw
 * mapping).
 *
 * <p>Serialization streams when the delegate provides the brace-less body
 * seam: fields first, then the discriminator — exactly the tree path's
 * append-last injection order, so the streamed output is byte-identical
 * to the injected tree. Mappings without the seam (any-getter extras,
 * legacy pre-seam classes) keep the injected tree, preserving one correct
 * output shape everywhere.</p>
 *
 * @param <T> the member type
 */
final class PolyGeneratedWrapper<T> extends GeneratedMapping<T> {

    private final GeneratedMapping<T> delegate;
    private final PolySerInfo info;
    /** Precomputed {@code "type":"a"} pair (both parts JSON-escaped). */
    private final String discrimPair;
    /** UTF-8 form of {@link #discrimPair}. */
    private final byte[] discrimPairBytes;

    PolyGeneratedWrapper(GeneratedMapping<T> delegate, PolySerInfo info) {
        this.delegate = delegate;
        this.info = info;
        StringBuilder sb = new StringBuilder(
                info.discriminator().length() + info.wireValue().length() + 4);
        JqValues.appendJsonString(sb, info.discriminator());
        sb.append(':');
        JqValues.appendJsonString(sb, info.wireValue());
        this.discrimPair = sb.toString();
        ByteOutput out = new ByteOutput(discrimPair.length() + 4);
        JqValues.appendJsonString(out, info.discriminator());
        out.writeByte(':');
        JqValues.appendJsonString(out, info.wireValue());
        this.discrimPairBytes = out.toByteArray();
    }

    @Override
    public Class<T> type() {
        return delegate.type();
    }

    @Override
    public boolean supportsViews() {
        return delegate.supportsViews();
    }

    @Override
    public boolean supportsSecureFields() {
        return delegate.supportsSecureFields();
    }

    @Override
    public T fromJqValue(JqValue value, JqMapper mapper) {
        return delegate.fromJqValue(value, mapper);
    }

    @Override
    public JqValue toJqValue(T instance, JqMapper mapper) {
        return info.inject(delegate.toJqValue(instance, mapper));
    }

    @Override
    public void appendJson(T instance, StringBuilder sb, JqMapper mapper) {
        if (mapper.activeView() != null || mapper.secureFieldFilter() != null) {
            toJqValue(instance, mapper).appendTo(sb);
            return;
        }
        if (delegate.supportsAppendJsonBody()) {
            sb.append('{');
            if (delegate.appendJsonBody(instance, sb, mapper)) sb.append(',');
            sb.append(discrimPair);
            sb.append('}');
        } else {
            toJqValue(instance, mapper).appendTo(sb);
        }
    }

    @Override
    public void appendJsonBytes(T instance, ByteOutput out, JqMapper mapper) {
        if (mapper.activeView() != null || mapper.secureFieldFilter() != null) {
            toJqValue(instance, mapper).appendToBytes(out);
            return;
        }
        if (delegate.supportsAppendJsonBody()) {
            out.writeByte('{');
            if (delegate.appendJsonBytesBody(instance, out, mapper)) out.writeByte(',');
            out.writeBytes(discrimPairBytes);
            out.writeByte('}');
        } else {
            toJqValue(instance, mapper).appendToBytes(out);
        }
    }
}

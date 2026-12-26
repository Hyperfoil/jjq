package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;

/**
 * Base class for compile-time generated mapping classes.
 *
 * <p>The {@code jjq-mapper-processor} annotation processor generates a subclass
 * of this class for each record annotated with {@link JqMapped}. The generated
 * class is named {@code ClassName_JqMapping} and is automatically discovered
 * by {@link JqMapper} via naming convention.</p>
 *
 * <p>Generated mappings provide:</p>
 * <ul>
 *   <li>Direct constructor calls (no {@code MethodHandle.invokeWithArguments})</li>
 *   <li>Direct accessor calls (no {@code MethodHandle.invoke})</li>
 *   <li>Inlined type conversions (no {@code TypeConverter} dispatch)</li>
 *   <li>Direct-to-JSON serialization ({@code appendJson}) bypassing the JqValue tree</li>
 *   <li>Direct-to-bytes serialization ({@code appendJsonBytes}) bypassing the JqValue tree</li>
 *   <li>Static {@code JqProgram} fields for {@code @JqField} expressions</li>
 *   <li>No reflection at runtime — GraalVM native-image friendly (except the
 *       private-field fallback below, which mirrors the reflection path)</li>
 * </ul>
 *
 * <p>Example generated class:</p>
 * <pre>{@code
 * public final class User_JqMapping extends GeneratedMapping<User> {
 *     private static final JqProgram P_NAME = JqProgram.compile(".name");
 *     private static final JqProgram P_AGE = JqProgram.compile(".age");
 *
 *     @Override
 *     public User fromJqValue(JqValue input, JqMapper mapper) {
 *         return new User(
 *             P_NAME.apply(input).asString(null),
 *             (int) P_AGE.apply(input).asLong(0)
 *         );
 *     }
 *
 *     @Override
 *     public JqValue toJqValue(User instance, JqMapper mapper) {
 *         return JqObject.builder(2)
 *             .put("name", instance.name())
 *             .put("age", (long) instance.age())
 *             .build();
 *     }
 *
 *     @Override
 *     public Class<User> type() { return User.class; }
 * }
 * }</pre>
 *
 * @param <T> the record type being mapped
 * @see JqMapped
 * @see JqMapper
 */
public abstract non-sealed class GeneratedMapping<T> implements Mapping<T> {

    /** Creates a new GeneratedMapping. */
    protected GeneratedMapping() {}

    /**
     * Opt in to the native CharOutput writer for mapper String serialization.
     * Older generated classes and caller-provided StringBuilder writers keep
     * their existing dispatch unless they explicitly override this method.
     * An opted-in mapping must provide a matching CharOutput emitter.
     *
     * @return true when the mapping provides a native buffered writer
     */
    protected boolean usesBufferedJsonWriter() {
        return false;
    }

    /**
     * True when this generated mapping serializes only non-recursive scalar
     * values, allowing cycle-detecting container loops to skip per-element
     * push/pop.
     *
     * @return true when instances can never participate in a cycle
     */
    @Override
    public boolean isFlatScalar() {
        return false;
    }

    /**
     * Delegate {@link #fromJqValue} to the mapper's cached reflective
     * structural mapping for {@code type} (used by generated mappings that
     * specialize hot serialization while delegating cold tree paths).
     *
     * @param mapper the active mapper
     * @param type   the mapped type
     * @param input  the JSON tree to bind
     * @param <T>    the target type
     * @return the deserialized instance
     */
    protected static <T> T reflectiveFromJqValue(JqMapper mapper, Class<T> type, JqValue input) {
        return mapper.reflectiveMapping(type).fromJqValue(input, mapper);
    }

    /**
     * Delegate {@link #toJqValue} to the mapper's cached reflective structural
     * mapping for {@code type} (used by generated mappings that specialize
     * hot byte/String serialization while delegating cold tree paths).
     *
     * @param mapper   the active mapper
     * @param type     the mapped type
     * @param instance the object to convert
     * @param <T>      the source type
     * @return the JSON tree
     */
    protected static <T> JqValue reflectiveToJqValue(JqMapper mapper, Class<T> type, T instance) {
        return mapper.reflectiveMapping(type).toJqValue(instance, mapper);
    }

    /**
     * Return the record class this mapping handles.
     *
     * @return the mapped record class
     */
    public abstract Class<T> type();

    /**
     * Whether this mapping can filter properties under an active
     * {@code @JqView}/{@code @JsonView} (issue #297). Older generated
     * classes return false, so view-bound mappers fall back to reflective
     * mapping instead of silently ignoring the view.
     *
     * @return true when generated view guards were emitted
     */
    public boolean supportsViews() {
        return false;
    }

    /**
     * Whether this mapping can apply {@code @SecureField} role filtering
     * (issue #296). Newly generated classes emit guards and return true;
     * older generated classes return false, so filtered mappers fall back
     * to reflective mapping instead of silently emitting guarded fields.
     *
     * @return true when generated secure-field guards were emitted
     */
    public boolean supportsSecureFields() {
        return false;
    }

    /**
     * Generated-code view predicate: true when the property participates
     * under the mapper's active view (issue #297).
     *
     * @param mapper the application mapper
     * @param views  the property's declared views; null when unannotated,
     *               an empty array for an explicit empty declaration
     * @return true when the property is bound
     */
    protected static boolean viewAllows(JqMapper mapper, Class<?>[] views) {
        Class<?> active = mapper.activeView();
        if (active == null) return true;
        if (views == null) return mapper.isDefaultViewInclusion();
        for (Class<?> view : views) {
            if (view.isAssignableFrom(active)) return true;
        }
        return false;
    }

    /**
     * Generated-code secure-field predicate (issue #296): true when the
     * property is unguarded or the active mapper's filter grants a role.
     * An explicit empty {@code rolesAllowed = {}} fails closed.
     *
     * @param mapper the application mapper
     * @param roles  the property's allowed roles; null when unguarded
     * @return true when the property is serialized
     */
    protected static boolean secureAllows(JqMapper mapper, String[] roles) {
        if (roles == null) return true;
        SecureFieldFilter filter = mapper.secureFieldFilter();
        return filter == null || filter.include(roles);
    }

    /**
     * View-aware required-property check (issue #297): required names whose
     * property is excluded by the active view are not enforced.
     *
     * @param input      the source document
     * @param names      required wire names
     * @param views      parallel view arrays (null entries when unannotated)
     * @param mapper     the application mapper
     * @param simpleName the mapped type name for diagnostics
     */
    protected static void checkRequiredForView(JqValue input, java.util.List<String> names,
            Class<?>[][] views, JqMapper mapper, String simpleName) {
        if (mapper.activeView() == null) {
            TypeConverter.checkRequired(input, names, simpleName);
            return;
        }
        if (names.isEmpty() || !(input instanceof JqObject obj)) return;
        for (int i = 0; i < names.size(); i++) {
            Class<?>[] declared = views != null && i < views.length ? views[i] : null;
            if (viewAllows(mapper, declared) && !obj.has(names.get(i))) {
                throw new JqMapperException("Missing required field \""
                        + names.get(i) + "\" for " + simpleName)
                        .prependPath(names.get(i));
            }
        }
    }

    /**
     * Wire names this generated mapping binds on deserialization
     * (including ignored ones), or {@code null} when the mapping accepts
     * arbitrary keys (any-setter, delegating creator) or does not expose
     * them. An enclosing {@code @JqUnwrapped} property consults this to
     * decide which document keys belong to the nested type (issue #291
     * review).
     *
     * @return the bound wire names, or null when open/unknown
     */
    public java.util.Set<String> knownWireNames() {
        return null;
    }

    /**
     * Optional compile-time generated {@link DirectReader} for single-pass
     * zero-tree bytes-to-target deserialization. Returns {@code null} when
     * the type is not direct-reader eligible (for example, types with
     * {@code @JqField} programs, custom converters, creators, or any-setters).
     *
     * @return the direct reader singleton, or {@code null}
     */
    public DirectReader<T> directReader() {
        return null;
    }

    /**
     * Returns {@code true} when this mapping overrides {@link #fromJsonBytes}
     * and {@link #fromDocument} to evaluate {@code @JqField} projections
     * directly against raw UTF-8 bytes or a {@link io.hyperfoil.tools.jjq.value.JqDocument}
     * tape without materializing an intermediate {@link JqValue} tree.
     */
    public boolean supportsDocumentRead() {
        return false;
    }

    /**
     * Leniently deserialize directly from UTF-8 JSON bytes using compiled
     * on-demand {@code BytePathPlan} queries (or a single {@code JqDocument}
     * tape parse). Returns {@code null} to fall back to tree parsing.
     */
    public T fromJsonBytes(byte[] json, JqMapper mapper) {
        return null;
    }

    /**
     * Deserialize directly from a pre-parsed {@link io.hyperfoil.tools.jjq.value.JqDocument}
     * tape without materializing the full {@link JqValue} tree. Returns
     * {@code null} to fall back to {@code fromJqValue(doc.toJqValue(), mapper)}.
     */
    public T fromDocument(io.hyperfoil.tools.jjq.value.JqDocument doc, JqMapper mapper) {
        return null;
    }

    /**
     * Field lookup that walks the superclass chain from {@code start}
     * (inherited fields, issue #286): plain {@code getDeclaredField} on the
     * mapped class only searches that class and misses superclass fields.
     * Generated mappings use this to initialize F_ handles of
     * superclass-declared private and cross-package fields.
     */
    protected static java.lang.reflect.Field findDeclaredField(Class<?> start, String name)
            throws NoSuchFieldException {
        for (Class<?> level = start; level != null; level = level.getSuperclass()) {
            try {
                return level.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                // keep walking up
            }
        }
        throw new NoSuchFieldException(
                "No field '" + name + "' declared on " + start.getName() + " or superclasses");
    }

    /**
     * Require a scalar (non-container) value for scalar conversion. Returns the
     * value unchanged for nulls and scalars (downstream {@code asX} accessors
     * keep their lenient defaults); throws a shape-mismatch error for arrays
     * and objects.
     *
     * @param value    the extracted value (never null from {@code JqProgram.apply})
     * @param expected human-readable target description for the error, e.g. {@code String}
     * @return the value unchanged
     * @throws JqMapperException if the value is an array or object
     */
    protected static JqValue requireScalar(JqValue value, JqValue.Type expectedType, String expected) {
        if (value != null && value.isContainer()) throw TypeConverter.mismatch(expectedType, expected, value);
        return value;
    }

    /**
     * Precomputed quoted JSON key as a string ({@code "name":}), for generated
     * serializers. Computed once at class-init with the same escaping as the
     * tree path, so exotic wire names serialize identically on every path.
     *
     * @param key the raw wire name
     * @return the quoted key with trailing colon
     */
    protected static String jsonKey(String key) {
        StringBuilder sb = new StringBuilder(key.length() + 3);
        io.hyperfoil.tools.jjq.value.JqValues.appendJsonString(sb, key);
        sb.append(':');
        return sb.toString();
    }

    /**
     * Precomputed quoted JSON key as UTF-8 bytes ({@code "name":}), for
     * generated serializers. Same escaping as {@link #jsonKey(String)}.
     *
     * @param key the raw wire name
     * @return a freshly allocated quoted key with trailing colon
     */
    protected static byte[] jsonKeyBytes(String key) {
        io.hyperfoil.tools.jjq.value.ByteOutput out =
                new io.hyperfoil.tools.jjq.value.ByteOutput(key.length() * 3 + 3);
        io.hyperfoil.tools.jjq.value.JqValues.appendJsonString(out, key);
        out.writeByte(':');
        return out.toByteArray();
    }

    /**
     * Pack the first four key bytes into a big-endian int (constant-key
     * emission, issue #312).
     */
    protected static int packedKeyInt(byte[] key, int offset) {
        return ((key[offset] & 0xFF) << 24)
                | ((key[offset + 1] & 0xFF) << 16)
                | ((key[offset + 2] & 0xFF) << 8)
                | (key[offset + 3] & 0xFF);
    }

    /**
     * Pack eight key bytes into a big-endian long (constant-key emission,
     * issue #312).
     */
    protected static long packedKeyLong(byte[] key, int offset) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (key[offset + i] & 0xFFL);
        }
        return v;
    }

    /**
     * Precomputed quoted JSON key with a fused structural prefix
     * (<code>"{\"name\":"</code> for the first serialized field,
     * {@code ",\"name\":"} for the rest): the no-inclusion serialization
     * path writes one constant per field instead of separate separator and
     * key appends. Same escaping as {@link #jsonKey(String)}.
     *
     * @param key    the raw wire name
     * @param prefix the structural byte before the key (<code>'{'</code> or {@code ','})
     * @return the prefixed quoted key with trailing colon
     */
    protected static String jsonKeyPrefixed(String key, char prefix) {
        StringBuilder sb = new StringBuilder(key.length() + 4);
        sb.append(prefix);
        io.hyperfoil.tools.jjq.value.JqValues.appendJsonString(sb, key);
        sb.append(':');
        return sb.toString();
    }

    /**
     * Precomputed quoted JSON key as UTF-8 bytes with a fused structural
     * prefix; see {@link #jsonKeyPrefixed(String, char)}.
     *
     * @param key    the raw wire name
     * @param prefix the structural byte before the key (<code>'{'</code> or {@code ','})
     * @return the prefixed quoted key bytes with trailing colon
     */
    protected static byte[] jsonKeyPrefixedBytes(String key, char prefix) {
        io.hyperfoil.tools.jjq.value.ByteOutput out =
                new io.hyperfoil.tools.jjq.value.ByteOutput(key.length() * 3 + 4);
        out.writeByte(prefix);
        io.hyperfoil.tools.jjq.value.JqValues.appendJsonString(out, key);
        out.writeByte(':');
        return out.toByteArray();
    }

    /**
     * Precomputed quoted JSON string for an enum wire value, for generated
     * serializers (the wire-name counterpart of {@link #jsonKey(String)},
     * minus the colon). Computed once at class-init with the same escaping
     * as the tree path, so baked wire names serialize identically on every
     * path.
     *
     * @param wire the raw wire value
     * @return the quoted wire value
     */
    protected static String quotedWire(String wire) {
        StringBuilder sb = new StringBuilder(wire.length() + 3);
        io.hyperfoil.tools.jjq.value.JqValues.appendJsonString(sb, wire);
        return sb.toString();
    }

    /**
     * Precomputed quoted JSON string as UTF-8 bytes for an enum wire value;
     * see {@link #quotedWire(String)}.
     *
     * @param wire the raw wire value
     * @return a freshly allocated quoted wire value
     */
    protected static byte[] quotedWireBytes(String wire) {
        io.hyperfoil.tools.jjq.value.ByteOutput out =
                new io.hyperfoil.tools.jjq.value.ByteOutput(wire.length() * 3 + 3);
        io.hyperfoil.tools.jjq.value.JqValues.appendJsonString(out, wire);
        return out.toByteArray();
    }

    /**
     * Whether this mapping provides the brace-less body emitters
     * {@link #appendJsonBody} and {@link #appendJsonBytesBody}: generated
     * mappings with direct emitters override this to true. The
     * polymorphic wrapper consults it before streaming (mappings with
     * any-getters and legacy pre-seam classes keep the injected tree).
     *
     * @return true when the body emitters are available
     */
    protected boolean supportsAppendJsonBody() {
        return false;
    }

    /**
     * Emit the fields of one object WITHOUT the enclosing braces: the
     * separator-flag emission shared with inclusion-filtered appendJson,
     * so a wrapper can frame the output itself (the polymorphic wrapper
     * writes the discriminator after the body, matching the tree path's
     * append-last injection order).
     *
     * @param instance the value to serialize
     * @param sb       the output buffer
     * @param mapper   the application mapper
     * @return true when at least one field was emitted (the caller's
     *         separator decision)
     */
    protected boolean appendJsonBody(T instance, StringBuilder sb, JqMapper mapper) {
        throw new UnsupportedOperationException(
                "This mapping does not support body serialization: " + getClass().getName());
    }

    /**
     * Bytes twin of {@link #appendJsonBody}; same contract.
     *
     * @param instance the value to serialize
     * @param out      the output buffer
     * @param mapper   the application mapper
     * @return true when at least one field was emitted
     */
    protected boolean appendJsonBytesBody(T instance, io.hyperfoil.tools.jjq.value.ByteOutput out,
            JqMapper mapper) {
        throw new UnsupportedOperationException(
                "This mapping does not support body serialization: " + getClass().getName());
    }

    /**
     * Emit any-getter extras into a builder after mapped fields (generated-code
     * counterpart of the reflection path). {@code JqObject} entries are used
     * directly; {@code Map} values are converted ({@code null} becomes JSON
     * null); anything else is ignored. Entries overwrite mapped fields on
     * collision.
     *
     * @param builder the builder holding the mapped fields
     * @param extras  the any-getter result (may be null)
     * @param mapper  the mapper for value conversion
     */
    protected static void putExtras(JqObject.Builder builder, Object extras, JqMapper mapper) {
        if (extras instanceof JqObject jo) {
            jo.forEach(builder::put);
        } else if (extras instanceof java.util.Map<?, ?> map) {
            if (mapper.isOrderMapEntriesByKeys()) {
                for (TypeConverter.WireEntry entry : TypeConverter.sortedMapEntries(map, mapper)) {
                    builder.put(entry.key(), TypeConverter.toJqValue(entry.value(), mapper));
                }
            } else {
                for (java.util.Map.Entry<?, ?> entry : map.entrySet()) {
                    // toJqValue passes JqValue through and maps null to JqNull
                    builder.put(TypeConverter.mapWireKey(entry.getKey(), mapper),
                            TypeConverter.toJqValue(entry.getValue(), mapper));
                }
            }
        }
    }

    /**
     * Lenient boolean coercion mirroring {@code TypeConverter} {@code BOOLEAN}
     * semantics: booleans pass through, numbers follow the zero rule,
     * {@code "true"}/{@code "false"} bind case-insensitively, anything else
     * (including other strings) is a shape mismatch; nulls stay false.
     *
     * @param value the extracted value (never null from {@code JqProgram.apply})
     * @return the coerced boolean
     * @throws JqMapperException if the value is an array, object, or non-boolean string
     */
    protected static boolean asBooleanChecked(JqValue value) {
        return TypeConverter.coerceBoolean(value);
    }

    /**
     * Lenient long coercion mirroring {@code TypeConverter} integral semantics:
     * numbers narrow, booleans follow 0/1, trimmed decimal strings parse,
     * anything else is a shape mismatch; nulls stay zero.
     *
     * @param value the extracted value (never null from {@code JqProgram.apply})
     * @return the coerced long
     * @throws JqMapperException if the value is an array, object, or non-numeric string
     */
    protected static long asLongChecked(JqValue value) {
        return TypeConverter.coerceLong(value, "long");
    }

    /**
     * Null-preserving boxed-scalar coercions mirroring the shared
     * {@code TypeConverter.convert} semantics for reference targets: absent
     * and explicit-null keys bind {@code null} (Jackson parity), non-null
     * inputs convert exactly like the primitive helpers. Small enough to
     * inline at every call site, unlike the {@code convert} switch.
     */
    protected static java.lang.Integer asIntegerChecked(JqValue value) {
        if (value == null || value instanceof io.hyperfoil.tools.jjq.value.JqNull) return null;
        return TypeConverter.coerceInt(value);
    }

    /** Null-preserving boxed coercion; see {@link #asIntegerChecked}. */
    protected static java.lang.Long asLongBoxedChecked(JqValue value) {
        if (value == null || value instanceof io.hyperfoil.tools.jjq.value.JqNull) return null;
        return TypeConverter.coerceLong(value, "long");
    }

    /** Null-preserving boxed coercion; see {@link #asIntegerChecked}. */
    protected static java.lang.Double asDoubleBoxedChecked(JqValue value) {
        if (value == null || value instanceof io.hyperfoil.tools.jjq.value.JqNull) return null;
        return TypeConverter.coerceDouble(value, "double");
    }

    /** Null-preserving boxed coercion; see {@link #asIntegerChecked}. */
    protected static java.lang.Float asFloatBoxedChecked(JqValue value) {
        if (value == null || value instanceof io.hyperfoil.tools.jjq.value.JqNull) return null;
        return (float) TypeConverter.coerceDouble(value, "float");
    }

    /** Null-preserving boxed coercion; see {@link #asIntegerChecked}. */
    protected static java.lang.Boolean asBooleanBoxedChecked(JqValue value) {
        if (value == null || value instanceof io.hyperfoil.tools.jjq.value.JqNull) return null;
        return TypeConverter.coerceBoolean(value);
    }

    /** Null-preserving boxed coercion; see {@link #asIntegerChecked}. */
    protected static java.lang.Short asShortBoxedChecked(JqValue value) {
        if (value == null || value instanceof io.hyperfoil.tools.jjq.value.JqNull) return null;
        return TypeConverter.coerceShort(value);
    }

    /** Null-preserving boxed coercion; see {@link #asIntegerChecked}. */
    protected static java.lang.Byte asByteBoxedChecked(JqValue value) {
        if (value == null || value instanceof io.hyperfoil.tools.jjq.value.JqNull) return null;
        return TypeConverter.coerceByte(value);
    }

    /** Null-preserving boxed coercion; see {@link #asIntegerChecked}. */
    protected static java.lang.Character asCharacterChecked(JqValue value) {
        if (value == null || value instanceof io.hyperfoil.tools.jjq.value.JqNull) return null;
        return TypeConverter.coerceChar(value);
    }

    /**
     * Lenient int coercion mirroring {@code TypeConverter} semantics, with
     * range checking: exact integral values that fit in 32 bits bind,
     * fractions and out-of-range magnitudes are shape mismatches.
     *
     * @param value the extracted value (never null from {@code JqProgram.apply})
     * @return the coerced int
     * @throws JqMapperException on lossy conversions
     */
    protected static int asIntChecked(JqValue value) {
        return TypeConverter.coerceInt(value);
    }

    /**
     * Lenient short coercion mirroring {@code TypeConverter} semantics, with
     * range checking.
     *
     * @param value the extracted value (never null from {@code JqProgram.apply})
     * @return the coerced short
     * @throws JqMapperException on lossy conversions
     */
    protected static short asShortChecked(JqValue value) {
        return TypeConverter.coerceShort(value);
    }

    /**
     * Lenient byte coercion mirroring {@code TypeConverter} semantics, with
     * range checking.
     *
     * @param value the extracted value (never null from {@code JqProgram.apply})
     * @return the coerced byte
     * @throws JqMapperException on lossy conversions
     */
    protected static byte asByteChecked(JqValue value) {
        return TypeConverter.coerceByte(value);
    }

    /**
     * Lenient double coercion mirroring {@code TypeConverter} semantics:
     * numbers widen, booleans follow 0/1, trimmed numeric strings parse,
     * anything else is a shape mismatch; nulls stay zero.
     *
     * @param value the extracted value (never null from {@code JqProgram.apply})
     * @return the coerced double
     * @throws JqMapperException if the value is an array, object, or non-numeric string
     */
    protected static double asDoubleChecked(JqValue value) {
        return TypeConverter.coerceDouble(value, "double");
    }

    /**
     * Lenient char coercion mirroring {@code TypeConverter} semantics:
     * single-character strings unwrap, numbers map by code point, anything
     * else is a shape mismatch; nulls and empty strings stay {@code '\0'}.
     *
     * @param value the extracted value (never null from {@code JqProgram.apply})
     * @return the coerced char
     * @throws JqMapperException if the value is an array, object, multi-character string, or boolean
     */
    protected static char asCharChecked(JqValue value) {
        return TypeConverter.coerceChar(value);
    }

    /**
     * Lenient {@code BigDecimal} coercion mirroring {@code TypeConverter}
     * semantics: numbers convert exactly, booleans map to one/zero, trimmed
     * decimal strings parse, anything else is a shape mismatch; nulls stay null.
     *
     * @param value the extracted value (never null from {@code JqProgram.apply})
     * @return the coerced decimal, or null for null inputs
     * @throws JqMapperException if the value is an array, object, or non-numeric string
     */
    protected static java.math.BigDecimal asBigDecimalChecked(JqValue value) {
        return TypeConverter.coerceBigDecimal(value);
    }

    /**
     * Exact {@code BigInteger} coercion mirroring {@code TypeConverter}
     * semantics: integral numbers of any magnitude bind, fractions and
     * non-finite values mismatch, trimmed integer strings parse; nulls
     * stay null.
     *
     * @param value the extracted value (may be null)
     * @return the coerced integer, or null for null inputs
     * @throws JqMapperException if the value is an array, object, boolean,
     *         fraction, or non-numeric string
     */
    protected static java.math.BigInteger asBigIntegerChecked(JqValue value) {
        return TypeConverter.coerceBigInteger(value);
    }

    /**
     * {@code UUID} coercion mirroring {@code TypeConverter} semantics:
     * canonical strings parse, anything else mismatches; nulls stay null.
     *
     * @param value the extracted value (may be null)
     * @return the UUID, or null for null inputs
     * @throws JqMapperException if the value is not a well-formed UUID string
     */
    protected static java.util.UUID asUuidChecked(JqValue value) {
        return TypeConverter.coerceUuid(value);
    }

    /**
     * {@code URI} coercion mirroring {@code TypeConverter} semantics:
     * strings parse (relative references bind), anything else mismatches;
     * nulls stay null.
     *
     * @param value the extracted value (may be null)
     * @return the URI, or null for null inputs
     * @throws JqMapperException if the value is not a well-formed URI string
     */
    protected static java.net.URI asUriChecked(JqValue value) {
        return TypeConverter.coerceUri(value);
    }

    /**
     * {@code URL} coercion mirroring {@code TypeConverter} semantics:
     * absolute URL strings parse, relative references mismatch; nulls stay null.
     *
     * @param value the extracted value (may be null)
     * @return the URL, or null for null inputs
     * @throws JqMapperException if the value is not a well-formed absolute URL string
     */
    protected static java.net.URL asUrlChecked(JqValue value) {
        return TypeConverter.coerceUrl(value);
    }

    /**
     * {@code Instant} coercion mirroring {@code TypeConverter} semantics:
     * ISO strings parse, epoch numbers bind; nulls stay null.
     */
    protected static java.time.Instant asInstantChecked(JqValue value) {
        return TypeConverter.coerceInstant(value);
    }

    /**
     * {@code LocalDate} coercion mirroring {@code TypeConverter} semantics:
     * ISO strings parse; nulls stay null.
     */
    protected static java.time.LocalDate asLocalDateChecked(JqValue value) {
        return TypeConverter.coerceLocalDate(value);
    }

    /**
     * {@code LocalTime} coercion mirroring {@code TypeConverter} semantics:
     * ISO strings parse; nulls stay null.
     */
    protected static java.time.LocalTime asLocalTimeChecked(JqValue value) {
        return TypeConverter.coerceLocalTime(value);
    }

    /**
     * {@code LocalDateTime} coercion mirroring {@code TypeConverter}
     * semantics: ISO strings parse; nulls stay null.
     */
    protected static java.time.LocalDateTime asLocalDateTimeChecked(JqValue value) {
        return TypeConverter.coerceLocalDateTime(value);
    }

    /**
     * {@code OffsetDateTime} coercion mirroring {@code TypeConverter}
     * semantics: ISO strings parse, epoch numbers bind at UTC; nulls stay null.
     */
    protected static java.time.OffsetDateTime asOffsetDateTimeChecked(JqValue value) {
        return TypeConverter.coerceOffsetDateTime(value);
    }

    /**
     * {@code ZonedDateTime} coercion mirroring {@code TypeConverter}
     * semantics: ISO strings parse, epoch numbers bind at UTC; nulls stay null.
     */
    protected static java.time.ZonedDateTime asZonedDateTimeChecked(JqValue value) {
        return TypeConverter.coerceZonedDateTime(value);
    }

    /**
     * {@code Duration} coercion mirroring {@code TypeConverter} semantics:
     * ISO strings parse, numbers bind as seconds; nulls stay null.
     */
    protected static java.time.Duration asDurationChecked(JqValue value) {
        return TypeConverter.coerceDuration(value);
    }

    /**
     * {@code Period} coercion mirroring {@code TypeConverter} semantics:
     * ISO strings parse; nulls stay null.
     */
    protected static java.time.Period asPeriodChecked(JqValue value) {
        return TypeConverter.coercePeriod(value);
    }

    /**
     * {@code Year} coercion mirroring {@code TypeConverter} semantics:
     * ISO strings parse, whole numbers bind; nulls stay null.
     */
    protected static java.time.Year asYearChecked(JqValue value) {
        return TypeConverter.coerceYear(value);
    }

    /**
     * {@code YearMonth} coercion mirroring {@code TypeConverter} semantics:
     * ISO strings parse; nulls stay null.
     */
    protected static java.time.YearMonth asYearMonthChecked(JqValue value) {
        return TypeConverter.coerceYearMonth(value);
    }

    /**
     * {@code MonthDay} coercion mirroring {@code TypeConverter} semantics:
     * ISO strings parse; nulls stay null.
     */
    protected static java.time.MonthDay asMonthDayChecked(JqValue value) {
        return TypeConverter.coerceMonthDay(value);
    }

    /**
     * {@code OffsetTime} coercion mirroring {@code TypeConverter} semantics:
     * ISO strings parse; nulls stay null.
     */
    protected static java.time.OffsetTime asOffsetTimeChecked(JqValue value) {
        return TypeConverter.coerceOffsetTime(value);
    }

    /**
     * {@code ZoneId} coercion mirroring {@code TypeConverter} semantics:
     * region, offset, and {@code Z} text parse; nulls stay null.
     */
    protected static java.time.ZoneId asZoneIdChecked(JqValue value) {
        return TypeConverter.coerceZoneId(value);
    }

    /**
     * {@code ZoneOffset} coercion mirroring {@code TypeConverter} semantics:
     * offset text and {@code Z} parse; nulls stay null.
     */
    protected static java.time.ZoneOffset asZoneOffsetChecked(JqValue value) {
        return TypeConverter.coerceZoneOffset(value);
    }

    /**
     * Lenient string coercion mirroring {@code TypeConverter} {@code STRING} semantics:
     * nulls stay null, strings unwrap, scalars with source text keep what was
     * written, other scalars render as JSON text, arrays and objects fail fast.
     *
     * @param value the extracted value (never null from {@code JqProgram.apply})
     * @return the coerced string, or null for null inputs
     * @throws JqMapperException if the value is an array or object
     */
    protected static String asStringChecked(JqValue value) {
        if (value == null || value instanceof io.hyperfoil.tools.jjq.value.JqNull) return null;
        if (value instanceof io.hyperfoil.tools.jjq.value.JqString s) return s.stringValue();
        if (value.isContainer()) throw TypeConverter.mismatch(JqValue.Type.STRING, "String", value);
        String source = value.sourceText();
        if (source != null) return source;
        return value.toJsonString();
    }

    /**
     * First-present lookup across a primary key and its aliases: returns the
     * first hit (an explicitly present {@code null} counts as present), else
     * JSON null. Backs aliased fields in generated slow paths, mirroring the
     * reflection {@code FieldMapping} extraction exactly.
     *
     * @param input   the input value (any shape; non-objects yield null)
     * @param primary the primary wire name
     * @param aliases alternative accepted wires, in priority order
     * @return the first present value, or JSON null
     */
    protected static JqValue firstPresent(JqValue input, String primary, String... aliases) {
        if (input instanceof JqObject obj) {
            var hit = obj.tryGet(primary);
            if (hit.isPresent()) return hit.get();
            for (String alias : aliases) {
                hit = obj.tryGet(alias);
                if (hit.isPresent()) return hit.get();
            }
        }
        return io.hyperfoil.tools.jjq.value.JqNull.NULL;
    }

    /**
     * Object-shape gate failure for generated {@code fromJqValue}: mirrors
     * the reflection rule (scalar/array documents with only direct lookups).
     *
     * @param value      the offending input value
     * @param simpleName the bound class simple name (for the message)
     * @return a shape mismatch (always thrown by callers)
     */
    protected static ShapeMismatchException mismatchObject(JqValue value, String simpleName) {
        return TypeConverter.mismatch(JqValue.Type.OBJECT, "object for " + simpleName, value);
    }

    /**
     * Fail on the first unrecognized input key (opt-in strict mode,
     * {@link JqMapper#isFailOnUnknownProperties}). Non-objects pass through
     * (the shape gate reports them); ignored properties belong in
     * {@code known} and never fail. Any-setter mappings skip this entirely
     * (their unknowns are forwarded, not failed) — enforced by codegen.
     *
     * @param input      the input value (may be any shape)
     * @param known      every non-program lookup key of the mapping
     * @param simpleName the bound class simple name (for the message)
     * @throws JqMapperException naming the key, pathed at the key
     */
    protected static void checkUnknownKeys(JqValue input, java.util.Set<String> known, String simpleName) {
        if (!(input instanceof io.hyperfoil.tools.jjq.value.JqObject obj)) return;
        for (int i = 0; i < obj.size(); i++) {
            String key = obj.keyAt(i);
            if (!known.contains(key)) {
                throw new JqMapperException("Unrecognized field \"" + key + "\" for "
                        + simpleName).prependPath(key);
            }
        }
    }

    /**
     * Require an array value for list conversion. Returns {@code null} for
     * null inputs (callers bind those to null — issue #155 Jackson parity);
     * throws a shape-mismatch error for any other non-array shape.
     *
     * @param value  the value to check (may be null)
     * @param target human-readable target description for the error, e.g. {@code List<Tool>}
     * @return the value as a {@code JqArray}, or {@code null} for null inputs
     * @throws JqMapperException if the value is a non-array shape
     */
    protected static io.hyperfoil.tools.jjq.value.JqArray requireArray(JqValue value, String target) {
        if (value == null || value instanceof io.hyperfoil.tools.jjq.value.JqNull) return null;
        if (value instanceof io.hyperfoil.tools.jjq.value.JqArray arr) return arr;
        throw TypeConverter.mismatch(JqValue.Type.ARRAY, "array for " + target, value);
    }

    /**
     * Require a string scalar for adapter {@code from} methods (issue #120):
     * strings unwrap, other non-container scalars coerce via {@code asText()}
     * (house scalar leniency), containers fail fast. Nulls never reach here —
     * generated deserializers short-circuit them first.
     *
     * @param value  the extracted value (never null from the guarded call sites)
     * @param target human-readable target description for the error
     * @return the scalar text
     * @throws JqMapperException if the value is a container
     */
    protected static String requireString(JqValue value, String target) {
        if (value instanceof io.hyperfoil.tools.jjq.value.JqString s) return s.stringValue();
        if (value != null && !value.isContainer()) return value.asText();
        throw TypeConverter.mismatch(JqValue.Type.STRING, target, value);
    }

    /**
     * Null-safe wrapper for adapter {@code to} methods returning
     * {@code String}: null becomes JSON null instead of throwing in
     * {@code JqString.of} (issue #120).
     *
     * @param wire the wire string (may be null)
     * @return the JSON string value, or null-as-{@code JqNull}
     */
    protected static JqValue adaptToString(String wire) {
        return wire == null ? io.hyperfoil.tools.jjq.value.JqNull.NULL : io.hyperfoil.tools.jjq.value.JqString.of(wire);
    }

    /**
     * Read a field through a {@code setAccessible(true)} handle — the
     * generated-code counterpart of the reflection path's field fallback
     * (issue #104). Emitted only for private fields with no usable getter;
     * every other shape keeps direct access and stays reflection-free.
     *
     * @param field    the accessible field handle (cached in a static field)
     * @param instance the object to read from
     * @return the field value (boxed for primitive fields)
     * @throws JqMapperException if the read fails
     */
    protected static Object readField(java.lang.reflect.Field field, Object instance) {
        try {
            return field.get(instance);
        } catch (IllegalAccessException e) {
            throw new JqMapperException("Cannot read field " + field.getName(), e);
        }
    }

    /** Primitive-typed field reads (avoid the boxing of {@link #readField}). */
    protected static boolean readBooleanField(java.lang.reflect.Field field, Object instance) {
        try {
            return field.getBoolean(instance);
        } catch (IllegalAccessException e) {
            throw new JqMapperException("Cannot read field " + field.getName(), e);
        }
    }

    /** Primitive-typed field reads (avoid the boxing of {@link #readField}). */
    protected static byte readByteField(java.lang.reflect.Field field, Object instance) {
        try {
            return field.getByte(instance);
        } catch (IllegalAccessException e) {
            throw new JqMapperException("Cannot read field " + field.getName(), e);
        }
    }

    /** Primitive-typed field reads (avoid the boxing of {@link #readField}). */
    protected static short readShortField(java.lang.reflect.Field field, Object instance) {
        try {
            return field.getShort(instance);
        } catch (IllegalAccessException e) {
            throw new JqMapperException("Cannot read field " + field.getName(), e);
        }
    }

    /** Primitive-typed field reads (avoid the boxing of {@link #readField}). */
    protected static int readIntField(java.lang.reflect.Field field, Object instance) {
        try {
            return field.getInt(instance);
        } catch (IllegalAccessException e) {
            throw new JqMapperException("Cannot read field " + field.getName(), e);
        }
    }

    /** Primitive-typed field reads (avoid the boxing of {@link #readField}). */
    protected static long readLongField(java.lang.reflect.Field field, Object instance) {
        try {
            return field.getLong(instance);
        } catch (IllegalAccessException e) {
            throw new JqMapperException("Cannot read field " + field.getName(), e);
        }
    }

    /** Primitive-typed field reads (avoid the boxing of {@link #readField}). */
    protected static float readFloatField(java.lang.reflect.Field field, Object instance) {
        try {
            return field.getFloat(instance);
        } catch (IllegalAccessException e) {
            throw new JqMapperException("Cannot read field " + field.getName(), e);
        }
    }

    /** Primitive-typed field reads (avoid the boxing of {@link #readField}). */
    protected static double readDoubleField(java.lang.reflect.Field field, Object instance) {
        try {
            return field.getDouble(instance);
        } catch (IllegalAccessException e) {
            throw new JqMapperException("Cannot read field " + field.getName(), e);
        }
    }

    /** Primitive-typed field reads (avoid the boxing of {@link #readField}). */
    protected static char readCharField(java.lang.reflect.Field field, Object instance) {
        try {
            return field.getChar(instance);
        } catch (IllegalAccessException e) {
            throw new JqMapperException("Cannot read field " + field.getName(), e);
        }
    }

    /**
     * Write a field through a {@code setAccessible(true)} handle — the
     * generated-code counterpart of the reflection path's field fallback
     * (issue #104). Emitted only for private non-final fields with no setter.
     * Boxed values auto-unbox for primitive fields.
     *
     * @param field    the accessible field handle (cached in a static field)
     * @param instance the object to write to
     * @param value    the value to write (boxed for primitive fields)
     * @throws JqMapperException if the write fails
     */
    protected static void writeField(java.lang.reflect.Field field, Object instance, Object value) {
        try {
            field.set(instance, value);
        } catch (IllegalAccessException e) {
            throw new JqMapperException("Cannot write field " + field.getName(), e);
        }
    }
}

package io.hyperfoil.tools.jjq.mapper.processor;

import io.hyperfoil.tools.jjq.value.JqValues;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Generates an inline {@code DirectReader} implementation inside a
 * {@code *_JqMapping} class emitted by {@link MappingCodeGenerator}.
 *
 * <p>Brings single-pass, zero-tree {@code JqCursor} deserialization to plain
 * Java / Maven / Gradle users of {@code jjq-mapper-processor} without
 * colliding with Quarkus's {@code *_DirectReader} bytecode classes. Anything
 * outside the canonical fast path throws {@code DirectReadFallbackException}
 * so {@code JqMapper} falls back transparently to tree parsing + binding.</p>
 */
final class DirectReaderCodeGenerator {

    private static final int KEY_TABLE_ABOVE_KEYS = 10;

    private DirectReaderCodeGenerator() {}

    private enum Kind {
        STRING, INT, BOXED_INT, LONG, BOXED_LONG, BOOLEAN, BOXED_BOOLEAN,
        DOUBLE, BOXED_DOUBLE, FLOAT, BOXED_FLOAT,
        SHORT, BOXED_SHORT, BYTE, BOXED_BYTE, CHAR, BOXED_CHAR,
        BIG_DECIMAL, BIG_INTEGER, UUID,
        INSTANT, LOCAL_DATE, LOCAL_TIME, LOCAL_DATE_TIME,
        OFFSET_DATE_TIME, ZONED_DATE_TIME, DURATION,
        BYTE_ARRAY, BYTE_BUFFER,
        ENUM, NESTED,
        OPTIONAL, LIST, SET, ARRAY, PRIMITIVE_ARRAY, MAP
    }

    private record TypeSpec(Kind kind, String javaType, TypeSpec inner) {}

    private record FieldSpec(
            String javaName,
            String wireName,
            List<String> aliases,
            TypeSpec typeSpec,
            String setterName, // POJO only (null => direct field write)
            int recordComponentIndex // Record only (-1 for POJOs)
    ) {}

    /** Emit {@code directReader()} + {@code DirectReaderImpl} for a record if eligible. */
    static void emitForRecord(StringBuilder sb, String recordSourceName,
                              List<JqMapperProcessor.ComponentInfo> components,
                              JqMapperProcessor.AnyInfo anyInfo,
                              JqMapperProcessor.CreatorInfo creator,
                              List<String> required,
                              boolean ignoreUnknown,
                              Predicate<String> mappedTypeNames,
                              Function<String, List<String[]>> enumWireResolver) {
        if (creator != null || (anyInfo != null && anyInfo.hasSetter())) return;
        List<FieldSpec> bindable = new ArrayList<>();
        for (int i = 0; i < components.size(); i++) {
            var c = components.get(i);
            if (c.ignored() || c.skipDeserialize()) continue;
            if (c.hasJqField() || c.converterClass() != null || c.adapter() != null
                    || c.format() != null || c.stringShape()) {
                return;
            }
            if (!isCleanWire(c.jsonName())) return;
            for (String a : c.aliases()) {
                if (!isCleanWire(a)) return;
            }
            TypeSpec spec = resolveType(c.typeName(), c.nestedMapped(), mappedTypeNames, enumWireResolver, true);
            if (spec == null) return;
            bindable.add(new FieldSpec(c.name(), c.jsonName(), c.aliases(), spec, null, i));
        }
        if (bindable.isEmpty() || bindable.size() > 64) return;
        emitImpl(sb, recordSourceName, false, components, bindable, required, ignoreUnknown, enumWireResolver);
    }

    /** Emit {@code directReader()} + {@code DirectReaderImpl} for a no-arg POJO if eligible. */
    static void emitForPojo(StringBuilder sb, String classSourceName,
                            List<JqMapperProcessor.PropertyInfo> properties,
                            JqMapperProcessor.AnyInfo anyInfo,
                            JqMapperProcessor.CreatorInfo creator,
                            JqMapperProcessor.BuilderInfo builder,
                            List<String> required,
                            boolean ignoreUnknown,
                            Predicate<String> mappedTypeNames,
                            Function<String, List<String[]>> enumWireResolver) {
        if (creator != null || builder != null || (anyInfo != null && anyInfo.hasSetter())) return;
        List<FieldSpec> bindable = new ArrayList<>();
        for (var p : properties) {
            if (p.ignored() || p.skipDeserialize()) continue;
            if (p.hasJqField() || p.converterClass() != null || p.adapter() != null
                    || p.format() != null || p.stringShape()) {
                return;
            }
            if (p.setterName() == null && (p.privateField() || p.finalField())) return;
            if (!isCleanWire(p.jsonName())) return;
            for (String a : p.aliases()) {
                if (!isCleanWire(a)) return;
            }
            TypeSpec spec = resolveType(p.typeName(), p.nestedMapped(), mappedTypeNames, enumWireResolver, true);
            if (spec == null) return;
            bindable.add(new FieldSpec(p.name(), p.jsonName(), p.aliases(), spec, p.setterName(), -1));
        }
        if (bindable.isEmpty() || bindable.size() > 64) return;
        emitImpl(sb, classSourceName, true, null, bindable, required, ignoreUnknown, enumWireResolver);
    }

    private static boolean isCleanWire(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\' || c < 0x20) return false;
        }
        return true;
    }

    private static TypeSpec resolveType(String typeName, boolean nestedMapped,
                                        Predicate<String> mappedTypeNames,
                                        Function<String, List<String[]>> enumWireResolver,
                                        boolean allowContainer) {
        if (typeName == null) return null;
        return switch (typeName) {
            case "java.lang.String", "String" -> new TypeSpec(Kind.STRING, "java.lang.String", null);
            case "int" -> new TypeSpec(Kind.INT, "int", null);
            case "java.lang.Integer", "Integer" -> new TypeSpec(Kind.BOXED_INT, "java.lang.Integer", null);
            case "long" -> new TypeSpec(Kind.LONG, "long", null);
            case "java.lang.Long", "Long" -> new TypeSpec(Kind.BOXED_LONG, "java.lang.Long", null);
            case "boolean" -> new TypeSpec(Kind.BOOLEAN, "boolean", null);
            case "java.lang.Boolean", "Boolean" -> new TypeSpec(Kind.BOXED_BOOLEAN, "java.lang.Boolean", null);
            case "double" -> new TypeSpec(Kind.DOUBLE, "double", null);
            case "java.lang.Double", "Double" -> new TypeSpec(Kind.BOXED_DOUBLE, "java.lang.Double", null);
            case "float" -> new TypeSpec(Kind.FLOAT, "float", null);
            case "java.lang.Float", "Float" -> new TypeSpec(Kind.BOXED_FLOAT, "java.lang.Float", null);
            case "short" -> new TypeSpec(Kind.SHORT, "short", null);
            case "java.lang.Short", "Short" -> new TypeSpec(Kind.BOXED_SHORT, "java.lang.Short", null);
            case "byte" -> new TypeSpec(Kind.BYTE, "byte", null);
            case "java.lang.Byte", "Byte" -> new TypeSpec(Kind.BOXED_BYTE, "java.lang.Byte", null);
            case "char" -> new TypeSpec(Kind.CHAR, "char", null);
            case "java.lang.Character", "Character" -> new TypeSpec(Kind.BOXED_CHAR, "java.lang.Character", null);
            case "java.math.BigDecimal" -> new TypeSpec(Kind.BIG_DECIMAL, "java.math.BigDecimal", null);
            case "java.math.BigInteger" -> new TypeSpec(Kind.BIG_INTEGER, "java.math.BigInteger", null);
            case "java.util.UUID" -> new TypeSpec(Kind.UUID, "java.util.UUID", null);
            case "java.time.Instant" -> new TypeSpec(Kind.INSTANT, "java.time.Instant", null);
            case "java.time.LocalDate" -> new TypeSpec(Kind.LOCAL_DATE, "java.time.LocalDate", null);
            case "java.time.LocalTime" -> new TypeSpec(Kind.LOCAL_TIME, "java.time.LocalTime", null);
            case "java.time.LocalDateTime" -> new TypeSpec(Kind.LOCAL_DATE_TIME, "java.time.LocalDateTime", null);
            case "java.time.OffsetDateTime" -> new TypeSpec(Kind.OFFSET_DATE_TIME, "java.time.OffsetDateTime", null);
            case "java.time.ZonedDateTime" -> new TypeSpec(Kind.ZONED_DATE_TIME, "java.time.ZonedDateTime", null);
            case "java.time.Duration" -> new TypeSpec(Kind.DURATION, "java.time.Duration", null);
            case "byte[]" -> new TypeSpec(Kind.BYTE_ARRAY, "byte[]", null);
            case "java.nio.ByteBuffer" -> new TypeSpec(Kind.BYTE_BUFFER, "java.nio.ByteBuffer", null);
            // char[] excluded (issue #289 review): its wire form is a JSON string.
            case "int[]", "long[]", "double[]", "float[]", "boolean[]", "short[]" ->
                    allowContainer ? new TypeSpec(Kind.PRIMITIVE_ARRAY, typeName, null) : null;
            default -> {
                if (allowContainer && typeName.startsWith("java.util.Optional<") && typeName.endsWith(">")) {
                    String inner = typeName.substring("java.util.Optional<".length(), typeName.length() - 1).trim();
                    TypeSpec innerSpec = resolveType(inner, false, mappedTypeNames, enumWireResolver, true);
                    if (innerSpec == null || isPrimitive(innerSpec.kind()) || innerSpec.kind() == Kind.OPTIONAL) {
                        yield null;
                    }
                    yield new TypeSpec(Kind.OPTIONAL, typeName, innerSpec);
                }
                if (allowContainer && typeName.startsWith("java.util.List<") && typeName.endsWith(">")) {
                    String inner = typeName.substring("java.util.List<".length(), typeName.length() - 1).trim();
                    TypeSpec innerSpec = resolveType(inner, false, mappedTypeNames, enumWireResolver, false);
                    if (innerSpec == null || isPrimitive(innerSpec.kind())) yield null;
                    yield new TypeSpec(Kind.LIST, typeName, innerSpec);
                }
                if (allowContainer && typeName.startsWith("java.util.Set<") && typeName.endsWith(">")) {
                    String inner = typeName.substring("java.util.Set<".length(), typeName.length() - 1).trim();
                    TypeSpec innerSpec = resolveType(inner, false, mappedTypeNames, enumWireResolver, false);
                    if (innerSpec == null || isPrimitive(innerSpec.kind())) yield null;
                    yield new TypeSpec(Kind.SET, typeName, innerSpec);
                }
                if (allowContainer && isSupportedMap(typeName)) {
                    String valArg = extractMapValueArg(typeName);
                    if (valArg == null) yield null;
                    TypeSpec valSpec = resolveType(valArg, false, mappedTypeNames, enumWireResolver, false);
                    if (valSpec == null || isPrimitive(valSpec.kind())) yield null;
                    yield new TypeSpec(Kind.MAP, typeName, valSpec);
                }
                if (allowContainer && typeName.endsWith("[]") && !typeName.endsWith("[][]")) {
                    String inner = typeName.substring(0, typeName.length() - 2);
                    TypeSpec innerSpec = resolveType(inner, false, mappedTypeNames, enumWireResolver, false);
                    if (innerSpec == null || isPrimitive(innerSpec.kind())) yield null;
                    yield new TypeSpec(Kind.ARRAY, typeName, innerSpec);
                }
                if (typeName.indexOf('<') >= 0 || typeName.endsWith("[]")) yield null;
                if (enumWireResolver.apply(typeName) != null) {
                    yield new TypeSpec(Kind.ENUM, typeName, null);
                }
                if (nestedMapped || mappedTypeNames.test(typeName)) {
                    yield new TypeSpec(Kind.NESTED, typeName, null);
                }
                yield null;
            }
        };
    }

    private static boolean isSupportedMap(String typeName) {
        return (typeName.startsWith("java.util.Map<")
                || typeName.startsWith("java.util.LinkedHashMap<")
                || typeName.startsWith("java.util.HashMap<")) && typeName.endsWith(">");
    }

    private static String extractMapValueArg(String typeName) {
        int lt = typeName.indexOf('<');
        String args = typeName.substring(lt + 1, typeName.length() - 1).trim();
        int comma = args.indexOf(',');
        if (comma < 0) return null;
        String keyArg = args.substring(0, comma).trim();
        if (!"java.lang.String".equals(keyArg) && !"String".equals(keyArg)) return null;
        return args.substring(comma + 1).trim();
    }

    private static boolean isPrimitive(Kind k) {
        return k == Kind.INT || k == Kind.LONG || k == Kind.BOOLEAN || k == Kind.DOUBLE || k == Kind.FLOAT
                || k == Kind.SHORT || k == Kind.BYTE || k == Kind.CHAR;
    }

    private static void emitImpl(StringBuilder sb, String targetSourceName, boolean pojo,
                                 List<JqMapperProcessor.ComponentInfo> allRecordComponents,
                                 List<FieldSpec> bindable, List<String> required,
                                 boolean ignoreUnknown,
                                 Function<String, List<String[]>> enumWireResolver) {
        // Verify all required wire names map to a bindable field slot
        int[] reqSlots = new int[required.size()];
        for (int r = 0; r < required.size(); r++) {
            String reqWire = required.get(r);
            int found = -1;
            for (int i = 0; i < bindable.size(); i++) {
                if (bindable.get(i).wireName().equals(reqWire)) {
                    found = i;
                    break;
                }
            }
            if (found < 0 || !bindable.get(found).aliases().isEmpty()) return;
            reqSlots[r] = found;
        }

        // Build dispatch keys: primaries in field order, then non-colliding aliases
        List<String> keyList = new ArrayList<>(bindable.size());
        for (FieldSpec f : bindable) keyList.add(f.wireName());
        List<Integer> aliasFields = new ArrayList<>();
        for (int i = 0; i < bindable.size(); i++) {
            for (String alias : bindable.get(i).aliases()) {
                if (!keyList.contains(alias)) {
                    keyList.add(alias);
                    aliasFields.add(i);
                }
            }
        }
        byte[][] encodedKeys = new byte[keyList.size()][];
        for (int i = 0; i < keyList.size(); i++) {
            byte[] encoded = JqValues.cleanUtf8Key(keyList.get(i));
            if (encoded == null) return;
            encodedKeys[i] = encoded;
        }
        boolean hasAliases = !aliasFields.isEmpty();
        boolean keyTable = keyList.size() > KEY_TABLE_ABOVE_KEYS;

        // Collect all referenced enum types for static wire-lookup helpers
        Map<String, String> enumHelpers = new LinkedHashMap<>();
        Map<String, List<String[]>> enumRows = new LinkedHashMap<>();
        for (FieldSpec f : bindable) {
            collectEnums(f.typeSpec(), enumWireResolver, enumHelpers, enumRows);
        }

        int dot = targetSourceName.lastIndexOf('.');
        String simpleName = dot >= 0 ? targetSourceName.substring(dot + 1) : targetSourceName;

        sb.append("\n    private static final io.hyperfoil.tools.jjq.mapper.DirectReader<")
          .append(targetSourceName).append("> DIRECT_READER = new _DirectReader();\n\n");
        sb.append("    @Override\n");
        sb.append("    public io.hyperfoil.tools.jjq.mapper.DirectReader<").append(targetSourceName)
          .append("> directReader() {\n");
        sb.append("        return DIRECT_READER;\n");
        sb.append("    }\n\n");

        sb.append("    private static final class _DirectReader implements io.hyperfoil.tools.jjq.mapper.DirectReader<")
          .append(targetSourceName).append("> {\n");
        sb.append("        private static final byte[][] KEYS = {\n");
        for (int i = 0; i < keyList.size(); i++) {
            sb.append("            \"").append(escapeJava(keyList.get(i)))
              .append("\".getBytes(java.nio.charset.StandardCharsets.UTF_8)");
            sb.append(i + 1 < keyList.size() ? ",\n" : "\n");
        }
        sb.append("        };\n");
        sb.append("        private static final int[] HASHES = {");
        for (int i = 0; i < keyList.size(); i++) {
            byte[] w = encodedKeys[i];
            if (i > 0) sb.append(", ");
            sb.append(JqValues.hashFieldName(w, 0, w.length));
        }
        sb.append("};\n");
        if (keyTable) {
            sb.append("        private static final int[] SLOTS = io.hyperfoil.tools.jjq.value.JqValues.buildKeySlots(KEYS, HASHES);\n");
        }
        if (hasAliases) {
            sb.append("        private static final int[] KEY_TO_FIELD = {");
            for (int i = 0; i < bindable.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(i);
            }
            for (int fi : aliasFields) {
                sb.append(", ").append(fi);
            }
            sb.append("};\n");
        }

        sb.append("\n        @Override\n");
        sb.append("        public Class<").append(targetSourceName).append("> type() {\n");
        sb.append("            return ").append(targetSourceName).append(".class;\n");
        sb.append("        }\n\n");

        sb.append("        @Override\n");
        sb.append("        public ").append(targetSourceName)
          .append(" read(byte[] _json, JqMapper _mapper) {\n");
        sb.append("            var _c = io.hyperfoil.tools.jjq.value.JqValues.strictCursor(_json);\n");
        sb.append("            if (!_c.beginDocument()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
        sb.append("            return readObject(_c, _mapper, true);\n");
        sb.append("        }\n\n");

        sb.append("        @Override\n");
        sb.append("        public ").append(targetSourceName)
          .append(" read(byte[] _json, int _offset, int _length, JqMapper _mapper) {\n");
        sb.append("            var _c = io.hyperfoil.tools.jjq.value.JqValues.strictCursor(_json, _offset, _length);\n");
        sb.append("            if (!_c.beginDocument()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
        sb.append("            return readObject(_c, _mapper, true);\n");
        sb.append("        }\n\n");

        sb.append("        @Override\n");
        sb.append("        public Object readAt(io.hyperfoil.tools.jjq.value.JqValues.JqCursor _c, JqMapper _mapper) {\n");
        sb.append("            return readObject(_c, _mapper, false);\n");
        sb.append("        }\n\n");

        sb.append("        private static ").append(targetSourceName)
          .append(" readObject(io.hyperfoil.tools.jjq.value.JqValues.JqCursor _c, JqMapper _mapper, boolean _checkEnd) {\n");
        sb.append("            if (!_c.beginObject()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");

        // Typed value locals initialized to mapping defaults
        for (int i = 0; i < bindable.size(); i++) {
            FieldSpec f = bindable.get(i);
            sb.append("            ").append(f.typeSpec().javaType()).append(" _v").append(i)
              .append(" = ").append(defaultExpr(f.typeSpec())).append(";\n");
        }
        boolean hasNested = bindable.stream().anyMatch(f -> containsNested(f.typeSpec()));
        sb.append("            long _seen = 0L;\n");
        String loopInd = hasNested ? "                " : "            ";
        if (hasNested) {
            sb.append("            try {\n");
        }
        sb.append(loopInd).append("while (_c.nextField()) {\n");
        if (keyTable) {
            sb.append(loopInd).append("    int _k = _c.fieldIndexTable(KEYS, HASHES, SLOTS);\n");
        } else {
            sb.append(loopInd).append("    int _k = _c.fieldIndexHashed(KEYS, HASHES);\n");
        }
        sb.append(loopInd).append("    if (_k < 0) {\n");
        sb.append(loopInd).append("        if (_k == io.hyperfoil.tools.jjq.value.JqValues.JqCursor.UNKNOWN_FIELD\n");
        if (!ignoreUnknown) {
            sb.append(loopInd).append("                && (_mapper == null || !_mapper.isFailOnUnknownProperties())\n");
        }
        sb.append(loopInd).append("                && _c.skipUnknownField()) {\n");
        sb.append(loopInd).append("            continue;\n");
        sb.append(loopInd).append("        }\n");
        sb.append(loopInd).append("        throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
        sb.append(loopInd).append("    }\n");
        if (hasAliases) {
            sb.append(loopInd).append("    int _slot = KEY_TO_FIELD[_k];\n");
        } else {
            sb.append(loopInd).append("    int _slot = _k;\n");
        }
        sb.append(loopInd).append("    long _bit = 1L << _slot;\n");
        sb.append(loopInd).append("    if ((_seen & _bit) != 0L) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
        sb.append(loopInd).append("    _seen |= _bit;\n");
        sb.append(loopInd).append("    if (!_c.expectColon()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
        sb.append(loopInd).append("    var _pk = _c.peekValue();\n");
        sb.append(loopInd).append("    switch (_slot) {\n");
        for (int i = 0; i < bindable.size(); i++) {
            FieldSpec f = bindable.get(i);
            sb.append(loopInd).append("        case ").append(i).append(" -> {\n");
            emitFieldDecode(sb, f.typeSpec(), f.wireName(), "_v" + i, enumHelpers, loopInd + "            ");
            sb.append(loopInd).append("        }\n");
        }
        sb.append(loopInd).append("        default -> throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
        sb.append(loopInd).append("    }\n");
        sb.append(loopInd).append("}\n");
        if (hasNested) {
            sb.append("            } catch (io.hyperfoil.tools.jjq.mapper.JqMapperException _e) {\n");
            sb.append("                if (_checkEnd) throw io.hyperfoil.tools.jjq.mapper.DirectReader.userFailure(_e);\n");
            sb.append("                throw _e;\n");
            sb.append("            }\n");
        }
        sb.append("            if (_checkEnd && !_c.endInput()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");

        // Required checks run after full syntax validation
        for (int r = 0; r < required.size(); r++) {
            String wire = required.get(r);
            int slot = reqSlots[r];
            sb.append("            if ((_seen & ").append(1L << slot).append("L) == 0L) {\n");
            sb.append("                throw new io.hyperfoil.tools.jjq.mapper.JqMapperException(\"Missing required field \\\"")
              .append(escapeJava(wire)).append("\\\" for ").append(escapeJava(simpleName))
              .append("\").prependPath(\"").append(escapeJava(wire)).append("\");\n");
            sb.append("            }\n");
        }

        if (pojo) {
            sb.append("            ").append(targetSourceName).append(" _obj;\n");
            sb.append("            try {\n");
            sb.append("                _obj = new ").append(targetSourceName).append("();\n");
            sb.append("            } catch (Exception _e) {\n");
            sb.append("                throw io.hyperfoil.tools.jjq.mapper.DirectReader.constructFailed(")
              .append(targetSourceName).append(".class, _e);\n");
            sb.append("            }\n");
            for (int i = 0; i < bindable.size(); i++) {
                FieldSpec f = bindable.get(i);
                if (f.setterName() != null) {
                    sb.append("            if ((_seen & ").append(1L << i).append("L) != 0L) {\n");
                    sb.append("                try {\n");
                    sb.append("                    _obj.").append(f.setterName()).append("(_v").append(i).append(");\n");
                    sb.append("                } catch (Exception _e) {\n");
                    sb.append("                    throw io.hyperfoil.tools.jjq.mapper.DirectReader.writeFailed(\"")
                      .append(escapeJava(f.javaName())).append("\", ").append(targetSourceName).append(".class, _e);\n");
                    sb.append("                }\n");
                    sb.append("            }\n");
                } else {
                    sb.append("            if ((_seen & ").append(1L << i).append("L) != 0L) ");
                    sb.append("_obj.").append(f.javaName()).append(" = _v").append(i).append(";\n");
                }
            }
            sb.append("            return _obj;\n");
        } else {
            // Map each record component index to its bindable local (or default if ignored/skipDeserialize)
            int[] compToBind = new int[allRecordComponents.size()];
            java.util.Arrays.fill(compToBind, -1);
            for (int i = 0; i < bindable.size(); i++) {
                compToBind[bindable.get(i).recordComponentIndex()] = i;
            }
            sb.append("            try {\n");
            sb.append("                return new ").append(targetSourceName).append("(");
            for (int ci = 0; ci < allRecordComponents.size(); ci++) {
                if (ci > 0) sb.append(", ");
                if (compToBind[ci] >= 0) {
                    sb.append("_v").append(compToBind[ci]);
                } else {
                    sb.append(defaultForUnboundType(allRecordComponents.get(ci).typeName()));
                }
            }
            sb.append(");\n");
            sb.append("            } catch (Exception _e) {\n");
            sb.append("                throw io.hyperfoil.tools.jjq.mapper.DirectReader.constructFailed(")
              .append(targetSourceName).append(".class, _e);\n");
            sb.append("            }\n");
        }
        sb.append("        }\n");

        // Emit static enum wire lookup helpers
        for (var entry : enumHelpers.entrySet()) {
            String enumType = entry.getKey();
            String helper = entry.getValue();
            List<String[]> rows = enumRows.get(enumType);
            sb.append("\n        private static ").append(enumType).append(" ").append(helper)
              .append("(String _s) {\n");
            sb.append("            if (_s == null) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
            // Wire names first, then constant names (matching JjqProcessor / TypeConverter)
            for (String[] row : rows) {
                sb.append("            if (\"").append(escapeJava(row[1])).append("\".equals(_s)) return ")
                  .append(enumType).append(".").append(row[0]).append(";\n");
            }
            for (String[] row : rows) {
                if (!row[0].equals(row[1])) {
                    sb.append("            if (\"").append(escapeJava(row[0])).append("\".equals(_s)) return ")
                      .append(enumType).append(".").append(row[0]).append(";\n");
                }
            }
            sb.append("            throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
            sb.append("        }\n");
        }

        sb.append("    }\n");
    }

    private static boolean containsNested(TypeSpec spec) {
        return spec != null && (spec.kind() == Kind.NESTED || containsNested(spec.inner()));
    }

    private static void emitFieldDecode(StringBuilder sb, TypeSpec spec, String fieldWire, String targetVar,
                                        Map<String, String> enumHelpers, String ind) {
        sb.append(ind).append("if (_pk == io.hyperfoil.tools.jjq.value.JqValues.JqCursor.ValueKind.NULL) {\n");
        sb.append(ind).append("    if (!_c.readNull()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
        sb.append(ind).append("    ").append(targetVar).append(" = ").append(defaultExpr(spec)).append(";\n");
        sb.append(ind).append("} else {\n");
        emitNonNullDecode(sb, spec, fieldWire, null, targetVar, "_pk", enumHelpers, ind + "    ");
        sb.append(ind).append("}\n");
    }

    private static void emitNonNullDecode(StringBuilder sb, TypeSpec spec, String fieldWire, String innerPathArg,
                                          String targetVar, String pkVar,
                                          Map<String, String> enumHelpers, String ind) {
        switch (spec.kind()) {
            case STRING -> {
                sb.append(ind).append("if (").append(pkVar).append(" != io.hyperfoil.tools.jjq.value.JqValues.JqCursor.ValueKind.STRING) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
                sb.append(ind).append("String _s = _c.readString();\n");
                sb.append(ind).append("if (_s == null) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
                sb.append(ind).append(targetVar).append(" = _s;\n");
            }
            case INT, BOXED_INT -> {
                sb.append(ind).append("if (").append(pkVar).append(" != io.hyperfoil.tools.jjq.value.JqValues.JqCursor.ValueKind.NUMBER || !_c.readInt()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
                sb.append(ind).append(targetVar).append(" = _c.intValue();\n");
            }
            case LONG, BOXED_LONG -> {
                sb.append(ind).append("if (").append(pkVar).append(" != io.hyperfoil.tools.jjq.value.JqValues.JqCursor.ValueKind.NUMBER || !_c.readLong()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
                sb.append(ind).append(targetVar).append(" = _c.longValue();\n");
            }
            case DOUBLE, BOXED_DOUBLE -> {
                sb.append(ind).append("if (").append(pkVar).append(" != io.hyperfoil.tools.jjq.value.JqValues.JqCursor.ValueKind.NUMBER || !_c.readDouble()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
                sb.append(ind).append(targetVar).append(" = _c.doubleValue();\n");
            }
            case FLOAT, BOXED_FLOAT -> {
                sb.append(ind).append("if (").append(pkVar).append(" != io.hyperfoil.tools.jjq.value.JqValues.JqCursor.ValueKind.NUMBER || !_c.readDouble()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
                sb.append(ind).append(targetVar).append(" = _c.floatValue();\n");
            }
            case BOOLEAN, BOXED_BOOLEAN -> {
                sb.append(ind).append("if ((").append(pkVar).append(" != io.hyperfoil.tools.jjq.value.JqValues.JqCursor.ValueKind.TRUE && ")
                  .append(pkVar).append(" != io.hyperfoil.tools.jjq.value.JqValues.JqCursor.ValueKind.FALSE) || !_c.readBoolean()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
                sb.append(ind).append(targetVar).append(" = _c.booleanValue();\n");
            }
            case SHORT, BOXED_SHORT -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readShort(_c, ").append(pkVar).append(");\n");
            case BYTE, BOXED_BYTE -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readByte(_c, ").append(pkVar).append(");\n");
            case CHAR, BOXED_CHAR -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readChar(_c, ").append(pkVar).append(");\n");
            case BIG_DECIMAL -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readBigDecimal(_c, ").append(pkVar).append(");\n");
            case BIG_INTEGER -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readBigInteger(_c, ").append(pkVar).append(");\n");
            case UUID -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readUuid(_c, ").append(pkVar).append(");\n");
            case INSTANT -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readInstant(_c, ").append(pkVar).append(");\n");
            case LOCAL_DATE -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readLocalDate(_c, ").append(pkVar).append(");\n");
            case LOCAL_TIME -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readLocalTime(_c, ").append(pkVar).append(");\n");
            case LOCAL_DATE_TIME -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readLocalDateTime(_c, ").append(pkVar).append(");\n");
            case OFFSET_DATE_TIME -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readOffsetDateTime(_c, ").append(pkVar).append(");\n");
            case ZONED_DATE_TIME -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readZonedDateTime(_c, ").append(pkVar).append(");\n");
            case DURATION -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readDuration(_c, ").append(pkVar).append(");\n");
            case BYTE_ARRAY -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readByteArray(_c, ").append(pkVar).append(");\n");
            case BYTE_BUFFER -> sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readByteBuffer(_c, ").append(pkVar).append(");\n");
            case PRIMITIVE_ARRAY -> {
                String helper = switch (spec.javaType()) {
                    case "int[]" -> "readIntArray";
                    case "long[]" -> "readLongArray";
                    case "double[]" -> "readDoubleArray";
                    case "float[]" -> "readFloatArray";
                    case "boolean[]" -> "readBooleanArray";
                    case "short[]" -> "readShortArray";
                    default -> throw new IllegalStateException("Unexpected primitive array: " + spec.javaType());
                };
                sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.")
                  .append(helper).append("(_c);\n");
            }
            case ENUM -> {
                sb.append(ind).append("if (").append(pkVar).append(" != io.hyperfoil.tools.jjq.value.JqValues.JqCursor.ValueKind.STRING) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
                sb.append(ind).append(targetVar).append(" = ").append(enumHelpers.get(spec.javaType()))
                  .append("(_c.readString());\n");
            }
            case NESTED -> {
                sb.append(ind).append(targetVar).append(" = io.hyperfoil.tools.jjq.mapper.DirectReader.readNested(")
                  .append(spec.javaType()).append(".class, _c, _mapper, \"")
                  .append(escapeJava(fieldWire)).append("\"");
                if (innerPathArg != null) {
                    sb.append(", ").append(innerPathArg);
                }
                sb.append(");\n");
            }
            case OPTIONAL -> {
                sb.append(ind).append(spec.inner().javaType()).append(" _optVal;\n");
                emitNonNullDecode(sb, spec.inner(), fieldWire, null, "_optVal", pkVar, enumHelpers, ind);
                sb.append(ind).append(targetVar).append(" = java.util.Optional.of(_optVal);\n");
            }
            case LIST, SET, ARRAY -> {
                String elemType = spec.inner().javaType();
                boolean nestedElem = spec.inner().kind() == Kind.NESTED;
                String collImpl = spec.kind() == Kind.SET
                        ? "java.util.LinkedHashSet<" + elemType + ">"
                        : "java.util.ArrayList<" + elemType + ">";
                sb.append(ind).append("if (!_c.beginArray()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
                sb.append(ind).append("var _coll = new ").append(collImpl).append("();\n");
                if (nestedElem) {
                    sb.append(ind).append("int _idx = 0;\n");
                }
                sb.append(ind).append("while (_c.nextElement()) {\n");
                sb.append(ind).append("    var _ep = _c.peekValue();\n");
                sb.append(ind).append("    if (_ep == io.hyperfoil.tools.jjq.value.JqValues.JqCursor.ValueKind.NULL) {\n");
                sb.append(ind).append("        if (!_c.readNull()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
                sb.append(ind).append("        _coll.add(null);\n");
                sb.append(ind).append("    } else {\n");
                sb.append(ind).append("        ").append(elemType).append(" _elem;\n");
                emitNonNullDecode(sb, spec.inner(), fieldWire, nestedElem ? "_idx" : null,
                        "_elem", "_ep", enumHelpers, ind + "        ");
                sb.append(ind).append("        _coll.add(_elem);\n");
                sb.append(ind).append("    }\n");
                if (nestedElem) {
                    sb.append(ind).append("    _idx++;\n");
                }
                sb.append(ind).append("}\n");
                if (spec.kind() == Kind.ARRAY) {
                    sb.append(ind).append(targetVar).append(" = _coll.toArray(new ").append(elemType).append("[0]);\n");
                } else {
                    sb.append(ind).append(targetVar).append(" = _coll;\n");
                }
            }
            case MAP -> {
                String valType = spec.inner().javaType();
                boolean nestedVal = spec.inner().kind() == Kind.NESTED;
                sb.append(ind).append("if (!_c.beginObject()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
                sb.append(ind).append("var _map = new java.util.LinkedHashMap<String, ").append(valType).append(">();\n");
                sb.append(ind).append("while (_c.nextField()) {\n");
                sb.append(ind).append("    String _mk = _c.readObjectKey();\n");
                sb.append(ind).append("    if (_mk == null || _map.containsKey(_mk) || !_c.expectColon()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
                sb.append(ind).append("    var _mp = _c.peekValue();\n");
                sb.append(ind).append("    if (_mp == io.hyperfoil.tools.jjq.value.JqValues.JqCursor.ValueKind.NULL) {\n");
                sb.append(ind).append("        if (!_c.readNull()) throw io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.INSTANCE;\n");
                sb.append(ind).append("        _map.put(_mk, null);\n");
                sb.append(ind).append("    } else {\n");
                sb.append(ind).append("        ").append(valType).append(" _mv;\n");
                emitNonNullDecode(sb, spec.inner(), fieldWire, nestedVal ? "_mk" : null,
                        "_mv", "_mp", enumHelpers, ind + "        ");
                sb.append(ind).append("        _map.put(_mk, _mv);\n");
                sb.append(ind).append("    }\n");
                sb.append(ind).append("}\n");
                sb.append(ind).append(targetVar).append(" = _map;\n");
            }
        }
    }

    private static void collectEnums(TypeSpec spec, Function<String, List<String[]>> enumWireResolver,
                                     Map<String, String> enumHelpers, Map<String, List<String[]>> enumRows) {
        if (spec == null) return;
        if (spec.kind() == Kind.ENUM && !enumHelpers.containsKey(spec.javaType())) {
            enumHelpers.put(spec.javaType(), "_enum" + enumHelpers.size());
            enumRows.put(spec.javaType(), enumWireResolver.apply(spec.javaType()));
        }
        collectEnums(spec.inner(), enumWireResolver, enumHelpers, enumRows);
    }

    private static String defaultExpr(TypeSpec spec) {
        return switch (spec.kind()) {
            case INT -> "0";
            case LONG -> "0L";
            case BOOLEAN -> "false";
            case DOUBLE -> "0.0d";
            case FLOAT -> "0.0f";
            case SHORT -> "(short) 0";
            case BYTE -> "(byte) 0";
            case CHAR -> "'\\0'";
            case OPTIONAL -> "java.util.Optional.empty()";
            default -> "null";
        };
    }

    private static String defaultForUnboundType(String typeName) {
        return switch (typeName) {
            case "int" -> "0";
            case "long" -> "0L";
            case "boolean" -> "false";
            case "double" -> "0.0d";
            case "float" -> "0.0f";
            case "byte" -> "(byte) 0";
            case "short" -> "(short) 0";
            case "char" -> "'\\0'";
            default -> typeName.startsWith("java.util.Optional<") ? "java.util.Optional.empty()" : "null";
        };
    }

    private static String escapeJava(String s) {
        var sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20 || Character.isSurrogate(c)) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}

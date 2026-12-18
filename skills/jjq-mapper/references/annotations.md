# jjq-mapper Annotation & Builder Cheat Sheet

## Side-by-Side Annotation Matrix

Priority order when multiple annotation sets are present: **native `@Jq*` → registered bridges (in registration order) → defaults**.

| Feature | Native (`jjq-mapper`) | Jackson (`jjq-mapper-jackson`) | JSON-B (`jjq-mapper-jsonb` / `jjq-jsonb`) |
|---|---|---|---|
| Compile-time codegen opt-in | `@JqMapped` | *(add `@JqMapped` alongside Jackson annotations)* | *(add `@JqMapped`, or auto-generated in `jjq-quarkus` for REST models)* |
| Rename wire property | `@JqName("wire")` (also opts non-public fields in) | `@JsonProperty("wire")` / `@JsonGetter` / `@JsonSetter` | `@JsonbProperty("wire")` |
| jq path / filter extraction | `@JqField(".a.b[0]")` | *(native only)* | *(native only)* |
| Alternate deser wire names | `@JqAlias({"a", "b"})` | `@JsonAlias({"a", "b"})` | — |
| Ignore property | `@JqIgnore` | `@JsonIgnore`, `@JsonIgnoreProperties({"a"})`, `@JsonIgnoreType` | `@JsonbTransient` |
| Ignore unknown keys per type | *(mapper default `failOnUnknownProperties(false)`)* | `@JsonIgnoreProperties(ignoreUnknown = true)` | *(JSON-B ignores unknown by default)* |
| Read-only / write-only | `@JqAccess(READ_ONLY \| WRITE_ONLY)` | `@JsonProperty(access = ...)` | `@JsonbTransient` on getter or setter only |
| Required on deserialization | `@JqRequired` | `@JsonProperty(required = true)` | *(creator params required)* |
| Null / absent / empty omission | `@JqInclude(ALWAYS \| NON_NULL \| NON_ABSENT \| NON_EMPTY \| NON_DEFAULT)` | `@JsonInclude(...)` (incl. `NON_ABSENT`) | `@JsonbNillable`, `@JsonbProperty(nillable = true)` |
| Naming strategy | `@JqNaming(SNAKE_CASE \| ...)` | `@JsonNaming(...)` (Jackson 2 & 3 strategies) | `JsonbConfig.withPropertyNamingStrategy(...)` |
| Property order | `@JqOrder({"a", "b"})` | `@JsonPropertyOrder` / `alphabetic` | `@JsonbPropertyOrder` |
| Custom constructor / factory | `@JqCreator` | `@JsonCreator` (`DELEGATING`, `PROPERTIES`) | `@JsonbCreator` (incl. package-private factories) |
| Builder deserialization | `@JqBuilder(value = ..., factory = ..., prefix = ...)` | `@JsonDeserialize(builder = ...)` | — |
| Concrete target / element type | `@JqConverter` / `@JqAdapter` | `@JsonDeserialize(as = ..., contentAs = ...)` | `@JsonbTypeAdapter` |
| Date/time & wire shapes | `@JqFormat(pattern, timezone, shape)` | `@JsonFormat(pattern, timezone, locale, shape)` | `@JsonbDateFormat`, `@JsonbNumberFormat` |
| Polymorphism (discriminator) | `@JqType` + `@JqSubtype` (or `sealed`) | `@JsonTypeInfo` + `@JsonSubTypes` + `@JsonTypeName` (incl. inherited) | `@JsonbTypeInfo` + `@JsonbSubtype` |
| Polymorphism (key presence) | `@JqKeys` + `@JqKey` | *(native only)* | *(native only)* |
| Dynamic extra properties | `@JqAnyGetter` / `@JqAnySetter` | `@JsonAnyGetter` / `@JsonAnySetter` (methods incl. non-public + `Map` fields) | — |
| Views | `@JqView(Views.Public.class)` | `@JsonView(Views.Public.class)` | — |
| Visibility | `@JqVisibility` | `@JsonAutoDetect` (incl. `fieldVisibility = NONE`) | `@JsonbVisibility` |
| Object identity / cycles | `@JqId` | `@JsonIdentityInfo(PropertyGenerator)` / `@JsonManagedReference` / `@JsonBackReference` | *(cycle detection throws `JsonbException`)* |
| Flattened nested object | `@JqUnwrapped` | `@JsonUnwrapped` | — |
| Root wrapper name | `@JqRootName("user")` | `@JsonRootName("user")` | — |
| Raw pre-encoded JSON string | `@JqRawValue` | `@JsonRawValue` | — |
| Enum single-value / leniency | `@JqName` on constants, `@JqEnum` | `@JsonValue`, `@JsonCreator` | — |
| Custom conversion | `@JqConverter(MyConv.class)` / `@JqAdapter` | — | `@JsonbTypeAdapter` / `JsonbTypeSerializer` / `JsonbTypeDeserializer` |

## Key `JqMapper.Builder` Options

- `failOnUnknownProperties(boolean)` (default `false`)
- `serializationInclusion(JqInclude.Include)` (`ALWAYS`, `NON_NULL`, `NON_ABSENT`, `NON_EMPTY`, `NON_DEFAULT`)
- `namingStrategy(JqNaming.Strategy)` (`IDENTITY`, `SNAKE_CASE`, `LOWER_CAMEL_CASE`, `UPPER_CAMEL_CASE`, `UPPER_SNAKE_CASE`, `LOWER_CASE`, `KEBAB_CASE`, `LOWER_DOT_CASE`)
- `timezone(ZoneId)` / `writeDatesAsTimestamps(boolean)` / `prettyPrint(boolean)`
- `acceptCaseInsensitiveEnums(boolean)` / `acceptCaseInsensitiveProperties(boolean)`
- `readUnknownEnumValuesAsNull(boolean)` / `acceptSingleValueAsArray(boolean)`
- `orderMapEntriesByKeys(boolean)` / `sortPropertiesAlphabetically(boolean)`
- `wrapRootValue(boolean)` / `unwrapRootValue(boolean)`
- `failOnNullForPrimitives(boolean)` / `failOnEmptyBeans(boolean)`
- `defaultViewInclusion(boolean)` / `strictParseOptions(ParseOptions)`
- `registerConverter(Class<T>, ValueConverter<T>)` / `addMixIn(Class<?>, Class<?>)` / `register(GeneratedMapping<?>)` / `registerDirectReader(DirectReader<?>)`
- `bridge(AnnotationBridge)` / `withView(Class<?>)` (runtime view projection)

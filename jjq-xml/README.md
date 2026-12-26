# jjq-xml

XML parsing, querying, and emission via jjq's [JqValue](../jjq-core) tree: jq programs over XML through an xq-compatible data projection.

```xml
<dependency>
    <groupId>io.hyperfoil.tools</groupId>
    <artifactId>jjq-xml</artifactId>
    <version>${jjq.version}</version>
</dependency>
```

```java
import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.xml.JqXml;

JqValue doc = JqXml.parse("<items><item><name>a</name></item><item><name>b</name></item></items>");
// Or directly from UTF-8 / BOM / encoding-declared bytes (zero-copy UTF-8 fast path):
// JqValue doc = JqXml.parse(Files.readAllBytes(Path.of("items.xml")));

JqValue names = JqProgram.compile("[.items.item[].name]").apply(doc);
// ["a","b"]

String xml = JqXml.toXml(doc); // the parsed tree renders back to equivalent XML
```

## Mapping

| XML | JqValue |
|-----|---------|
| Element with children | `JqObject` keyed by child name |
| Attribute | `@`-prefixed key (`<a x="1"/>` to `{"a":{"@x":"1"}}`) |
| Character content | `#text` key |
| Repeated siblings | `JqArray` |
| Empty element (`<a/>`, `<a></a>`, whitespace-only) | `JqNull` |
| Namespace declaration | Retained `@xmlns` / `@xmlns:prefix` keys |

Element and attribute names keep their prefixes (`<p:item>` to `"p:item"`).
Comments and processing instructions are dropped. Mixed content concatenates
text in document order after the children.

A single child stays a singleton; only repeated siblings become arrays, so
queries must handle both shapes (`.items.item` when one, `.items.item[]`
when many). This matches xq and is inherent to the mapping, not a bug.

## Security

DOCTYPE declarations and entity references are rejected (XXE hardening);
predefined references (`&amp;`, `&#65;`) and CDATA keep working. Nesting
past 10,000 is rejected by default (configurable via `new XmlOptions(coerceNumbers, maxDepth)`),
matching the JSON parser cap. Emission rejects illegal XML 1.0 control characters
(`0x00`–`0x08`, `0x0B`, `0x0C`, `0x0E`–`0x1F`, `0xFFFE`, `0xFFFF`, unpaired surrogates).

## Text and numbers

Text and attributes are strings by default. `XmlOptions.COERCE_NUMBERS`
lifts JSON-number-shaped strings to numbers (`30` to `30`, `3.5` to `3.5`);
anything else (`001`, `1.2.3`, version strings) stays a string.

## Emitting XML

```java
String xml = JqXml.toXml(doc);
String pretty = JqXml.toXml(doc, XmlEmitOptions.PRETTY);
String withDecl = JqXml.toXml(doc, XmlEmitOptions.PRETTY.withXmlDeclaration(true));
byte[] utf8 = JqXml.toXmlBytes(doc); // direct UTF-8 via pooled ByteOutput
JqXml.toXml(doc, outputStream);      // direct UTF-8 streaming (0 B/op steady-state)
JqXml.toXml(doc, writer);            // write to a java.io.Writer
JqXml.toXml(doc, byteOutput);         // append directly into a ByteOutput
```

When parsing from `byte[]` (`JqXml.parse(byte[])` / `parse(byte[], offset, length)`),
the returned tree may retain references to the input array through deferred strings
until materialized; do not mutate pooled arrays until after the parsed value is consumed.
`JqXml.parse(Reader)` / `parse(Reader, XmlOptions)` are also available for character streams.

The value needs a single root-element object (root `JqArray` values are rejected).
`@` keys become attributes, `#text` becomes character content (strings, numbers, and
booleans are all accepted in `@attr` and `#text`), other keys become child elements,
and arrays become repeated elements. No XML declaration or indentation is written by
default; configure both via `XmlEmitOptions` (`indentWidth` 0–10, `xmlDeclaration`).
The tree holds no comments, styles, or namespace URIs beyond the retained declarations,
so those do not survive emission.

## Performance

Measured with JMH (`XmlParseBenchmark`, `XmlEmitBenchmark`), 3 forks, 5+5 iterations,
`-prof gc`, JDK 27 Temurin, against Jackson 3.2.3 XML (`XmlMapper`, Woodstox) and
JDK DOM (`DocumentBuilder.parse`).

### Parse Latency & Allocation (lower is better)

| Fixture | Size | `jjq-xml` (`byte[]`) | `jjq-xml` (`String`) | `jjq-xml` (`byte[]`, `COERCE`) | Jackson 3 XML | JDK DOM | vs Jackson | vs DOM |
|---------|------|----------------------|----------------------|--------------------------------|---------------|---------|------------|--------|
| `small` | 2.1 KB | **4.6 us** / **4.6 KB** | **4.5 us** / 6.7 KB | **5.0 us** / **4.3 KB** | 12.6 us / 12.8 KB | 14.7 us / 17.9 KB | **2.7–2.8x** | **3.2x** |
| `records` | 96 KB | **192 us** / **159 KB** | **179 us** / 252 KB | **209 us** / **141 KB** | 524 us / 450 KB | 630 us / 615 KB | **2.7–2.9x** | **3.3–3.5x** |
| `attrs` | 91 KB | **134 us** / **184 KB** | **136 us** / 273 KB | **148 us** / **184 KB** | 397 us / 586 KB | 530 us / 396 KB | **3.0x** | **3.9x** |
| `nested` | 100 KB | **242 us** / **216 KB** | **236 us** / 314 KB | **253 us** / **187 KB** | 573 us / 558 KB | 744 us / 519 KB | **2.4x** | **3.1–3.2x** |

### Emission Latency & Allocation (lower is better)

| Fixture | `jjq-xml` (`toXml` String) | `jjq-xml` (`toXmlBytes`) | `jjq-xml` (`toXml(OutputStream)`) | Jackson 3 XML (`writeValueAsString`) | `toXml` vs Jackson |
|---------|----------------------------|--------------------------|-----------------------------------|--------------------------------------|--------------------|
| `small` | **2.6 us** / **1.8 KB** | **3.2 us** / **1.8 KB** | **2.8 us** / **0 B** | 4.6 us / 5.3 KB | **1.8x**, **3.0x** less alloc |
| `records` | **101 us** / **80 KB** | **143 us** / **80 KB** | **128 us** / **0 B** | 199 us / 397 KB | **2.0x**, **5.0x** less alloc |
| `attrs` | **95 us** / **87 KB** | **129 us** / **87 KB** | **119 us** / **0 B** | 235 us / 473 KB | **2.5x**, **5.4x** less alloc |
| `nested` | **128 us** / **86 KB** | **160 us** / **86 KB** | **146 us** / **0 B** | 209 us / 388 KB | **1.6x**, **4.5x** less alloc |

Where the speedups and allocation reductions come from:

- **Native byte-based parser** — `XmlParser` parses UTF-8 bytes directly into `JqValue`
  with zero `java.xml`/Xerces runtime overhead (eliminating the ~14 KB per-parse StAX
  reader allocation floor on small documents).
- **Zero-frame fast paths & flat frames** — self-closing tags and attribute-free leaf
  elements materialize without pushing a `Frame`; container elements reuse flat parallel
  arrays and `JqArray.arrayBuilder()` instead of `LinkedHashMap` entries.
- **Depth-indexed speculative schema sharing** — a 2-slot per-depth key cache shares
  `String[]` key arrays across repeated and alternating sibling schemas and skips
  redundant key interning and duplicate-attribute scans.
- **Deferred strings & byte-level coercion** — JSON-clean text and attribute slices use
  `JqString.deferredBytes`; `COERCE_NUMBERS` parses integers and canonical decimals
  directly from bytes.
- **Pooled & zero-alloc emission** — `XmlEmitter` pools its `StringBuilder` and
  validates shared-key object schemas once per depth, while `toXml(OutputStream)` /
  `toXmlBytes` stream UTF-8 directly through a pooled `ByteOutput`.

## Dependencies

This module depends only on `jjq-core` at compile/runtime scope (no `java.xml`/StAX
usage at runtime). JDK StAX is used only in test scope as the differential oracle
(`XmlDifferentialTest`).

# jjq Benchmark Module

JMH benchmarks for measuring jjq performance across the execution pipeline:
parser, bytecode VM, Jackson integration, and end-to-end round trips.

## Benchmark Classes

| Class | Benchmarks | What it measures |
|-------|-----------|------------------|
| `JjqBenchmark` | 18 | Core VM execution (shapes, builtins, fused iteration) and `JqProgram.apply()` path |
| `JjqParserBenchmark` | 23 | JSON parser throughput, full round-trips, and Jackson integration |
| `JjqAllocBenchmark` | 15 | Allocation-heavy workloads (object construction, iteration, try-catch) |
| `JacksonThresholdBenchmark` | 9 | Jackson lazy-vs-eager threshold at different object sizes |
| `JjqVsJacksonJqBenchmark` | 18 | Head-to-head comparison with jackson-jq library |
| `YamlParseBaselineBenchmark` | 9 | YAML parser throughput and allocation (`jjq-yaml` lenient/strict/stream vs Jackson 3 YAML and SnakeYAML) |
| `YamlEmitBenchmark` | 1 | YAML block emission throughput (`JqYaml.toYaml`) across `config`, `maps`, and `mixed` trees |
| `XmlParseBenchmark` | 9 | XML parser throughput and allocation (`jjq-xml` `byte[]`/`String`/`InputStream`/`COERCE_NUMBERS` vs Jackson 3 XML, JDK DOM, and JDK StAX) |
| `XmlEmitBenchmark` | 4 | XML emission throughput and allocation (`toXml`, `toXmlBytes`, `toXml(OutputStream)` vs Jackson 3 XML) |

## Building

```bash
./mvnw -f jjq-benchmark/pom.xml clean package -DskipTests
```

## Running

### All benchmarks

```bash
java -jar target/jjq-benchmark-*.jar
```

### Specific class

```bash
java -jar target/jjq-benchmark-*.jar JjqBenchmark
```

### Specific benchmark (regex)

```bash
java -jar target/jjq-benchmark-*.jar "vm_fieldAccess$"
```

### Using the runner script

```bash
# Baseline-quality run (5 warmup, 10 measurement, 3 forks, JSON output)
./scripts/run-benchmarks.sh

# Quick sanity check (2 warmup, 3 measurement, 1 fork)
./scripts/run-benchmarks.sh --quick JjqBenchmark

# Specific benchmarks
./scripts/run-benchmarks.sh "parse_.*1kb"
```

## Profiling

See [docs/profiling-guide.md](../docs/profiling-guide.md) for detailed recipes
covering allocation profiling, CPU flame graphs, and hardware counters.

Quick examples:

```bash
# Allocation rate per operation
java -jar target/jjq-benchmark-*.jar JjqParserBenchmark -prof gc

# CPU flame graph (requires async-profiler)
java -jar target/jjq-benchmark-*.jar JjqBenchmark \
  -prof "async:output=flamegraph;event=cpu"

# Hardware counters (Linux)
java -jar target/jjq-benchmark-*.jar JjqBenchmark -prof perfnorm
```

## Benchmark Data

Parser benchmarks load JSON and YAML inputs from resource files in
`src/main/resources/benchmark-data/`:

| Profile | Description | Sizes |
|---------|-------------|-------|
| `strings-*.json` | Array of user objects with string-heavy fields | 1KB, 10KB, 100KB, 1MB |
| `numbers-*.json` | Array of measurement objects with numeric fields | 1KB, 10KB, 100KB, 1MB |
| `nested-*.json` | h5m-style nested objects with runtime results | 1KB, 10KB, 100KB, 1MB |
| `flat-*.json` | Flat array of mixed scalars (ints, floats, strings, bools, nulls) | 1KB, 10KB, 100KB, 1MB |
| `config-*.yaml` | Nested service/application configuration YAML | 2KB, 10KB, 100KB, 1MB |
| `maps-*.yaml` | Mapping-heavy key-value YAML documents | 10KB, 100KB, 1MB |
| `mixed-*.yaml` | Mixed sequences, mappings, scalars, comments, and quoted strings | 10KB, 100KB, 1MB |
| `repeat-100kb.yaml` | Repeated-schema sequences of mappings | 100KB |

XML benchmarks generate deterministic in-memory fixtures via `XmlBenchmarkFixtures`
(`small` 2.1KB, `records` 96KB, `attrs` 91KB, `nested` 100KB).

## Key Benchmarks for the h5m Use Case

The h5m project uses jjq through the Jackson adapter. The most relevant
benchmarks for that path are:

- `prog_fieldAccess` -- `.name` via `JqProgram.apply()` (54% of h5m expressions)
- `prog_collectIterateField` -- `[.results[].load.avThroughput]` (33% of h5m expressions)
- `jackson_roundTrip_*` -- full `JsonNode -> JqValue -> VM -> JsonNode` round trip
- `JacksonThresholdBenchmark.*` -- lazy-vs-eager conversion at different object sizes

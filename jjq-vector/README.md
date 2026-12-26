# jjq-vector

Optional SIMD acceleration for jjq ([issue #187](https://github.com/Hyperfoil/jjq/issues/187),
[integration for #211](https://github.com/Hyperfoil/jjq/issues/211)).
Strictly opt-in: `jjq-core` never depends on this module, and every
accelerated path has a scalar fallback that is always present and always tested.

## What it accelerates

| Kernel | SPI | Accelerates | Measured effect (Temurin 27, 3 forks) |
|---|---|---|---|
| `VectorByteSkipKernel` | `JsonByteSkipKernel` | Container skipping in `JqProgram.apply(byte[])` and `applyStrict(byte[], ParseOptions)` | **5.9–8.2×** over scalar SWAR; `.search_metadata.count` on 631 KB `twitter.json` drops 307 → 50 µs (12.7 GB/s); 14 MB prod queries drop to 18–245 µs |
| `VectorStrictValidateKernel` | `JsonStrictValidateKernel` | Single-pass whole-document strict validation (grammar + UTF-8) in `applyStrict(byte[], ParseOptions)` | 14 MB prod drops **4.9 ms → 1.43–1.68 ms (~3× vs scalar, ~6–7× vs eager strict parse)**; 1 MB numeric telemetry (`numbers-1mb`) drops **1.03 ms → 514 µs (2×)**; non-compact / dense-nested / literal-dense heads decline cleanly via the 4-block head probe |
| `VectorStringValidateKernel` | `JsonStringValidateKernel` | Clean-string scanning in `StrictByteValidator` when the whole-document kernel declines (pretty-printed, escaped, or dense-nested docs) | **−10% to −12%** on declined `applyStrict` documents (`twitter.json`, `nested-1mb`, `wide-1mb`); escape validation stays scalar |
| `VectorTapeParseKernel` | `JsonTapeParseKernel` | Single-pass SIMD `JqDocument` tape construction (`parseDocument(byte[])` and `parseDocumentStrict(byte[], ...)` under `TRUST_UNIQUE` and default `REJECT`) | 14 MB prod drops **4.90 → 2.88 ms (−41%, 4.7 GB/s)** lenient, **5.29 → 2.81 ms (−47%, 4.9 GB/s)** strict `TRUST_UNIQUE`, and **7.71 → 4.55 ms (−41%, 3.0 GB/s)** strict `REJECT`; `numbers-1mb` drops **−23%** lenient, **−32%** `TRUST_UNIQUE`, and **−28%** `REJECT`; pretty/escaped/non-ASCII/nested/literal-dense/flat-array heads decline cleanly via the 4-block head probe |
| `VectorEscapeCopyKernel` | `JsonEscapeCopyKernel` | Clean-prefix scanning and copying for long strings in `ByteOutput` / `CharOutput` serialization | Speeds up long clean ASCII strings; short and escape-dense strings stay on the scalar path |
| `VectorKernels.scanFirstEscape` | *(direct utility)* | First-escape scanning over raw byte ranges | **13.3×** on 4 KB clean strings, ties on escape-dense |

The biggest wins come from queries that skip large subtrees (`apply(byte[])`) or
validate compact documents without building a tree (`applyStrict(byte[], ParseOptions)`
under `TRUST_UNIQUE`). Short skips, tiny documents, and shapes where SIMD setup cannot
amortize stay on the scalar path — each kernel gates engagement so there is no fixed
overhead when it cannot help.

## Requirements

- **JDK 27+** (class files are release 27; older JDKs cannot load the module)
- **`--add-modules jdk.incubator.vector`** on the `java` command line — the
  Vector API is still incubating (JEP 537); without the flag the module's
  classes fail to load, jjq-core's `ServiceLoader` lookup catches that, and
  the scalar path runs unchanged
- x86-64 with AVX2/AVX-512 or AArch64 NEON (any species of 128+ bits)

## Using it

Add the module as a dependency and start the JVM with the incubator
module flag — **no code changes**. The kernel registers itself via
`META-INF/services` and `jjq-core` discovers it through `ServiceLoader`
on first use.

### Maven setup

Add the dependency next to `jjq-core`:

```xml
<dependencies>
    <dependency>
        <groupId>io.hyperfoil.tools</groupId>
        <artifactId>jjq-core</artifactId>
        <version>${jjq.version}</version>
    </dependency>
    <dependency>
        <groupId>io.hyperfoil.tools</groupId>
        <artifactId>jjq-vector</artifactId>
        <version>${jjq.version}</version>
    </dependency>
</dependencies>
```

Your build must run on **JDK 27+** — the module's class files are
release 27, so older JDKs fail to resolve it. (The jjq reactor itself
gates the module behind a `[27,)` profile; consumers just need the
dependency and a new enough toolchain.)

The Vector API is an incubator module, so every JVM that loads the
kernel needs `--add-modules jdk.incubator.vector`. Wire the flag into
each place a JVM starts:

```xml
<build>
    <plugins>
        <!-- Unit / integration tests -->
        <plugin>
            <groupId>org.apache.maven.plugins</groupId>
            <artifactId>maven-surefire-plugin</artifactId>
            <configuration>
                <argLine>--add-modules jdk.incubator.vector</argLine>
            </configuration>
        </plugin>

        <!-- Running the app with mvn exec:java -->
        <plugin>
            <groupId>org.codehaus.mojo</groupId>
            <artifactId>exec-maven-plugin</artifactId>
            <configuration>
                <executable>java</executable>
                <arguments>
                    <argument>--add-modules=jdk.incubator.vector</argument>
                    <argument>-jar</argument>
                    <argument>target/app.jar</argument>
                </arguments>
            </configuration>
        </plugin>
    </plugins>
</build>
```

For a plain `java` launch (scripts, Docker ENTRYPOINT, service
definitions):

```bash
java --add-modules jdk.incubator.vector -jar app.jar
```

Forgetting the flag is safe: the module's classes fail to load,
`jjq-core`'s `ServiceLoader` lookup catches the failure, and the
scalar path runs unchanged — you just don't get the speedup.

### Gradle

```groovy
dependencies {
    implementation "io.hyperfoil.tools:jjq-core:${jjqVersion}"
    implementation "io.hyperfoil.tools:jjq-vector:${jjqVersion}"
}

test {
    jvmArgs '--add-modules=jdk.incubator.vector'
}

run {
    jvmArgs '--add-modules=jdk.incubator.vector'
}
```

Everything that worked before keeps working, identically: the on-demand
extraction APIs produce the same results with or without the module
(pinned by differential tests that run both arms and compare).

## Disabling it

Force the scalar path at runtime without removing the dependency:

```bash
java -Djjq.vector.enabled=false ...
```

The flag is read dynamically, so tests can toggle it per case
(`VectorByteSkipKernelTest.programApplyParityWithVectorToggled` does
exactly that to prove both arms agree).

## What happens without it

`jjq-core` alone is fully functional: all five `ServiceLoader` lookups
(`JsonByteSkipKernel`, `JsonStrictValidateKernel`, `JsonStringValidateKernel`,
`JsonTapeParseKernel`, `JsonEscapeCopyKernel`) return nothing and the scalar
SWAR paths handle every call. GraalVM native images and any JDK below 27 are
unaffected. The only cost of omitting the module is the SIMD speedups above.

## Verification discipline (non-negotiable)

- `jjq-core` stays dependency-free; this module is never mandatory.
- Scalar fallback always present, always tested.
- Every kernel ships with differential tests vs the scalar path
  (3000-round randomized documents, escape runs at every block-boundary
  residue, deep-nesting and truncation cases) and end-to-end — never
  kernel-only — benchmark verdicts.
- Incubator churn (JEP 537) is accepted experimental risk; the module is
  excluded from GraalVM native-image builds by construction.

## Benchmarks

`VectorScanBenchmark` and `VectorEscapeCopyBenchmark` live in `src/test/java`
(test-scope JMH so `jjq-vector` has zero compile-scope benchmark dependencies;
see the class headers for exact invocation commands). The container skipper
is gated end-to-end through `JqProgram.apply(byte[])` benchmarks with
`-Djjq.vector.enabled` toggled on an identical classpath.

package io.hyperfoil.tools.jjq.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end CLI tests (issue #182): the CLI entry calls
 * {@code System.exit}, so each case runs {@link JjqMain} in a child JVM
 * over piped stdin or temp files and asserts on stdout, stderr and the
 * exit code. Every run carries a timeout so a hanging parse (rather than
 * a clean error) fails the test instead of the build.
 */
class JjqCliTest {

    record Result(int exit, String stdout, String stderr) {}

    private static Result runCli(byte[] stdin, String... args) throws Exception {
        String javaBin = System.getProperty("java.home") + "/bin/java";
        var cmd = new java.util.ArrayList<String>();
        cmd.add(javaBin);
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add(JjqMain.class.getName());
        cmd.addAll(List.of(args));
        var proc = new ProcessBuilder(cmd).redirectErrorStream(false).start();
        try (OutputStream out = proc.getOutputStream()) {
            if (stdin != null) out.write(stdin);
        }
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        Thread stdoutDrain = drain(proc.getInputStream(), stdout);
        Thread stderrDrain = drain(proc.getErrorStream(), stderr);
        boolean finished = proc.waitFor(Duration.ofSeconds(30).toMillis(), TimeUnit.MILLISECONDS);
        stdoutDrain.join(5_000);
        stderrDrain.join(5_000);
        if (!finished) {
            proc.destroyForcibly();
            fail("CLI hung (no exit within 30s) for args " + List.of(args));
        }
        return new Result(proc.exitValue(),
                stdout.toString(StandardCharsets.UTF_8),
                stderr.toString(StandardCharsets.UTF_8));
    }

    private static Thread drain(InputStream in, ByteArrayOutputStream out) {
        Thread t = new Thread(() -> {
            try {
                in.transferTo(out);
            } catch (IOException ignored) {
                // Stream closed by teardown; buffered bytes are kept.
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static Result runStdin(String stdin, String... args) throws Exception {
        return runCli(stdin.getBytes(StandardCharsets.UTF_8), args);
    }

    @Test
    void jsonDefaultsUnchanged() throws Exception {
        Result r = runStdin("{\"a\":1}\n", ".a");
        assertEquals(0, r.exit());
        assertEquals("1\n", r.stdout());
    }

    @Test
    void yamlStdinToJson() throws Exception {
        Result r = runStdin("spec:\n  replicas: 2\n", "--input-format", "yaml", ".spec.replicas");
        assertEquals(0, r.exit());
        assertEquals("2\n", r.stdout());
    }

    @Test
    void jsonStdinToYaml() throws Exception {
        Result r = runStdin("{\"spec\":{\"replicas\":2}}\n", "--output-format", "yaml", ".");
        assertEquals(0, r.exit());
        assertEquals("spec:\n  replicas: 2\n", r.stdout());
    }

    @Test
    void yamlFileToYamlUpdate(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("deployment.yaml");
        Files.writeString(file, "spec:\n  replicas: 2\n");
        Result r = runCli(null, "--input-format", "yaml", "--output-format", "yaml",
                ".spec.replicas = 3", file.toString());
        assertEquals(0, r.exit());
        assertEquals("spec:\n  replicas: 3\n", r.stdout());
    }

    @Test
    void yamlMultiDocResultsSeparated() throws Exception {
        String input = "kind: A\n---\nkind: B\n";
        Result r = runStdin(input, "--input-format", "yaml", "--output-format", "yaml", ".");
        assertEquals(0, r.exit());
        assertEquals("kind: A\n---\nkind: B\n", r.stdout());
    }

    @Test
    void yamlSlurpCollectsDocuments() throws Exception {
        String input = "kind: A\n---\nkind: B\n";
        Result r = runStdin(input, "--input-format", "yaml", "-s", "-c", ".");
        assertEquals(0, r.exit());
        assertEquals("[{\"kind\":\"A\"},{\"kind\":\"B\"}]\n", r.stdout());
    }

    @Test
    void malformedInputFailsCleanly() throws Exception {
        // Issue #182: ":" used to loop parseAll until heap exhaustion.
        Result r = runStdin(":\n", ".");
        assertNotEquals(0, r.exit());
        assertTrue(r.stderr().contains("Invalid JSON value"),
                "stderr was: " + r.stderr());
    }

    @Test
    void malformedInputReportsLineColumnAndToken() throws Exception {
        Result r = runStdin("{\n  \"a\": 'x'\n}\n", ".");
        assertNotEquals(0, r.exit());
        assertTrue(r.stderr().contains("at line 2, column 8"), "stderr was: " + r.stderr());
        assertTrue(r.stderr().contains("expected"), "stderr was: " + r.stderr());
        assertTrue(r.stderr().contains("found"), "stderr was: " + r.stderr());
        assertTrue(r.stderr().contains("Single-quoted"), "stderr was: " + r.stderr());
    }

    @Test
    void unknownFormatRejected() throws Exception {
        Result r = runStdin("{\"a\":1}\n", "--input-format", "toml", ".");
        assertEquals(2, r.exit());
        assertTrue(r.stderr().contains("--input-format"));
        assertTrue(r.stderr().contains("json, yaml or xml"), r.stderr());
    }

    @Test
    void colorsOptInOnly() throws Exception {
        // Piped output must never carry escapes, whatever the runtime
        // reports for System.console() (non-null with redirected IO on
        // JDK <=24). Only -C enables color.
        Result plain = runStdin("{\"a\":1}\n", ".a");
        assertFalse(plain.stdout().contains("\u001B"), "escapes leaked: " + plain.stdout());
        Result forced = runStdin("{\"a\":1}\n", "-C", ".a");
        assertTrue(forced.stdout().contains("\u001B["), "no escapes: " + forced.stdout());
        Result off = runStdin("{\"a\":1}\n", "-M", ".a");
        assertEquals("1\n", off.stdout());
    }

    @Test
    void ndjsonStdinStreamsLiveBeforeEof() throws Exception {
        // Write one record and flush WITHOUT closing stdin: the CLI must emit
        // the first line before the second record arrives (proving no readAllBytes).
        String javaBin = System.getProperty("java.home") + "/bin/java";
        var proc = new ProcessBuilder(javaBin, "-cp", System.getProperty("java.class.path"),
                JjqMain.class.getName(), "-r", ".msg")
                .redirectErrorStream(false)
                .start();
        try {
            OutputStream stdin = proc.getOutputStream();
            var stdout = new java.io.BufferedReader(
                    new java.io.InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));

            stdin.write("{\"msg\":\"first\"}\n".getBytes(StandardCharsets.UTF_8));
            stdin.flush();
            assertEquals("first", stdout.readLine());

            stdin.write("{\"msg\":\"second\"}\n".getBytes(StandardCharsets.UTF_8));
            stdin.flush();
            assertEquals("second", stdout.readLine());

            stdin.close();
            assertNull(stdout.readLine());
            assertTrue(proc.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, proc.exitValue());
        } finally {
            proc.destroyForcibly();
        }
    }

    @Test
    void ndjsonFileAndArgStreamingAndSlurp(@TempDir Path dir) throws Exception {
        Path f1 = dir.resolve("a.ndjson");
        Path f2 = dir.resolve("b.ndjson");
        Files.writeString(f1, "{\"id\":1,\"k\":\"x\"}\n{\"id\":2,\"k\":\"y\"}\n");
        Files.writeString(f2, "{\"id\":3,\"k\":\"z\"}\n");

        Result r1 = runCli(null, "-c", ".id", f1.toString(), f2.toString());
        assertEquals(0, r1.exit());
        assertEquals("1\n2\n3\n", r1.stdout());

        Result r2 = runCli(null, "--arg", "want", "y", "select(.k == $want) | .id", f1.toString(), f2.toString());
        assertEquals(0, r2.exit());
        assertEquals("2\n", r2.stdout());

        Result r3 = runCli(null, "-s", "-c", "map(.id)", f1.toString(), f2.toString());
        assertEquals(0, r3.exit());
        assertEquals("[1,2,3]\n", r3.stdout());
    }

    @Test
    void xmlInputAndOutputFormatsWork() throws Exception {
        Result input = runStdin("<root><item x=\"1\">a</item><item x=\"2\">b</item></root>\n",
                "--input-format", "xml", "-c", ".root.item[0]");
        assertEquals(0, input.exit());
        assertEquals("{\"@x\":\"1\",\"#text\":\"a\"}\n", input.stdout());

        Result rawText = runStdin("<root><item x=\"1\">hello</item></root>\n",
                "--input-format", "xml", "-r", ".root.item[\"#text\"]");
        assertEquals(0, rawText.exit());
        assertEquals("hello\n", rawText.stdout());

        Result output = runStdin(
                "{\"root\":{\"item\":[{\"@x\":\"1\",\"#text\":\"a\"},{\"@x\":\"2\",\"#text\":\"b\"}]}}\n",
                "--output-format", "xml", ".");
        assertEquals(0, output.exit());
        assertEquals("<root><item x=\"1\">a</item><item x=\"2\">b</item></root>\n",
                output.stdout());

        Result invalid = runStdin("<a>", "--input-format", "xml", ".");
        assertNotEquals(0, invalid.exit());
    }

    @Test
    void xmlFileRoundTripUpdate(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("deployment.xml");
        Files.writeString(file, "<deployment><replicas>2</replicas></deployment>");
        Result r = runCli(null, "--input-format", "xml", "--output-format", "xml",
                ".deployment.replicas = \"3\"", file.toString());
        assertEquals(0, r.exit(), r.stderr());
        assertEquals("<deployment><replicas>3</replicas></deployment>\n", r.stdout());

        Result slurp = runCli(null, "--input-format", "xml", "-s", "-c", "length", file.toString());
        assertEquals(0, slurp.exit());
        assertEquals("1\n", slurp.stdout());
    }

    @Test
    void rawUnicodeAndPrettyFormattingDirectBytes() throws Exception {
        Result raw = runStdin("{\"msg\":\"caf\\u00e9 \\\"x\\\"\"}\n", "-r", ".msg");
        assertEquals(0, raw.exit());
        assertEquals("caf\u00e9 \"x\"\n", raw.stdout());

        String input = "{\"b\":[1,2],\"a\":{\"y\":null,\"x\":true}}\n";
        Result compact = runStdin(input, "-c", ".");
        assertEquals("{\"b\":[1,2],\"a\":{\"y\":null,\"x\":true}}\n", compact.stdout());
        Result sorted = runStdin(input, "-S", ".");
        assertEquals("{\n"
                + "  \"a\": {\n"
                + "    \"x\": true,\n"
                + "    \"y\": null\n"
                + "  },\n"
                + "  \"b\": [\n"
                + "    1,\n"
                + "    2\n"
                + "  ]\n"
                + "}\n", sorted.stdout());
        Result tabbed = runStdin(input, "-S", "--tab", ".");
        assertEquals("{\n"
                + "\t\"a\": {\n"
                + "\t\t\"x\": true,\n"
                + "\t\t\"y\": null\n"
                + "\t},\n"
                + "\t\"b\": [\n"
                + "\t\t1,\n"
                + "\t\t2\n"
                + "\t]\n"
                + "}\n", tabbed.stdout());
        Result indent4 = runStdin(input, "--indent", "4", ".");
        assertTrue(indent4.stdout().contains("\n    \"b\": ["), indent4.stdout());
        Result joined = runStdin("{\"s\":\"a\"}\n{\"s\":\"b\"}\n", "-r", "-j", ".s");
        assertEquals("ab", joined.stdout());

        Result duplicateKeys = runStdin("{\"b\":1,\"a\":2,\"a\":3}\n", "-S", ".");
        assertEquals("{\n  \"a\": 2,\n  \"a\": 3,\n  \"b\": 1\n}\n",
                duplicateKeys.stdout());

        Result loneSurrogate = runStdin("{\"s\":\"\\uD800\"}\n", "-r", ".s");
        assertEquals("?\n", loneSurrogate.stdout());
    }

    private static Path writeLargeNdjson(Path dir, int count) throws IOException {
        Path file = dir.resolve("large.ndjson");
        StringBuilder sb = new StringBuilder(count * 80);
        for (int i = 0; i < count; i++) {
            sb.append("{\"id\":").append(i)
              .append(",\"user\":{\"screen_name\":\"user").append(i)
              .append("\"},\"retweet_count\":").append(i % 200)
              .append(",\"lang\":\"").append((i & 1) == 0 ? "ja" : "en")
              .append("\"}\n");
        }
        Files.writeString(file, sb);
        assertTrue(Files.size(file) >= ParallelNdjson.MIN_FILE_SIZE,
                "test fixture too small: " + Files.size(file));
        return file;
    }

    private static void assertSameResult(Result expected, Result actual, String label) {
        assertEquals(expected.exit(), actual.exit(), label + " exit; stderr=" + actual.stderr());
        assertEquals(expected.stdout(), actual.stdout(), label + " stdout");
        assertEquals(expected.stderr(), actual.stderr(), label + " stderr");
    }

    @Test
    void parallelNdjsonMatchesSequentialForFilters(@TempDir Path dir) throws Exception {
        Path file = writeLargeNdjson(dir, 16_000);
        String path = file.toString();

        Result seq1 = runCli(null, "--threads", "1", "-c", ".", path);
        Result par1 = runCli(null, "-P", "-c", ".", path);
        assertSameResult(seq1, par1, "compact identity -P");

        Result seq2 = runCli(null, "--threads", "1", "-r", ".user.screen_name", path);
        Result par2 = runCli(null, "--threads", "4", "-r", ".user.screen_name", path);
        assertSameResult(seq2, par2, "raw extraction --threads 4");

        String filter = "select(.retweet_count > 100 and .lang == \"en\") | {id, user: .user.screen_name}";
        Result seq3 = runCli(null, "--threads", "1", "-c", filter, path);
        Result par3 = runCli(null, "--threads", "3", "-c", filter, path);
        assertSameResult(seq3, par3, "compound select projection");

        Result seq4 = runCli(null, "--threads", "1", "--arg", "want", "user12345",
                "-r", ".user.screen_name | select(. == $want)", path);
        Result par4 = runCli(null, "--threads", "2", "--arg", "want", "user12345",
                "-r", ".user.screen_name | select(. == $want)", path);
        assertSameResult(seq4, par4, "parallel with --arg");
    }

    @Test
    void parallelFallbackMatchesSequentialOnSingleLineMinifiedFile(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("minified.json");
        StringBuilder sb = new StringBuilder(1_100_000);
        sb.append("{\"items\":[");
        for (int i = 0; i < 120_000; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"id\":").append(i).append(",\"v\":").append(i & 7).append('}');
        }
        sb.append("]}");
        Files.writeString(file, sb);
        assertTrue(Files.size(file) >= ParallelNdjson.MIN_FILE_SIZE);
        Result seq = runCli(null, "--threads", "1", "-c", ".items | length", file.toString());
        assertEquals(0, seq.exit(), seq.stderr());
        assertEquals("120000\n", seq.stdout());
        Result par = runCli(null, "-P", "-c", ".items | length", file.toString());
        assertSameResult(seq, par, "single-line minified file single-chunk fallback");
    }

    @Test
    void parallelBomAfterWhitespaceMatchesSequential(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("bom-ws.ndjson");
        String normal = "{\"id\":1,\"pad\":\"" + "a".repeat(82) + "\"}\n";
        StringBuilder sb = new StringBuilder(1_200_000);
        while (true) {
            sb.append(normal);
            if (sb.length() - 1 >= 262_144) break;
        }
        sb.append(" \uFEFF{\"id\":999}\n");
        String rest = "{\"id\":2,\"pad\":\"" + "b".repeat(82) + "\"}\n";
        while (sb.length() < 1_150_000) sb.append(rest);
        Files.writeString(file, sb);
        assertTrue(Files.size(file) >= ParallelNdjson.MIN_FILE_SIZE);
        assertTrue(Files.size(file) < 2 * ParallelNdjson.MIN_FILE_SIZE);

        Result seq = runCli(null, "--threads", "1", "-c", ".id", file.toString());
        assertEquals(0, seq.exit(), seq.stderr());
        assertTrue(seq.stdout().contains("\nnull\n999\n"), "BOM record not parsed as stream scalar");
        Result par = runCli(null, "--threads", "2", "-c", ".id", file.toString());
        assertSameResult(seq, par, "whitespace + mid-stream BOM chunk boundary");
    }

    @Test
    void parallelSkipsBuiltinsWithSideEffectsAndSupportsLargeArgJson(@TempDir Path dir) throws Exception {
        Path file = writeLargeNdjson(dir, 16_000);
        String sideEffects = "if .id < 4 then (stderr | debug | empty) else empty end";
        Result seqSide = runCli(null, "--threads", "1", "-c", sideEffects, file.toString());
        Result parSide = runCli(null, "-P", "-c", sideEffects, file.toString());
        assertSameResult(seqSide, parSide, "stderr/debug parallel gating");

        StringBuilder bigObject = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) bigObject.append(',');
            bigObject.append("\"k").append(i).append("\":").append(i);
        }
        bigObject.append('}');
        Result seqArg = runCli(null, "--threads", "1", "--argjson", "cfg", bigObject.toString(),
                "-c", "$cfg.k39", file.toString());
        Result parArg = runCli(null, "--threads", "4", "--argjson", "cfg", bigObject.toString(),
                "-c", "$cfg.k39", file.toString());
        assertSameResult(seqArg, parArg, "large --argjson shared across workers");
        assertEquals(0, parArg.exit());
    }

    @Test
    void parallelFallbackMatchesSequentialOnMultiLineJson(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("pretty.json");
        StringBuilder sb = new StringBuilder("{\n  \"items\": [\n");
        for (int i = 0; i < 24_000; i++) {
            if (i > 0) sb.append(",\n");
            sb.append("    {\n      \"id\": ").append(i)
              .append(",\n      \"name\": \"user").append(i)
              .append("\"\n    }");
        }
        sb.append("\n  ]\n}\n");
        Files.writeString(file, sb);
        assertTrue(Files.size(file) >= ParallelNdjson.MIN_FILE_SIZE);

        Result seq = runCli(null, "--threads", "1", "-c", ".items | length", file.toString());
        assertEquals(0, seq.exit(), seq.stderr());
        assertEquals("24000\n", seq.stdout());
        Result par = runCli(null, "-P", "-c", ".items | length", file.toString());
        assertSameResult(seq, par, "multi-line single document fallback");
    }

    @Test
    void parallelFallbackMatchesSequentialOnMalformedNdjson(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("bad.ndjson");
        StringBuilder sb = new StringBuilder(1_400_000);
        int badAt = 12_000;
        for (int i = 0; i < 24_000; i++) {
            if (i == badAt) {
                sb.append("{\"id\":1,}\n");
            } else {
                sb.append("{\"id\":").append(i)
                  .append(",\"user\":{\"screen_name\":\"user").append(i)
                  .append("\"}}\n");
            }
        }
        Files.writeString(file, sb);
        assertTrue(Files.size(file) >= ParallelNdjson.MIN_FILE_SIZE);

        Result seq = runCli(null, "--threads", "1", "-c", ".", file.toString());
        assertNotEquals(0, seq.exit());
        Result par = runCli(null, "--threads", "4", "-c", ".", file.toString());
        assertSameResult(seq, par, "malformed NDJSON fallback");

        String runtimeError = "if .id == 15000 then error(\"stop\") else .id end";
        Result seqRuntime = runCli(null, "--threads", "1", "-c", runtimeError, file.toString());
        assertNotEquals(0, seqRuntime.exit());
        Result parRuntime = runCli(null, "-P", "-c", runtimeError, file.toString());
        // The malformed record at 12000 already stops both before the runtime error.
        assertSameResult(seqRuntime, parRuntime, "runtime error fallback");

        Result seqExit = runCli(null, "--threads", "1", "-e", "empty", file.toString());
        Result parExit = runCli(null, "-P", "-e", "empty", file.toString());
        assertSameResult(seqExit, parExit, "exit-status with empty output");
    }

    @Test
    void parallelFallbackMatchesSequentialOnRuntimeError(@TempDir Path dir) throws Exception {
        Path file = writeLargeNdjson(dir, 16_000);
        String filter = "if .id == 12_000 then error(\"stop\") else .id end";
        Result seq = runCli(null, "--threads", "1", "-c", filter, file.toString());
        assertNotEquals(0, seq.exit());
        Result par = runCli(null, "--threads", "4", "-c", filter, file.toString());
        assertSameResult(seq, par, "runtime error mid-stream");
    }

    @Test
    void invalidThreadsArgumentRejected() throws Exception {
        Result r = runCli(null, "--threads", "nope", ".");
        assertEquals(2, r.exit());
        assertTrue(r.stderr().contains("--threads"), r.stderr());
        Result negative = runCli(null, "--threads", "-1", ".");
        assertEquals(2, negative.exit());
    }

    @Test
    void versionFlagPrintsProjectVersion() throws Exception {
        String expected = JjqMain.resolveVersion();
        assertNotEquals("dev", expected);
        assertNotEquals("0.1.0", expected);
        assertFalse(expected.contains("${"), "unexpanded placeholder: " + expected);

        for (String flag : new String[]{"--version", "-V"}) {
            Result r = runCli(null, flag);
            assertEquals(0, r.exit());
            assertEquals("jjq " + expected + "\n", r.stdout());
        }
    }

    @Test
    void compactModeHonorsSortKeysAndColor() throws Exception {
        Result sorted = runStdin("{\"z\":1,\"a\":{\"d\":2,\"b\":3}}\n", "-c", "-S", ".");
        assertEquals(0, sorted.exit());
        assertEquals("{\"a\":{\"b\":3,\"d\":2},\"z\":1}\n", sorted.stdout());

        Result colored = runStdin("{\"a\":1}\n", "-c", "-C", ".");
        assertEquals(0, colored.exit());
        assertTrue(colored.stdout().contains("\u001B["), "expected ANSI codes in compact colored output");
        assertEquals("{\"a\":1}\n", colored.stdout().replaceAll("\u001B\\[[0-9;]*m", ""));
    }

    @Test
    void exitStatusMatchesJqSemantics() throws Exception {
        assertEquals(1, runStdin("false\n", "-e", ".").exit());
        assertEquals(1, runStdin("null\n", "-e", ".").exit());
        assertEquals(0, runStdin("true\n", "-e", ".").exit());
        assertEquals(0, runStdin("0\n", "-e", ".").exit());
        assertEquals(0, runStdin("\"\"\n", "-e", ".").exit());
        assertEquals(4, runStdin("1\n", "-e", "empty").exit());
        // Last output value decides exit code
        assertEquals(0, runStdin("1\n", "-e", "false, true").exit());
        assertEquals(1, runStdin("1\n", "-e", "true, false").exit());
    }

    @Test
    void rawInputStripsCrAndAvoidsTrailingEmptyLine() throws Exception {
        Result r = runStdin("one\r\ntwo\n", "-R", "-s", "-c", ".");
        assertEquals(0, r.exit());
        assertEquals("[\"one\",\"two\"]\n", r.stdout());

        Result noTrail = runStdin("one\ntwo", "-R", "-s", "-c", ".");
        assertEquals(0, noTrail.exit());
        assertEquals("[\"one\",\"two\"]\n", noTrail.stdout());
    }

    @Test
    void doubleDashAndMissingOrInvalidOptionArguments(@TempDir Path dir) throws Exception {
        Path dashed = dir.resolve("-input.json");
        Files.writeString(dashed, "{\"x\":7}\n");

        Result r = runCli(null, "-c", "--", ".x", dashed.toString());
        assertEquals(0, r.exit(), r.stderr());
        assertEquals("7\n", r.stdout());

        Result negFilter = runStdin("5\n", "--", "-.");
        assertEquals(0, negFilter.exit(), negFilter.stderr());
        assertEquals("-5\n", negFilter.stdout());

        assertEquals(2, runStdin("1\n", "--indent", "abc", ".").exit());
        assertEquals(2, runStdin("1\n", "--indent", "-1", ".").exit());
        assertEquals(2, runStdin("1\n", "--indent").exit());
        assertEquals(2, runStdin("1\n", "--arg", "onlyOne").exit());
        assertEquals(2, runStdin("1\n", "--argjson", "onlyOne").exit());
        assertEquals(2, runStdin("1\n", "-f").exit());
    }

    @Test
    void compactIdentityStreamingPassthroughEdgeCases(@TempDir Path dir) throws Exception {
        // Pretty-printed JSON with escapes, UTF-8, and nested containers
        String pretty = "{\n  \"a\" : 1,\n  \"b\" : \"hello  \\n  🌍\",\n  \"c\" : [ true , false , null , -0 ]\n}\n";
        Result r = runStdin(pretty, "-c", ".");
        assertEquals(0, r.exit(), r.stderr());
        assertEquals("{\"a\":1,\"b\":\"hello  \\n  🌍\",\"c\":[true,false,null,-0]}\n", r.stdout());

        // Non-canonical numbers & escapes still normalize identically
        Result nonCanon = runStdin("{\n  \"n\": 10.0,\n  \"s\": \"a\\/\\u0041\"\n}\n", "-c", ".");
        assertEquals(0, nonCanon.exit(), nonCanon.stderr());
        assertEquals("{\"n\":10,\"s\":\"a/A\"}\n", nonCanon.stdout());

        // Multi-document stream + -e truthiness / exit status semantics
        Result multi = runStdin(" { \"x\" : 1 }\n { \"y\" : 2 }\n", "-c", "-e", ".");
        assertEquals(0, multi.exit(), multi.stderr());
        assertEquals("{\"x\":1}\n{\"y\":2}\n", multi.stdout());

        assertEquals(1, runStdin(" { \"x\" : 1 }\n false \n", "-c", "-e", ".").exit());
        assertEquals(1, runStdin(" null \n", "-c", "-e", ".").exit());
        assertEquals(0, runStdin(" 0 \n", "-c", "-e", ".").exit());
        assertEquals(0, runStdin(" \"\" \n", "-c", "-e", ".").exit());
        assertEquals(4, runStdin("   \n", "-c", "-e", ".").exit());

        // File input + malformed JSON exit code 5
        Path file = dir.resolve("pretty.json");
        Files.writeString(file, "{\n  \"ok\": true\n}\n");
        Result fromFile = runCli(null, "-c", ".", file.toString());
        assertEquals(0, fromFile.exit(), fromFile.stderr());
        assertEquals("{\"ok\":true}\n", fromFile.stdout());

        Result invalid = runStdin("{\"ok\":1}\n{\n  \"a\": 'x'\n}\n", "-c", ".");
        assertEquals(5, invalid.exit());
        assertTrue(invalid.stderr().contains("at line 3, column 8"), invalid.stderr());
    }
}

package io.hyperfoil.tools.jjq.cli;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.evaluator.Environment;
import io.hyperfoil.tools.jjq.value.*;
import io.hyperfoil.tools.jjq.xml.JqXml;
import io.hyperfoil.tools.jjq.yaml.JqYaml;
import io.hyperfoil.tools.jjq.yaml.YamlEmitOptions;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

public final class JjqMain {

    private boolean compactOutput = false;
    private boolean rawOutput = false;
    private boolean rawInput = false;
    private boolean slurp = false;
    private boolean nullInput = false;
    private boolean exitStatus = false;
    private boolean sortKeys = false;
    private boolean tab = false;
    private boolean joinOutput = false;
    private boolean colorOutput = false;
    private boolean monochromeOutput = false;
    private boolean parallel = false;
    private boolean unbuffered = false;
    private int threads = 0;
    private int indent = 2;
    private String filter = null;
    private String fromFile = null;
    private String inputFormat = "json";
    private String outputFormat = "json";
    private final List<String> files = new ArrayList<>();
    private final Map<String, String> argVars = new LinkedHashMap<>();
    private final Map<String, String> argJsonVars = new LinkedHashMap<>();

    public static void main(String[] args) {
        var main = new JjqMain();
        main.parseArgs(args);
        int exitCode = main.run();
        System.exit(exitCode);
    }

    private void parseArgs(String[] args) {
        int i = 0;
        boolean endOfOptions = false;
        while (i < args.length) {
            String arg = args[i];
            if (endOfOptions) {
                if (filter == null && fromFile == null) filter = arg;
                else files.add(arg);
                i++;
                continue;
            }
            if (arg.equals("--")) {
                endOfOptions = true;
                i++;
                continue;
            }
            switch (arg) {
                case "-c", "--compact-output" -> compactOutput = true;
                case "-r", "--raw-output" -> rawOutput = true;
                case "-R", "--raw-input" -> rawInput = true;
                case "-s", "--slurp" -> slurp = true;
                case "-n", "--null-input" -> nullInput = true;
                case "-e", "--exit-status" -> exitStatus = true;
                case "-S", "--sort-keys" -> sortKeys = true;
                case "-P", "--parallel" -> parallel = true;
                case "--unbuffered" -> unbuffered = true;
                case "--threads" -> {
                    requireArg(args, i, 1, "--threads takes a number");
                    threads = parseThreads(args[++i]);
                }
                case "--tab" -> { tab = true; indent = 1; }
                case "--indent" -> {
                    requireArg(args, i, 1, "--indent takes a number");
                    indent = parseIndent(args[++i]);
                }
                case "--input-format" -> {
                    requireArg(args, i, 1, "--input-format takes a format");
                    inputFormat = parseFormat(args[++i], "--input-format");
                }
                case "--output-format" -> {
                    requireArg(args, i, 1, "--output-format takes a format");
                    outputFormat = parseFormat(args[++i], "--output-format");
                }
                case "-j", "--join-output" -> joinOutput = true;
                case "-C", "--color-output" -> { colorOutput = true; monochromeOutput = false; }
                case "-M", "--monochrome-output" -> { monochromeOutput = true; colorOutput = false; }
                case "-f", "--from-file" -> {
                    requireArg(args, i, 1, "--from-file takes a path");
                    fromFile = args[++i];
                }
                case "--arg" -> {
                    requireArg(args, i, 2, "--arg takes a name and value");
                    String name = args[++i];
                    String value = args[++i];
                    argVars.put(name, value);
                }
                case "--argjson" -> {
                    requireArg(args, i, 2, "--argjson takes a name and JSON value");
                    String name = args[++i];
                    String json = args[++i];
                    argJsonVars.put(name, json);
                }
                case "-h", "--help" -> { printHelp(); System.exit(0); }
                case "-V", "--version" -> { System.out.println("jjq " + resolveVersion()); System.exit(0); }
                default -> {
                    if (arg.startsWith("-") && !arg.equals("-")) {
                        System.err.println("Unknown option: " + arg);
                        System.exit(2);
                    }
                    if (filter == null && fromFile == null) {
                        filter = arg;
                    } else {
                        files.add(arg);
                    }
                }
            }
            i++;
        }

        // If --from-file is specified, read filter from file
        if (fromFile != null) {
            if (filter != null) {
                files.add(0, filter);
            }
            try {
                filter = Files.readString(Path.of(fromFile), StandardCharsets.UTF_8).trim();
            } catch (IOException e) {
                System.err.println("jjq: could not read filter file: " + fromFile + ": " + e.getMessage());
                System.exit(2);
            }
        }

        if (filter == null) {
            System.err.println("jjq - commandline JSON processor");
            System.err.println("Usage: jjq [OPTIONS] FILTER [FILE...]");
            System.exit(2);
        }
    }

    private static void requireArg(String[] args, int i, int needed, String message) {
        if (i + needed >= args.length) {
            System.err.println("jjq: " + message);
            System.exit(2);
        }
    }

    private static int parseIndent(String value) {
        try {
            int n = Integer.parseInt(value);
            if (n < 0 || n > 10) throw new NumberFormatException();
            return n;
        } catch (NumberFormatException e) {
            System.err.println("jjq: --indent takes a number between 0 and 10, was: " + value);
            System.exit(2);
            throw new AssertionError("unreachable");
        }
    }

    private static int parseThreads(String value) {
        try {
            int n = Integer.parseInt(value);
            if (n < 0) throw new NumberFormatException();
            if (n == 0) return Math.max(1, Runtime.getRuntime().availableProcessors());
            return n;
        } catch (NumberFormatException e) {
            System.err.println("jjq: --threads takes a number (0: every CPU), was: " + value);
            System.exit(2);
            throw new AssertionError("unreachable");
        }
    }

    private static String parseFormat(String value, String flag) {
        if (value.equals("json") || value.equals("yaml") || value.equals("xml")) return value;
        System.err.println("jjq: " + flag + " must be json, yaml or xml, was: " + value);
        System.exit(2);
        throw new AssertionError("unreachable");
    }

    private boolean yamlInput() { return inputFormat.equals("yaml"); }

    private boolean yamlOutput() { return outputFormat.equals("yaml"); }

    private boolean xmlInput() { return inputFormat.equals("xml"); }

    private boolean xmlOutput() { return outputFormat.equals("xml"); }

    /**
     * Emitter options for YAML output (issue #182): the CLI default indent
     * of 2 matches {@link YamlEmitOptions#DEFAULT}; {@code --indent N}
     * widens it. Tabs are not valid YAML indentation, so YAML output
     * always uses spaces.
     */
    private YamlEmitOptions yamlOptions() {
        if (indent == 2) return YamlEmitOptions.DEFAULT;
        return new YamlEmitOptions(Math.min(10, Math.max(1, indent)),
                YamlEmitOptions.Style.BLOCK, YamlEmitOptions.Style.BLOCK);
    }

    private boolean useColor() {
        // Colors are opt-in only (-C). System.console() cannot tell a pipe
        // from a terminal on all supported JDKs (it reports non-null with
        // fully redirected IO on <=24, fixed only in 25), so auto-detecting
        // would inject escapes into pipes and files. Never color unless
        // asked: script output stays clean everywhere.
        if (monochromeOutput) return false;
        return colorOutput;
    }

    private int run() {
        int workerThreads = threads > 0 ? threads
                : (parallel ? Math.min(Math.max(1, Runtime.getRuntime().availableProcessors()), 32) : 1);
        CliFormatter formatter = new CliFormatter(compactOutput, rawOutput, joinOutput,
                sortKeys, tab, useColor(), yamlOutput(), xmlOutput(), indent, yamlOptions());
        boolean streamingJson = !nullInput && !slurp && !rawInput && !yamlInput() && !xmlInput();
        boolean stdinInput = files.isEmpty() || files.contains("-");
        boolean flushPerRecord = unbuffered || joinOutput || System.console() != null
                || (streamingJson && stdinInput);
        CliOutput output = new CliOutput(System.out, formatter, flushPerRecord);
        int exitCode;
        try {
            JqProgram program = JqProgram.compile(filter);

            boolean hasEnv = !argVars.isEmpty() || !argJsonVars.isEmpty();
            Environment env = new Environment();
            Map<String, JqValue> initialVars = new LinkedHashMap<>();
            for (var entry : argVars.entrySet()) {
                JqValue value = JqString.of(entry.getValue());
                env.setVariable(entry.getKey(), value);
                initialVars.put(entry.getKey(), value);
            }
            for (var entry : argJsonVars.entrySet()) {
                JqValue value = JqValues.parse(entry.getValue());
                env.setVariable(entry.getKey(), value);
                initialVars.put(entry.getKey(), value);
            }

            boolean[] anyOutput = {false};
            boolean[] firstOutput = {true};
            boolean[] lastTruthy = {false};

            if (streamingJson) {
                // True streaming JSON path: O(single-record) memory, zero double
                // UTF-8 encode/decode, live flushing on pipes, and per-record
                // BytePathPlan on-demand skipping when no --arg/--argjson vars.
                boolean parallelJson = workerThreads > 1 && outputFormat.equals("json")
                        && !program.referencesBuiltin("debug")
                        && !program.referencesBuiltin("stderr");
                if (files.isEmpty()) {
                    streamJson(program, System.in, hasEnv, env, output, anyOutput, firstOutput, lastTruthy);
                } else {
                    for (String file : files) {
                        if (file.equals("-")) {
                            streamJson(program, System.in, hasEnv, env, output, anyOutput, firstOutput, lastTruthy);
                        } else {
                            Path path = Path.of(file);
                            if (parallelJson && Files.isRegularFile(path)) {
                                long size = Files.size(path);
                                if (size >= ParallelNdjson.MIN_FILE_SIZE) {
                                    long resume = ParallelNdjson.run(path, size, workerThreads,
                                            program, hasEnv, initialVars, formatter, output, anyOutput, lastTruthy);
                                    if (resume < size) {
                                        streamFileFrom(program, path, resume, hasEnv, env,
                                                output, anyOutput, firstOutput, lastTruthy);
                                    }
                                    continue;
                                }
                            }
                            try (InputStream in = Files.newInputStream(path)) {
                                streamJson(program, in, hasEnv, env, output, anyOutput, firstOutput, lastTruthy);
                            }
                        }
                    }
                }
            } else {
                List<JqValue> inputs = readInputs();
                List<JqValue> results = program.applyAll(inputs, env);
                for (JqValue result : results) {
                    anyOutput[0] = true;
                    lastTruthy[0] = result.isTruthy();
                    output.writeValue(result, firstOutput[0]);
                    firstOutput[0] = false;
                }
            }

            if (!exitStatus) {
                exitCode = 0;
            } else if (!anyOutput[0]) {
                exitCode = 4;
            } else {
                exitCode = lastTruthy[0] ? 0 : 1;
            }
        } catch (Exception e) {
            System.err.println("jjq: error: " + errorMessage(e));
            exitCode = 5;
        }
        try {
            output.close();
        } catch (IOException e) {
            System.err.println("jjq: error: " + errorMessage(e));
            if (exitCode == 0) exitCode = 5;
        }
        return exitCode;
    }

    private static String errorMessage(Throwable error) {
        if (error instanceof UncheckedIOException && error.getCause() != null) {
            error = error.getCause();
        }
        return error.getMessage() != null ? error.getMessage() : error.toString();
    }

    private void streamJson(JqProgram program, InputStream in, boolean hasEnv, Environment env,
                            CliOutput output, boolean[] anyOutput, boolean[] firstOutput,
                            boolean[] lastTruthy) throws IOException {
        if (!hasEnv && program.isIdentity() && compactOutput
                && !rawOutput && !joinOutput && !sortKeys && !useColor()
                && !yamlOutput() && !xmlOutput()) {
            streamIdentityCompact(program, in, output, anyOutput, firstOutput, lastTruthy);
            return;
        }
        if (!hasEnv) {
            program.applyStream(in, result -> {
                anyOutput[0] = true;
                lastTruthy[0] = result.isTruthy();
                try {
                    output.writeValue(result, firstOutput[0]);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                firstOutput[0] = false;
            });
            return;
        }
        JsonStreamReader reader = JqValues.stream(in);
        JqValue input;
        while ((input = reader.nextValue()) != null) {
            for (JqValue result : program.applyAll(input, env)) {
                anyOutput[0] = true;
                lastTruthy[0] = result.isTruthy();
                output.writeValue(result, firstOutput[0]);
                firstOutput[0] = false;
            }
        }
    }

    /**
     * Tree-free byte-to-byte compact passthrough for {@code jjq -c .}: routes
     * framed JSON records straight through {@link JqProgram#applyToBytes}
     * (canonical validation + AVX-512 minify when {@code jjq-vector} is active).
     */
    private static void streamIdentityCompact(JqProgram program, InputStream in, CliOutput output,
                                              boolean[] anyOutput, boolean[] firstOutput,
                                              boolean[] lastTruthy) throws IOException {
        ByteOutput recBuf = new ByteOutput(64 * 1024);
        JsonStreamReader reader = JqValues.stream(in);
        reader.forEachSlice((data, off, len) -> {
            recBuf.reset();
            try {
                program.applyToBytes(data, off, len, recBuf);
            } catch (IllegalArgumentException e) {
                throw reader.rebaseCurrentRecordError(e);
            }
            int n = recBuf.size();
            if (n > 0) {
                anyOutput[0] = true;
                firstOutput[0] = false;
                byte first = recBuf.rawBytes()[0];
                // Compact JSON false/null are falsy; all other values are truthy.
                lastTruthy[0] = first != 'f' && first != 'n';
                recBuf.writeByte('\n');
                try {
                    output.writeRaw(recBuf.rawBytes(), 0, recBuf.size());
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        });
    }

    private void streamFileFrom(JqProgram program, Path path, long offset, boolean hasEnv, Environment env,
                                CliOutput output, boolean[] anyOutput, boolean[] firstOutput,
                                boolean[] lastTruthy) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.position(offset);
            InputStream in = Channels.newInputStream(channel);
            try {
                streamJson(program, in, hasEnv, env, output, anyOutput, firstOutput, lastTruthy);
            } catch (IllegalArgumentException e) {
                if (offset > 0) {
                    // Parallel NDJSON resumes at a failed chunk boundary; rebase
                    // the tail-relative diagnostic to file-absolute coordinates.
                    throw JsonDiagnostics.rebase(e, streamPositionAt(path, offset));
                }
                throw e;
            }
        }
    }

    /** Line/code-point column at a file byte offset (cold fallback error path). */
    private static JsonDiagnostics.Position streamPositionAt(Path path, long offset) throws IOException {
        if (offset <= 0) return JsonDiagnostics.Position.START;
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            byte[] buf = new byte[64 * 1024];
            JsonDiagnostics.Position position = JsonDiagnostics.Position.START;
            long pos = 0;
            while (pos < offset) {
                int want = (int) Math.min(buf.length, offset - pos);
                ByteBuffer target = ByteBuffer.wrap(buf, 0, want);
                while (target.hasRemaining()) {
                    int n = channel.read(target, pos + target.position());
                    if (n < 0) break;
                }
                int read = target.position();
                if (read == 0) break;
                boolean finalChunk = pos + read >= offset;
                int end = finalChunk ? read : completeUtf8Prefix(buf, read);
                if (end <= 0) end = read;
                position = JsonDiagnostics.advance(buf, 0, end, position);
                pos += end;
            }
            return position;
        }
    }

    /** Largest prefix ending on a UTF-8 boundary, holding back a split sequence. */
    private static int completeUtf8Prefix(byte[] buf, int length) {
        int min = Math.max(0, length - 3);
        for (int i = min; i < length; i++) {
            int b = buf[i] & 0xFF;
            int expected;
            if (b < 0xC2) continue;
            if (b < 0xE0) expected = 2;
            else if (b < 0xF0) expected = 3;
            else if (b <= 0xF4) expected = 4;
            else continue;
            int have = length - i;
            if (have >= expected) continue;
            if (have >= 2) {
                int b1 = buf[i + 1] & 0xFF;
                if ((b1 & 0xC0) != 0x80) continue;
                if ((b == 0xE0 && b1 < 0xA0) || (b == 0xED && b1 > 0x9F)
                        || (b == 0xF0 && b1 < 0x90) || (b == 0xF4 && b1 > 0x8F)) {
                    continue;
                }
            }
            if (have >= 3 && (buf[i + 2] & 0xC0) != 0x80) continue;
            return i;
        }
        return length;
    }

    private List<JqValue> readInputs() throws IOException {
        if (nullInput) {
            return List.of(JqNull.NULL);
        }

        var inputs = new ArrayList<JqValue>();

        if (files.isEmpty()) {
            inputs.addAll(readValuesFromStream(System.in));
        } else {
            for (String file : files) {
                if (file.equals("-")) {
                    inputs.addAll(readValuesFromStream(System.in));
                } else if (!rawInput && !yamlInput() && !xmlInput()) {
                    try (InputStream in = Files.newInputStream(Path.of(file))) {
                        inputs.addAll(JqValues.parseAll(in));
                    }
                } else if (rawInput) {
                    addRawLines(Files.readString(Path.of(file), StandardCharsets.UTF_8), inputs);
                } else if (yamlInput()) {
                    inputs.addAll(JqYaml.parseAll(Files.readAllBytes(Path.of(file))));
                } else {
                    try (InputStream in = Files.newInputStream(Path.of(file))) {
                        inputs.add(JqXml.parse(in));
                    }
                }
            }
        }

        if (slurp) {
            return List.of(JqArray.of(inputs));
        }

        return inputs;
    }

    private List<JqValue> readValuesFromStream(InputStream in) throws IOException {
        if (rawInput) {
            var result = new ArrayList<JqValue>();
            addRawLines(new String(in.readAllBytes(), StandardCharsets.UTF_8), result);
            return result;
        }
        if (xmlInput()) {
            return List.of(JqXml.parse(in));
        }
        if (yamlInput()) {
            return JqYaml.parseAll(in);
        }
        return JqValues.parseAll(in);
    }

    private static void addRawLines(String content, List<JqValue> out) {
        int len = content.length();
        int lineStart = 0;
        for (int i = 0; i < len; i++) {
            if (content.charAt(i) == '\n') {
                int lineEnd = (i > lineStart && content.charAt(i - 1) == '\r') ? i - 1 : i;
                out.add(JqString.of(content.substring(lineStart, lineEnd)));
                lineStart = i + 1;
            }
        }
        if (lineStart < len) {
            int lineEnd = content.charAt(len - 1) == '\r' ? len - 1 : len;
            out.add(JqString.of(content.substring(lineStart, lineEnd)));
        }
    }

    private void printHelp() {
        System.out.println("Usage: jjq [OPTIONS] FILTER [FILE...]");
        System.out.println();
        System.out.println("jjq - commandline JSON processor (Java implementation)");
        System.out.println();
        System.out.println("Options:");
        System.out.println("  -c, --compact-output   Compact output");
        System.out.println("  -r, --raw-output       Raw string output (no quotes)");
        System.out.println("  -R, --raw-input         Read each line as a string");
        System.out.println("  -s, --slurp             Slurp all inputs into an array");
        System.out.println("  -n, --null-input        Use null as input");
        System.out.println("  -e, --exit-status       Set exit status based on output");
        System.out.println("  -S, --sort-keys         Sort object keys");
        System.out.println("  -j, --join-output       Don't print newlines between outputs");
        System.out.println("  -f, --from-file FILE    Read filter from file");
        System.out.println("  -C, --color-output      Force colored output (never automatic)");
        System.out.println("  -M, --monochrome-output Disable colored output");
        System.out.println("  --arg NAME VALUE        Set $NAME to VALUE (string)");
        System.out.println("  --argjson NAME JSON     Set $NAME to parsed JSON value");
        System.out.println("  --tab                   Use tab for indentation");
        System.out.println("  --indent N              Use N spaces for indentation");
        System.out.println("  --unbuffered            Flush after each input");
        System.out.println("  -P, --parallel          Filter large NDJSON files on several threads (CPUs, up to 32)");
        System.out.println("  --threads N             Worker threads for large files (1: sequential, 0: every CPU)");
        System.out.println("  --input-format FMT      Input format: json, yaml or xml (default: json)");
        System.out.println("  --output-format FMT     Output format: json, yaml or xml (default: json)");
        System.out.println("                          YAML output is block-style with --- separators;");
        System.out.println("                          -c/--tab/-j/-S have no effect on YAML/XML output");
        System.out.println("  -h, --help              Show this help");
        System.out.println("  -V, --version           Show version");
    }

    static String resolveVersion() {
        try (InputStream in = JjqMain.class.getResourceAsStream("/META-INF/jjq-cli-version.properties")) {
            if (in != null) {
                var props = new Properties();
                props.load(in);
                String v = props.getProperty("version");
                if (v != null && !v.isBlank() && !v.contains("${")) {
                    return v.trim();
                }
            }
        } catch (IOException ignored) {
            // Fall back to JAR manifest below.
        }
        Package pkg = JjqMain.class.getPackage();
        String impl = pkg != null ? pkg.getImplementationVersion() : null;
        return (impl != null && !impl.isBlank()) ? impl : "dev";
    }
}

package io.hyperfoil.tools.jjq.cli;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.evaluator.Environment;
import io.hyperfoil.tools.jjq.value.*;
import io.hyperfoil.tools.jjq.yaml.JqYaml;
import io.hyperfoil.tools.jjq.yaml.YamlEmitOptions;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
        while (i < args.length) {
            String arg = args[i];
            switch (arg) {
                case "-c", "--compact-output" -> compactOutput = true;
                case "-r", "--raw-output" -> rawOutput = true;
                case "-R", "--raw-input" -> rawInput = true;
                case "-s", "--slurp" -> slurp = true;
                case "-n", "--null-input" -> nullInput = true;
                case "-e", "--exit-status" -> exitStatus = true;
                case "-S", "--sort-keys" -> sortKeys = true;
                case "--tab" -> { tab = true; indent = 1; }
                case "--indent" -> { i++; indent = Integer.parseInt(args[i]); }
                case "--input-format" -> { i++; inputFormat = parseFormat(args[i], "--input-format"); }
                case "--output-format" -> { i++; outputFormat = parseFormat(args[i], "--output-format"); }
                case "-j", "--join-output" -> joinOutput = true;
                case "-C", "--color-output" -> { colorOutput = true; monochromeOutput = false; }
                case "-M", "--monochrome-output" -> { monochromeOutput = true; colorOutput = false; }
                case "-f", "--from-file" -> { i++; fromFile = args[i]; }
                case "--arg" -> {
                    String name = args[++i];
                    String value = args[++i];
                    argVars.put(name, value);
                }
                case "--argjson" -> {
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
                    if (filter == null) {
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

    private static String parseFormat(String value, String flag) {
        if (value.equals("json") || value.equals("yaml")) return value;
        System.err.println("jjq: " + flag + " must be json or yaml, was: " + value);
        System.exit(2);
        throw new AssertionError("unreachable");
    }

    private boolean yamlInput() { return inputFormat.equals("yaml"); }

    private boolean yamlOutput() { return outputFormat.equals("yaml"); }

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
        try {
            JqProgram program = JqProgram.compile(filter);

            boolean hasEnv = !argVars.isEmpty() || !argJsonVars.isEmpty();
            Environment env = new Environment();
            for (var entry : argVars.entrySet()) {
                env.setVariable(entry.getKey(), JqString.of(entry.getValue()));
            }
            for (var entry : argJsonVars.entrySet()) {
                env.setVariable(entry.getKey(), JqValues.parse(entry.getValue()));
            }

            boolean[] anyOutput = {false};
            boolean[] firstOutput = {true};

            if (!nullInput && !slurp && !rawInput && !yamlInput()) {
                // True streaming JSON path: O(single-record) memory, zero double
                // UTF-8 encode/decode, live flushing on pipes, and per-record
                // BytePathPlan on-demand skipping when no --arg/--argjson vars.
                if (files.isEmpty()) {
                    streamJson(program, System.in, hasEnv, env, anyOutput, firstOutput);
                } else {
                    for (String file : files) {
                        if (file.equals("-")) {
                            streamJson(program, System.in, hasEnv, env, anyOutput, firstOutput);
                        } else {
                            try (InputStream in = Files.newInputStream(Path.of(file))) {
                                streamJson(program, in, hasEnv, env, anyOutput, firstOutput);
                            }
                        }
                    }
                }
            } else {
                List<JqValue> inputs = readInputs();
                List<JqValue> results = program.applyAll(inputs, env);
                for (JqValue result : results) {
                    anyOutput[0] = true;
                    printValue(result, firstOutput[0]);
                    firstOutput[0] = false;
                }
            }

            if (exitStatus && !anyOutput[0]) return 4;
            return 0;
        } catch (Exception e) {
            System.err.println("jjq: error: " + e.getMessage());
            return 5;
        }
    }

    private void streamJson(JqProgram program, InputStream in, boolean hasEnv, Environment env,
                            boolean[] anyOutput, boolean[] firstOutput) throws IOException {
        if (!hasEnv) {
            program.applyStream(in, result -> {
                anyOutput[0] = true;
                printValue(result, firstOutput[0]);
                firstOutput[0] = false;
                if (joinOutput) System.out.flush();
            });
            return;
        }
        JsonStreamReader reader = JqValues.stream(in);
        JqValue input;
        while ((input = reader.nextValue()) != null) {
            for (JqValue result : program.applyAll(input, env)) {
                anyOutput[0] = true;
                printValue(result, firstOutput[0]);
                firstOutput[0] = false;
                if (joinOutput) System.out.flush();
            }
        }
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
                } else if (!rawInput && !yamlInput()) {
                    try (InputStream in = Files.newInputStream(Path.of(file))) {
                        inputs.addAll(JqValues.parseAll(in));
                    }
                } else {
                    String content = Files.readString(Path.of(file), StandardCharsets.UTF_8);
                    if (rawInput) {
                        for (String line : content.split("\n", -1)) {
                            inputs.add(JqString.of(line));
                        }
                    } else {
                        inputs.addAll(JqYaml.parseAll(content));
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
        if (!rawInput && !yamlInput()) {
            return JqValues.parseAll(in);
        }
        String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        if (rawInput) {
            var result = new ArrayList<JqValue>();
            for (String line : content.split("\n", -1)) {
                result.add(JqString.of(line));
            }
            return result;
        }
        return JqYaml.parseAll(content);
    }

    private void printValue(JqValue value, boolean firstOutput) {
        // YAML output is always block-style, newline-terminated, with
        // `---` between documents. Raw strings still print unwrapped;
        // JSON-only modes (compact, tab, join, sort, color) do not apply.
        if (yamlOutput() && !(rawOutput && value instanceof JqString)) {
            if (!firstOutput) {
                System.out.println("---");
            }
            System.out.print(JqYaml.toYaml(value, yamlOptions()));
            return;
        }
        String text;
        if (rawOutput && value instanceof JqString s) {
            text = s.stringValue();
        } else if (compactOutput) {
            text = useColor() ? colorize(value.toJsonString(), value) : value.toJsonString();
        } else {
            text = prettyPrint(value, 0, useColor());
        }

        if (joinOutput) {
            System.out.print(text);
        } else {
            System.out.println(text);
        }
    }

    // ANSI color codes for JSON syntax highlighting
    private static final String RESET   = "\033[0m";
    private static final String DIM     = "\033[2m";      // null → grey/dim
    private static final String YELLOW  = "\033[33m";     // booleans
    private static final String CYAN    = "\033[36m";     // numbers
    private static final String GREEN   = "\033[32m";     // strings
    private static final String BLUE_BOLD = "\033[1;34m"; // keys
    // brackets/braces use default (no color)

    private String colorizeScalar(JqValue value) {
        String json = value.toJsonString();
        return switch (value) {
            case JqNull ignored   -> DIM + json + RESET;
            case JqBoolean ignored -> YELLOW + json + RESET;
            case JqNumber ignored  -> CYAN + json + RESET;
            case JqString ignored  -> GREEN + json + RESET;
            default -> json;
        };
    }

    /**
     * Simple colorization for compact output of a single scalar value.
     */
    private String colorize(String json, JqValue value) {
        // For scalars, wrap the whole thing
        if (value instanceof JqNull || value instanceof JqBoolean
                || value instanceof JqNumber || value instanceof JqString) {
            return colorizeScalar(value);
        }
        // For arrays/objects in compact mode, fall back to uncolored
        return json;
    }

    private String prettyPrint(JqValue value, int depth, boolean color) {
        String indentStr = tab ? "\t".repeat(depth) : " ".repeat(depth * indent);
        String childIndent = tab ? "\t".repeat(depth + 1) : " ".repeat((depth + 1) * indent);

        return switch (value) {
            case JqArray arr -> {
                if (arr.arrayValue().isEmpty()) yield "[]";
                var sb = new StringBuilder("[\n");
                var items = arr.arrayValue();
                for (int i = 0; i < items.size(); i++) {
                    sb.append(childIndent).append(prettyPrint(items.get(i), depth + 1, color));
                    if (i < items.size() - 1) sb.append(",");
                    sb.append("\n");
                }
                sb.append(indentStr).append("]");
                yield sb.toString();
            }
            case JqObject obj -> {
                if (obj.objectValue().isEmpty()) yield "{}";
                var sb = new StringBuilder("{\n");
                var entries = sortKeys
                        ? obj.objectValue().entrySet().stream()
                                .sorted(java.util.Map.Entry.comparingByKey())
                                .toList()
                        : new ArrayList<>(obj.objectValue().entrySet());
                for (int i = 0; i < entries.size(); i++) {
                    var entry = entries.get(i);
                    String keyStr = JqString.of(entry.getKey()).toJsonString();
                    if (color) keyStr = BLUE_BOLD + keyStr + RESET;
                    sb.append(childIndent)
                      .append(keyStr)
                      .append(": ")
                      .append(prettyPrint(entry.getValue(), depth + 1, color));
                    if (i < entries.size() - 1) sb.append(",");
                    sb.append("\n");
                }
                sb.append(indentStr).append("}");
                yield sb.toString();
            }
            default -> color ? colorizeScalar(value) : value.toJsonString();
        };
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
        System.out.println("  --input-format FMT    Input format: json or yaml (default: json)");
        System.out.println("  --output-format FMT   Output format: json or yaml (default: json)");
        System.out.println("                        YAML output is block-style with --- separators;");
        System.out.println("                        -c/--tab/-j/-S have no effect on YAML output");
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

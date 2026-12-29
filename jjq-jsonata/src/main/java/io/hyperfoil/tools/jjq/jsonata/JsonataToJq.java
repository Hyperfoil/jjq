package io.hyperfoil.tools.jjq.jsonata;

import io.hyperfoil.tools.jjq.jsonata.JsonataParser.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Translates a JSONata AST to a jq expression string.
 */
final class JsonataToJq {

    private static final Map<String, String> BUILTIN_FUNCTIONS = Map.ofEntries(
            // Aggregation
            Map.entry("$sum", "add"),
            Map.entry("$max", "max"),
            Map.entry("$min", "min"),
            // $count handled as special case (returns 0 for null, not null)
            // String ($string handled as special case in emitFunctionCall)
            Map.entry("$length", "length"),
            Map.entry("$uppercase", "ascii_upcase"),
            Map.entry("$lowercase", "ascii_downcase"),
            Map.entry("$trim", "gsub(\"[\\\\s]+\"; \" \") | ltrimstr(\" \") | rtrimstr(\" \")"),
            // $number, $type, $keys, $not, $boolean handled as special cases in emitFunctionCall
            // Array
            Map.entry("$sort", "sort"),
            Map.entry("$reverse", "reverse"),
            Map.entry("$distinct", "unique"),
            Map.entry("$values", "[.[]]")
    );

    /** JSONata truthiness helper (jq def body). */
    private static final String JSONATA_BOOLEAN_DEF =
            "def _jb: if . == null or . == false then false"
            + " elif type == \"boolean\" then ."
            + " elif type == \"number\" then . != 0"
            + " elif type == \"string\" then length > 0"
            + " elif type == \"object\" then length > 0"
            + " elif type == \"array\" then (length > 0 and ([.[] | _jb] | any))"
            + " else true end;";

    /** JSONata banker's rounding (half-to-even) helper, normalizing -0 to 0. */
    private static final String BANKERS_ROUND =
            "((. | floor) as $f | (. | ceil) as $c | "
            + "if (. - $f) == 0.5 then (if ($f % 2) == 0 then $f else $c end) "
            + "elif ($c - .) == 0.5 then (if ($c % 2) == 0 then $c else $f end) "
            + "else round end | if . == 0 then 0 else . end)";

    static String translate(Node node) {
        var sb = new StringBuilder();
        emit(node, sb, false);
        return sb.toString();
    }

    private static void emit(Node node, StringBuilder sb, boolean inPath) {
        switch (node) {
            case FieldNode f -> {
                if (!inPath) sb.append('.');
                if (needsQuoting(f.name())) {
                    sb.append('"').append(escapeJqString(f.name())).append('"');
                } else {
                    sb.append(f.name());
                }
            }

            case QuotedFieldNode f -> {
                if (!inPath) sb.append('.');
                sb.append('"').append(escapeJqString(f.name())).append('"');
            }

            case PathNode p -> emitPath(p.steps(), sb);

            case IndexNode idx -> {
                emit(idx.base(), sb, false);
                sb.append('[');
                emit(idx.index(), sb, false);
                sb.append(']');
            }

            case PredicateNode pred -> {
                // Phone[type='mobile'] → null-safe, flattens nested arrays from multi-step paths;
                // returns array for array bases and matched value/null for singleton bases.
                sb.append("(");
                emit(pred.base(), sb, false);
                sb.append(" | if . == null then null elif type == \"array\" then [flatten[] | select(");
                emitPredicate(pred.predicate(), sb);
                sb.append(")] else (if ");
                emitPredicate(pred.predicate(), sb);
                sb.append(" then . else null end) end)");
            }

            case NumberNode n -> sb.append(n.value());

            case StringNode s -> sb.append('"').append(escapeJqString(s.value())).append('"');

            case BooleanNode b -> sb.append(b.value() ? "true" : "false");

            case NullNode ignored -> sb.append("null");

            case VariableNode v -> {
                if ("$".equals(v.name())) {
                    sb.append('.');
                } else {
                    // JSONata $var → jq $var (same syntax for variable references)
                    sb.append(v.name());
                }
            }

            case FunctionCallNode fn -> emitFunctionCall(fn, sb);

            case BinaryNode bin -> emitBinary(bin, sb);

            case UnaryNode un -> {
                if ("-".equals(un.op())) {
                    if (un.operand() instanceof NumberNode) {
                        // Simple negative number — no null guard needed
                        sb.append("-(");
                        emit(un.operand(), sb, false);
                        sb.append(')');
                    } else {
                        sb.append("((");
                        emit(un.operand(), sb, false);
                        sb.append(") | if . == null then null else -. end)");
                    }
                } else if ("not".equals(un.op())) {
                    sb.append('(');
                    emit(un.operand(), sb, false);
                    sb.append(" | not)");
                }
            }

            case TernaryNode ter -> {
                sb.append("if ");
                emit(ter.condition(), sb, false);
                sb.append(" then ");
                emit(ter.then(), sb, false);
                sb.append(" else ");
                emit(ter.otherwise(), sb, false);
                sb.append(" end");
            }

            case ArrayNode arr -> {
                sb.append('[');
                for (int i = 0; i < arr.elements().size(); i++) {
                    if (i > 0) sb.append(", ");
                    emit(arr.elements().get(i), sb, false);
                }
                sb.append(']');
            }

            case ObjectNode obj -> {
                sb.append('{');
                for (int i = 0; i < obj.entries().size(); i++) {
                    if (i > 0) sb.append(", ");
                    Entry entry = obj.entries().get(i);
                    emit(entry.key(), sb, false);
                    sb.append(": ");
                    emit(entry.value(), sb, false);
                }
                sb.append('}');
            }

            case RangeNode range -> {
                sb.append("[range(");
                emit(range.start(), sb, false);
                sb.append("; ");
                emit(range.end(), sb, false);
                sb.append(" + 1)]"); // JSONata range is inclusive, jq range is exclusive
            }

            case GroupNode g -> {
                sb.append('(');
                emit(g.expr(), sb, false);
                sb.append(')');
            }

            case JsonataParser.LambdaNode lambda -> {
                // Lambda expressions can't be represented as values in jq.
                // They are only useful when passed to HOFs ($map, $filter, etc.)
                // which handle them via inlineLambda(). Standalone lambdas throw.
                throw new JsonataException("Unsupported: standalone lambda expression (lambdas are only supported as arguments to $map, $filter, $reduce, $sort)");
            }

            case JsonataParser.BlockNode block -> emitBlock(block, sb);

            case JsonataParser.AssignNode assign -> {
                // Standalone $var := expr evaluates to the assigned value
                sb.append("((");
                emit(assign.value(), sb, false);
                sb.append(") as ").append(assign.varName()).append(" | ").append(assign.varName()).append(')');
            }

            case JsonataParser.MapNode m -> {
                // .(expr) — map operator: iterate and evaluate expr for each element
                // In a path context, this was preceded by a field/path
                if (!inPath) sb.append(".");
                sb.append("[] | ");
                emit(m.expr(), sb, false);
            }

            case WildcardNode ignored -> {
                if (inPath) {
                    sb.append("[]");
                } else {
                    // Standalone '*' collects object values / array elements with singleton unwrap
                    sb.append("([if type == \"object\" then .[] elif type == \"array\" then .[] else empty end] | if length == 0 then null elif length == 1 then .[0] else . end)");
                }
            }

            case DescendantNode ignored -> {
                // ** (recursive descent) → .. in jq
                sb.append("..");
            }
        }
    }

    /**
     * Emit a block expression {@code (stmt1; stmt2; ...; stmtN)}.
     * Chained assignments ({@code $a := $b := 5}) are flattened so all bound
     * variables stay in scope for subsequent statements, and non-assignment
     * statements preserve {@code .} by binding to {@code $_discard}.
     */
    private static void emitBlock(BlockNode block, StringBuilder sb) {
        List<Node> stmts = block.statements();
        if (stmts.isEmpty()) {
            sb.append("null");
            return;
        }
        sb.append('(');
        for (int i = 0; i < stmts.size(); i++) {
            Node stmt = stmts.get(i);
            boolean isLast = (i == stmts.size() - 1);
            if (isLast) {
                emit(stmt, sb, false);
            } else if (stmt instanceof AssignNode assign) {
                emitChainedAssignBindings(assign, sb);
            } else {
                sb.append('(');
                emit(stmt, sb, false);
                sb.append(") as $_discard | ");
            }
        }
        sb.append(')');
    }

    /** Flatten {@code $a := $b := expr} into {@code (expr) as $b | ($b) as $a | }. */
    private static void emitChainedAssignBindings(AssignNode assign, StringBuilder sb) {
        var vars = new ArrayList<String>();
        Node cur = assign;
        while (cur instanceof AssignNode a) {
            vars.add(a.varName());
            cur = a.value();
        }
        // Bind innermost variable first, then propagate outward
        String innerVar = vars.get(vars.size() - 1);
        sb.append('(');
        emit(cur, sb, false);
        sb.append(") as ").append(innerVar).append(" | ");
        for (int i = vars.size() - 2; i >= 0; i--) {
            sb.append('(').append(vars.get(i + 1)).append(") as ").append(vars.get(i)).append(" | ");
        }
    }

    /**
     * Emit a path expression, handling implicit array mapping.
     *
     * <p>JSONata automatically iterates arrays encountered in a path: {@code foo.blah.baz}
     * where {@code blah} is an array iterates each element and collects {@code .baz} values.
     * Wrapped in outer parentheses so internal {@code |} never leaks into surrounding
     * array/object constructors, and filters {@code select(. != null)} instead of
     * {@code // empty} so boolean {@code false} values are preserved.</p>
     */
    private static void emitPath(List<Node> steps, StringBuilder sb) {
        if (steps.isEmpty()) return;

        // If path contains non-field steps (predicates, functions, indices),
        // handle them in the complex path
        if (!isSimpleFieldPath(steps)) {
            emitComplexPath(steps, sb);
            return;
        }

        if (steps.size() == 1) {
            sb.append('.');
            emitFieldName(steps.get(0), sb);
            return;
        }

        // 2+ step paths: auto-map arrays at every step (including step 0 and intermediate
        // nested arrays via flatten[]), preserve boolean false, and singleton-unwrap.
        sb.append("([");
        for (int i = 0; i < steps.size(); i++) {
            if (i > 0) sb.append(" | ");
            sb.append("(if type == \"array\" then flatten[] else . end | .");
            emitFieldName(steps.get(i), sb);
            sb.append("? | select(. != null))");
        }
        sb.append("] | if length == 0 then null elif length == 1 then .[0] else . end)");
    }

    /**
     * Emit a complex path containing non-field steps (indices, predicates, functions,
     * map, wildcards, descendants, variables). Always wrapped in outer parentheses.
     */
    private static void emitComplexPath(List<Node> steps, StringBuilder sb) {
        sb.append("([");
        emit(steps.get(0), sb, false);
        for (int i = 1; i < steps.size(); i++) {
            Node step = steps.get(i);
            Node prevStep = steps.get(i - 1);
            if (step instanceof FieldNode || step instanceof QuotedFieldNode) {
                if (prevStep instanceof DescendantNode) {
                    sb.append(" | (.");
                    emitFieldName(step, sb);
                    sb.append("? | select(. != null))");
                } else {
                    sb.append(" | (if type == \"array\" then flatten[] else . end | .");
                    emitFieldName(step, sb);
                    sb.append("? | select(. != null))");
                }
            } else if (step instanceof DescendantNode) {
                sb.append(" | ..");
            } else if (step instanceof WildcardNode) {
                sb.append(" | (if type == \"object\" then .[] elif type == \"array\" then flatten[] else empty end)");
            } else if (step instanceof VariableNode v) {
                if ("$".equals(v.name())) {
                    sb.append(" | (if type == \"array\" then .[] else . end)");
                } else {
                    sb.append(" | ").append(v.name());
                }
            } else if (step instanceof FunctionCallNode fn) {
                sb.append(" | (if type == \"array\" then .[] else . end) | ");
                emitFunctionCall(fn, sb);
            } else if (step instanceof JsonataParser.MapNode m) {
                sb.append(" | (if type == \"array\" then flatten[] else . end) | ");
                emit(m.expr(), sb, false);
            } else if (step instanceof PredicateNode pred) {
                sb.append(" | (if type == \"array\" then flatten[] else . end) | select(");
                emitPredicate(pred.predicate(), sb);
                sb.append(")");
            } else if (step instanceof IndexNode idx) {
                sb.append(" | .[");
                emit(idx.index(), sb, false);
                sb.append("]");
            } else {
                sb.append(" | ");
                emit(step, sb, false);
            }
        }
        sb.append("] | [.[] | select(. != null)] | if length == 0 then null elif length == 1 then .[0] else . end)");
    }

    private static boolean isSimpleFieldPath(List<Node> steps) {
        for (Node step : steps) {
            if (!(step instanceof FieldNode) && !(step instanceof QuotedFieldNode)) {
                return false;
            }
        }
        return true;
    }

    private static boolean needsImplicitIteration(Node step) {
        // For Phase 1, we don't do implicit iteration for standalone paths.
        // Implicit iteration is handled in function calls via emitIteratingArg().
        return false;
    }

    /**
     * Emit a function argument that should produce an array for collection functions.
     * For multi-step paths, generates the auto-mapping collection WITHOUT singleton unwrap.
     * JSONata: $sum(orders.price) → [.orders | (.price? // empty | ...)] | add
     */
    private static void emitIteratingArg(Node arg, StringBuilder sb) {
        if (arg instanceof PathNode p && p.steps().size() >= 2 && isSimpleFieldPath(p.steps())) {
            // Emit the auto-mapping collection without singleton unwrap,
            // preserving boolean false and flattening nested arrays.
            sb.append('[');
            for (int i = 0; i < p.steps().size(); i++) {
                if (i > 0) sb.append(" | ");
                sb.append("(if type == \"array\" then flatten[] else . end | .");
                emitFieldName(p.steps().get(i), sb);
                sb.append("? | select(. != null))");
            }
            sb.append(" | if type == \"array\" then flatten[] else . end]");
        } else {
            emit(arg, sb, false);
        }
    }

    private static void emitFieldName(Node step, StringBuilder sb) {
        if (step instanceof FieldNode f) {
            if (needsQuoting(f.name())) {
                sb.append('"').append(escapeJqString(f.name())).append('"');
            } else {
                sb.append(f.name());
            }
        } else if (step instanceof QuotedFieldNode f) {
            sb.append('"').append(escapeJqString(f.name())).append('"');
        }
    }

    private static void emitPredicate(Node pred, StringBuilder sb) {
        // Standard emit() handles $, field access, nested paths, 'in', '&',
        // comparisons, boolean ops, and function calls consistently.
        emit(pred, sb, false);
    }

    private static void emitBinary(BinaryNode bin, StringBuilder sb) {
        if ("~>".equals(bin.op())) {
            // Chain operator: A ~> $fn(b, c) → $fn(A, b, c); A ~> $fn → $fn(A)
            if (bin.right() instanceof FunctionCallNode fn) {
                var newArgs = new ArrayList<Node>(fn.args().size() + 1);
                newArgs.add(bin.left());
                newArgs.addAll(fn.args());
                emitFunctionCall(new FunctionCallNode(fn.name(), newArgs), sb);
                return;
            }
            if (bin.right() instanceof VariableNode v && !"$".equals(v.name())) {
                emitFunctionCall(new FunctionCallNode(v.name(), List.of(bin.left())), sb);
                return;
            }
            if (bin.right() instanceof LambdaNode lambda && lambda.params().size() == 1) {
                sb.append("((");
                emit(bin.left(), sb, false);
                sb.append(") as ").append(lambda.params().get(0)).append(" | ");
                emit(lambda.body(), sb, false);
                sb.append(')');
                return;
            }
            sb.append('(');
            emit(bin.left(), sb, false);
            sb.append(" | ");
            emit(bin.right(), sb, false);
            sb.append(')');
            return;
        }
        if ("&".equals(bin.op())) {
            // String concatenation: undefined/null maps to "" in JSONata
            sb.append("(((");
            emit(bin.left(), sb, false);
            sb.append(") | if . == null then \"\" else tostring end) + ((");
            emit(bin.right(), sb, false);
            sb.append(") | if . == null then \"\" else tostring end))");
        } else if ("in".equals(bin.op())) {
            // a in b → (b | index(a)) != null (evaluate both in outer scope)
            sb.append("((");
            emit(bin.left(), sb, false);
            sb.append(") as $__needle | (");
            emit(bin.right(), sb, false);
            sb.append(") | if type == \"array\" then (index($__needle) != null) else (. == $__needle) end)");
        } else {
            sb.append('(');
            emit(bin.left(), sb, false);
            sb.append(' ');
            sb.append(translateComparisonOp(bin.op()));
            sb.append(' ');
            emit(bin.right(), sb, false);
            sb.append(')');
        }
    }

    private static void emitFunctionCall(FunctionCallNode fn, StringBuilder sb) {
        String name = fn.name();
        List<Node> args = fn.args();

        // Handle $sort with 2 args (comparator function) before builtin check
        if ("$sort".equals(name) && args.size() == 2 && args.get(1) instanceof LambdaNode lambda) {
            SortBySpec spec = detectSortBySpec(lambda);
            if (spec != null) {
                sb.append("(");
                emitIteratingArg(args.get(0), sb);
                sb.append(" | if . == null then null elif type != \"array\" then [.] else . end | sort_by(");
                emit(spec.keyExpr(), sb, false);
                sb.append(")");
                if (spec.descending()) {
                    sb.append(" | reverse");
                }
                sb.append(")");
            } else {
                throw new JsonataException("$sort comparator must compare the same key expression on both parameters (e.g., function($a,$b) { $a.field > $b.field })");
            }
            return;
        }

        // Check built-in single-arg pipe functions
        String jqBuiltin = BUILTIN_FUNCTIONS.get(name);
        if (jqBuiltin != null && args.size() <= 1) {
            if (args.isEmpty()) {
                // No arg — apply to current input with null guard
                sb.append("if . == null then null else ").append(jqBuiltin).append(" end");
            } else {
                // Single arg — pipe arg to builtin with null guard
                if (isCollectionFunction(name)) {
                    sb.append("(");
                    emitIteratingArg(args.get(0), sb);
                    sb.append(" | if . == null then null elif type != \"array\" then [.] else . end | if . == null then null else ");
                    sb.append(jqBuiltin).append(" end)");
                } else {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | if . == null then null else ").append(jqBuiltin).append(" end)");
                }
            }
            return;
        }

        // Special multi-arg functions
        switch (name) {
            case "$average" -> {
                if (args.size() == 1) {
                    sb.append("(");
                    emitIteratingArg(args.get(0), sb);
                    sb.append(" | if . == null then null elif type != \"array\" then . elif length == 0 then null else (add / length) end)");
                } else {
                    throw new JsonataException("$average requires exactly 1 argument");
                }
            }
            case "$type" -> {
                if (args.isEmpty()) {
                    sb.append("type");
                } else if (args.size() == 1) {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | type)");
                } else {
                    throw new JsonataException("$type requires 0 or 1 arguments");
                }
            }
            case "$boolean" -> {
                if (args.isEmpty()) {
                    sb.append('(').append(JSONATA_BOOLEAN_DEF).append(" _jb)");
                } else if (args.size() == 1) {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | ").append(JSONATA_BOOLEAN_DEF).append(" _jb)");
                } else {
                    throw new JsonataException("$boolean requires 0 or 1 arguments");
                }
            }
            case "$not" -> {
                if (args.isEmpty()) {
                    sb.append('(').append(JSONATA_BOOLEAN_DEF).append(" _jb | not)");
                } else if (args.size() == 1) {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | ").append(JSONATA_BOOLEAN_DEF).append(" _jb | not)");
                } else {
                    throw new JsonataException("$not requires 0 or 1 arguments");
                }
            }
            case "$keys" -> {
                String keysBody = "if type == \"object\" then (keys_unsorted | if length == 0 then null elif length == 1 then .[0] else . end)"
                        + " elif type == \"array\" then (reduce (flatten[] | select(type == \"object\") | keys_unsorted[]) as $k ([]; if index($k) == null then . + [$k] else . end) | if length == 0 then null elif length == 1 then .[0] else . end)"
                        + " else null end";
                if (args.isEmpty()) {
                    sb.append('(').append(keysBody).append(')');
                } else if (args.size() == 1) {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | ").append(keysBody).append(')');
                } else {
                    throw new JsonataException("$keys requires 0 or 1 arguments");
                }
            }
            case "$contains" -> {
                if (args.size() == 2) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__s | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__p | if $__s == null then null elif ($__s | type) != \"string\" then false else ($__s | contains($__p)) end)");
                } else {
                    throw new JsonataException("$contains requires exactly 2 arguments");
                }
            }
            case "$split" -> {
                if (args.size() == 2) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__s | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__sep | if $__s == null or ($__s | type) != \"string\" then null else ($__s | split($__sep)) end)");
                } else if (args.size() == 3) {
                    // $split(str, sep, limit) — floor limit to match JSONata truncation
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__s | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__sep | (");
                    emit(args.get(2), sb, false);
                    sb.append(") as $__lim | if $__s == null or ($__s | type) != \"string\" then null elif $__lim <= 0 then [] else ($__s | split($__sep)[:($__lim | floor)]) end)");
                } else {
                    throw new JsonataException("$split requires 2 or 3 arguments");
                }
            }
            case "$join" -> {
                if (args.size() == 1) {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | if . == null then null elif type == \"string\" then . elif type == \"array\" then join(\"\") else null end)");
                } else if (args.size() == 2) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__a | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__sep | if $__a == null then null elif ($__a | type) == \"string\" then $__a elif ($__a | type) == \"array\" then ($__a | join($__sep // \"\")) else null end)");
                } else {
                    throw new JsonataException("$join requires 1 or 2 arguments");
                }
            }
            case "$substring" -> {
                // JSONata $substring uses JavaScript substr semantics with floored start/length:
                // - null input → null
                // - negative start counts from end, clamped to 0
                // - length is max chars to return (not end position); <= 0 → ""
                if (args.size() == 2) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__s | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__rawi | if $__s == null then null else ($__rawi | floor) as $__i | $__s[(if $__i < 0 then ([($__s | length) + $__i, 0] | max) else $__i end):] end)");
                } else if (args.size() == 3) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__s | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__rawi | (");
                    emit(args.get(2), sb, false);
                    sb.append(") as $__rawl | if $__s == null then null else ($__rawi | floor) as $__i | ($__rawl | floor) as $__l | (if $__i < 0 then ([($__s | length) + $__i, 0] | max) else $__i end) as $__start | if $__l <= 0 then \"\" else $__s[$__start:($__start + $__l)] end end)");
                } else {
                    throw new JsonataException("$substring requires 2 or 3 arguments");
                }
            }
            case "$append" -> {
                if (args.size() == 2) {
                    // Skip null args, return the other; wrap non-array for concatenation
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__a | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__b | if $__a == null and $__b == null then null elif $__a == null then $__b elif $__b == null then $__a else (($__a | if type != \"array\" then [.] else . end) + ($__b | if type != \"array\" then [.] else . end)) end)");
                } else {
                    throw new JsonataException("$append requires exactly 2 arguments");
                }
            }
            case "$merge" -> {
                if (args.size() == 1) {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | if . == null then null elif type == \"object\" then . elif type == \"array\" then add else null end)");
                } else {
                    throw new JsonataException("$merge requires exactly 1 argument (array of objects)");
                }
            }
            case "$count" -> {
                if (args.size() == 1) {
                    sb.append("(");
                    emitIteratingArg(args.get(0), sb);
                    sb.append(" | if . == null then 0 elif type != \"array\" then 1 else length end)");
                } else if (args.isEmpty()) {
                    sb.append("(if . == null then 0 elif type != \"array\" then 1 else length end)");
                } else {
                    throw new JsonataException("$count requires 0 or 1 arguments");
                }
            }
            case "$string" -> {
                if (args.isEmpty()) {
                    sb.append("tostring");
                } else if (args.size() == 1) {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | tostring)");
                } else if (args.size() == 2) {
                    // $string(value, prettify) — ignore prettify flag, just stringify
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | tostring)");
                } else {
                    throw new JsonataException("$string requires 0-2 arguments");
                }
            }
            case "$number" -> {
                if (args.size() == 1) {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | if type == \"number\" then . elif type == \"boolean\" then if . then 1 else 0 end elif type == \"string\" then tonumber elif . == null then null else null end)");
                } else {
                    throw new JsonataException("$number requires exactly 1 argument");
                }
            }
            case "$exists" -> {
                if (args.size() == 1) {
                    Node arg = args.get(0);
                    if (arg instanceof NullNode || arg instanceof BooleanNode
                            || arg instanceof NumberNode || arg instanceof StringNode
                            || arg instanceof ArrayNode || arg instanceof ObjectNode) {
                        // Literal value always exists
                        sb.append("true");
                    } else if (arg instanceof FieldNode || arg instanceof QuotedFieldNode) {
                        String key = arg instanceof FieldNode f ? f.name() : ((QuotedFieldNode) arg).name();
                        String esc = escapeJqString(key);
                        sb.append("(if type == \"object\" then has(\"").append(esc)
                          .append("\") elif type == \"array\" then ([flatten[] | select(type == \"object\" and has(\"")
                          .append(esc).append("\"))] | length > 0) else false end)");
                    } else if (arg instanceof PathNode p && p.steps().size() >= 2 && isSimpleFieldPath(p.steps())) {
                        // Walk parent steps with array unwrapping, then check has(lastKey) with object guard
                        // so explicit JSON null counts as existing and non-objects never throw.
                        Node last = p.steps().get(p.steps().size() - 1);
                        String lastKey = last instanceof FieldNode f ? f.name() : ((QuotedFieldNode) last).name();
                        sb.append("([");
                        for (int i = 0; i < p.steps().size() - 1; i++) {
                            if (i > 0) sb.append(" | ");
                            sb.append("(if type == \"array\" then flatten[] else . end | .");
                            emitFieldName(p.steps().get(i), sb);
                            sb.append("? | select(. != null))");
                        }
                        sb.append(" | if type == \"array\" then flatten[] else . end | select(type == \"object\" and has(\"")
                          .append(escapeJqString(lastKey)).append("\"))] | length > 0)");
                    } else {
                        // General case: evaluate and check not null
                        sb.append("((");
                        emit(arg, sb, false);
                        sb.append(") != null)");
                    }
                } else {
                    throw new JsonataException("$exists requires exactly 1 argument");
                }
            }
            case "$abs" -> {
                if (args.size() == 1) {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | if . == null then null else fabs end)");
                } else {
                    throw new JsonataException("$abs requires exactly 1 argument");
                }
            }
            case "$floor" -> {
                if (args.size() == 1) {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | if . == null then null else floor end)");
                } else {
                    throw new JsonataException("$floor requires exactly 1 argument");
                }
            }
            case "$ceil" -> {
                if (args.size() == 1) {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | if . == null then null else ceil end)");
                } else {
                    throw new JsonataException("$ceil requires exactly 1 argument");
                }
            }
            case "$round" -> {
                // JSONata uses banker's rounding (half-to-even), normalizing -0 to 0
                if (args.size() == 1) {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | if . == null then null else ").append(BANKERS_ROUND).append(" end)");
                } else if (args.size() == 2) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__n | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__p | if $__n == null then null else (($__n * pow(10; $__p) | ");
                    sb.append(BANKERS_ROUND);
                    sb.append(") / pow(10; $__p) | if . == 0 then 0 else . end) end)");
                } else {
                    throw new JsonataException("$round requires 1 or 2 arguments");
                }
            }
            case "$substringBefore" -> {
                if (args.size() == 2) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__s | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__c | if $__s == null then null elif $__c == \"\" then \"\" elif ($__s | contains($__c)) then ($__s | split($__c) | .[0]) else $__s end)");
                } else {
                    throw new JsonataException("$substringBefore requires exactly 2 arguments");
                }
            }
            case "$substringAfter" -> {
                if (args.size() == 2) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__s | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__c | if $__s == null then null elif $__c == \"\" then $__s elif ($__s | contains($__c)) then ($__s | split($__c) | .[1:] | join($__c)) else $__s end)");
                } else {
                    throw new JsonataException("$substringAfter requires exactly 2 arguments");
                }
            }
            case "$power" -> {
                if (args.size() == 2) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__b | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__e | if $__b == null or $__e == null then null else pow($__b; $__e) end)");
                } else {
                    throw new JsonataException("$power requires exactly 2 arguments");
                }
            }
            case "$sqrt" -> {
                if (args.size() == 1) {
                    sb.append('(');
                    emit(args.get(0), sb, false);
                    sb.append(" | if . == null then null else sqrt end)");
                } else {
                    throw new JsonataException("$sqrt requires exactly 1 argument");
                }
            }
            case "$map" -> {
                if (args.size() == 2 && args.get(1) instanceof LambdaNode lambda) {
                    // Bind lambda parameters ($v, $i, $a) via jq 'as' so any JSONata
                    // expression works inside the lambda body without AST rewriting.
                    sb.append("((");
                    emitIteratingArg(args.get(0), sb);
                    sb.append(") as $__arr | if $__arr == null then null else ($__arr | if type != \"array\" then [.] else . end) as $__list | [range(0; $__list | length) as $__idx");
                    emitLambdaParamBindings(lambda.params(), "$__list[$__idx]", "$__idx", "$__list", sb);
                    sb.append(" | ");
                    emit(lambda.body(), sb, false);
                    sb.append("] end)");
                } else if (args.size() == 2 && args.get(1) instanceof VariableNode fnRef && !"$".equals(fnRef.name())) {
                    // Builtin function reference: $map(arr, $uppercase)
                    sb.append("((");
                    emitIteratingArg(args.get(0), sb);
                    sb.append(") as $__arr | if $__arr == null then null else ($__arr | if type != \"array\" then [.] else . end) as $__list | [$__list[] as $__v | ");
                    emitFunctionCall(new FunctionCallNode(fnRef.name(), List.of(new VariableNode("$__v"))), sb);
                    sb.append("] end)");
                } else {
                    throw new JsonataException("$map requires an array and a function argument");
                }
            }
            case "$filter" -> {
                if (args.size() == 2 && args.get(1) instanceof LambdaNode lambda) {
                    // Null-safe, coerces non-array to [x], binds ($v, $i, $a), applies JSONata truthiness,
                    // and singleton-unwraps single matches / returns null for no matches.
                    sb.append("((");
                    emitIteratingArg(args.get(0), sb);
                    sb.append(") as $__arr | if $__arr == null then null else ").append(JSONATA_BOOLEAN_DEF)
                      .append(" ($__arr | if type != \"array\" then [.] else . end) as $__list | [range(0; $__list | length) as $__idx | ($__list[$__idx]) as $__val");
                    emitLambdaParamBindings(lambda.params(), "$__val", "$__idx", "$__list", sb);
                    sb.append(" | select((");
                    emit(lambda.body(), sb, false);
                    sb.append(") | _jb) | $__val] | if length == 0 then null elif length == 1 then .[0] else . end end)");
                } else if (args.size() == 2 && args.get(1) instanceof VariableNode fnRef && !"$".equals(fnRef.name())) {
                    sb.append("((");
                    emitIteratingArg(args.get(0), sb);
                    sb.append(") as $__arr | if $__arr == null then null else ").append(JSONATA_BOOLEAN_DEF)
                      .append(" ($__arr | if type != \"array\" then [.] else . end) as $__list | [$__list[] as $__val | select((");
                    emitFunctionCall(new FunctionCallNode(fnRef.name(), List.of(new VariableNode("$__val"))), sb);
                    sb.append(") | _jb) | $__val] | if length == 0 then null elif length == 1 then .[0] else . end end)");
                } else {
                    throw new JsonataException("$filter requires an array and a function argument");
                }
            }
            case "$reduce" -> {
                if ((args.size() == 2 || args.size() == 3) && args.get(1) instanceof LambdaNode lambda) {
                    // $reduce(array, function($acc, $v [, $i [, $a]]) { body } [, init])
                    if (lambda.params().size() < 2) {
                        throw new JsonataException("$reduce function must have at least 2 parameters");
                    }
                    String accParam = lambda.params().get(0);
                    List<String> elemParams = lambda.params().subList(1, lambda.params().size());
                    if (args.size() == 3) {
                        sb.append("((");
                        emitIteratingArg(args.get(0), sb);
                        sb.append(") as $__arr | (");
                        emit(args.get(2), sb, false);
                        sb.append(") as $__init | if $__arr == null then $__init else ($__arr | if type != \"array\" then [.] else . end) as $__list | reduce range(0; $__list | length) as $__idx ($__init; . as ")
                          .append(accParam);
                        emitLambdaParamBindings(elemParams, "$__list[$__idx]", "$__idx", "$__list", sb);
                        sb.append(" | ");
                        emit(lambda.body(), sb, false);
                        sb.append(") end)");
                    } else {
                        sb.append("((");
                        emitIteratingArg(args.get(0), sb);
                        sb.append(") as $__arr | if $__arr == null then null else ($__arr | if type != \"array\" then [.] else . end) as $__list | if ($__list | length) == 0 then null elif ($__list | length) == 1 then $__list[0] else reduce range(1; $__list | length) as $__idx ($__list[0]; . as ")
                          .append(accParam);
                        emitLambdaParamBindings(elemParams, "$__list[$__idx]", "$__idx", "$__list", sb);
                        sb.append(" | ");
                        emit(lambda.body(), sb, false);
                        sb.append(") end end)");
                    }
                } else {
                    throw new JsonataException("$reduce requires array, function, and optional initial value");
                }
            }
            case "$pad" -> {
                // $pad(str, width [, char]): null-safe, empty char defaults to " ",
                // multi-char pad strings are truncated to exact target width.
                if (args.size() >= 2 && args.size() <= 3) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__s | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__w | ");
                    if (args.size() == 3) {
                        sb.append("(");
                        emit(args.get(2), sb, false);
                        sb.append(") as $__rawc | ");
                    } else {
                        sb.append("\" \" as $__rawc | ");
                    }
                    sb.append("if $__s == null then null else (if $__rawc == null or $__rawc == \"\" then \" \" else $__rawc end) as $__c | (($__w | fabs | floor) - ($__s | length)) as $__need | if $__need <= 0 then $__s else (($__c * (($__need / ($__c | length)) | ceil))[:$__need]) as $__pad | if $__w > 0 then ($__s + $__pad) else ($__pad + $__s) end end end)");
                } else {
                    throw new JsonataException("$pad requires 2 or 3 arguments");
                }
            }
            case "$replace" -> {
                // $replace(str, pattern, replacement [, limit]): literal string replace
                // (not regex gsub), evaluates all args in outer scope, respects limit.
                if (args.size() == 3) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__s | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__p | (");
                    emit(args.get(2), sb, false);
                    sb.append(") as $__r | if $__s == null or ($__s | type) != \"string\" then null elif $__p == \"\" then error(\"Second argument of $replace cannot be empty string\") else ($__s | split($__p) | join($__r)) end)");
                } else if (args.size() == 4) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__s | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__p | (");
                    emit(args.get(2), sb, false);
                    sb.append(") as $__r | (");
                    emit(args.get(3), sb, false);
                    sb.append(") as $__lim | if $__s == null or ($__s | type) != \"string\" then null elif $__p == \"\" then error(\"Second argument of $replace cannot be empty string\") else ($__s | split($__p)) as $__parts | ($__lim | floor) as $__k | if $__k <= 0 or ($__parts | length) <= 1 then $__s elif $__k >= (($__parts | length) - 1) then ($__parts | join($__r)) else (($__parts[:($__k + 1)] | join($__r)) + $__p + ($__parts[($__k + 1):] | join($__p))) end end)");
                } else {
                    throw new JsonataException("$replace requires 3 or 4 arguments");
                }
            }
            case "$spread" -> {
                if (args.size() == 1) {
                    sb.append("(");
                    emit(args.get(0), sb, false);
                    sb.append(" | if . == null then null elif type == \"object\" then [to_entries[] | {(.key): .value}] elif type == \"array\" then [.[] | if type == \"object\" then to_entries[] | {(.key): .value} else . end] else [.] end)");
                } else {
                    throw new JsonataException("$spread requires exactly 1 argument");
                }
            }
            case "$formatBase" -> {
                // $formatBase(number [, radix]): null-safe, banker's-rounds number,
                // truncates radix (2..36), handles negative numbers without looping.
                if (args.size() == 1 || args.size() == 2) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__rawn | ");
                    if (args.size() == 2) {
                        sb.append("(");
                        emit(args.get(1), sb, false);
                        sb.append(") as $__rawr | ");
                    } else {
                        sb.append("10 as $__rawr | ");
                    }
                    sb.append("if $__rawn == null then null else ($__rawn | ").append(BANKERS_ROUND).append(") as $__n | ($__rawr | floor) as $__r | if $__r < 2 or $__r > 36 then error(\"Radix must be between 2 and 36\") elif $__n == 0 then \"0\" else (if $__n < 0 then \"-\" else \"\" end) as $__sign | ({n: ($__n | fabs), s: \"\"} | until(.n == 0; ((.n % $__r) | floor) as $d | {n: ((.n / $__r) | floor), s: (\"0123456789abcdefghijklmnopqrstuvwxyz\"[$d:($d + 1)] + .s)}) | $__sign + .s) end end)");
                } else {
                    throw new JsonataException("$formatBase requires 1 or 2 arguments");
                }
            }
            case "$lookup" -> {
                if (args.size() == 2) {
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__o | (");
                    emit(args.get(1), sb, false);
                    sb.append(") as $__k | if $__o == null then null elif ($__o | type) == \"object\" then $__o[$__k] elif ($__o | type) == \"array\" then ([$__o | flatten[] | select(type == \"object\") | .[$__k] | select(. != null)] | if length == 0 then null elif length == 1 then .[0] else . end) else null end)");
                } else {
                    throw new JsonataException("$lookup requires exactly 2 arguments");
                }
            }
            case "$each" -> {
                if (args.size() == 2 && args.get(1) instanceof LambdaNode lambda) {
                    // $each(obj, function($v [, $k]) { body })
                    sb.append("((");
                    emit(args.get(0), sb, false);
                    sb.append(") as $__o | if $__o == null or ($__o | type) != \"object\" then null else [$__o | to_entries[]");
                    if (!lambda.params().isEmpty()) {
                        sb.append(" | .value as ").append(lambda.params().get(0));
                    }
                    if (lambda.params().size() >= 2) {
                        sb.append(" | .key as ").append(lambda.params().get(1));
                    }
                    sb.append(" | ");
                    emit(lambda.body(), sb, false);
                    sb.append("] | if length == 0 then null elif length == 1 then .[0] else . end end)");
                } else {
                    throw new JsonataException("$each requires an object and a function argument");
                }
            }
            default -> throw new JsonataException("Unsupported JSONata function: " + name);
        }
    }

    /** Emit jq `| <expr> as $p` bindings for up to 3 HOF lambda parameters (value, index, array). */
    private static void emitLambdaParamBindings(List<String> params, String valExpr,
                                                String idxExpr, String arrExpr, StringBuilder sb) {
        if (!params.isEmpty()) {
            sb.append(" | (").append(valExpr).append(") as ").append(params.get(0));
        }
        if (params.size() >= 2) {
            sb.append(" | (").append(idxExpr).append(") as ").append(params.get(1));
        }
        if (params.size() >= 3) {
            sb.append(" | (").append(arrExpr).append(") as ").append(params.get(2));
        }
    }

    private record SortBySpec(Node keyExpr, boolean descending) {}

    /**
     * Detect if a $sort comparator lambda compares the same key expression on
     * both parameters, e.g. {@code function($a, $b) { $a.Price > $b.Price }}
     * (ascending), {@code $a.Price < $b.Price} (descending), or
     * {@code $a.(Price * Quantity) > $b.(Price * Quantity)}.
     */
    private static SortBySpec detectSortBySpec(LambdaNode lambda) {
        if (lambda.params().size() != 2) return null;
        if (!(lambda.body() instanceof BinaryNode bin)) return null;
        boolean isGt = ">".equals(bin.op());
        boolean isLt = "<".equals(bin.op());
        if (!isGt && !isLt) return null;

        String pA = lambda.params().get(0);
        String pB = lambda.params().get(1);

        Node leftA = extractSortKey(bin.left(), pA);
        Node rightB = extractSortKey(bin.right(), pB);
        if (leftA != null && leftA.equals(rightB)) {
            return new SortBySpec(leftA, isLt);
        }

        Node leftB = extractSortKey(bin.left(), pB);
        Node rightA = extractSortKey(bin.right(), pA);
        if (leftB != null && leftB.equals(rightA)) {
            return new SortBySpec(leftB, isGt);
        }
        return null;
    }

    private static Node extractSortKey(Node side, String param) {
        if (side instanceof VariableNode v && v.name().equals(param)) {
            return new VariableNode("$");
        }
        if (side instanceof PathNode p && p.steps().size() == 2
                && p.steps().get(0) instanceof VariableNode v && v.name().equals(param)) {
            Node step = p.steps().get(1);
            if (step instanceof FieldNode || step instanceof QuotedFieldNode) {
                return step;
            }
            if (step instanceof MapNode m) {
                return m.expr();
            }
        }
        return null;
    }

    private static boolean isCollectionFunction(String name) {
        return "$sum".equals(name) || "$max".equals(name) || "$min".equals(name)
                || "$count".equals(name) || "$sort".equals(name)
                || "$reverse".equals(name) || "$distinct".equals(name);
    }

    private static String translateComparisonOp(String op) {
        return switch (op) {
            case "=" -> "==";
            case "!=" -> "!=";
            default -> op; // <, >, <=, >=, and, or — same in jq
        };
    }

    private static boolean needsQuoting(String name) {
        if (name.isEmpty()) return true;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (i == 0) {
                if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_')) return true;
            } else {
                if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9') || c == '_')) return true;
            }
        }
        // Check for jq keywords
        return switch (name) {
            case "and", "or", "not", "if", "then", "else", "end",
                 "as", "def", "reduce", "foreach", "try", "catch",
                 "import", "include", "label", "break", "null",
                 "true", "false" -> true;
            default -> false;
        };
    }

    private static String escapeJqString(String s) {
        var sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }
}

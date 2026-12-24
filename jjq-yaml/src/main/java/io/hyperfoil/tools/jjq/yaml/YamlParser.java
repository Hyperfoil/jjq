package io.hyperfoil.tools.jjq.yaml;

import io.hyperfoil.tools.jjq.value.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Native YAML parser: {@code byte[]} straight to {@link JqValue}, no intermediate
 * node tree (unlike SnakeYAML's scan → parse → compose pipeline).
 *
 * <p>Covers: block mappings/sequences (with lenient same-map joining of deeper
 * keys), plain and quoted scalars (with folding), flow collections (including
 * multi-line), literal/folded block scalars, anchors/aliases (incl. {@code <<}
 * merges), tags, comments, multi-document streams. Directives are skipped;
 * explicit {@code ?} keys and complex (flow) mapping keys are rejected.</p>
 *
 * <p>Zero-copy techniques borrowed from the JSON byte parser: field-name
 * interning through the shared {@link JqValues#internFieldName} table
 * (enables reference-equality lookup in {@link JqObject#get}), direct digit
 * accumulation for numbers, no per-token position objects. String values are
 * materialized (deferred decoding is a measured follow-up).</p>
 */
final class YamlParser {

    private final byte[] d;
    private final int end;
    private final int inputLength;
    private final YamlOptions options;
    private int pos;
    private int line = 1;
    private Map<String, JqValue> anchors;
    /** Current collection nesting depth (reset per document). */
    private int depth;
    /** parseBlockNode recursion depth (guards non-collection tag/anchor cycles). */
    private int blockNodeDepth;
    /** Collection nodes materialized through aliases in the current document. */
    private long aliasExpansionUsed;
    /** Total expanded entries (collections + scalars) materialized through collection aliases. */
    private long aliasEntryExpansionUsed;
    /** Memoized per-collection expanded-node costs for alias budgeting (lazy). */
    private IdentityHashMap<JqValue, Long> aliasCostCache;
    /** Memoized per-collection total-entry costs (collections + scalars) for wide-anchor DoS defense. */
    private IdentityHashMap<JqValue, Long> aliasEntryCostCache;
    /** `%TAG` handles defined by the current document's directives (lazy). */
    private Map<String, String> tagHandles;
    /** Custom constructors for explicitly tagged nodes (issue #165). */
    private final YamlTagConstructors constructors;
    /** A `%YAML` directive was seen in this stream (duplicates are errors). */
    private boolean seenYamlDirective;
    /** Whether the last parsed document ended with an explicit `...`. */
    private boolean lastDocEnded;
    /**
     * Depth-indexed schema cache (per document): keys of the last completed
     * mapping at each nesting depth. Consecutive mappings at the same depth
     * (even with alternating nested child schemas like item/labels or
     * tool/params) speculatively match key bytes directly against the cached
     * key array and share it with zero Builder/String[] allocation.
     */
    private static final int SCHEMA_CACHE_DEPTHS = 16;
    private static final int SCHEMA_MAX_KEYS = 32;
    private String[][] prevKeysByDepth;
    /**
     * Second-sighting admission for key interning: hashes of plain keys seen
     * once in this stream. Lazily allocated on first intern-table miss, sized
     * proportionally to input length, and grown on probe-window overflow up to
     * {@link #SEEN_MAX_CAPACITY} so wide unique-key maps stay eviction-free and
     * can skip builder hash-index construction.
     */
    private int[] seenKeyHashes;
    private int seenMask;
    private boolean seenKeyEvicted;
    private boolean lastKeyWasFresh;
    /** Scratch out-param for {@link JqValues#probeFieldName} hash reuse (no per-key alloc). */
    private final int[] probeHash = new int[1];
    /** Scratch outputs of {@link #scanPlainLine(int)} (copied to locals before recursion). */
    private int scanColon;
    private int scanCe;
    private int scanLe;
    private static final int SEEN_MAX_CAPACITY = 131072;
    private static final int SEEN_PROBES = 8;
    private static final double[] POW10 = {
        1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7,
        1e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14, 1e15
    };
    /**
     * An anchor from an `&x` + nested-block value is waiting for its node.
     * Another anchor on that same root node is a duplicate (suite 4JVG:
     * `&node2` + `&v2 val2`); anchors on deeper nodes are independent.
     * Set only by the anchor-empty branch; cleared on collection dispatch.
     */
    private boolean outerValueAnchorPending;

    private YamlParser(byte[] data, int offset, int length, YamlOptions options) {
        this(data, offset, length, options, YamlTagConstructors.EMPTY);
    }

    private YamlParser(byte[] data, int offset, int length, YamlOptions options,
            YamlTagConstructors constructors) {
        int start = offset;
        int end = offset + length;
        if (end - start >= 3
                && data[start] == (byte) 0xEF && data[start + 1] == (byte) 0xBB && data[start + 2] == (byte) 0xBF) {
            start += 3;
        }
        this.d = data;
        this.pos = start;
        this.end = end;
        this.inputLength = end - start;
        this.options = options != null ? options : YamlOptions.LENIENT;
        this.constructors = constructors != null ? constructors : YamlTagConstructors.EMPTY;
    }

    /** Parse a single document (first of a stream). Empty input yields {@link JqNull#NULL}. */
    static JqValue parse(byte[] data, int offset, int length, YamlOptions options) {
        return parse(data, offset, length, options, YamlTagConstructors.EMPTY);
    }

    /** Parse a single document with custom tag constructors (issue #165). */
    static JqValue parse(byte[] data, int offset, int length, YamlOptions options,
            YamlTagConstructors constructors) {
        YamlParser p = new YamlParser(data, offset, length, options, constructors);
        JqValue doc = p.parseDocument(true);
        if (doc != null && !p.lastDocEnded && p.skipBlankAndComments()) {
            int c = p.d[p.pos];
            if (c != '%' && !p.matchMarker("---") && !p.isDocEndAtLineStart()) {
                throw new YamlParseException("content after document without document marker", p.line);
            }
        }
        return doc == null ? JqNull.NULL : doc;
    }

    /** Parse all documents of a {@code ---}-separated stream. */
    static List<JqValue> parseAll(byte[] data, int offset, int length, YamlOptions options) {
        return parseAll(data, offset, length, options, YamlTagConstructors.EMPTY);
    }

    /** Parse all documents of a stream with custom tag constructors (issue #165). */
    static List<JqValue> parseAll(byte[] data, int offset, int length, YamlOptions options,
            YamlTagConstructors constructors) {
        YamlParser p = new YamlParser(data, offset, length, options, constructors);
        var docs = new ArrayList<JqValue>();
        boolean anyDoc = false;
        for (;;) {
            p.anchors = null;
            p.tagHandles = null;
            if (p.prevKeysByDepth != null) Arrays.fill(p.prevKeysByDepth, null);
            if (anyDoc) {
                p.skipTrailingEndMarkers();
            }
            JqValue doc = p.parseDocument(!anyDoc);
            if (doc == null) break;
            anyDoc = true;
            docs.add(doc);
            // An explicit `...` ends the directive scope (suite W4TN parity);
            // without it a repeated %YAML is a duplicate (suite SF5V).
            if (p.lastDocEnded) {
                p.seenYamlDirective = false;
            }
            // Content after a complete document needs a `---` marker to start
            // a new one (suite BS4K/KS4U parity; SnakeYAML agrees) — unless the
            // previous document ended with `...` (suite 7Z25 parity).
            // Directives are exempt here: their own placement rule reports them.
            if (!p.lastDocEnded && p.skipBlankAndComments()) {
                int c = p.d[p.pos];
                if (c != '%' && !p.matchMarker("---") && !p.isDocEndAtLineStart()) {
                    throw new YamlParseException("content after document without document marker",
                            p.line);
                }
            }
        }
        return docs;
    }

    /** Increment collection nesting depth, failing with JqYamlException when over the limit. */
    private void enterDepth() {
        int max = options.maxDepth();
        if (++depth > max) {
            depth--;
            throw JqYamlException.depthLimit(max, line);
        }
    }

    private void exitDepth() {
        depth--;
    }

    /**
     * Resolve an alias and charge its expanded collection-node cost against
     * the document's alias budget. Returns null for an unknown anchor.
     * Scalar aliases are free (only collection expansion is unbounded work).
     */
    private void putAnchor(String name, JqValue value) {
        if (anchors == null) anchors = new HashMap<>();
        anchors.put(name, value);
    }

    private JqValue getAnchor(String name) {
        return anchors == null ? null : anchors.get(name);
    }

    private void putTagHandle(String handle, String uri) {
        if (tagHandles == null) tagHandles = new HashMap<>();
        tagHandles.put(handle, uri);
    }

    private boolean hasTagHandle(String handle) {
        return tagHandles != null && tagHandles.containsKey(handle);
    }

    private JqValue aliasedValue(String name, int line) {
        JqValue aliased = getAnchor(name);
        if (aliased == null) return null;
        if (aliased.isArray() || aliased.isObject()) {
            int limit = options.maxAliasExpansion();
            long cost = aliasCollectionCost(aliased);
            if (cost > limit - aliasExpansionUsed) {
                throw JqYamlException.aliasLimit(limit, line);
            }
            long entryLimit = Math.max(10_000L, (long) limit * 1_000L);
            long entryCost = aliasEntryCost(aliased, entryLimit);
            if (entryCost > entryLimit - aliasEntryExpansionUsed) {
                throw JqYamlException.aliasLimit(limit, line);
            }
            aliasExpansionUsed += cost;
            aliasEntryExpansionUsed += entryCost;
        }
        return aliased;
    }

    /**
     * Total expanded entries (collections + direct scalar elements/values) in
     * the subtree rooted at {@code root}, capped at {@code entryLimit + 1}.
     * Prevents wide scalar-only anchors (e.g. 10,000 scalars aliased 50 times)
     * from amplifying memory/CPU while staying under the collection-node budget.
     */
    private long aliasEntryCost(JqValue root, long entryLimit) {
        IdentityHashMap<JqValue, Long> cache = aliasEntryCostCache;
        if (cache == null) {
            cache = new IdentityHashMap<>();
            aliasEntryCostCache = cache;
        }
        Long cached = cache.get(root);
        if (cached != null) return cached;
        long cap = entryLimit + 1;
        ArrayDeque<AliasCostFrame> stack = new ArrayDeque<>();
        stack.push(new AliasCostFrame(root));
        long result = 0;
        while (!stack.isEmpty()) {
            AliasCostFrame frame = stack.peek();
            if (!frame.started) {
                Long known = cache.get(frame.value);
                if (known != null) {
                    stack.pop();
                    if (stack.isEmpty()) result = known;
                    else stack.peek().add(known, cap);
                    continue;
                }
                frame.started = true;
                frame.sum = 1;
            }
            if (frame.sum >= cap) {
                long value = cap;
                cache.put(frame.value, value);
                stack.pop();
                if (stack.isEmpty()) result = value;
                else stack.peek().add(value, cap);
                continue;
            }
            JqValue child = frame.nextChildCountingScalars(cap);
            if (child != null) {
                stack.push(new AliasCostFrame(child));
                continue;
            }
            long value = Math.min(frame.sum, cap);
            cache.put(frame.value, value);
            stack.pop();
            if (stack.isEmpty()) result = value;
            else stack.peek().add(value, cap);
        }
        return result;
    }

    /**
     * Number of collection nodes in the fully expanded subtree rooted at
     * {@code root}, capped at {@code maxAliasExpansion + 1}. Iterative with
     * identity memoization so shared DAG nodes are visited once and deep
     * collections cannot recurse the Java stack during budgeting.
     */
    private long aliasCollectionCost(JqValue root) {
        IdentityHashMap<JqValue, Long> cache = aliasCostCache;
        if (cache == null) {
            cache = new IdentityHashMap<>();
            aliasCostCache = cache;
        }
        Long cached = cache.get(root);
        if (cached != null) return cached;
        long cap = (long) options.maxAliasExpansion() + 1;
        ArrayDeque<AliasCostFrame> stack = new ArrayDeque<>();
        stack.push(new AliasCostFrame(root));
        long result = 0;
        while (!stack.isEmpty()) {
            AliasCostFrame frame = stack.peek();
            if (!frame.started) {
                Long known = cache.get(frame.value);
                if (known != null) {
                    stack.pop();
                    if (stack.isEmpty()) result = known;
                    else stack.peek().add(known, cap);
                    continue;
                }
                frame.started = true;
                frame.sum = 1;
            }
            if (frame.sum >= cap) {
                long value = cap;
                cache.put(frame.value, value);
                stack.pop();
                if (stack.isEmpty()) result = value;
                else stack.peek().add(value, cap);
                continue;
            }
            // Only collection children contribute cost > 0; skip scalar
            // children without allocating frames, and abort once capped.
            JqValue child = frame.nextCollectionChild();
            if (child != null) {
                stack.push(new AliasCostFrame(child));
                continue;
            }
            long value = Math.min(frame.sum, cap);
            cache.put(frame.value, value);
            stack.pop();
            if (stack.isEmpty()) result = value;
            else stack.peek().add(value, cap);
        }
        return result;
    }

    private static final class AliasCostFrame {
        final JqValue value;
        int index;
        long sum;
        boolean started;

        AliasCostFrame(JqValue value) {
            this.value = value;
        }

        JqValue nextCollectionChild() {
            if (value instanceof JqArray arr) {
                int size = arr.size();
                while (index < size) {
                    JqValue child = arr.elementAt(index++);
                    if (child.isArray() || child.isObject()) return child;
                }
            } else {
                JqObject obj = (JqObject) value;
                int size = obj.size();
                while (index < size) {
                    JqValue child = obj.valueAt(index++);
                    if (child.isArray() || child.isObject()) return child;
                }
            }
            return null;
        }

        JqValue nextChildCountingScalars(long cap) {
            if (value instanceof JqArray arr) {
                int size = arr.size();
                while (index < size) {
                    JqValue child = arr.elementAt(index++);
                    if (child.isArray() || child.isObject()) return child;
                    if (++sum >= cap) return null;
                }
            } else {
                JqObject obj = (JqObject) value;
                int size = obj.size();
                while (index < size) {
                    JqValue child = obj.valueAt(index++);
                    if (child.isArray() || child.isObject()) return child;
                    if (++sum >= cap) return null;
                }
            }
            return null;
        }

        void add(long cost, long cap) {
            if (sum < cap) sum = Math.min(cap, sum + cost);
        }
    }

    // ========================================================================
    //  Documents
    // ========================================================================

    /** Parse one document. Returns null at clean EOF (no more documents). */
    private JqValue parseDocument(boolean firstDoc) {
        depth = 0;
        blockNodeDepth = 0;
        aliasExpansionUsed = 0;
        aliasEntryExpansionUsed = 0;
        if (aliasCostCache != null) aliasCostCache.clear();
        if (aliasEntryCostCache != null) aliasEntryCostCache.clear();
        boolean sawDirectives = skipDocPreamble();
        // Directives mid-stream need a `...` footer on the previous document
        // (suite 9HCY/EB22 parity).
        if (sawDirectives && !firstDoc && !lastDocEnded) {
            throw new YamlParseException("directive without document end marker", line);
        }
        lastDocEnded = false;
        if (pos >= end) {
            // Directives with no document at all are malformed (suite 9MMA).
            if (sawDirectives) {
                throw new YamlParseException("directives without document", line);
            }
            return null;
        }
        if (isDocEndAtLineStart()) {
            // A bare `...` ends the stream with no document. Directives alone
            // do not start one, so `%YAML` + `...` is malformed (B63P parity).
            if (sawDirectives) {
                throw new YamlParseException("document end marker without document", line);
            }
            return null;
        }
        String rest = consumeDocStart();
        JqValue doc;
        if (rest != null) {
            boolean commented = hasTrailingComment(rest);
            String stripped = stripLine(rest);
            // Bare `---`: empty, tag/anchor-only prefixes (suite UGM3:
            // `--- !<tag:...>` attaches to the following block), or a `#`
            // comment (a `#` not followed by space is content, e.g. `--- #foo`
            // is the scalar "#foo").
            boolean bare = stripped.isEmpty() || anchorOrTagOnly(stripped) != null
                    || (stripped.charAt(0) == '#'
                        && (stripped.length() == 1 || stripped.charAt(1) == ' '
                            || stripped.charAt(1) == '\t'));
            if (bare) {
                // Content follows on later lines, an empty doc, an immediate
                // `...` end, or another `---` (empty doc, left for next document).
                if (!skipBlankAndComments()) return JqNull.NULL;
                if (consumeDocEnd()) {
                    lastDocEnded = true;
                    return JqNull.NULL;
                }
                if (matchMarker("---")) {
                    return JqNull.NULL;
                }
                doc = parseBlockNode(0, false, firstDoc);
            } else {
                // Inline content after `--- `: full dispatch on the first line.
                // Block mappings/sequences cannot open on the same line as the
                // marker (SnakeYAML parity). Doc-root context for scalars.
                int kind = classifyFirstLine(stripped);
                if (kind == LINE_SEQ || kind == LINE_MAP) {
                    throw new YamlParseException(
                            "block collections cannot follow '---' on the same line", line);
                }
                if (kind == LINE_EXPLICIT) {
                    throw new YamlParseException("explicit '? ' mapping keys are not supported", line);
                }
                doc = parseScalarDocument(stripped, 0, commented);
            }
        } else {
            doc = parseBlockNode(0, false, firstDoc);
        }
        skipBlankAndComments();
        // Consume a trailing end marker (validates it stands alone).
        // Content after `...` starts a new document (suite 7Z25 parity).
        if (consumeDocEnd()) {
            lastDocEnded = true;
        }
        return doc == null ? JqNull.NULL : doc;
    }

    /**
     * If a `...` marker opens the line, validate it stands alone (only spaces
     * or a comment may follow) and consume it. Returns whether one was found.
     */
    private boolean consumeDocEnd() {
        if (!isDocEndAtLineStart()) return false;
        int p = pos + 3;
        while (p < end && (d[p] == ' ' || d[p] == '\t')) p++;
        if (p < end && d[p] != '\n' && d[p] != '\r' && d[p] != '#') {
            throw new YamlParseException("content after document end marker", line);
        }
        advanceLine();
        return true;
    }

    /** Skip consecutive `...`-only lines (legal trailing markers after a completed document). */
    private void skipTrailingEndMarkers() {
        for (;;) {
            int saved = pos;
            int savedLine = line;
            if (!skipBlankAndComments()) return;
            int le = lineEnd(pos);
            int cs = contentStart(d, pos, le);
            // End-marker line: exactly `...` plus optional trailing comment
            boolean marker = le - cs >= 3 && d[cs] == '.' && d[cs + 1] == '.' && d[cs + 2] == '.'
                    && (cs + 3 == le || d[cs + 3] == ' ' || d[cs + 3] == '\t');
            if (marker) {
                int q = cs + 3;
                while (q < le && (d[q] == ' ' || d[q] == '\t')) q++;
                if (q < le && d[q] != '#') marker = false;
            }
            if (!marker) {
                pos = saved;
                line = savedLine;
                return;
            }
            advanceLine();
        }
    }

    /**
     * Skip and validate `%`-directive lines at the current position.
     * `%YAML n.m` must be exact (suite H7TQ/MUS6/00: no extra words, `#` needs
     * separation space) and appear at most once per stream (suite SF5V/MUS6/01).
     * `%TAG handle uri` records the handle for this document (suite QLJ7:
     * handles do not cross `---` boundaries; the table resets per document).
     */
    private void skipDirectives() {
        while (pos < end && d[pos] == '%') {
            int le = lineEnd(pos);
            String directive = new String(d, pos, le - pos, StandardCharsets.UTF_8);
            if (isDirective(directive, "%YAML")) {
                // Separation whitespace required (`%YAML 1.1#...` is malformed,
                // suite MUS6/00); trailing comment allowed (suite BEC7).
                if (!isValidYamlDirective(directive)) {
                    throw new YamlParseException("invalid %YAML directive", line);
                }
                if (seenYamlDirective) {
                    throw new YamlParseException("duplicate %YAML directive", line);
                }
                seenYamlDirective = true;
            } else if (isDirective(directive, "%TAG")) {
                parseTagDirective(directive);
            }
            // Any other %-directive is reserved and ignored (suite 2LFX/6LVF).
            advanceLine();
            skipBlankLinesOnly();
        }
    }

    private static boolean isAsciiRegexWs(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == 0x0B;
    }

    /** Match `%YAML\s+[0-9]+\.[0-9]+(\s+(#.*)?)?` without compiling a regex. */
    private static boolean isValidYamlDirective(String s) {
        int n = s.length();
        int i = 5; // caller already verified startsWith("%YAML")
        if (i >= n || !isAsciiRegexWs(s.charAt(i))) return false;
        while (i < n && isAsciiRegexWs(s.charAt(i))) i++;
        int majorStart = i;
        while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
        if (i == majorStart || i >= n || s.charAt(i) != '.') return false;
        i++;
        int minorStart = i;
        while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
        if (i == minorStart) return false;
        if (i == n) return true;
        if (!isAsciiRegexWs(s.charAt(i))) return false;
        while (i < n && isAsciiRegexWs(s.charAt(i))) i++;
        return i == n || s.charAt(i) == '#';
    }

    /** Parse `%TAG <handle> <uri>` without regex splitting. */
    private void parseTagDirective(String directive) {
        int n = directive.length();
        int i = 4; // after "%TAG"
        while (i < n && isAsciiRegexWs(directive.charAt(i))) i++;
        int hStart = i;
        while (i < n && !isAsciiRegexWs(directive.charAt(i))) i++;
        int hEnd = i;
        while (i < n && isAsciiRegexWs(directive.charAt(i))) i++;
        int uStart = i;
        while (i < n && !isAsciiRegexWs(directive.charAt(i))) i++;
        int uEnd = i;
        while (i < n && isAsciiRegexWs(directive.charAt(i))) i++;
        if (hEnd <= hStart || uEnd <= uStart || i < n || directive.charAt(hStart) != '!') {
            throw new YamlParseException("invalid %TAG directive", line);
        }
        putTagHandle(directive.substring(hStart, hEnd), directive.substring(uStart, uEnd));
    }

    /**
     * True when the directive line is exactly `%NAME` or `%NAME` + separation
     * whitespace (`%YAMLL` is not `%YAML`, suite MUS6/06 parity).
     */
    private static boolean isDirective(String directive, String name) {
        if (directive.equals(name)) return true;
        return directive.startsWith(name)
                && directive.length() > name.length()
                && (directive.charAt(name.length()) == ' '
                    || directive.charAt(name.length()) == '\t');
    }

    /**
     * Skip the document preamble: blank lines, comment lines and `%`-directives
     * in any interleaving (comments may separate `...` from a following `%TAG`).
     * Returns true when at least one directive was consumed. On return, either
     * pos is at EOF or content (non-blank, non-comment) is ahead.
     */
    private boolean skipDocPreamble() {
        boolean sawDirectives = false;
        for (;;) {
            int before = pos;
            skipDirectives();
            if (pos != before) sawDirectives = true;
            if (!skipBlankAndComments()) return sawDirectives;
            if (d[pos] != '%') return sawDirectives;
        }
    }

    /** If a `---` marker opens the line, consume it and return the raw rest of
     * the line (comment intact: callers need it for comment detection). */
    private String consumeDocStart() {
        if (matchMarker("---")) {
            pos += 3;
            // Skip the separation space after the marker, keep the rest
            while (pos < end && (d[pos] == ' ' || d[pos] == '\t')) pos++;
            return readLine();
        }
        return null;
    }

    private boolean isDocEndAtLineStart() {
        return matchMarker("...");
    }

    /** True when `---`/`...` opens the line (followed by space, tab, or EOL). */
    private boolean matchMarker(String marker) {
        int m = marker.length();
        if (pos + m > end) return false;
        for (int i = 0; i < m; i++) {
            if (d[pos + i] != marker.charAt(i)) return false;
        }
        if (pos + m == end) return true;
        byte c = d[pos + m];
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    // ========================================================================
    //  Lines
    // ========================================================================

    /** Skip blank lines (whitespace only). Comment lines are NOT skipped. */
    private void skipBlankLinesOnly() {
        for (;;) {
            int p = pos;
            while (p < end && (d[p] == ' ' || d[p] == '\t')) p++;
            if (p < end && (d[p] == '\n' || d[p] == '\r')) {
                advanceLine();
            } else {
                return;
            }
        }
    }

    /**
     * Skip blank lines and comment-only lines. Returns false at EOF.
     * Leaves {@code pos} at the START of the next content line (leading
     * spaces included) — every block parser relies on this invariant.
     */
    private boolean skipBlankAndComments() {
        for (;;) {
            if (pos >= end) return false;
            int p = pos;
            while (p < end && (d[p] == ' ' || d[p] == '\t')) p++;
            if (p >= end) {
                pos = end;
                return false;
            }
            byte c = d[p];
            if (c == '\n' || c == '\r' || c == '#') {
                advanceLine();
                continue;
            }
            return true;
        }
    }

    /**
     * Skip blank and comment-only lines, leaving {@code pos} at the start of
     * the next content line. Returns leading space count ({@code >= 0}) when
     * the indent is space-only, {@code -1} at EOF, or {@code -(ind + 2)} when
     * the indent contains a tab (caller decodes {@code ind = -r - 2}).
     */
    private int nextContentIndent() {
        byte[] data = this.d;
        int e = this.end;
        int p = this.pos;
        for (;;) {
            if (p >= e) {
                this.pos = e;
                return -1;
            }
            int lineStart = p;
            while (p < e && data[p] == ' ') p++;
            if (p < e && data[p] != '\t') {
                byte c = data[p];
                if (c == '\n') {
                    p++;
                    this.line++;
                    continue;
                }
                if (c == '\r') {
                    if (p + 1 < e && data[p + 1] == '\n') p++;
                    p++;
                    this.line++;
                    continue;
                }
                if (c == '#') {
                    while (p < e && data[p] != '\n' && data[p] != '\r') p++;
                    if (p < e) {
                        if (data[p] == '\r' && p + 1 < e && data[p + 1] == '\n') p++;
                        p++;
                        this.line++;
                    }
                    continue;
                }
                this.pos = lineStart;
                return p - lineStart;
            }
            while (p < e && (data[p] == ' ' || data[p] == '\t')) p++;
            if (p >= e) {
                this.pos = e;
                return -1;
            }
            byte c = data[p];
            if (c == '\n' || c == '\r' || c == '#') {
                while (p < e && data[p] != '\n' && data[p] != '\r') p++;
                if (p < e) {
                    if (data[p] == '\r' && p + 1 < e && data[p + 1] == '\n') p++;
                    p++;
                    this.line++;
                }
                continue;
            }
            this.pos = lineStart;
            return -(p - lineStart) - 2;
        }
    }

    /** Advance {@code pos} past the line ending at {@code le} and increment {@code line}. */
    private void advancePastEol(int le) {
        int p = le;
        if (p < end) {
            if (d[p] == '\r' && p + 1 < end && d[p + 1] == '\n') p++;
            p++;
            line++;
        }
        pos = p;
    }

    /**
     * Single-pass byte scanner for a line whose first content byte at {@code cs}
     * is NOT a quote, flow opener, tag, anchor, alias, explicit key, or colon.
     * Populates {@code scanColon}, {@code scanCe}, and {@code scanLe}. Falls
     * back to {@link #commentStart} + {@link #findMappingColon} only when flow
     * brackets appear before the colon or {@code #} appears anywhere on the line.
     */
    private void scanPlainLine(int cs) {
        byte[] data = this.d;
        int e = this.end;
        int p = cs;
        int colon = -1;
        while (p < e) {
            byte c = data[p];
            if (c == '\n' || c == '\r') {
                this.scanLe = p;
                this.scanCe = p;
                this.scanColon = -1;
                return;
            }
            if (c == ':') {
                int next = p + 1;
                if (next >= e || data[next] == ' ' || data[next] == '\t'
                        || data[next] == '\n' || data[next] == '\r') {
                    colon = p;
                    p = next;
                    break;
                }
            } else if (c == '[' || c == '{' || c == '#') {
                int le = lineEnd(cs);
                int ce = commentStart(data, cs, le);
                this.scanLe = le;
                this.scanCe = ce;
                this.scanColon = findMappingColon(cs, ce);
                return;
            }
            p++;
        }
        if (colon < 0) {
            this.scanLe = p;
            this.scanCe = p;
            this.scanColon = -1;
            return;
        }
        boolean hasHash = false;
        while (p < e) {
            byte c = data[p];
            if (c == '\n' || c == '\r') break;
            if (c == '#') hasHash = true;
            p++;
        }
        this.scanLe = p;
        if (!hasHash) {
            this.scanCe = p;
            this.scanColon = colon;
            return;
        }
        int ce = commentStart(data, cs, p);
        this.scanCe = ce;
        this.scanColon = colon < ce ? colon : findMappingColon(cs, ce);
    }

    /** Advance past the current line (any of \n, \r\n, \r). Counts the line. */
    private void advanceLine() {
        while (pos < end && d[pos] != '\n' && d[pos] != '\r') pos++;
        if (pos < end) {
            if (d[pos] == '\r' && pos + 1 < end && d[pos + 1] == '\n') pos++;
            pos++;
            line++;
        }
    }

    /**
     * Read from pos to end of line (excluding the break, one trailing \r).
     * Advances past the break. Returns the raw line INCLUDING leading spaces.
     */
    private String readLine() {
        int s = pos;
        int e = s;
        while (e < end && d[e] != '\n' && d[e] != '\r') e++;
        int trim = e;
        if (trim > s && d[trim - 1] == '\r') trim--;
        pos = e;
        if (pos < end) {
            if (d[pos] == '\r' && pos + 1 < end && d[pos + 1] == '\n') pos++;
            pos++;
            line++;
        }
        return new String(d, s, trim - s, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Look at the current line without consuming it. */
    // Line classification codes for block-structure decisions. Computed on byte
    // ranges (no String allocation on the peek path); quoted regions tracked
    // since quote characters are single bytes even in UTF-8 content.
    private static final int LINE_BLANK = 0;    // whitespace only
    private static final int LINE_COMMENT = 1;  // comment-only line
    private static final int LINE_SEQ = 2;      // '- ' entry
    private static final int LINE_EXPLICIT = 3; // '? ' key
    private static final int LINE_MARKER = 4;   // '---' / '...'
    private static final int LINE_MAP = 5;      // contains a mapping indicator
    private static final int LINE_PLAIN = 6;    // anything else

    /** End offset (excl. break, excl. one trailing \r) of the line starting at p. No allocation. */
    private int lineEnd(int p) {
        int e = p;
        while (e < end && d[e] != '\n' && d[e] != '\r') e++;
        return (e > p && d[e - 1] == '\r') ? e - 1 : e;
    }

    /** First non-space/tab offset in [s, e), or e. Tabs are NOT skipped (indent errors surface elsewhere). */
    private static int contentStart(byte[] d, int s, int e) {
        int p = s;
        while (p < e && (d[p] == ' ' || d[p] == '\t')) p++;
        return p;
    }

    /** Classify the line [s, e) for block-structure decisions. */
    private int classifyLine(int s, int e) {
        int p = contentStart(d, s, e);
        if (p >= e) return LINE_BLANK;
        byte c0 = d[p];
        if (c0 == '#') return LINE_COMMENT;
        boolean quoted = c0 == '\'' || c0 == '"';
        if (!quoted) {
            if (c0 == '-' && (p + 1 >= e || d[p + 1] == ' ' || d[p + 1] == '\t')) return LINE_SEQ;
            if (c0 == '?' && (p + 1 >= e || d[p + 1] == ' ' || d[p + 1] == '\t')) return LINE_EXPLICIT;
            if (isMarkerAt(p, e)) return LINE_MARKER;
        }
        // Fast path: no colon means no mapping (single vectorizable scan);
        // the quote-aware scan runs only when a colon exists.
        boolean hasColon = false;
        for (int i = s; i < e; i++) {
            if (d[i] == ':') {
                hasColon = true;
                break;
            }
        }
        if (!hasColon) return LINE_PLAIN;
        return findMappingColon(s, e) >= 0 ? LINE_MAP : LINE_PLAIN;
    }

    /**
     * Classify a first-line String (doc-start content) with the same rules as
     * {@link #classifyLine(int, int)}.
     */
    private static int classifyFirstLine(String first) {
        if (first.isEmpty()) return LINE_BLANK;
        char c0 = first.charAt(0);
        if (c0 == '\'' || c0 == '"') return LINE_PLAIN;
        if (c0 == '-' && (first.length() == 1 || first.charAt(1) == ' ' || first.charAt(1) == '\t')) {
            return LINE_SEQ;
        }
        if (c0 == '?' && (first.length() == 1 || first.charAt(1) == ' ' || first.charAt(1) == '\t')) {
            return LINE_EXPLICIT;
        }
        if (first.equals("---") || first.equals("...")
                || first.startsWith("--- ") || first.startsWith("---\t")
                || first.startsWith("... ") || first.startsWith("...\t")) {
            return LINE_MARKER;
        }
        return findMappingColon(first) >= 0 ? LINE_MAP : LINE_PLAIN;
    }

    /** True when `---`/`...` opens at p with a space/tab/EOL boundary at e. */
    private boolean isMarkerAt(int p, int e) {
        return matchMarkerBytes(p, e, '-') || matchMarkerBytes(p, e, '.');
    }

    private boolean matchMarkerBytes(int p, int e, char c) {
        if (p + 3 > e || d[p] != c || d[p + 1] != c || d[p + 2] != c) return false;
        return p + 3 == e || d[p + 3] == ' ' || d[p + 3] == '\t';
    }

    /**
     * Indentation width in columns (tabs count one). Lenient by itself: block
     * map/sequence dispatch rejects tab-indented structure lines (suite
     * 4EJS/DK95/06), while flow/scalar lines stay tab-tolerant (suite
     * 6CA3/Q5MG/DK95/00).
     */
    private int peekIndent() {
        int n = 0;
        while (pos + n < end && (d[pos + n] == ' ' || d[pos + n] == '\t')) n++;
        return n;
    }

    /** True when the indent region [pos, pos+n) holds no tab. */
    private boolean indentClean(int n) {
        for (int k = 0; k < n; k++) {
            if (d[pos + k] == '\t') return false;
        }
        return true;
    }

    /**
     * Strip a trailing ` #comment` (outside quotes). Idempotent: safe to apply twice.
     * A `#` without preceding space/tab is content (e.g. `a#b`).
     */
    private static String stripComment(String line) {
        // Fast path: quoteless lines skip quote tracking (intrinsic scans).
        if (line.indexOf('\'') < 0 && line.indexOf('"') < 0) {
            int idx = line.indexOf('#');
            while (idx > 0) {
                char p = line.charAt(idx - 1);
                if (p == ' ' || p == '\t') return line.substring(0, idx).stripTrailing();
                idx = line.indexOf('#', idx + 1);
            }
            return line;
        }
        int start = commentStart(line);
        return start < 0 ? line : line.substring(0, start).stripTrailing();
    }

    /**
     * Index of a trailing ` #comment` in a line, or -1. YAML 1.2: a quote
     * opens a quoted scalar only at the start of a scalar node (after
     * indentation, `- `/`? `/`: ` indicators, mapping colon, flow
     * delimiters, or tag/anchor properties); inside a plain scalar quotes are
     * ordinary characters and do not suspend the comment rule.
     */
    private static int commentStart(String line) {
        boolean sq = false, dq = false, esc = false;
        boolean nodeStart = true, inPlain = false, inProperty = false;
        int flowDepth = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (sq) {
                if (c == '\'') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        sq = false;
                    }
                }
                continue;
            }
            if (dq) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') dq = false;
                continue;
            }
            if (c == '#' && i > 0
                    && (line.charAt(i - 1) == ' ' || line.charAt(i - 1) == '\t')) {
                return i;
            }
            if (c == ' ' || c == '\t') {
                if (inProperty) {
                    inProperty = false;
                    nodeStart = true;
                }
                continue;
            }
            if (inProperty) continue;
            if (nodeStart) {
                if (c == '\'' || c == '"') {
                    if (c == '\'') sq = true;
                    else dq = true;
                    nodeStart = false;
                    inPlain = false;
                    continue;
                }
                if (c == '!' || c == '&') {
                    inProperty = true;
                    nodeStart = false;
                    continue;
                }
                if ((c == '-' || c == '?') && isSpaceCharAt(line, i + 1)) {
                    continue; // sequence/explicit-key indicator keeps node start
                }
                if (c == ':' && isSpaceCharAt(line, i + 1)) {
                    continue; // empty key / value position keeps node start
                }
                if (c == '[' || c == '{') {
                    flowDepth++;
                    continue;
                }
                nodeStart = false;
                inPlain = true;
                continue;
            }
            boolean colonDelimiter = c == ':'
                    && (flowDepth > 0 || isSpaceCharAt(line, i + 1));
            if (colonDelimiter) {
                nodeStart = true;
                inPlain = false;
                continue;
            }
            if (flowDepth > 0) {
                if (c == ',') {
                    nodeStart = true;
                    inPlain = false;
                } else if (c == '[' || c == '{') {
                    flowDepth++;
                    nodeStart = true;
                    inPlain = false;
                } else if (c == ']' || c == '}') {
                    flowDepth--;
                    nodeStart = false;
                    inPlain = flowDepth == 0;
                }
            }
        }
        return -1;
    }

    private static boolean isSpaceCharAt(String text, int index) {
        return index >= text.length() || text.charAt(index) == ' '
                || text.charAt(index) == '\t';
    }

    // ========================================================================
    //  Block structure
    // =====================================================================///

    /**
     * Parse a block node (mapping, sequence, flow or scalar document).
     * {@code indent} is the caller's indent context; the effective indent
     * adopts from the first content line when {@code adoptRoot} (stream-start
     * content like ` - a`, suite 2AUY/93JH/F2C7 parity; later documents keep
     * the strict throw, suite 2CMS parity) or always when nested.
     * {@code nested} selects value-position sequence termination: a non-entry
     * line ends the sequence for the outer map instead of throwing
     * (suite 57H4/AZ63/RLU9/S9E8 parity).
     *
     * <p>Anchor/tag-only lines (`&a`, `!foo`) prefix the following node: the base
     * adopts the anchor line's indent, so same-indent content nests
     * (suite U3XV/SKE5/M5C3 parity) while dedented content ends the node
     * (probe: `key:` + `  &a` + `sub: 1` yields `{key: null, sub: 1}`).
     */
    private JqValue parseBlockNode(int indent, boolean nested, boolean adoptRoot) {
        long maxNodeDepth = (long) options.maxDepth() + 1;
        if (++blockNodeDepth > maxNodeDepth) {
            blockNodeDepth--;
            throw JqYamlException.depthLimit(options.maxDepth(), line);
        }
        try {
        int eff = indent;
        boolean first = true;
        String anchorName = null;
        int anchorInd = -1;
        for (;;) {
            int r = nextContentIndent();
            if (r == -1) return JqNull.NULL;
            // A `%` line here is a misplaced directive: directives end at `---`
            // (suite MUS6/01 parity; `%` cannot start a plain scalar either).
            if (pos < end && d[pos] == '%') {
                throw new YamlParseException("directive after document start marker", line);
            }
            boolean indClean = r >= 0;
            int ind = indClean ? r : (-r - 2);
            if (ind < eff) return attachAnchor(JqNull.NULL, anchorName);
            int cs = pos + ind;
            byte c0 = d[cs];
            if (indClean && isSeqEntryAt(cs)) {
                // Adopt the sequence's own indent on first content (or throw
                // for later documents, 2CMS parity).
                if (first) {
                    if (ind > eff && !nested && !adoptRoot) {
                        throw new YamlParseException("unexpected indentation", line);
                    }
                    eff = ind;
                }
                first = false;
                outerValueAnchorPending = false;
                return attachAnchor(parseBlockSeq(eff, nested), anchorName);
            }
            int kind;
            if (c0 != '&' && c0 != '!' && c0 != '?' && c0 != '*' && c0 != '\''
                    && c0 != '"' && c0 != '{' && c0 != '[' && c0 != ':'
                    && c0 != '-' && c0 != '.') {
                scanPlainLine(cs);
                kind = scanColon >= 0 ? LINE_MAP : LINE_PLAIN;
            } else {
                int le = lineEnd(pos);
                kind = classifyLine(pos, le);
            }
            if (kind == LINE_MARKER) {
                pos += ind;
                break;
            }
            if (kind == LINE_SEQ) {
                // A `- ` the spaces-only entry check rejected is tab-indented.
                throw new YamlParseException("tabs are not allowed for indentation", line);
            }
            if (c0 != '&' && c0 != '!') {
                if (anchorName != null && nested && ind < anchorInd) {
                    return JqNull.NULL;
                }
                if (kind == LINE_MAP || kind == LINE_EXPLICIT) {
                    if (!indClean) {
                        throw new YamlParseException("tabs are not allowed for indentation", line);
                    }
                    if (first && ind > eff && !nested && !adoptRoot) {
                        throw new YamlParseException("unexpected indentation", line);
                    }
                    outerValueAnchorPending = false;
                    return attachAnchor(parseBlockMap(ind), anchorName);
                }
            }
            int linePos = pos;
            int lineSaved = line;
            String rawFirst = readLine();
            String stripped = stripLine(rawFirst);
            String onlyAnchor = (c0 == '&' || c0 == '!') ? anchorOrTagOnly(stripped) : null;
            if (onlyAnchor != null) {
                // Anchor/tag-only lines prefix the following node without
                // adopting indent themselves (suite M5C3 parity: `!foo` at 3
                // then `>1` at 2 still nests under the caller base).
                if (!onlyAnchor.isEmpty()) {
                    if (anchorName != null || outerValueAnchorPending) {
                        throw new YamlParseException("duplicate anchor", line);
                    }
                    anchorName = onlyAnchor;
                    anchorInd = ind;
                }
                continue;
            }
            if (anchorName != null && nested && ind < anchorInd) {
                // Dropped below the anchor prefix in value position: the anchor
                // attaches to nothing (probe: `key:` + `  &a` + `sub: 1`
                // yields `{key: null, sub: 1}`). Restore the sibling line.
                pos = linePos;
                line = lineSaved;
                return JqNull.NULL;
            }
            if (kind == LINE_MAP || kind == LINE_EXPLICIT) {
                if (!indClean) {
                    throw new YamlParseException("tabs are not allowed for indentation", line);
                }
                if (first) {
                    if (ind > eff && !nested && !adoptRoot) {
                        pos = linePos;
                        line = lineSaved;
                        throw new YamlParseException("unexpected indentation", line);
                    }
                    eff = ind;
                }
                first = false;
                // Rewind: the map loop reads its first entry itself.
                pos = linePos;
                line = lineSaved;
                outerValueAnchorPending = false;
                return attachAnchor(parseBlockMap(ind), anchorName);
            }
            if (first) {
                if (ind > eff && !nested && !adoptRoot) {
                    pos = linePos;
                    line = lineSaved;
                    throw new YamlParseException("unexpected indentation", line);
                }
                eff = ind;
            }
            first = false;
            boolean commentedFirst = hasTrailingComment(rawFirst);
            JqValue deferredDoc = !commentedFirst
                    ? tryDeferSeqItem(linePos, ind, stripped, ind, ind, false)
                    : null;
            if (deferredDoc != null) return attachAnchor(deferredDoc, anchorName);
            return attachAnchor(
                    parseScalarDocument(stripped, ind, commentedFirst), anchorName);
        }
        return attachAnchor(JqNull.NULL, anchorName);
        } finally {
            blockNodeDepth--;
        }
    }

    /** Attach a block-level anchor to a parsed node (no-op when absent). */
    private JqValue attachAnchor(JqValue node, String anchorName) {
        if (anchorName != null && node != null && node != JqNull.NULL) {
            putAnchor(anchorName, node);
        }
        return node;
    }

    /**
     * If the stripped line is only anchor/tag prefixes (`&a`, `!foo`,
     * `&a !b`), return the anchor name (or "" for tags alone); else null.
     */
    private String anchorOrTagOnly(String stripped) {
        String t = stripped;
        String anchorName = null;
        boolean any = false;
        for (;;) {
            if (t.startsWith("&") || t.startsWith("!")) {
                int sp = -1;
                for (int i = 0; i < t.length(); i++) {
                    char c = t.charAt(i);
                    if (c == ' ' || c == '\t') {
                        sp = i;
                        break;
                    }
                }
                if (sp < 0) {
                    // Whole line is one token: anchor/tag only if named
                    if (t.length() > 1) {
                        any = true;
                        if (t.startsWith("&")) anchorName = t.substring(1);
                        else validateTag(t);
                        return anchorName == null ? "" : anchorName;
                    }
                    return null;
                }
                String token = t.substring(0, sp);
                if (token.length() <= 1) return null;
                any = true;
                if (token.startsWith("&")) anchorName = token.substring(1);
                else validateTag(token);
                t = t.substring(sp).strip();
                if (t.isEmpty()) return anchorName == null ? "" : anchorName;
            } else {
                return null;
            }
        }
    }

    /** A scalar-starting node whose first line is known. Dispatches quoted/flow/
     * standalone-block-header/prefixed lines; anything else folds as a plain
     * scalar ({@code level} gates continuation indent). */
    private JqValue parseScalarDocument(String first, int level, boolean commented) {
        if (first.isEmpty()) return JqNull.NULL;
        char c0 = first.charAt(0);
        if (c0 == '"' || c0 == '\'' || c0 == '{' || c0 == '[') {
            return parseInlineValue(first, level, true, false);
        }
        if (isBlockScalarHeader(first)) {
            // Standalone header: content indent auto-detects (doc-root-like rules)
            return parseInlineValue(first, -1, true, false);
        }
        if (c0 == '&' || c0 == '*' || c0 == '!') {
            return parseInlineValue(first, level, true, false);
        }
        // A trailing comment completes the scalar: no folding past it (BF9H parity)
        if (commented) {
            return convertScalar(first, null, line);
        }
        // Plain scalar document: fold following lines (entry rules terminate).
        // Blank lines are paragraph breaks when deeper plain content follows
        // (suite HS5T/NB6Z + probe scalar-blank parity); deeper `- ` lines
        // fold as literal text (AB8U parity).
        StringBuilder sb = new StringBuilder(first);
        boolean pendingBlank = false;
        for (;;) {
            if (pos >= end) break;
            int le = lineEnd(pos);
            int kind = classifyLine(pos, le);
            if (kind == LINE_BLANK) {
                int q = le;
                if (q < end && d[q] == '\r') q++;
                if (q < end && d[q] == '\n') q++;
                int qi = 0;
                while (q + qi < end && d[q + qi] == ' ') qi++;
                if (q + qi < end && d[q + qi] != '\n' && d[q + qi] != '\r'
                        && classifyLine(q, lineEnd(q)) == LINE_PLAIN) {
                    int csq = contentStart(d, q, lineEnd(q));
                    if (csq - q >= level) {
                        pendingBlank = true;
                        advanceTo(q);
                        continue;
                    }
                }
                break;
            }
            int cs;
            if (kind == LINE_SEQ) {
                cs = contentStart(d, pos, le);
                if (cs - pos <= level) break;
            } else {
                if (kind != LINE_PLAIN) break;
                cs = contentStart(d, pos, le);
                if (cs - pos < level) break;
            }
            // The line is plain content: consume it (comment already excluded by kind)
            if (pendingBlank) {
                sb.append('\n');
                pendingBlank = false;
            } else {
                sb.append(' ');
            }
            pos = cs;
            sb.append(stripComment(readLine()).strip());
        }
        return convertScalar(sb.toString(), null, line);
    }

    /**
     * True when the text is a block scalar header (`|`, `>`, optional
     * chomping/indent, then end/space/tab/comment). Anything else starting
     * with `|`/`>` (e.g. `>foo`) is a plain scalar.
     */
    private static boolean isBlockScalarHeader(String text) {
        if (text.isEmpty()) return false;
        char c0 = text.charAt(0);
        if (c0 != '|' && c0 != '>') return false;
        if (text.length() == 1) return true;
        int i = 1;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '+' || c == '-' || (c >= '0' && c <= '9')) i++;
            else break;
        }
        return i >= text.length() || text.charAt(i) == ' ' || text.charAt(i) == '\t'
                || text.charAt(i) == '#';
    }
    private boolean isSeqEntryAt(int p) {
        if (p >= end || d[p] != '-') return false;
        if (p + 1 >= end) return true;
        byte c = d[p + 1];
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    /** True when the line at pos opens a `- ` sequence entry (pos at line start). */
    private boolean isSeqEntry() {
        int p = pos;
        while (p < end && d[p] == ' ') p++;
        return isSeqEntryAt(p);
    }

    /**
     * Offset of the first top-level `: ` separator (colon + space/tab/EOL
     * outside quotes and flow brackets), or -1. Quote tracking falls back to
     * quote-blind scanning when quotes never close (e.g. apostrophes in
     * {@code don't} or stray quotes in plain scalars): an unbalanced quote
     * must not hide a real mapping separator.
     */
    private int findMappingColon(int s, int e) {
        int found = scanMappingColon(s, e, true);
        // Blind rescan only when quotes never closed (unbalanced); a clean
        // miss stays a miss without paying for a second scan.
        return found == -2 ? scanMappingColon(s, e, false) : found;
    }

    /** Byte-range variant: -1 = none, -2 = unbalanced quotes (caller retries blind). */
    private int scanMappingColon(int s, int e, boolean trackQuotes) {
        boolean sq = false, dq = false, esc = false;
        int depth = 0;
        int start = s;
        // A leading `&anchor:` token keeps its colon (suite 2SXE); a leading
        // `*alias:` does too, even at end of line (`*a:` is one alias).
        // Leading indentation is skipped first (`  *a:`, suite 2SXE).
        int cs = s;
        while (cs < e && (d[cs] == ' ' || d[cs] == '\t')) cs++;
        if (trackQuotes && e - cs > 1 && (d[cs] == '&' || d[cs] == '*')) {
            int j = cs + 1;
            while (j < e && d[j] != ' ' && d[j] != '\t' && d[j] != '\n' && d[j] != '\r') j++;
            if (j > cs + 1 && d[j - 1] == ':' && (j < e || d[cs] == '*')) {
                start = j;
            }
        }
        // YAML 1.2: a quote is an indicator only at the start of a scalar.
        // Inside a plain scalar it is an ordinary character, so quotes that
        // appear after the first plain-scalar character must not suspend the
        // top-level `: ` mapping-separator rule. Skip leading whitespace and
        // any tag/anchor property tokens to find the actual scalar start.
        int scalarStart = start;
        if (trackQuotes) {
            while (scalarStart < e
                    && (d[scalarStart] == ' ' || d[scalarStart] == '\t')) scalarStart++;
            for (;;) {
                if (scalarStart >= e) break;
                byte c = d[scalarStart];
                if (c != '&' && c != '!') break;
                while (scalarStart < e && d[scalarStart] != ' ' && d[scalarStart] != '\t') {
                    scalarStart++;
                }
                while (scalarStart < e
                        && (d[scalarStart] == ' ' || d[scalarStart] == '\t')) scalarStart++;
            }
        }
        for (int i = start; i < e; i++) {
            byte c = d[i];
            if (trackQuotes) {
                if (esc) {
                    esc = false;
                    continue;
                }
                if (sq) {
                    if (c == '\'') {
                        if (i + 1 < e && d[i + 1] == '\'') {
                            i++;
                        } else {
                            sq = false;
                        }
                    }
                    continue;
                }
                if (dq) {
                    if (c == '\\') esc = true;
                    else if (c == '"') dq = false;
                    continue;
                }
                if (c == '\'' || c == '"') {
                    // A quote opens a quoted scalar only at scalar start (or
                    // anywhere inside a flow collection, preserving existing
                    // flow bracket tracking).
                    if (i == scalarStart || depth > 0) {
                        if (c == '\'') sq = true;
                        else dq = true;
                        continue;
                    }
                }
            }
            if (c == '[' || c == '{') depth++;
            else if ((c == ']' || c == '}') && depth > 0) depth--;
            else if (c == ':' && depth == 0) {
                if (i + 1 >= e || d[i + 1] == ' ' || d[i + 1] == '\t') {
                    return i;
                }
            }
        }
        if (trackQuotes && (sq || dq)) return -2;
        return -1;
    }

    /** String variant with the same two-pass fallback. Returns index or -1. */
    private static int findMappingColon(String text) {
        int found = scanMappingColon(text, true);
        return found == -2 ? scanMappingColon(text, false) : found;
    }

    /** String variant: -1 = none, -2 = unbalanced quotes. */
    private static int scanMappingColon(String text, boolean trackQuotes) {
        boolean sq = false, dq = false, esc = false;
        int depth = 0;
        int start = 0;
        // A leading `&anchor:` token keeps its colon (suite 2SXE); a leading
        // `*alias:` does too, even at end of line (`*a:` is one alias).
        // Leading indentation is skipped first (`  *a:`, suite 2SXE).
        int cs = 0;
        while (cs < text.length() && (text.charAt(cs) == ' ' || text.charAt(cs) == '\t')) cs++;
        if (trackQuotes && text.length() - cs > 1
                && (text.charAt(cs) == '&' || text.charAt(cs) == '*')) {
            int j = cs + 1;
            while (j < text.length() && text.charAt(j) != ' ' && text.charAt(j) != '\t') j++;
            if (j > cs + 1 && text.charAt(j - 1) == ':'
                    && (j < text.length() || text.charAt(cs) == '*')) {
                start = j;
            }
        }
        int scalarStart = start;
        if (trackQuotes) {
            while (scalarStart < text.length()
                    && (text.charAt(scalarStart) == ' ' || text.charAt(scalarStart) == '\t')) {
                scalarStart++;
            }
            for (;;) {
                if (scalarStart >= text.length()) break;
                char c = text.charAt(scalarStart);
                if (c != '&' && c != '!') break;
                while (scalarStart < text.length() && text.charAt(scalarStart) != ' '
                        && text.charAt(scalarStart) != '\t') {
                    scalarStart++;
                }
                while (scalarStart < text.length()
                        && (text.charAt(scalarStart) == ' ' || text.charAt(scalarStart) == '\t')) {
                    scalarStart++;
                }
            }
        }
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (trackQuotes) {
                if (esc) {
                    esc = false;
                    continue;
                }
                if (sq) {
                    if (c == '\'') {
                        if (i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                            i++;
                        } else {
                            sq = false;
                        }
                    }
                    continue;
                }
                if (dq) {
                    if (c == '\\') esc = true;
                    else if (c == '"') dq = false;
                    continue;
                }
                if (c == '\'' || c == '"') {
                    if (i == scalarStart || depth > 0) {
                        if (c == '\'') sq = true;
                        else dq = true;
                        continue;
                    }
                }
            }
            if (c == '[' || c == '{') depth++;
            else if ((c == ']' || c == '}') && depth > 0) depth--;
            else if (c == ':' && depth == 0) {
                if (i + 1 >= text.length() || text.charAt(i + 1) == ' '
                        || text.charAt(i + 1) == '\t') {
                    return i;
                }
            }
        }
        if (trackQuotes && (sq || dq)) return -2;
        return -1;
    }

    private JqArray parseBlockSeq(int indent, boolean nested) {
        enterDepth();
        try {
        var elems = JqArray.arrayBuilder(4);
        for (;;) {
            int r = nextContentIndent();
            if (r == -1) break;
            if (r < -1) {
                int ind = -r - 2;
                if (ind < indent) break;
                // Tab-indented entries are rejected (block-structure strictness).
                throw new YamlParseException("tabs are not allowed for indentation", line);
            }
            int ind = r;
            if (ind < indent) break;
            int lineStart = pos;
            int cs = lineStart + ind;
            byte lead = d[cs];
            if ((lead == '-' && cs + 1 < end && d[cs + 1] == '-') || lead == '.') {
                if (isMarkerAt(cs, lineEnd(cs))) break;
            }
            if (ind > indent || !isSeqEntryAt(cs)) {
                // In value position a non-entry line ends the sequence for the
                // outer block (suite 57H4/AZ63/RLU9/S9E8 parity); at statement
                // level it is an error. Nothing consumed yet (pos at line start).
                if (nested) break;
                throw new YamlParseException("expected '-' sequence entry", line);
            }
            pos = cs + 1; // consume '-'
            if (pos < end && (d[pos] == ' ' || d[pos] == '\t')) {
                boolean tabSeparated = false;
                while (pos < end && (d[pos] == ' ' || d[pos] == '\t')) {
                    if (d[pos] == '\t') tabSeparated = true;
                    pos++;
                }
                // Column (not absolute offset) of the item content, for nested indent
                int dashCol = pos - lineStart;
                if (!tabSeparated && pos < end && d[pos] != '\n' && d[pos] != '\r') {
                    byte c0 = d[pos];
                    if (c0 != '?' && c0 != '!' && c0 != '&' && c0 != '*'
                            && c0 != '{' && c0 != '[' && c0 != ':'
                            && c0 != '-' && c0 != '#' && c0 != '|' && c0 != '>') {
                        int sle, ce, colon;
                        if (c0 != '\'' && c0 != '"') {
                            scanPlainLine(pos);
                            sle = scanLe;
                            ce = scanCe;
                            colon = scanColon;
                        } else {
                            sle = lineEnd(pos);
                            ce = commentStart(d, pos, sle);
                            colon = -1;
                        }
                        if (colon >= 0) {
                            JqValue fastMap = tryParseInlineMapFast(pos, sle, ce, colon, dashCol, indent);
                            if (fastMap != null) {
                                elems.add(fastMap);
                                continue;
                            }
                        } else {
                            int ve = ce;
                            while (ve > pos && (d[ve - 1] == ' ' || d[ve - 1] == '\t')) ve--;
                            if (ve > pos && !hasTrailingGap(d, pos, ve)) {
                                int itemStart = pos;
                                int savedPos = pos;
                                int savedLine = line;
                                advancePastEol(sle);
                                JqValue fastScalar = tryParsePlainScalarFast(itemStart, ve, indent,
                                        indent, true, ce < sle);
                                if (fastScalar != null) {
                                    elems.add(fastScalar);
                                    continue;
                                }
                                pos = savedPos;
                                line = savedLine;
                            }
                        }
                    }
                }
                String rawRest = readLine();
                String rest = stripLine(rawRest);
                // A tab between `-` and a nested `- ` entry is illegal
                // separation (suite Y79Y/004 `/-\t-` and /005; `-` + tab +
                // content stays legal, suite 6BCT parity).
                if (tabSeparated && isNestedSeqRest(rest)) {
                    throw new YamlParseException("tabs cannot separate nested sequence entries",
                            line - 1);
                }
                JqValue deferred = tabSeparated
                        ? tryDeferSeqItem(lineStart, dashCol, rest, indent, indent, true)
                        : null;
                if (deferred != null) {
                    elems.add(deferred);
                } else {
                    elems.add(parseSeqItemContent(rest, indent, dashCol, hasTrailingComment(rawRest),
                            indent));
                }
            } else {
                // Bare '-' (EOL right after): null, or nested block on following lines.
                // Same-indent following entries are siblings, never nested.
                advanceLinePastEol();
                elems.add(nestedBlockOrNull(indent, false));
            }
        }
        return elems.build();
        } finally {
            exitDepth();
        }
    }

    /**
     * Nested block on following lines, or null when absent (pos restored).
     * When {@code sameIndentSeq}, a sequence entry at exactly {@code indent}
     * counts as nested (mapping-value position: `key:` + `- x`); otherwise only
     * deeper blocks nest (sequence items: bare `-` + `- x` are siblings).
     */
    private JqValue nestedBlockOrNull(int indent, boolean sameIndentSeq) {
        int saved = pos;
        int savedLine = line;
        int r = nextContentIndent();
        if (r != -1) {
            int li = r >= 0 ? r : (-r - 2);
            if (li > indent || (sameIndentSeq && li == indent && r >= 0 && isSeqEntryAt(pos + li))) {
                // Caller indent is passed through: anchor-only lines prefix the
                // following node without establishing indent (U3XV/SKE5 parity).
                return parseBlockNode(indent, true, true);
            }
        }
        pos = saved;
        line = savedLine;
        return JqNull.NULL;
    }

    /** Consume an expected EOL (pos is at end of line content). */
    private void advanceLinePastEol() {
        if (pos < end && d[pos] == '\r') pos++;
        if (pos < end && d[pos] == '\n') {
            pos++;
            line++;
        } else if (pos < end) {
            throw new YamlParseException("expected end of line", line);
        }
    }

    /**
     * Parse one sequence item whose same-line remainder is {@code rest}.
     * {@code dashCol} is the column just after "- " (for nested indent).
     * {@code foldSeqIndent}: `- ` lines at or below this indent terminate
     * (owned by an enclosing sequence loop); deeper ones fold as text.
     */
    private JqValue parseSeqItemContent(String rest, int indent, int dashCol, boolean commented,
            int foldSeqIndent) {
        // A leading `#` starts a comment: `- # Empty` is an empty (null) item.
        // (Quoted `"#..."` never reaches here starting with `#`.)
        if (!rest.isEmpty() && rest.charAt(0) == '#') {
            rest = "";
        }
        if (rest.isEmpty()) {
            return nestedBlockOrNull(foldSeqIndent, false);
        }
        // `- - a` nested sequence: must be checked before inlineMapStart so
        // `- - 'a: b'` and `- - k: v` open the inner sequence instead of
        // mistaking the leading `-` and inner colon for a mapping key (#338).
        // Tab separation counts too (suite A2M4: `-` TAB `c` nests).
        if (isNestedSeqRest(rest)) {
            return parseNestedInlineSeq(rest, indent, dashCol, commented);
        }
        // `- key: value` opens an inline mapping at the key's column
        if (inlineMapStart(rest)) {
            return parseInlineMap(rest, dashCol, indent, commented);
        }
        return parseValueText(rest, indent, false, commented, foldSeqIndent);
    }

    private static boolean isNestedSeqRest(String s) {
        int len = s.length();
        if (len == 0 || s.charAt(0) != '-') return false;
        if (len == 1) return true;
        char c1 = s.charAt(1);
        return c1 == ' ' || c1 == '\t';
    }

    /**
     * Strip the leading `-` and separating spaces/tabs from a nested inline
     * sequence entry at {@code dashCol}, rejecting tab separation before a
     * deeper `-` entry (suite Y79Y/004 & /005 parity), then parse the inner
     * sequence with the exact column of its first item.
     */
    private JqValue parseNestedInlineSeq(String dashRest, int indent, int dashCol, boolean commented) {
        int p = 1;
        boolean tabSep = false;
        int len = dashRest.length();
        while (p < len && (dashRest.charAt(p) == ' ' || dashRest.charAt(p) == '\t')) {
            if (dashRest.charAt(p) == '\t') tabSep = true;
            p++;
        }
        String inner = dashRest.substring(p);
        if (tabSep && isNestedSeqRest(inner)) {
            throw new YamlParseException("tabs cannot separate nested sequence entries", line - 1);
        }
        return parseInlineSeq(inner, indent, dashCol, dashCol + p, commented);
    }

    /**
     * True when {@code rest} opens an inline `key:` mapping (a `:` outside quotes
     * and flow brackets, with a non-empty non-flow key).
     */
    private boolean inlineMapStart(String rest) {
        int idx = findMappingColon(rest);
        if (idx < 0) return false;
        String key = rest.substring(0, idx).strip();
        return !key.isEmpty() && key.charAt(0) != '[' && key.charAt(0) != '{'
                && !key.equals("-") && !key.startsWith("? ");
    }

    /** Parse `- - a` style nested sequences (rare but legal).
     * {@code dashCol} is the column of this level's `-` dashes;
     * {@code firstContentCol} is the column of the first item's content.
     * `- ` lines at {@code dashCol} belong to this loop; only deeper ones may
     * fold as item text. */
    private JqValue parseInlineSeq(String rest, int indent, int dashCol, int firstContentCol,
            boolean firstCommented) {
        enterDepth();
        try {
        var elems = JqArray.arrayBuilder(4);
        elems.add(parseSeqItemContent(rest, indent, firstContentCol, firstCommented, dashCol));
        // Following `- ...` lines at the same dash column continue the sequence
        for (;;) {
            int saved = pos;
            int savedLine = line;
            if (!skipBlankAndComments() || peekIndent() != dashCol
                    || classifyLine(pos, lineEnd(pos)) == LINE_MARKER || !isSeqEntry()) {
                pos = saved;
                line = savedLine;
                break;
            }
            int lineStart = pos;
            int p = pos;
            while (p < end && d[p] == ' ') p++;
            pos = p + 1;
            if (pos < end && (d[pos] == ' ' || d[pos] == '\t')) {
                boolean tabSeparated = false;
                while (pos < end && (d[pos] == ' ' || d[pos] == '\t')) {
                    if (d[pos] == '\t') tabSeparated = true;
                    pos++;
                }
                int col = pos - lineStart;
                String rawNext = readLine();
                String next = stripLine(rawNext);
                if (tabSeparated && isNestedSeqRest(next)) {
                    throw new YamlParseException("tabs cannot separate nested sequence entries",
                            line - 1);
                }
                JqValue deferredSeq = tryDeferSeqItem(lineStart, col, next, indent, dashCol, true);
                if (deferredSeq != null) {
                    elems.add(deferredSeq);
                } else {
                    elems.add(parseSeqItemContent(next, indent, col, hasTrailingComment(rawNext),
                            dashCol));
                }
            } else {
                advanceLinePastEol();
                elems.add(nestedBlockOrNull(dashCol, false));
            }
        }
        return elems.build();
        } finally {
            exitDepth();
        }
    }

    private JqObject parseBlockMap(int indent) {
        enterDepth();
        try {
        boolean strict = !options.allowDuplicateKeys();
        String[] expected = getPrevKeys(depth);
        JqValue[] specVals = (expected != null && expected.length > 0 && expected.length <= SCHEMA_MAX_KEYS)
                ? new JqValue[expected.length] : null;
        int specMatched = 0;
        JqObject.Builder builder = specVals == null ? JqObject.builder(8) : null;
        Set<String> explicitKeys = null;
        boolean pureUnique = specVals == null;
        for (;;) {
            int r = nextContentIndent();
            if (r == -1) break;
            if (r < -1) {
                int ind = -r - 2;
                if (ind < indent) break;
                // Tab-indented keys are rejected (suite 4EJS/DK95/06).
                throw new YamlParseException("tabs are not allowed for indentation", line);
            }
            int ind = r;
            if (ind < indent) break;
            // Deeper keys are rejected (SnakeYAML parity: same-indent alignment
            // is required; cf. "mapping values are not allowed here")
            if (ind > indent) {
                throw new YamlParseException("unexpected indentation in mapping", line);
            }
            int cs = pos + ind;
            byte c0 = d[cs];
            if (c0 == '-' && isSeqEntryAt(cs)) {
                throw new YamlParseException("expected mapping key, found sequence entry", line);
            }
            pos = cs;
            if ((c0 == '-' || c0 == '.') && isMarkerAt(cs, lineEnd(cs))) break;
            // Single-pass byte-range fast path for plain keys (no key/line substrings).
            if (c0 != '?' && c0 != '!' && c0 != '&' && c0 != '*' && c0 != '\''
                    && c0 != '"' && c0 != '{' && c0 != '[' && c0 != ':') {
                scanPlainLine(cs);
                int colon = scanColon;
                int ce = scanCe;
                int le = scanLe;
                if (colon < 0) {
                    throw new YamlParseException("expected ':' in mapping entry", line);
                }
                int ks = cs, ke = colon;
                while (ke > ks && (d[ke - 1] == ' ' || d[ke - 1] == '\t')) ke--;
                if (ke > ks && !(ke - ks == 2 && d[ks] == '<' && d[ks + 1] == '<')) {
                    int vs = colon + 1, ve = ce;
                    while (vs < ve && (d[vs] == ' ' || d[vs] == '\t')) vs++;
                    while (ve > vs && (d[ve - 1] == ' ' || d[ve - 1] == '\t')) ve--;
                    boolean commented = ce < le;
                    if (specVals != null) {
                        if (specMatched < expected.length
                                && asciiKeyMatches(d, ks, ke, expected[specMatched])) {
                            advancePastEol(le);
                            specVals[specMatched++] = parseBlockMapFastValue(vs, ve, indent, commented);
                            continue;
                        }
                        builder = materializeSpecBuilder(expected, specVals, specMatched);
                        specVals = null;
                        pureUnique = false;
                    }
                    String key = JqValues.probeFieldName(d, ks, ke, probeHash);
                    boolean freshUnique = false;
                    if (key == null) {
                        key = admitKey(
                                new String(d, ks, ke - ks, java.nio.charset.StandardCharsets.UTF_8),
                                probeHash[0]);
                        freshUnique = lastKeyWasFresh;
                    }
                    if (!freshUnique) pureUnique = false;
                    int keyLine = line;
                    advancePastEol(le);
                    JqValue value = parseBlockMapFastValue(vs, ve, indent, commented);
                    if (pureUnique) {
                        builder.putUnchecked(key, value);
                    } else {
                        putExplicitMapEntry(builder, strict, explicitKeys, key, value, keyLine);
                    }
                    continue;
                }
            }
            if (specVals != null) {
                builder = materializeSpecBuilder(expected, specVals, specMatched);
                specVals = null;
            }
            pureUnique = false;
            String rawRest = readLine();
            String rawLine = stripLine(rawRest);
            if (rawLine.isEmpty()) continue;
            if (rawLine.equals("?") || rawLine.startsWith("? ") || rawLine.startsWith("?\t")) {
                explicitKeys = parseExplicitEntry(builder, strict, explicitKeys, rawLine, rawRest, indent);
                continue;
            }
            if (rawLine.equals(":") || rawLine.startsWith(": ")) {
                throw new YamlParseException("':' without '?' explicit key", line);
            }
            MapEntry entry = splitKeyValue(rawLine);
            String key = unquoteKey(entry.key());
            if ("<<".equals(key)) {
                if (strict && explicitKeys == null) explicitKeys = initExplicitKeys(builder);
                applyMerge(builder::putIfAbsent, entry.value(), indent);
                continue;
            }
            int keyLine = line - 1;
            JqValue value = parseMapValue(entry.value(), indent, hasTrailingComment(rawRest));
            putExplicitMapEntry(builder, strict, explicitKeys, key, value, keyLine);
        }
        if (specVals != null) {
            if (specMatched == expected.length) {
                return JqObject.ofArrays(expected, specVals, specMatched);
            }
            if (specMatched == 0) return JqObject.EMPTY;
            String[] ks = Arrays.copyOf(expected, specMatched);
            JqValue[] vs = Arrays.copyOf(specVals, specMatched);
            setPrevKeys(depth, ks);
            return JqObject.ofArrays(ks, vs, specMatched);
        }
        return finishBlockMap(builder, depth);
        } finally {
            exitDepth();
        }
    }

    private JqValue parseBlockMapFastValue(int vs, int ve, int indent, boolean commented) {
        if (vs >= ve) {
            return nestedBlockOrNull(indent, true);
        }
        JqValue fast = tryParsePlainScalarFast(vs, ve, indent, Integer.MAX_VALUE, true, commented);
        return fast != null ? fast
                : parseMapValue(new String(d, vs, ve - vs, java.nio.charset.StandardCharsets.UTF_8),
                        indent, commented);
    }

    private JqValue parseInlineMapFastValue(int vs, int ve, int keyCol, int parentIndent,
            boolean commented) {
        if (vs >= ve) {
            return nestedBlockOrNull(keyCol, true);
        }
        JqValue fast = tryParsePlainScalarFast(vs, ve, parentIndent,
                Integer.MAX_VALUE, true, commented);
        return fast != null ? fast
                : parseInlineMapValue(
                        new String(d, vs, ve - vs, java.nio.charset.StandardCharsets.UTF_8),
                        keyCol, parentIndent, commented);
    }

    private String[] getPrevKeys(int d) {
        return prevKeysByDepth != null && d > 0 && d <= SCHEMA_CACHE_DEPTHS
                ? prevKeysByDepth[d - 1] : null;
    }

    private void setPrevKeys(int d, String[] keys) {
        if (d <= 0 || d > SCHEMA_CACHE_DEPTHS || keys.length == 0 || keys.length > SCHEMA_MAX_KEYS) {
            return;
        }
        if (prevKeysByDepth == null) prevKeysByDepth = new String[SCHEMA_CACHE_DEPTHS][];
        prevKeysByDepth[d - 1] = keys;
    }

    private static boolean asciiKeyMatches(byte[] data, int ks, int ke, String expected) {
        int len = ke - ks;
        if (len != expected.length()) return false;
        for (int i = 0; i < len; i++) {
            char ch = expected.charAt(i);
            if (ch >= 0x80 || (byte) ch != data[ks + i]) return false;
        }
        return true;
    }

    private static JqObject.Builder materializeSpecBuilder(String[] expected, JqValue[] vals, int count) {
        var builder = JqObject.builder(Math.max(count + 4, expected.length));
        for (int i = 0; i < count; i++) {
            builder.putUnchecked(expected[i], vals[i]);
        }
        return builder;
    }

    /**
     * Finalize a builder-constructed mapping, adopting the depth-cached shared
     * key array directly (single {@link JqObject} allocation) when reference-identical,
     * or caching a snapshot for subsequent mappings at this depth.
     */
    private JqObject finishBlockMap(JqObject.Builder builder, int d) {
        int n = builder.size();
        if (n == 0) return JqObject.EMPTY;
        String[] prev = getPrevKeys(d);
        if (prev != null && builder.keysMatchReference(prev)) {
            return builder.buildWithSharedKeys(prev);
        }
        if (n <= SCHEMA_MAX_KEYS && d > 0 && d <= SCHEMA_CACHE_DEPTHS) {
            String[] snap = builder.copyKeys();
            setPrevKeys(d, snap);
            return builder.buildWithSharedKeys(snap);
        }
        return builder.build();
    }

    private static Set<String> initExplicitKeys(JqObject.Builder builder) {
        int n = builder.size();
        Set<String> set = new HashSet<>(Math.max(8, n * 2));
        for (int i = 0; i < n; i++) {
            set.add(builder.keyAt(i));
        }
        return set;
    }

    private static void putExplicitMapEntry(JqObject.Builder builder, boolean strict,
            Set<String> explicitKeys, String key, JqValue value, int keyLine) {
        if (explicitKeys != null) {
            if (!explicitKeys.add(key)) {
                throw new JqYamlException(key, keyLine);
            }
            builder.put(key, value);
        } else if (strict) {
            if (!builder.putIfAbsent(key, value)) {
                throw new JqYamlException(key, keyLine);
            }
        } else {
            builder.put(key, value);
        }
    }

    /**
     * Parse an inline `- key: value...` mapping: first pair on this line,
     * deeper-or-equal lines join the same mapping.
     */
    private JqValue parseInlineMap(String firstLine, int keyCol, int parentIndent, boolean firstCommented) {
        enterDepth();
        try {
        boolean strict = !options.allowDuplicateKeys();
        var builder = JqObject.builder(4);
        Set<String> explicitKeys = null;
        MapEntry first = splitKeyValue(firstLine);
        String key = unquoteKey(first.key());
        if ("<<".equals(key)) {
            if (strict) explicitKeys = new HashSet<>();
            applyMerge(builder::putIfAbsent, first.value(), parentIndent);
        } else {
            int keyLine = line - 1;
            JqValue val = parseInlineMapValue(first.value(), keyCol, parentIndent, firstCommented);
            putExplicitMapEntry(builder, strict, explicitKeys, key, val, keyLine);
        }
        parseInlineMapEntries(builder, strict, explicitKeys, false, keyCol, parentIndent);
        return finishBlockMap(builder, depth);
        } finally {
            exitDepth();
        }
    }

    /**
     * Try to open and fully parse an inline (`key: value`) mapping when the
     * first line's byte range is still available (jjq#311). Returns null
     * without consuming anything when the line does not open a plain inline
     * map or the first entry needs the String path; callers then run the
     * existing readLine/stripLine path. On success both the first entry and
     * all continuation entries use the byte-range fast paths.
     */
    private JqValue tryParseInlineMapFast(int cs, int le, int ce, int colon, int keyCol, int parentIndent) {
        int ks = cs, ke = colon;
        while (ke > ks && (d[ke - 1] == ' ' || d[ke - 1] == '\t')) ke--;
        if (ke <= ks) return null;
        byte k0 = d[ks];
        // Mirror inlineMapStart: flow, sequence-dash, comment, merge and explicit-key
        // shapes go through the String path (which handles all their rules).
        if (k0 == '[' || k0 == '{' || k0 == '#' || k0 == '-'
                || (k0 == '?' && ke - ks >= 2 && d[ks + 1] == ' ')
                || (ke - ks == 2 && k0 == '<' && d[ks + 1] == '<')) {
            return null;
        }
        enterDepth();
        try {
        boolean strict = !options.allowDuplicateKeys();
        int vs = colon + 1, ve = ce;
        while (vs < ve && (d[vs] == ' ' || d[vs] == '\t')) vs++;
        while (ve > vs && (d[ve - 1] == ' ' || d[ve - 1] == '\t')) ve--;
        boolean commented = ce < le;
        String[] expected = getPrevKeys(depth);
        if (expected != null && expected.length > 0 && expected.length <= SCHEMA_MAX_KEYS
                && asciiKeyMatches(d, ks, ke, expected[0])) {
            JqValue[] specVals = new JqValue[expected.length];
            advancePastEol(le);
            specVals[0] = parseInlineMapFastValue(vs, ve, keyCol, parentIndent, commented);
            return parseInlineMapEntriesSpec(expected, specVals, 1, strict, keyCol, parentIndent);
        }
        var builder = JqObject.builder(4);
        String key = JqValues.probeFieldName(d, ks, ke, probeHash);
        boolean pureUnique = false;
        if (key == null) {
            key = admitKey(new String(d, ks, ke - ks, java.nio.charset.StandardCharsets.UTF_8),
                    probeHash[0]);
            pureUnique = lastKeyWasFresh;
        }
        advancePastEol(le);
        JqValue value = parseInlineMapFastValue(vs, ve, keyCol, parentIndent, commented);
        builder.putUnchecked(key, value); // first entry is always unique
        parseInlineMapEntries(builder, strict, null, pureUnique, keyCol, parentIndent);
        return finishBlockMap(builder, depth);
        } finally {
            exitDepth();
        }
    }

    /**
     * Speculative continuation loop for inline mappings matching the depth-cached
     * key schema directly from raw UTF-8 bytes without allocating a Builder or
     * probing the intern table. On any mismatch, materializes a Builder from the
     * matched prefix and finishes via {@link #parseInlineMapEntries}.
     */
    private JqObject parseInlineMapEntriesSpec(String[] expected, JqValue[] specVals, int matched,
            boolean strict, int keyCol, int parentIndent) {
        for (;;) {
            int saved = pos;
            int savedLine = line;
            int r = nextContentIndent();
            if (r == -1) {
                pos = saved;
                line = savedLine;
                break;
            }
            int li = r >= 0 ? r : (-r - 2);
            if (li < keyCol || (r >= 0 && isSeqEntryAt(pos + li))) {
                pos = saved;
                line = savedLine;
                break;
            }
            if (li > keyCol) {
                throw new YamlParseException("unexpected indentation in mapping", line);
            }
            int cs2 = pos + li;
            byte c0 = d[cs2];
            if ((c0 == '-' || c0 == '.') && isMarkerAt(cs2, lineEnd(cs2))) {
                pos = saved;
                line = savedLine;
                break;
            }
            if (c0 != '?' && c0 != '!' && c0 != '&' && c0 != '*'
                    && c0 != '\'' && c0 != '"' && c0 != '{' && c0 != '[' && c0 != ':') {
                scanPlainLine(cs2);
                int colon = scanColon;
                int ce = scanCe;
                int le = scanLe;
                if (colon >= 0) {
                    int ks = cs2, ke = colon;
                    while (ke > ks && (d[ke - 1] == ' ' || d[ke - 1] == '\t')) ke--;
                    if (ke > ks && matched < expected.length
                            && asciiKeyMatches(d, ks, ke, expected[matched])) {
                        int vs = colon + 1, ve = ce;
                        while (vs < ve && (d[vs] == ' ' || d[vs] == '\t')) vs++;
                        while (ve > vs && (d[ve - 1] == ' ' || d[ve - 1] == '\t')) ve--;
                        advancePastEol(le);
                        specVals[matched++] = parseInlineMapFastValue(vs, ve, keyCol, parentIndent,
                                ce < le);
                        continue;
                    }
                }
            }
            // Mismatch or special line: restore to line start, materialize Builder, finish normally.
            pos = saved;
            line = savedLine;
            var builder = materializeSpecBuilder(expected, specVals, matched);
            parseInlineMapEntries(builder, strict, null, false, keyCol, parentIndent);
            return finishBlockMap(builder, depth);
        }
        if (matched == expected.length) {
            return JqObject.ofArrays(expected, specVals, matched);
        }
        String[] ks = Arrays.copyOf(expected, matched);
        JqValue[] vs = Arrays.copyOf(specVals, matched);
        setPrevKeys(depth, ks);
        return JqObject.ofArrays(ks, vs, matched);
    }

    /**
     * Parse the continuation entries of an inline mapping: following lines at
     * exactly {@code keyCol} belong to the same mapping. Plain entries use
     * {@link #scanPlainLine}; special entries fall back to the String path.
     */
    private void parseInlineMapEntries(JqObject.Builder builder, boolean strict,
            Set<String> explicitKeys, boolean pureUnique, int keyCol, int parentIndent) {
        for (;;) {
            int saved = pos;
            int savedLine = line;
            int r = nextContentIndent();
            if (r == -1) {
                pos = saved;
                line = savedLine;
                break;
            }
            int li = r >= 0 ? r : (-r - 2);
            if (li < keyCol || (r >= 0 && isSeqEntryAt(pos + li))) {
                pos = saved;
                line = savedLine;
                break;
            }
            // Deeper entries are rejected (SnakeYAML parity, like parseBlockMap)
            if (li > keyCol) {
                throw new YamlParseException("unexpected indentation in mapping", line);
            }
            int cs2 = pos + li;
            byte c0 = d[cs2];
            if ((c0 == '-' || c0 == '.') && isMarkerAt(cs2, lineEnd(cs2))) {
                pos = saved;
                line = savedLine;
                break;
            }
            pos = cs2;
            if (c0 != '?' && c0 != '!' && c0 != '&' && c0 != '*'
                    && c0 != '\'' && c0 != '"' && c0 != '{' && c0 != '[' && c0 != ':') {
                scanPlainLine(cs2);
                int colon = scanColon;
                int ce = scanCe;
                int le = scanLe;
                if (colon < 0) {
                    throw new YamlParseException("expected ':' in mapping entry", line);
                }
                int ks = cs2, ke = colon;
                while (ke > ks && (d[ke - 1] == ' ' || d[ke - 1] == '\t')) ke--;
                if (ke > ks && !(ke - ks == 2 && d[ks] == '<' && d[ks + 1] == '<')) {
                    int vs = colon + 1, ve = ce;
                    while (vs < ve && (d[vs] == ' ' || d[vs] == '\t')) vs++;
                    while (ve > vs && (d[ve - 1] == ' ' || d[ve - 1] == '\t')) ve--;
                    String key = JqValues.probeFieldName(d, ks, ke, probeHash);
                    boolean freshUnique = false;
                    if (key == null) {
                        key = admitKey(
                                new String(d, ks, ke - ks, java.nio.charset.StandardCharsets.UTF_8),
                                probeHash[0]);
                        freshUnique = lastKeyWasFresh;
                    }
                    if (!freshUnique) pureUnique = false;
                    int keyLine = line;
                    advancePastEol(le);
                    JqValue value = parseInlineMapFastValue(vs, ve, keyCol, parentIndent, ce < le);
                    if (pureUnique) {
                        builder.putUnchecked(key, value);
                    } else {
                        putExplicitMapEntry(builder, strict, explicitKeys, key, value, keyLine);
                    }
                    continue;
                }
            }
            pureUnique = false;
            String rawRest2 = readLine();
            String rawLine = stripLine(rawRest2);
            if (rawLine.isEmpty()) continue;
            MapEntry entry = splitKeyValue(rawLine);
            String k = unquoteKey(entry.key());
            if ("<<".equals(k)) {
                if (strict && explicitKeys == null) explicitKeys = initExplicitKeys(builder);
                applyMerge(builder::putIfAbsent, entry.value(), parentIndent);
                continue;
            }
            int keyLine = line - 1;
            JqValue val = parseInlineMapValue(entry.value(), keyCol, parentIndent,
                    hasTrailingComment(rawRest2));
            putExplicitMapEntry(builder, strict, explicitKeys, k, val, keyLine);
        }
    }

    /**
     * A value inside an inline (`- key: ...`) mapping. Block scalar headers use
     * the key column as their indent base (explicit `|2` counts from the keys,
     * suite 4WA9 parity); everything else uses the outer indent.
     * An empty value looks for nested blocks at the key column, so following
     * keys at the same column stay siblings instead of nesting (issue #134).
     */
    private JqValue parseInlineMapValue(String inline, int keyCol, int parentIndent, boolean commented) {
        if (!inline.isEmpty() && isBlockScalarHeader(inline)) {
            return parseInlineValue(inline, keyCol, true, true);
        }
        if (inline.isEmpty()) {
            return nestedBlockOrNull(keyCol, true);
        }
        return parseMapValue(inline, parentIndent, commented);
    }

    /**
     * Parse an explicit `? key` entry (suite #97: 2XXW/35KP/5WE3/X8DW/S9E8 and
     * siblings). The key fragment folds like a value and must resolve to a
     * string (block scalars unfolded, tags/anchors honored); anything else is
     * a complex key. A following `:` line at the same indent (blank and
     * comment lines skipped) supplies the value, else null.
     */
    private Set<String> parseExplicitEntry(JqObject.Builder builder,
            boolean strict, Set<String> explicitKeys, String rawLine, String rawRest, int indent) {
        String keyFirst = rawLine.length() == 1 ? "" : rawLine.substring(1).strip();
        // A `- ` entry cannot be an explicit key (suite Y79Y/007).
        if (keyFirst.equals("-") || keyFirst.startsWith("- ") || keyFirst.startsWith("-\t")) {
            throw new YamlParseException("complex mapping keys are not supported", line - 1);
        }
        JqValue keyNode = keyFirst.isEmpty() ? JqString.of("")
                : parseValueText(keyFirst, indent, true, hasTrailingComment(rawRest),
                        Integer.MAX_VALUE);
        if (!keyNode.isString()) {
            throw new YamlParseException("complex mapping keys are not supported", line - 1);
        }
        String key = keyNode.stringValue();
        String vtext = null;
        boolean hasValue = false;
        boolean commentedValue = false;
        boolean valueIsSeq = false;
        int valueDashCol = 0;
        int saved = pos;
        int savedLine = line;
        if (skipBlankAndComments() && peekIndent() == indent) {
            int lineStart = pos;
            int p = lineStart + indent;
            if (p < end && d[p] == ':'
                    && (p + 1 >= end || d[p + 1] == ' ' || d[p + 1] == '\t'
                        || d[p + 1] == '\n' || d[p + 1] == '\r')) {
                pos = p + 1;
                while (pos < end && (d[pos] == ' ' || d[pos] == '\t')) pos++;
                if (pos < end && d[pos] == '-' && (pos + 1 >= end || d[pos + 1] == ' '
                        || d[pos + 1] == '\t' || d[pos + 1] == '\n' || d[pos + 1] == '\r')) {
                    // An explicit value opening with `- ` is a block sequence
                    // (probe: `? k` + `: - one` nests, while implicit
                    // `key: - a` throws in SnakeYAML — deliberate asymmetry).
                    valueDashCol = pos - lineStart;
                    valueIsSeq = true;
                }
                String vraw = readLine();
                vtext = stripLine(vraw);
                commentedValue = hasTrailingComment(vraw);
                hasValue = true;
            } else {
                pos = saved;
                line = savedLine;
            }
        } else {
            pos = saved;
            line = savedLine;
        }
        if ("<<".equals(key)) {
            if (hasValue) {
                if (strict && explicitKeys == null) explicitKeys = initExplicitKeys(builder);
                applyMerge(builder::putIfAbsent, vtext, indent);
            }
            return explicitKeys;
        }
        int keyLine = line - 1;
        JqValue value;
        if (!hasValue) {
            value = JqNull.NULL;
        } else if (valueIsSeq) {
            value = parseExplicitSeqValue(vtext, indent, valueDashCol, commentedValue);
        } else {
            value = parseMapValue(vtext, indent, commentedValue);
        }
        putExplicitMapEntry(builder, strict, explicitKeys, key, value, keyLine);
        return explicitKeys;
    }

    /**
     * An explicit `: - ...` value: first item inline, following `- ` lines at
     * the dash column continue (suite 5WE3/A2M4 parity). A tab between the
     * value dash and a nested dash is illegal separation (Y79Y/004 parity).
     */
    private JqValue parseExplicitSeqValue(String vtext, int indent, int dashCol, boolean commented) {
        return parseNestedInlineSeq(vtext, indent, dashCol, commented);
    }

    /**
     * Offset of a ` #`-style comment opener in [s, e), or e. Byte mirror of
     * {@link #stripComment(String)} (quote- and escape-aware, no allocation).
     */
    private static int commentStart(byte[] d, int s, int e) {
        // Fast path: lines with no '#' skip the full YAML 1.2 state machine.
        boolean hasHash = false;
        for (int i = s; i < e; i++) {
            if (d[i] == '#') {
                hasHash = true;
                break;
            }
        }
        if (!hasHash) return e;
        boolean sq = false, dq = false, esc = false;
        boolean nodeStart = true, inPlain = false, inProperty = false;
        int flowDepth = 0;
        for (int i = s; i < e; i++) {
            byte c = d[i];
            if (sq) {
                if (c == '\'') {
                    if (i + 1 < e && d[i + 1] == '\'') {
                        i++;
                    } else {
                        sq = false;
                    }
                }
                continue;
            }
            if (dq) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') dq = false;
                continue;
            }
            if (c == '#' && i > s
                    && (d[i - 1] == ' ' || d[i - 1] == '\t')) {
                return i;
            }
            if (c == ' ' || c == '\t') {
                if (inProperty) {
                    inProperty = false;
                    nodeStart = true;
                }
                continue;
            }
            if (inProperty) continue;
            if (nodeStart) {
                if (c == '\'' || c == '"') {
                    if (c == '\'') sq = true;
                    else dq = true;
                    nodeStart = false;
                    inPlain = false;
                    continue;
                }
                if (c == '!' || c == '&') {
                    inProperty = true;
                    nodeStart = false;
                    continue;
                }
                if ((c == '-' || c == '?') && isSpaceByteAt(d, i + 1, e)) {
                    continue;
                }
                if (c == ':' && isSpaceByteAt(d, i + 1, e)) {
                    continue;
                }
                if (c == '[' || c == '{') {
                    flowDepth++;
                    continue;
                }
                nodeStart = false;
                inPlain = true;
                continue;
            }
            boolean colonDelimiter = c == ':'
                    && (flowDepth > 0 || isSpaceByteAt(d, i + 1, e));
            if (colonDelimiter) {
                nodeStart = true;
                inPlain = false;
                continue;
            }
            if (flowDepth > 0) {
                if (c == ',') {
                    nodeStart = true;
                    inPlain = false;
                } else if (c == '[' || c == '{') {
                    flowDepth++;
                    nodeStart = true;
                    inPlain = false;
                } else if (c == ']' || c == '}') {
                    flowDepth--;
                    nodeStart = false;
                    inPlain = flowDepth == 0;
                }
            }
        }
        return e;
    }

    private static boolean isSpaceByteAt(byte[] d, int index, int e) {
        return index >= e || d[index] == ' ' || d[index] == '\t';
    }

    /** True when a trailing odd-backslash + tab gap needs the String path (DE56). */
    private static boolean hasTrailingGap(byte[] d, int s, int e) {
        int ge = e;
        while (ge > s && (d[ge - 1] == ' ' || d[ge - 1] == '\t')) ge--;
        int bs = 0;
        while (bs < ge - s && d[ge - 1 - bs] == '\\') bs++;
        if (bs % 2 == 0) return false;
        for (int k = ge; k < e; k++) {
            if (d[k] == '\t') return true;
        }
        return false;
    }

    /**
     * Byte-range fast path for unambiguous single-line plain scalars:
     * canonical decimal longs ({@code 0}, {@code -?[1-9][0-9]{0,17}}),
     * canonical lowercase {@code true}/{@code false}/{@code null}/{@code ~},
     * and clean plain strings (deferred via {@link JqString#deferredBytes}
     * with no value substring or conversion scans).
     *
     * <p>Conservative by design — anything ambiguous (floats, non-canonical
     * ints/booleans that attach source text, short bool-initial words, escapes
     * needing JSON quoting, inline mapping colons, or multi-line continuations)
     * returns {@code null} so the materializing path produces identical
     * results. A trailing comment terminates plain scalars (BF9H parity), so
     * {@code commented == true} skips the continuation lookahead.</p>
     */
    private JqValue tryParsePlainScalarFast(int vs, int ve, int indent, int foldSeqIndent,
            boolean plainStrict, boolean commented) {
        if (vs >= ve) return null;
        int len = ve - vs;
        byte c0 = d[vs];
        // Fast path 0: escape-free single-line quoted scalar ("..." or '...').
        // A single-line closed quoted scalar never folds following lines.
        if (c0 == '"' || c0 == '\'') {
            if (len < 2 || d[ve - 1] != c0) return null;
            if (c0 == '"') {
                for (int k = vs + 1; k < ve - 1; k++) {
                    int b = d[k] & 0xFF;
                    if (b == '"' || b == '\\' || b < 0x20 || b == 0x7f) return null;
                }
            } else {
                for (int k = vs + 1; k < ve - 1; k++) {
                    int b = d[k] & 0xFF;
                    if (b == '\'' || b == '"' || b == '\\' || b < 0x20 || b == 0x7f) return null;
                }
            }
            return JqString.deferredBytes(d, vs + 1, ve - 1, false);
        }
        // Fast path 1: canonical decimal integer (0, or -?[1-9][0-9]{0,17}),
        // canonical decimal float (single-conversion integer folding, no trailing zeros),
        // or guaranteed-string positive digit-prefixed plain scalar (e.g. `8g`, `2026-12-17`).
        if ((c0 >= '0' && c0 <= '9') || c0 == '-') {
            boolean neg = c0 == '-';
            int p = neg ? vs + 1 : vs;
            if (p >= ve) return null;
            byte first = d[p];
            if (first == '0') {
                if (p + 1 == ve) {
                    if (neg) return null; // `-0` resolves as float (-0.0)
                    if (!commented && valueContinues(indent, foldSeqIndent, plainStrict)) return null;
                    return JqNumber.of(0L);
                }
                if (d[p + 1] == '.') {
                    return tryParseCanonicalFloat(0L, 1, p + 2, ve, neg, indent, foldSeqIndent,
                            plainStrict, commented);
                }
                return null;
            }
            if (first >= '1' && first <= '9') {
                long val = first - '0';
                int k = p + 1;
                while (k < ve) {
                    byte b = d[k];
                    int digit = b - '0';
                    if (digit >= 0 && digit <= 9) {
                        if (k - p >= 18) return null;
                        val = val * 10 + digit;
                        k++;
                        continue;
                    }
                    if (b == '.') {
                        return tryParseCanonicalFloat(val, k - p, k + 1, ve, neg,
                                indent, foldSeqIndent, plainStrict, commented);
                    }
                    // Positive [1-9][0-9]* followed by a char that cannot continue any
                    // YAML int (`_`, `:`) or float (`.`, `_`, `e`, `E`) is always a string.
                    if (!neg && b != '_' && b != ':' && b != 'e' && b != 'E') {
                        return tryDeferPlainString(vs, ve, indent, foldSeqIndent, plainStrict, commented);
                    }
                    return null;
                }
                if (!commented && valueContinues(indent, foldSeqIndent, plainStrict)) return null;
                return JqNumber.of(neg ? -val : val);
            }
            return null;
        }
        // Fast path 2: canonical lowercase boolean / null keywords (no sourceText).
        if (c0 == '~' && len == 1) {
            if (!commented && valueContinues(indent, foldSeqIndent, plainStrict)) return null;
            return JqNull.NULL;
        }
        if (len <= 5) {
            if (len == 4 && c0 == 't' && d[vs + 1] == 'r' && d[vs + 2] == 'u' && d[vs + 3] == 'e') {
                if (!commented && valueContinues(indent, foldSeqIndent, plainStrict)) return null;
                return JqBoolean.TRUE;
            }
            if (len == 5 && c0 == 'f' && d[vs + 1] == 'a' && d[vs + 2] == 'l'
                    && d[vs + 3] == 's' && d[vs + 4] == 'e') {
                if (!commented && valueContinues(indent, foldSeqIndent, plainStrict)) return null;
                return JqBoolean.FALSE;
            }
            if (len == 4 && c0 == 'n' && d[vs + 1] == 'u' && d[vs + 2] == 'l' && d[vs + 3] == 'l') {
                if (!commented && valueContinues(indent, foldSeqIndent, plainStrict)) return null;
                return JqNull.NULL;
            }
        }
        // Fast path 3: plain deferred string. Every YAML bool/null keyword is
        // <= 5 bytes, so longer t/f/y/n/o-initial values are unambiguously strings.
        if (c0 < 0 || c0 == '_' || c0 == '$' || c0 == '/') {
            // Non-ASCII UTF-8 lead byte, '_', '$', or '/': never a keyword/number/indicator.
        } else if ((c0 >= 'a' && c0 <= 'z') || (c0 >= 'A' && c0 <= 'Z')) {
            if (len <= 5) {
                switch (c0 | 0x20) {
                    case 't', 'f', 'y', 'n', 'o':
                        return null;
                    default:
                        break;
                }
            }
        } else {
            return null;
        }
        return tryDeferPlainString(vs, ve, indent, foldSeqIndent, plainStrict, commented);
    }

    /**
     * Exact fast path for canonical decimal floats ({@code -?(0|[1-9][0-9]*)\.[0-9]*[1-9]}
     * with {@code intDigits <= 7} and {@code <= 15} total digits, no trailing zeros).
     * Single-conversion integer folding ({@code (double) unscaled / POW10[fracDigits]})
     * is bit-identical to {@code Double.parseDouble}, preserves exact {@code decimalValue()}
     * and plain {@code toJsonString()}, and requires no {@code sourceText}.
     */
    private JqValue tryParseCanonicalFloat(long intPart, int intDigits, int fracStart, int ve,
            boolean neg, int indent, int foldSeqIndent, boolean plainStrict, boolean commented) {
        int fracDigits = ve - fracStart;
        if (fracDigits < 1 || intDigits > 7 || intDigits + fracDigits > 15) return null;
        if (d[ve - 1] == '0') return null;
        // Values with |v| < 1e-3 format as `X.0E-k` in Double.toString, which adds a
        // trailing zero to BigDecimal.valueOf(d) (e.g. `0.0001` -> scale 5 `0.00010`).
        // Keep fast path strictly in Java's plain Double.toString range [1e-3, 1e7).
        if (intPart == 0 && fracDigits > 3
                && d[fracStart] == '0' && d[fracStart + 1] == '0' && d[fracStart + 2] == '0') {
            return null;
        }
        long unscaled = intPart;
        for (int k = fracStart; k < ve; k++) {
            int digit = d[k] - '0';
            if (digit < 0 || digit > 9) return null;
            unscaled = unscaled * 10 + digit;
        }
        if (!commented && valueContinues(indent, foldSeqIndent, plainStrict)) return null;
        double v = (double) unscaled / POW10[fracDigits];
        return JqNumber.of(neg ? -v : v, true);
    }

    /** Defer a clean single-line plain string range; rejects JSON-escapable bytes and `: ` colons. */
    private JqValue tryDeferPlainString(int vs, int ve, int indent, int foldSeqIndent,
            boolean plainStrict, boolean commented) {
        // JSON-special bytes disqualify: the zero-copy serializer writes
        // deferred ranges verbatim, so `"`, `\` and controls must escape via
        // the materializing path (suite 4V8U/RZT7 parity).
        for (int k = vs; k < ve; k++) {
            int c = d[k] & 0xFF;
            if (c == '"' || c == '\\' || c < 0x20 || c == 0x7f) return null;
            if (c == ':' && (k + 1 >= ve || d[k + 1] == ' ' || d[k + 1] == '\t')) return null;
        }
        if (!commented && valueContinues(indent, foldSeqIndent, plainStrict)) return null;
        return JqString.deferredBytes(d, vs, ve, false);
    }

    /**
     * Byte-range deferral for a sequence item whose stripped rest starts at
     * {@code lineStart + contentCol}. Returns the deferred value or null.
     * The stripped text gates cheaply (first character); ranges recompute
     * from the source so comments, trailing whitespace, and gap tails route
     * to the materializing path with identical results.
     */
    private JqValue tryDeferSeqItem(int lineStart, int contentCol, String rest, int indent,
            int foldSeqIndent, boolean plainStrict) {
        if (rest.isEmpty()) return null;
        char r0 = rest.charAt(0);
        if (r0 == '"' || r0 == '\'' || r0 == '{' || r0 == '[' || r0 == '|' || r0 == '>'
                || r0 == '&' || r0 == '*' || r0 == '!' || r0 == '?' || r0 == '-') {
            return null;
        }
        int cs = lineStart + contentCol;
        int le = lineEnd(lineStart);
        int ce = commentStart(d, cs, le);
        int ve = ce;
        while (ve > cs && (d[ve - 1] == ' ' || d[ve - 1] == '\t')) ve--;
        if (hasTrailingGap(d, cs, ve)) return null;
        return tryParsePlainScalarFast(cs, ve, indent, foldSeqIndent, plainStrict, ce < le);
    }

    /**
     * True when a plain value at {@code indent} would fold following lines
     * (same rules as the materializing path, read-only): a deeper plain line,
     * paragraph or direct. Sequence lines continue only past
     * {@code foldSeqIndent} (AB8U parity); map values never fold them.
     */
    private boolean valueContinues(int indent, int foldSeqIndent, boolean plainStrict) {
        int p = pos;
        int e = end;
        byte[] data = this.d;
        int limit = plainStrict ? Math.min(indent, foldSeqIndent) : indent - 1;
        // Inline fast peek: skip blank/comment lines and return false immediately
        // when the next content line has <= limit leading spaces (no save/restore).
        while (p < e) {
            int sp = 0;
            while (p + sp < e && data[p + sp] == ' ') {
                sp++;
                if (sp > limit) break;
            }
            int q = p + sp;
            if (q >= e) return false;
            byte c = data[q];
            if (c == '\n') {
                p = q + 1;
                continue;
            }
            if (c == '\r') {
                p = (q + 1 < e && data[q + 1] == '\n') ? q + 2 : q + 1;
                continue;
            }
            if (c == '#') {
                p = q + 1;
                while (p < e && data[p] != '\n' && data[p] != '\r') p++;
                if (p < e) {
                    p = (data[p] == '\r' && p + 1 < e && data[p + 1] == '\n') ? p + 2 : p + 1;
                }
                continue;
            }
            if (sp <= limit && c != '\t') return false;
            break;
        }
        if (p >= e) return false;
        int saved = pos;
        int savedLine = line;
        try {
            if (!skipBlankAndComments()) return false;
            int li = peekIndent();
            if (plainStrict) {
                if (li <= indent && li <= foldSeqIndent) return false;
            } else if (li < indent) {
                return false;
            }
            int le = lineEnd(pos);
            int kind = classifyLine(pos, le);
            if (kind == LINE_PLAIN) return plainStrict ? li > indent : li >= indent;
            if (kind == LINE_SEQ) {
                int cs = contentStart(d, pos, le);
                return cs - pos > foldSeqIndent;
            }
            return false;
        } finally {
            pos = saved;
            line = savedLine;
        }
    }

    /** Split a `key: value` line at the first top-level `: ` (flow-aware). */
    private MapEntry splitKeyValue(String rawLine) {
        int i = findMappingColon(rawLine);
        if (i < 0) {
            throw new YamlParseException("expected ':' in mapping entry", line - 1);
        }
        String key = rawLine.substring(0, i).strip();
        if (key.startsWith("{") || key.startsWith("[")) {
            throw new YamlParseException("complex mapping keys are not supported", line - 1);
        }
        return new MapEntry(key, rawLine.substring(i + 1).strip());
    }

    private record MapEntry(String key, String value) {}

    /** Strip quotes from a mapping key (single/double), else resolve prefixes.
     * Callers pass pre-stripped keys (splitKeyValue strips both parts). */
    private String unquoteKey(String key) {
        String t = key;
        if (t.length() >= 2) {
            char q = t.charAt(0);
            if ((q == '\'' || q == '"') && t.charAt(t.length() - 1) == q) {
                return unquoteScalar(t.substring(1, t.length() - 1), q, line);
            }
        }
        return resolveKeyPrefixes(t);
    }

    /**
     * Strip leading tag (`!...`) and anchor (`&name`) prefixes from a mapping key.
     * Anchors on keys register the final key string (suite 7BMT/ZH7C/E76Z parity);
     * alias keys (`*name`) resolve to the anchored scalar (suite 26DV parity).
     * Quoted keys never reach here (handled above).
     */
    private String resolveKeyPrefixes(String key) {
        // Fast path: ordinary keys intern directly (single comparison).
        if (!key.isEmpty()) {
            char c0 = key.charAt(0);
            if (c0 != '!' && c0 != '&' && c0 != '*') {
                return internKey(key);
            }
        }
        String t = key;
        String anchorName = null;
        for (;;) {
            if (t.startsWith("!")) {
                int sp = indexOfWs(t);
                // A lone tag coerces its empty to the tagged type (str -> "",
                // suite WZ62 parity with LE5A values).
                if (sp < 0) {
                    return "str".equals(normalizeTag(t)) ? internKey("") : internKey(t);
                }
                t = t.substring(sp).strip();
            } else if (t.startsWith("&")) {
                int sp = indexOfWs(t);
                if (sp < 0) return internKey(t);
                anchorName = t.substring(1, sp);
                t = t.substring(sp).strip();
            } else if (t.startsWith("*")) {
                // Anchors cannot sit on alias keys either (suite SU74: `&b *alias`).
                if (anchorName != null) {
                    throw new YamlParseException("anchor on alias", line);
                }
                int sp = indexOfWs(t);
                String alias = sp < 0 ? t.substring(1) : t.substring(1, sp);
                JqValue v = getAnchor(alias);
                if (v != null && v.isString()) {
                    String rest = sp < 0 ? "" : t.substring(sp).strip();
                    if (rest.isEmpty()) {
                        return internKey(v.stringValue());
                    }
                }
                return internKey(t);
            } else {
                break;
            }
        }
        // Bare remainder, possibly quoted (`&a6 'key6'`): unquote if needed
        String resolved = t;
        if (t.length() >= 2) {
            char q = t.charAt(0);
            if ((q == '\'' || q == '"') && t.charAt(t.length() - 1) == q) {
                resolved = unquoteScalar(t.substring(1, t.length() - 1), q, line);
            }
        }
        String interned = internKey(resolved);
        if (anchorName != null) {
            putAnchor(anchorName, JqString.of(resolved));
        }
        return interned;
    }

    /** Index of first space/tab, or -1. */
    private static int indexOfWs(String t) {
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == ' ' || c == '\t') return i;
        }
        return -1;
    }

    /** Intern a mapping key through the shared table (reference equality downstream). */
    private static String internKey(String key) {
        return JqValues.internFieldName(key);
    }

    /**
     * Admit a materialized plain key to the shared intern table on repeat
     * sighting (see {@link #seenKeyHashes}). First sightings return the
     * given string as-is (it is retained by the document regardless, so
     * nothing is allocated here beyond what the document needs).
     * A full probe window evicts its last slot (steady-state turnover —
     * never degrades to admit-everything); evicted keys simply re-enter
     * as first sightings.
     */
    private String admitKey(String raw, int h) {
        int[] table = seenKeyHashes;
        int mask;
        if (table == null) {
            int cap = seenTableSize(inputLength);
            table = new int[cap];
            seenKeyHashes = table;
            mask = cap - 1;
            seenMask = mask;
        } else {
            mask = seenMask;
        }
        int m = h;
        if (raw.length() == 8) {
            // For exactly 8 bytes the intern word hash overlaps w0/wLast and
            // collapses tail-byte variants into a few ints; fold the last
            // char into unused bits so common keys stay distinct in this
            // int-only seen table (the intern table itself resolves
            // collisions by full bytes).
            m ^= raw.charAt(7) << 16;
        }
        if (m == 0) m = 1; // reserve 0 as the empty-slot marker
        int s = mixHash(m) & mask;
        for (int i = 0; i < SEEN_PROBES; i++) {
            int slot = (s + i) & mask;
            int v = table[slot];
            if (v == m) {
                lastKeyWasFresh = false;
                return JqValues.internFieldName(raw); // repeat — admit
            }
            if (v == 0) {
                table[slot] = m;
                lastKeyWasFresh = !seenKeyEvicted;
                return raw;
            }
        }
        // Probe window full: grow up to SEEN_MAX_CAPACITY while eviction-free
        // so large flat unique-key maps skip Builder's hash index.
        if (!seenKeyEvicted && table.length < SEEN_MAX_CAPACITY && growSeenKeyTable(m)) {
            lastKeyWasFresh = true;
            return raw;
        }
        // Fallback: evict the last slot and disable unchecked first-sighting shortcut.
        seenKeyEvicted = true;
        lastKeyWasFresh = false;
        table[(s + SEEN_PROBES - 1) & mask] = m;
        return raw;
    }

    private boolean growSeenKeyTable(int pendingHash) {
        int[] old = seenKeyHashes;
        int newCap = old.length << 1;
        int newMask = newCap - 1;
        int[] grown = new int[newCap];
        for (int v : old) {
            if (v == 0) continue;
            if (!insertSeenHash(grown, newMask, v)) return false;
        }
        if (!insertSeenHash(grown, newMask, pendingHash)) return false;
        seenKeyHashes = grown;
        seenMask = newMask;
        return true;
    }

    private static boolean insertSeenHash(int[] table, int mask, int m) {
        int s = mixHash(m) & mask;
        for (int i = 0; i < SEEN_PROBES; i++) {
            int slot = (s + i) & mask;
            if (table[slot] == 0) {
                table[slot] = m;
                return true;
            }
        }
        return false;
    }

    private static int seenTableSize(int len) {
        if (len <= 2048) return 256;
        if (len <= 8192) return 1024;
        return 4096;
    }

    /** Multiplicative hash spread (same construction as the intern tables). */
    private static int mixHash(int h) {
        h *= 0x9E3779B1;
        return h ^ (h >>> 16);
    }

    /**
     * Parse a mapping value's first-line text: nested block, gathered
     * multi-line scalar, or single-line value. {@code indent} is the enclosing map's.
     * A same-indent sequence entry nests (indentless `key:` + `- x`).
     */
    private JqValue parseMapValue(String inline, int indent, boolean commented) {
        if (inline.isEmpty()) {
            return nestedBlockOrNull(indent, true);
        }
        // Map values never fold `- ` lines (conservative: same-or-deeper
        // entries terminate for the outer loops to judge).
        return parseValueText(inline, indent, true, commented, Integer.MAX_VALUE);
    }

    /**
     * Parse a first-line value fragment: gather quoted/flow continuations,
     * fold plain continuations, then dispatch through prefixes.
     * {@code sameIndentSeq} selects the nested-block rule (mapping values nest
     * same-indent sequences; sequence items treat them as siblings).
     */
    private JqValue parseValueText(String first, int indent, boolean sameIndentSeq, boolean firstCommented,
            int foldSeqIndent) {
        char c0 = first.charAt(0);
        if (c0 == '"' || c0 == '\'' || c0 == '{' || c0 == '['
                || c0 == '|' || c0 == '>' || c0 == '&' || c0 == '*' || c0 == '!') {
            return parseInlineValue(first, indent, sameIndentSeq, true);
        }
        // A trailing comment completes the scalar: no folding past it (BF9H parity)
        String folded = firstCommented ? null : foldPlainContinuation(first, indent, foldSeqIndent);
        if (folded != null) {
            return convertScalar(folded, null, line);
        }
        return convertScalar(first, null, line);
    }

    /**
     * Fold following deeper-indented lines into a plain scalar. Returns null when
     * there is no continuation. Comment lines terminate (SnakeYAML parity);
     * markers, explicit keys and new mapping entries do too. A deeper `- ` line
     * folds as literal text (suite AB8U + probe parity); same-or-less indented
     * entries terminate. A trailing comment on a consumed line completes the
     * scalar (suite BF9H: nothing may follow a comment-terminated plain line).
     */
    private String foldPlainContinuation(String first, int indent, int foldSeqIndent) {
        StringBuilder sb = null;
        boolean pendingBlank = false;
        for (;;) {
            if (pos >= end) break;
            int le = lineEnd(pos);
            int kind = classifyLine(pos, le);
            if (kind == LINE_BLANK) {
                // Paragraph break only if deeper content follows (look past the break)
                int q = le;
                if (q < end && d[q] == '\r') q++;
                if (q < end && d[q] == '\n') q++;
                int qi = 0;
                while (q + qi < end && d[q + qi] == ' ') qi++;
                if (q + qi < end && d[q + qi] != '\n' && d[q + qi] != '\r' && qi > indent) {
                    pendingBlank = true;
                    advanceTo(q);
                    continue;
                }
                break;
            }
            int cs;
            if (kind == LINE_SEQ) {
                // Deeper entries fold as text (kept with their `- ` prefix);
                // entries at or below the fold indent terminate instead.
                cs = contentStart(d, pos, le);
                if (cs - pos <= foldSeqIndent) break;
            } else {
                if (kind != LINE_PLAIN) break;
                cs = contentStart(d, pos, le);
                if (cs - pos <= indent) break;
            }
            if (sb == null) {
                sb = new StringBuilder(first);
            }
            if (pendingBlank) {
                sb.append('\n');
                pendingBlank = false;
            } else {
                sb.append(' ');
            }
            pos = cs;
            String line = readLine();
            sb.append(stripComment(line).strip());
            if (hasTrailingComment(line)) {
                break;
            }
        }
        return sb == null ? null : sb.toString();
    }

    /**
     * Strip a value first-line: comment + surrounding whitespace, except a
     * trailing odd-backslash + tab-bearing gap is restored as a `\t` escape
     * (suite DE56/02,03: `\` + TAB at line end is literal, and downstream
     * escape handling decodes it; plain values are unaffected since the rule
     * only fires for quote-starting lines and backslash-bearing tails).
     */
    private static String stripLine(String raw) {
        String noComment = stripComment(raw);
        String s = noComment.strip();
        if (s.isEmpty() || (s.charAt(0) != '"' && s.charAt(0) != '\'')) return s;
        int e = noComment.length();
        while (e > 0 && (noComment.charAt(e - 1) == ' ' || noComment.charAt(e - 1) == '\t')) e--;
        int bs = 0;
        while (bs < e && noComment.charAt(e - 1 - bs) == '\\') bs++;
        String ws = noComment.substring(e);
        if (bs % 2 == 1 && ws.indexOf('\t') >= 0) {
            int st = 0;
            while (st < e - bs
                    && (noComment.charAt(st) == ' ' || noComment.charAt(st) == '\t')) st++;
            return noComment.substring(st, e - bs) + "\\t";
        }
        return s;
    }

    /** True when the line carries a trailing ` #comment` (outside quotes). */
    private static boolean hasTrailingComment(String line) {
        // Fast path: most lines hold no '#' at all (single intrinsic scan).
        if (line.indexOf('#') < 0) return false;
        boolean sq = false, dq = false, esc = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (esc) esc = false;
            else if (c == '\\' && dq) esc = true;
            else if (c == '\'' && !dq) sq = !sq;
            else if (c == '"' && !sq) dq = !dq;
            else if (c == '#' && !sq && !dq && i > 0
                    && (line.charAt(i - 1) == ' ' || line.charAt(i - 1) == '\t')) {
                return true;
            }
        }
        return false;
    }

    /** Move pos to q, counting any line breaks crossed. */
    private void advanceTo(int q) {
        while (pos < q) {
            if (d[pos] == '\n') line++;
            else if (d[pos] == '\r') {
                line++;
                if (pos + 1 < q && d[pos + 1] == '\n') pos++;
            }
            pos++;
        }
    }

    /** Merge-expansion into list assembly (replace-in-place, like Builder.put). */
    private void applyMerge(java.util.function.BiConsumer<String, JqValue> put, String inline,
            int indent) {
        JqValue mergeValue = inline.isEmpty() ? parseNestedMerge(indent) : parseInlineValue(inline, indent, true, true);
        if (mergeValue instanceof JqObject obj) {
            obj.forEach(put);
        } else if (mergeValue instanceof JqArray arr) {
            for (JqValue item : arr) {
                if (item instanceof JqObject obj) {
                    obj.forEach(put);
                }
            }
        }
    }

    /** A `<<` with no inline value takes the nested block on following lines. */
    private JqValue parseNestedMerge(int indent) {
        int saved = pos;
        int savedLine = line;
        if (skipBlankAndComments() && peekIndent() > indent) {
            return parseBlockNode(indent, true, true);
        }
        pos = saved;
        line = savedLine;
        return JqNull.NULL;
    }

    // ========================================================================
    //  Inline values and multi-line gathering
    // ========================================================================

    /**
     * Complete a first-line fragment that may continue on following lines:
     * quoted scalars (until the closing quote), flow collections (until balanced),
     * anything else returned as-is. Joins flow lines with a space (YAML folding).
     */
    private String gatherValueText(String first, int indent, boolean quotedGate) {
        if (first.isEmpty()) return first;
        char c0 = first.charAt(0);
        if (c0 == '"' || c0 == '\'') {
            checkQuotedTrailing(first, c0);
            return gatherQuoted(first, c0, indent, quotedGate);
        }
        if (c0 == '{' || c0 == '[') {
            return gatherFlow(first, indent);
        }
        return first;
    }

    /**
     * Reject trailing content after a quoted scalar closed on its first line
     * (suite Q4CL/JY7Z/ZL4Z parity: `"quoted2" trailing`, `}in: valid`-class
     * junk). Callers pre-strip comments, so any remainder is real junk —
     * including `#...` without separation space (suite SU5Z parity).
     */
    private static void checkQuotedTrailing(String first, char quote) {
        int close = closingQuote(first, quote, 1);
        if (close >= 0 && !first.substring(close + 1).isBlank()) {
            throw new YamlParseException("trailing content after quoted scalar", -1);
        }
    }

    /** Index of the closing quote (escape-aware, `''`-aware), or -1. */
    private static int closingQuote(String text, char quote, int from) {
        for (int i = from; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote == '"' && c == '\\') {
                i++;
            } else if (c == quote) {
                if (quote == '\'' && i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                    i++;
                } else {
                    return i;
                }
            }
        }
        return -1;
    }

    /** Gather a possibly multi-line quoted scalar; folding like plain scalars.
     * Quotes delimit unambiguously: consume until close (blank and comment
     * lines inside quotes are content), erroring only at EOF. A trailing
     * backslash escapes the line break itself (double quotes only), joining
     * the next line directly; other breaks fold to a space. A document marker
     * line aborts gathering (suite 5TRB: markers recognized mid-quote). */
    /**
     * Gather continuations. When {@code gate} (map/sequence values only — bare
     * document scalars are exempt, suite 7A4E/NP9H/Q8AD/PRH3/TL85/6WPF/9MQT/KSS4
     * vs QB6E/JKF3/DK95 parity), non-blank continuations must stay deeper than
     * the enclosing indent (spaces only; suite DK95/01), except a lone closing
     * quote line (suite 6WPF).
     */
    private String gatherQuoted(String first, char quote, int indent, boolean gate) {
        if (isClosedQuote(first, quote)) return first;
        String continued = quote == '"' ? stripContinuation(first) : null;
        StringBuilder sb = new StringBuilder(continued != null ? continued : first);
        boolean prevContinued = continued != null;
        boolean prevBreak = false;
        for (;;) {
            if (pos >= end) {
                throw new YamlParseException("unterminated quoted scalar", line);
            }
            if (classifyLine(pos, lineEnd(pos)) == LINE_MARKER) {
                throw new YamlParseException("document marker inside quoted scalar", line);
            }
            int le = lineEnd(pos);
            int kind = classifyLine(pos, le);
            String rawLine = readLine();
            String content = rawLine.strip();
            // A trailing backslash followed by a tab is a literal gap
            // (`\<TAB>` escape at line end, suite DE56/02,03 — SnakeYAML-load
            // throws here, suite oracle wins): drop the backslash, keep the
            // tab, and fold normally (no continuation). Plain trailing
            // backslashes still continue (565N parity).
            boolean literalGap = false;
            {
                int re = rawLine.length();
                while (re > 0 && rawLine.charAt(re - 1) == ' ') re--;
                if (re >= 2 && rawLine.charAt(re - 1) == '\t'
                        && rawLine.charAt(re - 2) == '\\'
                        && (re < 3 || rawLine.charAt(re - 3) != '\\')) {
                    int gs = 0;
                    while (gs < re - 2 && (rawLine.charAt(gs) == ' ' || rawLine.charAt(gs) == '\t')) {
                        gs++;
                    }
                    content = rawLine.substring(gs, re - 2) + '\t';
                    literalGap = true;
                }
            }
            // A zero-indent continuation at root indent ends the quote region
            // (suite QB6E/JKF3 parity: `"a` + `b` at base is an error; tabs do
            // not count toward indent, suite DK95/01 parity). Blanks and
            // comment lines inside quotes are content, as is a lone
            // closing-quote line (suite 6WPF parity).
            if (gate && kind != LINE_BLANK && kind != LINE_COMMENT
                    && !content.equals("\"") && !content.equals("'")) {
                int ci = 0;
                while (ci < rawLine.length() && rawLine.charAt(ci) == ' ') ci++;
                if (ci <= indent) {
                    throw new YamlParseException("under-indented quoted continuation", line - 1);
                }
            }
            continued = literalGap ? null : quote == '"' ? stripContinuation(content) : null;
            String chunk;
            if (continued != null) {
                chunk = continued;
                sb.append(continued);
                prevBreak = false;
            } else if (content.isEmpty()) {
                chunk = "\n";
                sb.append('\n');
                prevBreak = true;
            } else if (prevContinued || prevBreak) {
                chunk = content;
                sb.append(content);
                prevBreak = false;
            } else {
                // The ' ' separator is quote-inert: scan content alone.
                chunk = content;
                sb.append(' ').append(content);
                prevBreak = false;
            }
            prevContinued = continued != null;
            if (chunkClosesScalar(chunk, quote)) return sb.toString();
        }
    }

    /**
     * True when a newly appended chunk closes the scalar (issue #159).
     * Scans only the chunk: every quote in the prior accumulation pairs
     * up (a lone one would already have closed, and boundary pairing is
     * impossible since a trailing quote is always the paired second half),
     * and appended chunks never end mid-escape (stripContinuation consumed
     * odd trailing backslashes; even runs are complete). This keeps
     * gathering linear instead of re-scanning the whole prefix per line.
     */
    private static boolean chunkClosesScalar(String chunk, char quote) {
        if (quote == '"') {
            boolean esc = false;
            for (int i = 0; i < chunk.length(); i++) {
                char c = chunk.charAt(i);
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') return true;
            }
            return false;
        }
        for (int i = 0; i < chunk.length(); i++) {
            if (chunk.charAt(i) == '\'') {
                if (i + 1 < chunk.length() && chunk.charAt(i + 1) == '\'') i++;
                else return true;
            }
        }
        return false;
    }

    /**
     * Strip one trailing backslash for line continuation, or return null when
     * the line does not continue (even backslash runs are literals).
     */
    private static String stripContinuation(String content) {
        int bs = 0;
        while (bs < content.length() && content.charAt(content.length() - 1 - bs) == '\\') {
            bs++;
        }
        if (bs % 2 == 0) return null;
        return content.substring(0, content.length() - 1);
    }

    /** True when the text holds a complete quoted scalar (closing quote present). */
    private static boolean isClosedQuote(String text, char quote) {
        if (text.length() < 2 || text.charAt(0) != quote) return false;
        if (quote == '\'') {
            // Closed when a lone trailing ' exists ('' is an escaped quote)
            int i = 1;
            while (i < text.length()) {
                if (text.charAt(i) == '\'') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                        i += 2;
                        continue;
                    }
                    return i == text.length() - 1 || text.charAt(i + 1) != '\'';
                }
                i++;
            }
            return false;
        }
        boolean esc = false;
        for (int i = 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (esc) esc = false;
            else if (c == '\\') esc = true;
            else if (c == '"') return true;
        }
        return false;
    }

    /** Gather a possibly multi-line flow collection until brackets balance.
     * Blank lines inside flow are skipped; comment-only lines are rejected
     * (suite CML9 parity; suite 7TMG's comma-following comment stays legal
     * only when the flow remains valid — see below). A bare `:` must not open
     * a continuation line at or below the enclosing indent (suite VJP3/00 vs
     * VJP3/01 parity). Continuation indent itself is lenient (SnakeYAML parity;
     * suite 9C9N stays documented-lenient since UT92/C2DT need the leniency).
     * Tab-indented content lines are rejected, while bracket-only tab lines
     * stay tolerated (suite Y79Y/003 vs 6CA3 parity). */
    private String gatherFlow(String first, int indent) {
        int maxFlowDepth = options.maxDepth() - depth;
        boolean[] quoteState = new boolean[3]; // single, double, escape
        int[] bracketDepth = new int[1];
        scanFlowNesting(first, first.length(), maxFlowDepth, quoteState, bracketDepth);
        if (bracketDepth[0] == 0) return first;
        StringBuilder sb = new StringBuilder(first);
        for (;;) {
            if (pos >= end) {
                throw new YamlParseException("unbalanced flow collection", line);
            }
            int le = lineEnd(pos);
            int kind = classifyLine(pos, le);
            if (kind == LINE_BLANK) {
                advanceLine();
                continue;
            }
            if (kind == LINE_COMMENT) {
                // Comment lines are skipped only at a comma/bracket boundary
                // (probe: `[ word1` + `# c` + `, word2]` parses but
                // `[ word1` + `# c` + `word2 ]` throws, suite CML9 vs 7TMG).
                int last = sb.length() - 1;
                while (last >= 0 && (sb.charAt(last) == ' ' || sb.charAt(last) == '\t')) last--;
                int nl = le;
                if (nl < end && d[nl] == '\r') nl++;
                if (nl < end && d[nl] == '\n') nl++;
                int ne = nl;
                while (ne < end && d[ne] != '\n' && d[ne] != '\r') ne++;
                String nextLine = new String(d, nl, ne - nl, StandardCharsets.UTF_8).strip();
                boolean prevOk = last >= 0 && ",[{".indexOf(sb.charAt(last)) >= 0;
                boolean nextOk = !nextLine.isEmpty() && ",]}".indexOf(nextLine.charAt(0)) >= 0;
                if (!prevOk && !nextOk) {
                    throw new YamlParseException("comments are not allowed inside flow collections",
                            line);
                }
                advanceLine();
                continue;
            }
            if (kind == LINE_MARKER) {
                throw new YamlParseException("unbalanced flow collection", line);
            }
            String rawLine = readLine();
            String content = rawLine.strip();
            // Tab-indented content is rejected (suite Y79Y/003); lines holding
            // only brackets/commas stay tab-tolerant (suite 6CA3).
            if (!content.isEmpty() && rawLine.charAt(0) == '\t' && !isFlowPunctOnly(content)) {
                throw new YamlParseException("tabs are not allowed for indentation in flow", line);
            }
            String joined = stripComment(rawLine).strip();
            // A `:`-opening continuation re-splits key and separator. Pending
            // keys (since the last top-level comma or the opener) that are
            // quoted rejoin unless glued without space in sequences (suite 4MUZ
            // vs ZXT5/5MUD); plain keys never split in sequences (suite DK4H)
            // but rejoin in mappings (suite 4MUZ/02); a bare `:` needs depth
            // (suite VJP3/00 vs /01).
            if (joined.startsWith(":")) {
                boolean bare = joined.length() == 1;
                boolean seqOuter = sb.length() > 0 && sb.charAt(0) == '[';
                boolean quotedKey = isPendingKeyQuoted(sb);
                if (quotedKey) {
                    if (!bare && seqOuter
                            && joined.charAt(1) != ' ' && joined.charAt(1) != '\t') {
                        throw new YamlParseException(
                                "flow mapping separator glued to value", line);
                    }
                } else if (!bare && seqOuter) {
                    throw new YamlParseException(
                            "flow mapping separator on its own line", line);
                } else if (bare) {
                    int li = 0;
                    while (li < rawLine.length()
                            && (rawLine.charAt(li) == ' ' || rawLine.charAt(li) == '\t')) li++;
                    if (li <= indent) {
                        throw new YamlParseException(
                                "flow mapping separator on its own line", line);
                    }
                }
            }
            int scanEnd = joined.length();
            if (joined.endsWith("\\")) {
                scanEnd--;
                sb.append(joined, 0, scanEnd);
            } else {
                sb.append(' ').append(joined);
                // The folding separator space consumes any pending escape
                // (exact parity with scanning the assembled text).
                quoteState[2] = false;
            }
            scanFlowNesting(joined, scanEnd, maxFlowDepth, quoteState, bracketDepth);
            if (bracketDepth[0] == 0) return sb.toString();
        }
    }

    /**
     * Incrementally scan a flow-text fragment for bracket nesting depth and
     * reject early when it would exceed the remaining depth budget. Quote and
     * escape state carries across multi-line fragments.
     */
    private void scanFlowNesting(String text, int end, int maxFlowDepth,
            boolean[] quoteState, int[] bracketDepth) {
        boolean sq = quoteState[0];
        boolean dq = quoteState[1];
        boolean esc = quoteState[2];
        int fd = bracketDepth[0];
        for (int i = 0; i < end; i++) {
            char c = text.charAt(i);
            if (esc) {
                esc = false;
                continue;
            }
            if (c == '\\' && dq) {
                esc = true;
                continue;
            }
            if (c == '\'' && !dq) {
                sq = !sq;
            } else if (c == '"' && !sq) {
                dq = !dq;
            } else if (!sq && !dq) {
                if (c == '[' || c == '{') {
                    if (++fd > maxFlowDepth) {
                        throw JqYamlException.depthLimit(options.maxDepth(), line);
                    }
                } else if (c == ']' || c == '}') {
                    fd--;
                }
            }
        }
        quoteState[0] = sq;
        quoteState[1] = dq;
        quoteState[2] = esc;
        bracketDepth[0] = fd;
    }

    /** True when the text holds only flow brackets/commas (tab-tolerant lines). */
    private static boolean isFlowPunctOnly(String content) {
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (c != '[' && c != ']' && c != '{' && c != '}' && c != ',') return false;
        }
        return !content.isEmpty();
    }

    /** True when the pending flow key (since the last top-level comma or the
     * opener) starts with a quote (suite 4MUZ vs DK4H). */
    private static boolean isPendingKeyQuoted(StringBuilder sb) {
        int depth = 0;
        boolean sq = false, dq = false, esc = false;
        int fragStart = 0;
        for (int i = 0; i < sb.length(); i++) {
            char c = sb.charAt(i);
            if (esc) {
                esc = false;
            } else if (c == '\\' && dq) {
                esc = true;
            } else if (c == '\'' && !dq) {
                sq = !sq;
            } else if (c == '"' && !sq) {
                dq = !dq;
            } else if (!sq && !dq) {
                if (c == '[' || c == '{') {
                    if (depth == 0) fragStart = i + 1;
                    depth++;
                } else if (c == ']' || c == '}') {
                    depth--;
                } else if (c == ',' && depth == 1) {
                    fragStart = i + 1;
                }
            }
        }
        int k = fragStart;
        while (k < sb.length() && (sb.charAt(k) == ' ' || sb.charAt(k) == '\t')) k++;
        return k < sb.length() && (sb.charAt(k) == '\'' || sb.charAt(k) == '"');
    }

    /** Parse a same-line value with tag/anchor/alias prefixes. {@code indent} is the enclosing context.
     * {@code quotedGate} enables the quoted-continuation indent gate (map/sequence
     * values only; bare scalars exempt). */
    private JqValue parseInlineValue(String text, int indent, boolean sameIndentSeq, boolean quotedGate) {
        String t = text.strip();
        String tag = null;
        String anchorName = null;
        while (t.startsWith("!") || t.startsWith("&") || t.startsWith("*")) {
            if (t.startsWith("*")) {
                // Anchors cannot sit on aliases (suite SR86: `&b *a`).
                if (anchorName != null) {
                    throw new YamlParseException("anchor on alias", line);
                }
                int sp = -1;
                for (int i = 1; i < t.length(); i++) {
                    if (isAsciiRegexWs(t.charAt(i))) {
                        sp = i;
                        break;
                    }
                }
                String name = sp < 0 ? t.substring(1) : t.substring(1, sp);
                JqValue aliased = aliasedValue(name, line);
                if (aliased == null) {
                    throw new YamlParseException("unknown anchor '" + name + "'", line);
                }
                return aliased;
            }
            int sp = indexOfSplitBlind(t);
            String token = sp < 0 ? t : t.substring(0, sp);
            String rest = sp < 0 ? "" : stripLine(t.substring(sp));
            if (token.startsWith("&")) {
                if (anchorName != null || outerValueAnchorPending) {
                    throw new YamlParseException("duplicate anchor", line);
                }
                anchorName = token.substring(1);
                if (rest.isEmpty()) {
                    boolean savedPending = outerValueAnchorPending;
                    outerValueAnchorPending = true;
                    try {
                        JqValue value = parseAnchoredNested(indent, sameIndentSeq);
                        putAnchor(anchorName, value);
                        return value;
                    } finally {
                        outerValueAnchorPending = savedPending;
                    }
                }
                t = rest;
                continue;
            }
            tag = token;
            validateTag(token);
            t = rest;
            if (t.isEmpty()) {
                JqValue value = parseAnchoredNested(indent, sameIndentSeq);
                // An explicit `!!str` with no value is an empty string
                // (suite LE5A); other tags fall through to null.
                if (value.isNull() && "str".equals(normalizeTag(tag))) {
                    value = JqString.of("");
                }
                value = applyConstructor(tag, value);
                if (anchorName != null) putAnchor(anchorName, value);
                return value;
            }
        }
        // A block sequence cannot open on the same line after an anchor/tag
        // (suite SY6V: `&anchor - sequence entry`).
        if ((anchorName != null || tag != null) && (t.equals("-") || t.startsWith("- ")
                || t.startsWith("-\t"))) {
            throw new YamlParseException("block sequence cannot follow anchor/tag on the same line", line);
        }
        t = gatherValueText(t, indent, quotedGate);
        JqValue value;
        if (startsBlockScalar(t)) {
            value = applyConstructor(tag, parseBlockScalar(t, indent));
        } else if (t.startsWith("{")) {
            value = applyConstructor(tag, parseFlowMap(t));
        } else if (t.startsWith("[")) {
            value = applyConstructor(tag, parseFlowSeq(t));
        } else if (t.length() >= 2 && ((t.startsWith("'") && t.endsWith("'"))
                || (t.startsWith("\"") && t.endsWith("\"")))) {
            value = applyConstructor(tag,
                    JqString.of(unquoteScalar(t.substring(1, t.length() - 1), t.charAt(0), line)));
        } else {
            value = applyConstructor(tag, convertScalar(t, tag, line));
        }
        if (anchorName != null) putAnchor(anchorName, value);
        return value;
    }

    /** Index of the first space/tab outside quotes, or -1. */
    private int indexOfSplit(String t) {
        boolean sq = false, dq = false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '\'' && !dq) sq = !sq;
            else if (c == '"' && !sq) dq = !dq;
            else if ((c == ' ' || c == '\t') && !sq && !dq) return i;
        }
        return -1;
    }

    /**
     * Index of the first space/tab, quotes ignored: anchor/tag names may
     * contain quotes and colons (suite W5VH: `&:@*!$"<foo>:`).
     */
    private static int indexOfSplitBlind(String t) {
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == ' ' || c == '\t') return i;
        }
        return -1;
    }

    /** An anchored/tagged value whose content is the nested block on following lines. */
    private JqValue parseAnchoredNested(int indent, boolean sameIndentSeq) {
        return nestedBlockOrNull(indent, sameIndentSeq);
    }

    private boolean startsBlockScalar(String t) {
        return t.startsWith("|") || t.startsWith(">");
    }

    /**
     * Parse a literal (`|`) or folded (`>`) block scalar header plus content lines.
     * Header: `|`/`>` + optional chomping (`+`/`-`) + optional indent digit.
     */
    private JqValue parseBlockScalar(String header, int indent) {
        char style = header.charAt(0);
        char chomp = ' '; // ' ' = clip, '-' = strip, '+' = keep
        int explicitIndent = 0;
        int i = 1;
        while (i < header.length()) {
            char c = header.charAt(i);
            if (c == '+' || c == '-') chomp = c;
            else if (c >= '1' && c <= '9') explicitIndent = c - '0';
            else if (c == ' ' || c == '\t' || c == '#') break;
            else throw new YamlParseException("invalid block scalar header", line);
            i++;
        }
        // After the indicators only separation space (then an optional comment)
        // may follow: `> first line` is content on the header line (suite S4GJ)
        // and `># comment` lacks the separation space (suite X4QW). A `#` only
        // starts a comment after space/tab; anything else is junk.
        if (i < header.length()) {
            char c = header.charAt(i);
            if (c == '#') {
                throw new YamlParseException("invalid block scalar header", line);
            }
            int j = i;
            while (j < header.length() && (header.charAt(j) == ' ' || header.charAt(j) == '\t')) j++;
            if (j < header.length() && header.charAt(j) != '#') {
                throw new YamlParseException("content on block scalar header line", line);
            }
        }
        var content = new ArrayList<String>();
        var blanks = new HashSet<Integer>();
        var keepLines = new HashSet<Integer>();
        var leadingBlankLis = new ArrayList<Integer>();
        int contentIndent = -1;
        // Content must exceed the enclosing indent (doc-root passes -1, so
        // column-0 content is accepted there); explicit digits pin it exactly
        // (absolute columns at doc root, parent-relative when nested).
        int floor = explicitIndent > 0
                ? (indent < 0 ? explicitIndent : indent + explicitIndent)
                : indent + 1;
        for (;;) {
            if (pos >= end) break;
            int saved = pos;
            int savedLine = line;
            // Document markers terminate block scalar content only at
            // column 0 (YAML 1.2 §9.1.2/§8.1.1): indented `---`/`...`
            // lines are ordinary content (issue #150). pos is at line
            // start here, so a leading `-`/`.` means column 0.
            if ((d[pos] == '-' || d[pos] == '.') && isMarkerAt(pos, lineEnd(pos))) break;
            int ls = pos;
            while (ls < end && (d[ls] == ' ' || d[ls] == '\t')) ls++;
            boolean blank = ls >= end || d[ls] == '\n' || d[ls] == '\r';
            int fullLi = ls - pos;
            // Content indent counts spaces only: tabs are content (suite 96NN:
            // ` \tbar` strips one space, keeping `\tbar`); termination and
            // keep-lines use the full measure (suite MJS9: `\t bar` stays).
            int li = 0;
            while (li < fullLi && d[pos + li] == ' ') li++;
            if (!blank) {
                if (fullLi < floor) {
                    pos = saved;
                    line = savedLine;
                    break;
                }
                if (contentIndent < 0) {
                    contentIndent = explicitIndent > 0
                            ? (indent < 0 ? explicitIndent : indent + explicitIndent)
                            : li;
                    // Leading blanks must not exceed the first content indent
                    // (suite S98Z/5LLU/W9L4 parity; spaces-only measure keeps
                    // the R4YG tab remainder passing).
                    for (int bli : leadingBlankLis) {
                        if (bli > contentIndent) {
                            throw new YamlParseException(
                                    "block scalar leading blank line over-indented", line);
                        }
                    }
                }
                if (fullLi < contentIndent) {
                    pos = saved;
                    line = savedLine;
                    break;
                }
            }
            String rawLine = readLine();
            // A tab in first position is illegal indentation (suite Y79Y/000
            // parity); tabs after spaces are content (suite R4YG parity).
            if (!rawLine.isEmpty() && rawLine.charAt(0) == '\t') {
                throw new YamlParseException("tabs are not allowed for indentation", line - 1);
            }
            if (blank) {
                blanks.add(content.size());
                // Store raw; the remainder past the (possibly not yet known)
                // content indent is significant (suite L24T/R4YG parity).
                // Stripped in post-processing below.
                content.add(rawLine);
                if (contentIndent < 0) {
                    int bli = 0;
                    while (bli < rawLine.length() && rawLine.charAt(bli) == ' ') bli++;
                    leadingBlankLis.add(bli);
                }
            } else {
                // rawLine holds leading spaces (pos was at line start):
                // strip up to contentIndent of them (extra indent is
                // significant; tab-first lines keep their tab, MJS9 parity).
                int cut = 0;
                while (cut < contentIndent && cut < rawLine.length()
                        && rawLine.charAt(cut) == ' ') cut++;
                content.add(rawLine.substring(cut));
                // In folded scalars, more-indented lines break folding and are
                // kept with line breaks (suite 6VJK/7T8X/F6MC/MJS9 parity).
                if (style == '>' && fullLi > contentIndent) {
                    keepLines.add(content.size() - 1);
                }
            }
        }
        if (contentIndent < 0) {
            // No content lines at all: indent from the first blank line's
            // leading spaces (tabs stop the scan, suite Y79Y/001 parity),
            // so whitespace-only lines keep their remainder; JEF9's
            // spaces-only blanks strip to empty. Rendering below + chomping
            // decide what survives (JEF9/K858 parity).
            String firstRaw = content.isEmpty() ? "" : content.get(0);
            int li = 0;
            while (li < firstRaw.length() && firstRaw.charAt(li) == ' ') li++;
            contentIndent = li;
        }
        if (content.isEmpty()) {
            return JqString.of("");
        }
        // Strip the content indent from the stored raw blank lines
        for (int b : blanks) {
            String raw = content.get(b);
            int cut = 0;
            while (cut < contentIndent && cut < raw.length() && raw.charAt(cut) == ' ') cut++;
            content.set(b, raw.substring(cut));
        }
        if (chomp != '+') {
            // Trailing blanks with empty remainders are dropped (suite K858
            // clip + `foo: |` + `  x` + `  ` probe parity); non-empty ones
            // survive chomping (L24T/Y79Y parity).
            while (!content.isEmpty()) {
                int last = content.size() - 1;
                if (!blanks.contains(last) || !content.get(last).isEmpty()) break;
                content.remove(last);
                blanks.remove(last);
                keepLines.remove(last);
            }
            if (content.isEmpty()) {
                return JqString.of("");
            }
        }
        StringBuilder sb = new StringBuilder();
        if (style == '|') {
            for (int k = 0; k < content.size(); k++) {
                sb.append(content.get(k)).append('\n');
            }
        } else {
            // Folded (suite 6VJK/7T8X/F6MC/MJS9/R4YG + probes): every line is
            // emitted; the separator folds to a space only between two plain
            // lines, otherwise a break. A middle blank run whose remainders are
            // all empty and which touches no keep line on either side collapses
            // to a single forced break (7T8X `line\nnext` parity); all other
            // blank runs are preserved line by line (with remainders, R4YG).
            // Build runs of content/blank lines first.
            var runBlank = new ArrayList<Boolean>();
            var runStart = new ArrayList<Integer>();
            for (int k = 0; k < content.size(); k++) {
                boolean b = blanks.contains(k);
                if (k == 0 || b != runBlank.get(runBlank.size() - 1)) {
                    runBlank.add(b);
                    runStart.add(k);
                }
            }
            runStart.add(content.size());
            int runs = runBlank.size();
            boolean[] collapse = new boolean[runs];
            int[] empties = new int[runs];
            for (int r = 0; r < runs; r++) {
                if (!runBlank.get(r)) continue;
                int len = runStart.get(r + 1) - runStart.get(r);
                if (r == 0 || r == runs - 1) {
                    // Leading/trailing runs: every blank is an empty line.
                    empties[r] = len;
                    continue;
                }
                boolean allEmpty = true;
                for (int k = runStart.get(r); k < runStart.get(r + 1); k++) {
                    if (!content.get(k).isEmpty()) {
                        allEmpty = false;
                        break;
                    }
                }
                if (!allEmpty) {
                    // Non-empty remainders are always preserved (R4YG probe).
                    empties[r] = len;
                    continue;
                }
                // Empty-remainder middle runs (probes + suite): a lone blank
                // with no keep neighbor collapses to just the break;
                // multi-blank runs keep n-1 empties; keep-adjacency adds one.
                int prevLine = runStart.get(r) - 1;
                int nextLine = runStart.get(r + 1);
                boolean keepAdj = keepLines.contains(prevLine) || keepLines.contains(nextLine);
                if (len == 1 && !keepAdj) {
                    collapse[r] = true;
                } else {
                    empties[r] = len - 1 + (keepAdj ? 1 : 0);
                }
            }
            boolean needSep = false;
            boolean prevNormal = false;
            for (int r = 0; r < runs; r++) {
                if (collapse[r]) {
                    sb.append('\n');
                    needSep = false;
                    prevNormal = false;
                    continue;
                }
                if (runBlank.get(r)) {
                    for (int j = 0; j < empties[r]; j++) {
                        int k = runStart.get(r) + j;
                        if (needSep) sb.append('\n');
                        sb.append(content.get(k));
                        needSep = true;
                        prevNormal = false;
                    }
                    continue;
                }
                for (int k = runStart.get(r); k < runStart.get(r + 1); k++) {
                    boolean keep = keepLines.contains(k);
                    if (needSep) {
                        sb.append(prevNormal && !keep ? ' ' : '\n');
                    }
                    sb.append(content.get(k));
                    needSep = true;
                    prevNormal = !keep;
                }
            }
            sb.append('\n');
        }
        String body = sb.toString();
        if (chomp == '-') {
            int e = body.length();
            while (e > 0 && body.charAt(e - 1) == '\n') e--;
            body = body.substring(0, e);
        } else if (chomp == ' ') {
            int e = body.length();
            while (e > 0 && body.charAt(e - 1) == '\n') e--;
            body = body.substring(0, e) + "\n";
        }
        return JqString.of(body);
    }

    /** Parse a `{k: v, ...}` flow mapping (complete text, possibly multi-line joined). */
    private JqValue parseFlowMap(String text) {
        enterDepth();
        try {
        checkFlowText(text);
        FlowCursor c = new FlowCursor(text, 1);
        c.skipWs();
        if (c.peek() == '}') return JqObject.EMPTY;
        boolean strict = !options.allowDuplicateKeys();
        var builder = JqObject.builder(4);
        Set<String> explicitKeys = null;
        for (;;) {
            c.skipWs();
            String key = c.flowKey();
            c.skipWs();
            JqValue value;
            if (c.peek() == ',' || c.peek() == '}') {
                // Valueless entry (suite 8KB6/9BXH).
                value = JqNull.NULL;
            } else {
                if (c.next() != ':') {
                    throw new YamlParseException("expected ':' in flow mapping", line);
                }
                c.skipWs();
                value = c.flowValue();
            }
            if ("<<".equals(key)) {
                if (strict && explicitKeys == null) explicitKeys = initExplicitKeys(builder);
                mergeFlowValue(builder, value);
            } else {
                putExplicitMapEntry(builder, strict, explicitKeys, key, value, line);
            }
            c.skipWs();
            char ch = c.next();
            if (ch == '}') break;
            if (ch != ',') {
                throw new YamlParseException("expected ',' or '}' in flow mapping", line);
            }
            // Trailing comma before close is legal (suite 5KJE/UDR7 parity)
            c.skipWs();
            if (c.peek() == '}') {
                c.next();
                break;
            }
        }
        return finishBlockMap(builder, depth);
        } finally {
            exitDepth();
        }
    }

    private void mergeFlowValue(JqObject.Builder builder, JqValue value) {
        if (value instanceof JqObject obj) {
            obj.forEach(builder::putIfAbsent);
        } else if (value instanceof JqArray arr) {
            for (JqValue item : arr) {
                if (item instanceof JqObject obj) {
                    obj.forEach(builder::putIfAbsent);
                }
            }
        }
    }

    /** Parse a `[a, b]` flow sequence (complete text, possibly multi-line joined). */
    private JqValue parseFlowSeq(String text) {
        enterDepth();
        try {
        checkFlowText(text);
        FlowCursor c = new FlowCursor(text, 1);
        c.skipWs();
        if (c.peek() == ']') return JqArray.EMPTY;
        if (c.peek() == ',') {
            throw new YamlParseException("empty flow element", line);
        }
        var elems = JqArray.arrayBuilder(4);
        for (;;) {
            c.skipWs();
            elems.add(c.flowSeqElement());
            c.skipWs();
            char ch = c.next();
            if (ch == ']') break;
            if (ch != ',') {
                throw new YamlParseException("expected ',' or ']' in flow sequence", line);
            }
            // Trailing comma before close is legal (suite 5KJE/UDR7 parity);
            // any other comma adjacency is an empty element (9MAG/CTN5).
            c.skipWs();
            if (c.peek() == ']') {
                c.next();
                break;
            }
            if (c.peek() == ',') {
                throw new YamlParseException("empty flow element", line);
            }
        }
        return elems.build();
        } finally {
            exitDepth();
        }
    }

    /**
     * Validate complete flow text before parsing: nothing may trail the
     * closing bracket (suite 62EZ/P2EQ/C2SP: `{ y: z }in: valid`), and an
     * unquoted `#` right after `,`, `[`, `{` or `:` is an invalid comment
     * (suite CVW2: `[ a, b, c,#invalid`). Callers pre-strip separated
     * comments, so any remainder is real junk (suite 9JBA: `]#invalid`).
     */
    private void checkFlowText(String text) {
        int close = findFlowClose(text);
        if (close >= 0 && !text.substring(close + 1).isBlank()) {
            throw new YamlParseException("trailing content after flow collection", line);
        }
        boolean sq = false, dq = false, esc = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (esc) {
                esc = false;
            } else if (c == '\\' && dq) {
                esc = true;
            } else if (c == '\'' && !dq) {
                sq = !sq;
            } else if (c == '"' && !sq) {
                dq = !dq;
            } else if (c == '#' && !sq && !dq && i > 0) {
                char p = text.charAt(i - 1);
                if (p == ',' || p == '[' || p == '{' || p == ':') {
                    throw new YamlParseException("invalid comment in flow collection", line);
                }
            }
        }
    }

    /** Index of the bracket closing the opener at 0 (quote-aware), or -1. */
    private static int findFlowClose(String text) {
        boolean sq = false, dq = false, esc = false;
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (esc) {
                esc = false;
            } else if (c == '\\' && dq) {
                esc = true;
            } else if (c == '\'' && !dq) {
                sq = !sq;
            } else if (c == '"' && !sq) {
                dq = !dq;
            } else if (!sq && !dq) {
                if (c == '[' || c == '{') depth++;
                else if (c == ']' || c == '}') {
                    depth--;
                    if (depth == 0) return i;
                }
            }
        }
        return -1;
    }

    /** Cursor over a flow scalar/collection. */
    private final class FlowCursor {
        private final String s;
        private int i;

        FlowCursor(String s, int i) {
            this.s = s;
            this.i = i;
        }

        void skipWs() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++;
                else break;
            }
        }

        char peek() {
            return i < s.length() ? s.charAt(i) : 0;
        }

        char next() {
            if (i >= s.length()) throw new YamlParseException("unexpected end of flow", line);
            return s.charAt(i++);
        }

        /** A flow mapping key: quoted, or plain up to the top-level `:`. */
        String flowKey() {
            skipWs();
            char c = peek();
            if (c == '\'' || c == '"') {
                char q = next();
                return internKey(quoted(q));
            }
            // A leading `? ` is the explicit-key marker (suite CT4Q).
            String key = resolveKeyPrefixes(plain());
            if (key.startsWith("? ")) {
                key = internKey(key.substring(2));
            }
            return key;
        }

        String quoted(char q) {
            StringBuilder sb = new StringBuilder();
            for (;;) {
                if (i >= s.length()) throw new YamlParseException("unterminated quote", line);
                char c = s.charAt(i++);
                if (c == q) {
                    if (q == '\'' && i < s.length() && s.charAt(i) == '\'') {
                        sb.append('\'');
                        i++;
                    } else {
                        return sb.toString();
                    }
                } else if (c == '\\' && q == '"') {
                    appendFlowEscape(sb);
                } else {
                    sb.append(c);
                }
            }
        }

        private void appendFlowEscape(StringBuilder sb) {
            if (i >= s.length()) throw new YamlParseException("unterminated escape", line);
            char c = s.charAt(i++);
            switch (c) {
                case 'n' -> sb.append('\n');
                case 't' -> sb.append('\t');
                case 'r' -> sb.append('\r');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'a' -> sb.append('\u0007');
                case 'v' -> sb.append('\u000B');
                case 'e' -> sb.append('\u001B');
                case ' ' -> sb.append(' ');
                case '\t' -> sb.append('\t');
                case '"' -> sb.append('"');
                // No \' arm: invalid in double quotes (suite HRE5)
                case '\\' -> sb.append('\\');
                case '/' -> sb.append('/');
                case 'N' -> sb.append('\u0085');
                case '_' -> sb.append('\u00A0');
                case 'L' -> sb.append('\u2028');
                case 'P' -> sb.append('\u2029');
                case '0' -> sb.append('\0');
                case 'x' -> {
                    sb.append((char) parseHexEscape(s, i, 2, line));
                    i += 2;
                }
                case 'u' -> {
                    sb.append((char) parseHexEscape(s, i, 4, line));
                    i += 4;
                }
                case 'U' -> {
                    int cp = parseHexEscape(s, i, 8, line);
                    if (!Character.isValidCodePoint(cp)) {
                        throw new YamlParseException("invalid Unicode code point in \\U escape", line);
                    }
                    sb.appendCodePoint(cp);
                    i += 8;
                }
                default -> throw new YamlParseException("invalid escape '\\" + c + "'", line);
            }
        }

        /**
         * Plain scalar up to a top-level `,`, `]`, `}` or the `:` that ends a key.
         * Nested flow brackets are crossed; quoted sections are skipped whole.
         */
        String plain() {
            int start = i;
            int depth = 0;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '\'' || c == '"') {
                    char q = c;
                    i++;
                    boolean esc = false;
                    while (i < s.length()) {
                        char d = s.charAt(i);
                        if (esc) esc = false;
                        else if (d == '\\' && q == '"') esc = true;
                        else if (d == q) {
                            if (q == '\'' && i + 1 < s.length() && s.charAt(i + 1) == '\'') {
                                i++;
                            } else {
                                break;
                            }
                        }
                        i++;
                    }
                    i++;
                    continue;
                }
                if (c == '[' || c == '{') depth++;
                else if (c == ']' || c == '}') {
                    if (depth == 0) break;
                    depth--;
                } else if (c == ':' && depth == 0
                        && (i + 1 >= s.length() || s.charAt(i + 1) == ' ' || s.charAt(i + 1) == '\t'
                            || s.charAt(i + 1) == ',' || s.charAt(i + 1) == ']'
                            || s.charAt(i + 1) == '}')) {
                    break;
                } else if (depth == 0 && (c == ',')) {
                    break;
                }
                i++;
            }
            return s.substring(start, i).strip();
        }

        /**
         * A flow-sequence element: a value, or an implicit single-pair mapping
         * when `:` follows (suite 87E4: `['implicit flow key' : value]`).
         */
        JqValue flowSeqElement() {
            JqValue first = flowValue();
            skipWs();
            if (peek() != ':') return first;
            if (!first.isString()) {
                throw new YamlParseException("complex mapping keys are not supported", line);
            }
            next();
            skipWs();
            enterDepth();
            JqValue value;
            try {
                value = flowValue();
            } finally {
                exitDepth();
            }
            // A leading `? ` is the explicit-key marker (suite CT4Q).
            String key = first.stringValue();
            if (key.startsWith("? ")) {
                key = key.substring(2);
            }
            return JqObject.builder(1).put(internKey(key), value).build();
        }

        JqValue flowValue() {
            skipWs();
            char c = peek();
            String anchor = null;
            String tag = null;
            while (c == '&' || c == '!' || c == '*') {
                if (c == '*') {
                    i++;
                    String name = plain();
                    JqValue aliased = aliasedValue(name, line);
                    if (aliased == null) throw new YamlParseException("unknown anchor '" + name + "'", line);
                    return aliased;
                }
                int start = i;
                i++;
                if (s.charAt(start) == '!' && i < s.length() && s.charAt(i) == '<') {
                    while (i < s.length() && s.charAt(i) != '>') i++;
                    if (i < s.length()) i++;
                } else {
                    while (i < s.length() && s.charAt(i) != ' ' && s.charAt(i) != '\t'
                            && s.charAt(i) != '\n' && s.charAt(i) != '\r' && s.charAt(i) != ','
                            && s.charAt(i) != '[' && s.charAt(i) != ']' && s.charAt(i) != '{'
                            && s.charAt(i) != '}') i++;
                }
                String token = s.substring(start, i);
                if (token.startsWith("&")) anchor = token.substring(1);
                else {
                    tag = token;
                    validateTag(token);
                }
                skipWs();
                c = peek();
            }
            JqValue value;
            if (c == '{') {
                i++;
                value = applyConstructor(tag, parseFlowMapRest());
            } else if (c == '[') {
                i++;
                value = applyConstructor(tag, parseFlowSeqRest());
            } else if (c == '\'' || c == '"') {
                char q = c;
                i++;
                // quoted() already decodes escapes inline; decoding again
                // would corrupt (issue #183: trailing "\\" threw, "\\n"
                // became a newline).
                value = applyConstructor(tag, JqString.of(quoted(q)));
            } else {
                String plainText = plain();
                // A bare `-` is not a value in flow (suite G5U8/YJV2 parity;
                // SnakeYAML-load is lenient here, suite oracle wins).
                if (plainText.equals("-")) {
                    throw new YamlParseException("dashes are not allowed as flow values", line);
                }
                value = applyConstructor(tag, convertScalar(plainText, tag, line));
            }
            if (anchor != null) putAnchor(anchor, value);
            return value;
        }

        JqValue parseFlowMapRest() {
            enterDepth();
            try {
            skipWs();
            if (peek() == '}') {
                i++;
                return JqObject.EMPTY;
            }
            boolean strict = !options.allowDuplicateKeys();
            var builder = JqObject.builder(4);
            Set<String> explicitKeys = null;
            for (;;) {
                skipWs();
                String key = flowKey();
                skipWs();
                JqValue value;
                if (peek() == ',' || peek() == '}') {
                    // Valueless entry (suite 8KB6/9BXH).
                    value = JqNull.NULL;
                } else {
                    if (next() != ':') {
                        throw new YamlParseException("expected ':' in flow mapping", line);
                    }
                    skipWs();
                    value = flowValue();
                }
                if ("<<".equals(key)) {
                    if (strict && explicitKeys == null) explicitKeys = initExplicitKeys(builder);
                    mergeFlowValue(builder, value);
                } else {
                    putExplicitMapEntry(builder, strict, explicitKeys, key, value, line);
                }
                skipWs();
                char ch = next();
                if (ch == '}') break;
                if (ch != ',') {
                    throw new YamlParseException("expected ',' or '}' in flow mapping", line);
                }
                // Trailing comma before close is legal (suite 5KJE/UDR7 parity)
                skipWs();
                if (peek() == '}') {
                    next();
                    break;
                }
            }
            return finishBlockMap(builder, depth);
            } finally {
                exitDepth();
            }
        }

        JqValue parseFlowSeqRest() {
            enterDepth();
            try {
            skipWs();
            if (peek() == ']') {
                i++;
                return JqArray.EMPTY;
            }
            var elems = JqArray.arrayBuilder(4);
            for (;;) {
                skipWs();
                elems.add(flowSeqElement());
                skipWs();
                char ch = next();
                if (ch == ']') break;
                if (ch != ',') {
                    throw new YamlParseException("expected ',' or ']' in flow sequence", line);
                }
                // Trailing comma before close is legal (suite 5KJE/UDR7 parity)
                skipWs();
                if (peek() == ']') {
                    next();
                    break;
                }
            }
            return elems.build();
            } finally {
                exitDepth();
            }
        }
    }

    // ========================================================================
    //  Scalars
    // ========================================================================

    /** Unquote an already-extracted inner scalar (no surrounding quotes). */
    private static String unquoteScalar(String inner, char quote, int errLine) {
        if (quote == '\'') return inner.replace("''", "'");
        if (inner.indexOf('\\') < 0) return inner;
        StringBuilder sb = new StringBuilder(inner.length());
        for (int k = 0; k < inner.length(); k++) {
            char c = inner.charAt(k);
            if (c == '\\') {
                if (k + 1 >= inner.length()) throw new YamlParseException("unterminated escape", errLine);
                char e = inner.charAt(++k);
                switch (e) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'a' -> sb.append('\u0007');
                    case 'v' -> sb.append('\u000B');
                    case 'e' -> sb.append('\u001B');
                    case ' ' -> sb.append(' ');
                    case '\t' -> sb.append('\t');
                    case '"' -> sb.append('"');
                    // No \' arm: \' is not a valid double-quote escape (suite HRE5)
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'N' -> sb.append('\u0085');
                    case '_' -> sb.append('\u00A0');
                    case 'L' -> sb.append('\u2028');
                    case 'P' -> sb.append('\u2029');
                    case '0' -> sb.append('\0');
                    case 'x' -> {
                        sb.append((char) parseHexEscape(inner, k + 1, 2, errLine));
                        k += 2;
                    }
                    case 'u' -> {
                        sb.append((char) parseHexEscape(inner, k + 1, 4, errLine));
                        k += 4;
                    }
                    case 'U' -> {
                        int cp = parseHexEscape(inner, k + 1, 8, errLine);
                        if (!Character.isValidCodePoint(cp)) {
                            throw new YamlParseException("invalid Unicode code point in \\U escape", errLine);
                        }
                        sb.appendCodePoint(cp);
                        k += 8;
                    }
                    default -> throw new YamlParseException("invalid escape '\\" + e + "'", errLine);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static int parseHexEscape(String s, int start, int digits, int errLine) {
        if (start + digits > s.length()) {
            throw new YamlParseException("incomplete hex escape sequence", errLine);
        }
        int val = 0;
        for (int idx = 0; idx < digits; idx++) {
            char h = s.charAt(start + idx);
            int d;
            if (h >= '0' && h <= '9') d = h - '0';
            else if (h >= 'a' && h <= 'f') d = 10 + (h - 'a');
            else if (h >= 'A' && h <= 'F') d = 10 + (h - 'A');
            else throw new YamlParseException("invalid hex digit in escape", errLine);
            val = (val << 4) | d;
        }
        return val;
    }

    /**
     * YAML 1.1 boolean words (mirrors SnakeYAML's implicit resolution, which
     * follows the core schema here: single-letter y/n are STRINGS, unlike
     * older YAML 1.1 drafts).
     */
    private static boolean isTrueWord(String v) {
        return v.equalsIgnoreCase("yes") || v.equalsIgnoreCase("true") || v.equalsIgnoreCase("on");
    }

    private static boolean isBoolWord(String v) {
        return isTrueWord(v) || v.equalsIgnoreCase("no")
                || v.equalsIgnoreCase("false") || v.equalsIgnoreCase("off");
    }

    /**
     * Normalize `!foo` / `!!str` / `!<uri>` to a short tag name.
     * Shared with {@link YamlTagConstructors} registration so lookup
     * keys cannot drift from node-tag keys.
     */
    static String normalizeTag(String token) {
        String t = token;
        while (t.startsWith("!")) t = t.substring(1);
        if (t.startsWith("<") && t.endsWith(">") && t.length() > 2) {
            String uri = t.substring(1, t.length() - 1);
            int cut = Math.max(uri.lastIndexOf(':'), uri.lastIndexOf('/'));
            t = cut >= 0 ? uri.substring(cut + 1) : uri;
        }
        return t;
    }

    /**
     * Validate a tag token: verbatim `!<uri>` must close; shorthand bodies
     * must not contain flow/map characters (suite LHL4: `!invalid{}tag`,
     * U99R: `!!str,`). A `!handle!` prefix must be `%TAG`-defined in this
     * document (`!!` and bare `!x` are always allowed; suite QLJ7 parity).
     */
    private void validateTag(String token) {
        if (token.startsWith("!<")) {
            if (!token.endsWith(">")) {
                throw new YamlParseException("invalid verbatim tag", line);
            }
            return;
        }
        String body = token;
        while (body.startsWith("!")) body = body.substring(1);
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '{' || c == '}' || c == '[' || c == ']' || c == ',' || c == ' ') {
                throw new YamlParseException("invalid tag", line);
            }
        }
        int second = token.indexOf('!', 1);
        if (second > 0) {
            String handle = token.substring(0, second + 1);
            if (!handle.equals("!!") && !hasTagHandle(handle)) {
                throw new YamlParseException("unknown tag handle '" + handle + "'", line);
            }
        }
    }
    /**
     * True when the parser would read {@code value} back as a plain string:
     * no surrounding whitespace/newlines, no leading indicator, no `#`, and
     * scalar conversion yields a string. The emitter uses this to decide
     * bare-vs-quoted (round-trip safety by construction).
     */
    static boolean parsesAsPlainString(String value) {
        if (value.isEmpty()) return false;
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        if (first == ' ' || first == '\t' || last == ' ' || last == '\t') return false;
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) return false;
        if ("-?:,[]{}#&*!|>'\"%@`".indexOf(first) >= 0 || first == '<') return false;
        if (value.indexOf('#') >= 0) return false;
        // Document end marker `...` (alone or followed by horizontal space)
        // must be quoted so a top-level scalar is not reparsed as doc end.
        if (value.startsWith("...")
                && (value.length() == 3 || value.charAt(3) == ' ' || value.charAt(3) == '\t')) {
            return false;
        }
        // Lone surrogates cannot survive UTF-8 encoding (they decode as
        // U+FFFD), so they must go through double-quoted U+XXXX escapes.
        // Valid astral pairs stay bare: their UTF-8 round-trips exactly.
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c == ':' && (i + 1 == len || value.charAt(i + 1) == ' ' || value.charAt(i + 1) == '\t')) {
                // Mapping indicator (`: `, `:\t`, or trailing `:`) breaks
                // plain scalars in sequence items and mapping keys.
                return false;
            }
            if (c < 0x20) {
                // Tab is the only C0 control a plain scalar may hold
                // (LF/CR already rejected above); the rest are not
                // printable YAML, so they need double-quoted \xXX
                // escapes (issue #163).
                if (c != '\t') return false;
            } else if (c == 0x7f || (c >= 0x80 && c <= 0x9f)) {
                // DEL and C1 controls (NEL included: raw it would be a
                // line break) are not printable YAML either.
                return false;
            } else if (Character.isHighSurrogate(c)) {
                if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        try {
            return convertScalar(value, null, -1) instanceof JqString;
        } catch (YamlParseException e) {
            return false;
        }
    }

    /**
     * Run the registered custom constructor for an explicitly tagged node
     * (issue #165): the node is decoded normally first, then the handler
     * replaces it. Untagged nodes and empty registries skip the lookup.
     */
    private JqValue applyConstructor(String tag, JqValue decoded) {
        if (tag == null || constructors.isEmpty()) return decoded;
        String norm = normalizeTag(tag);
        YamlConstructor ctor = constructors.find(norm);
        return ctor == null ? decoded : ctor.construct(norm, decoded);
    }

    /**
     * Convert a plain scalar to a value. {@code tag} is an explicit `!`/`!!` tag
     * or null. Known tags coerce (with lenient fallbacks); unknown tags and
     * untagged values go through core-schema auto-detect.
     */
    private static JqValue convertScalar(String value, String tag, int line) {
        if (tag != null) {
            String norm = normalizeTag(tag);
            // Bare `!` is the non-specific tag: plain scalars resolve as strings
            // (suite S4JQ; SnakeYAML-load resolves to int here, suite oracle wins).
            if (norm.isEmpty()) {
                return JqString.of(value);
            }
            switch (norm) {
                case "null" -> {
                    return JqNull.NULL;
                }
                case "bool" -> {
                    return JqBoolean.of(isTrueWord(value));
                }
                case "int" -> {
                    return convertInteger(value);
                }
                case "float" -> {
                    return convertFloat(value);
                }
                case "str" -> {
                    return JqString.of(value);
                }
                default -> {
                    // Unknown tags (incl. seq/map on scalars): fall through to auto-detect
                }
            }
        }
        // A top-level `: ` inside a single-line plain value is a nested mapping
        // (suite ZCZ6: `a: b: c: d`); quoted/flow values never reach here.
        // Tagged values are exempt (the tag disambiguates). The indexOf gate
        // keeps colon-less values (the common case) on a single intrinsic scan.
        if (tag == null && value.indexOf(':') >= 0 && findMappingColon(value) >= 0) {
            throw new YamlParseException("nested mapping in single-line value", line);
        }
        // Untagged or unknown-tag auto-detect
        if (value.isEmpty() || value.equals("null") || value.equals("Null") || value.equals("NULL")
                || value.equals("~")) {
            return JqNull.NULL;
        }
        if (isBoolWord(value)) {
            return withSourceText(JqBoolean.of(isTrueWord(value)), value);
        }
        if (isIntegerShape(value)) {
            return withSourceText(convertInteger(value), value);
        }
        if (isFloatShape(value) || isSpecialFloat(value)) {
            return withSourceText(convertFloat(value), value);
        }
        return JqString.of(value);
    }

    /**
     * Attach source text to a resolved scalar when its rendering diverges
     * (e.g. {@code 0022} resolving to {@code 18}): String binding then
     * preserves what was written (Jackson parity, issue #126). Canonical
     * scalars ({@code 30}, {@code true}) render identically and carry
     * nothing; strings and nulls need no source. Explicitly tagged values
     * never reach here, so tags keep typed-rendering semantics.
     */
    private static JqValue withSourceText(JqValue resolved, String source) {
        if (!(resolved instanceof JqNumber) && !(resolved instanceof JqBoolean)) return resolved;
        // Canonical decimal ints render identically, so there is nothing
        // to attach (issue #129): skip the render-compare. The screen
        // admits only `0` and `-?[1-9][0-9]{0,18}` — every convertInteger
        // outcome for these renders the same digits (long directly, or
        // BigDecimal on overflow, which is exact for <=19 digits).
        // `-0` (a double), `+`, leading zeros, underscores, base prefixes
        // and sexagesimal all fail the screen and keep the full check.
        if (isCanonicalInt(source)) return resolved;
        if (resolved.toJsonString().equals(source)) return resolved;
        if (resolved instanceof JqNumber n) return n.withSourceText(source);
        return ((JqBoolean) resolved).withSourceText(source);
    }

    /** Canonical long renderings: `0`, or an optional `-` plus 1-19 digits without a leading zero. */
    private static boolean isCanonicalInt(String source) {
        int n = source.length();
        int i = n > 0 && source.charAt(0) == '-' ? 1 : 0;
        int digits = n - i;
        if (digits < 1 || digits > 19) return false;
        char first = source.charAt(i);
        if (first < '1' || first > '9') {
            // Only bare `0` (no sign: `-0` resolves to a double).
            return digits == 1 && first == '0' && i == 0;
        }
        for (int j = i + 1; j < n; j++) {
            char c = source.charAt(j);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static boolean isSpecialFloat(String value) {
        return value.equals(".inf") || value.equals(".Inf") || value.equals(".INF")
                || value.equals("-.inf") || value.equals("-.Inf") || value.equals("-.INF")
                || value.equals(".nan") || value.equals(".NaN") || value.equals(".NAN");
    }

    /**
     * Integer shapes accepted for conversion, mirroring SnakeYAML's implicit
     * int regexp: optional sign, binary/hex/octal prefixes, plain decimals
     * (a leading zero allows only 0-7, so `09` stays a string), underscores
     * anywhere in digit runs, and base-60 `H:M[:S]` sexagesimal. Notably there
     * is NO `0o` prefix support (SnakeYAML leaves `0o17` a string).
     */
    private static boolean isIntegerShape(String value) {
        if (value.isEmpty()) return false;
        int i = (value.charAt(0) == '-' || value.charAt(0) == '+') ? 1 : 0;
        if (i >= value.length()) return false;
        // Work on offsets into value throughout: no substring allocation
        if (startsWithAt(value, i, "0b") || startsWithAt(value, i, "0B")) {
            return allIn(value, i + 2, "01_");
        }
        if (startsWithAt(value, i, "0x") || startsWithAt(value, i, "0X")) {
            return allIn(value, i + 2, "0123456789abcdefABCDEF_");
        }
        // indexOf is allocation-free; plain and sexagesimal have different
        // leading-zero rules, so branch before validating
        int colon = value.indexOf(':', i);
        if (colon < 0) {
            if (!isDigitRun(value, i, value.length())) return false;
            if (value.length() - i > 1 && value.charAt(i) == '0') {
                // Leading zero: only 0-7 and underscores (09 stays a string)
                return allIn(value, i + 1, "01234567_");
            }
            return true;
        }
        // Sexagesimal H:M[:S]: hours are a digit run with no leading zero
        int partStart = i;
        int parts = 0;
        for (int k = i; k <= value.length(); k++) {
            if (k == value.length() || value.charAt(k) == ':') {
                parts++;
                if (parts > 3) return false;
                if (parts == 1) {
                    if (!isDigitRun(value, partStart, k) || value.charAt(partStart) == '0') return false;
                } else {
                    // Minutes/seconds: 1-2 plain digits each (no underscores), tens <= 5
                    int len = k - partStart;
                    if (len < 1 || len > 2) return false;
                    for (int j = partStart; j < k; j++) {
                        if (value.charAt(j) < '0' || value.charAt(j) > '9') return false;
                    }
                    if (len == 2 && value.charAt(partStart) > '5') return false;
                }
                partStart = k + 1;
            }
        }
        return true;
    }

    private static boolean startsWithAt(String s, int from, String prefix) {
        if (s.length() - from < prefix.length()) return false;
        for (int k = 0; k < prefix.length(); k++) {
            if (s.charAt(from + k) != prefix.charAt(k)) return false;
        }
        return true;
    }

    private static boolean allIn(String s, int from, String alphabet) {
        if (s.length() <= from) return false;
        for (int k = from; k < s.length(); k++) {
            if (alphabet.indexOf(s.charAt(k)) < 0) return false;
        }
        return true;
    }

    private static boolean isDigitRun(String s, int from, int to) {
        if (from >= to || s.charAt(from) < '0' || s.charAt(from) > '9') return false;
        for (int k = from + 1; k < to; k++) {
            char c = s.charAt(k);
            if (!(c >= '0' && c <= '9') && c != '_') return false;
        }
        return true;
    }

    private static boolean isFloatShape(String value) {
        if (value.isEmpty()) return false;
        int i = (value.charAt(0) == '-' || value.charAt(0) == '+') ? 1 : 0;
        boolean dot = false, digit = false, exp = false;
        for (; i < value.length(); i++) {
            char c = value.charAt(i);
            // Underscores are visual separators (stripped before parsing, like SnakeYAML)
            if (c == '_' && digit) continue;
            if (c >= '0' && c <= '9') digit = true;
            else if (c == '.' && !dot && !exp) dot = true;
            else if ((c == 'e' || c == 'E') && digit && !exp) {
                exp = true;
                digit = false;
                if (i + 1 < value.length()
                        && (value.charAt(i + 1) == '+' || value.charAt(i + 1) == '-')) {
                    i++;
                }
            } else {
                return false;
            }
        }
        return digit && (dot || exp);
    }

    /**
     * Integer conversion by direct digit accumulation (no substrings, no
     * underscore-stripping copy on the hot path). Mirrors the previous
     * parseLong-based semantics exactly, including octal/hex/binary prefixes,
     * sexagesimal, and the BigDecimal-overflow fallback.
     */
    private static JqValue convertInteger(String value) {
        int s = 0;
        int e = value.length();
        boolean neg = false;
        if (s < e && (value.charAt(s) == '-' || value.charAt(s) == '+')) {
            neg = value.charAt(s) == '-';
            s++;
        }
        int base = 10;
        if (e - s > 2 && value.charAt(s) == '0'
                && (value.charAt(s + 1) == 'x' || value.charAt(s + 1) == 'X')) {
            base = 16;
            s += 2;
        } else if (e - s > 2 && value.charAt(s) == '0'
                && (value.charAt(s + 1) == 'b' || value.charAt(s + 1) == 'B')) {
            base = 2;
            s += 2;
        } else if (e - s > 1 && value.charAt(s) == '0') {
            // YAML 1.1 octal: leading 0 (e.g., 077 = 63)
            base = 8;
            s++;
        }
        try {
            long total = 0;
            long part = 0;
            boolean partHasDigit = false;
            boolean anyDigit = false;
            while (s < e) {
                char c = value.charAt(s);
                if (c == '_') {
                    s++;
                    continue;
                }
                if (c == ':' && base == 10) {
                    // Sexagesimal H:M[:S] part boundary (empty parts reject).
                    if (!partHasDigit) throw new NumberFormatException("empty sexagesimal part");
                    if (total > (Long.MAX_VALUE - part) / 60) {
                        throw new NumberFormatException("overflow");
                    }
                    total = total * 60 + part;
                    part = 0;
                    partHasDigit = false;
                    anyDigit = true;
                    s++;
                    continue;
                }
                int digit = Character.digit(c, base);
                if (digit < 0) throw new NumberFormatException("bad digit: " + c);
                if (part > (Long.MAX_VALUE - digit) / base) {
                    throw new NumberFormatException("overflow");
                }
                part = part * base + digit;
                partHasDigit = true;
                anyDigit = true;
                s++;
            }
            // A trailing colon leaves an empty part; no digits at all rejects.
            if (!anyDigit || !partHasDigit) throw new NumberFormatException("no digits");
            // Fold the final part (single-part values fold trivially).
            if (total > (Long.MAX_VALUE - part) / 60) throw new NumberFormatException("overflow");
            total = total * 60 + part;
            // Explicit negative zero is a float (matches JSON parsing).
            if (neg && total == 0) return JqNumber.of(-0.0, true);
            return JqNumber.of(neg ? -total : total);
        } catch (NumberFormatException ex) {
            return convertIntegerFallback(value);
        }
    }

    private static boolean exceedsSafeDecimalBounds(String s) {
        int len = s.length();
        if (len > 1_000) return true;
        int eIdx = s.indexOf('e');
        if (eIdx < 0) eIdx = s.indexOf('E');
        if (eIdx >= 0) {
            int p = eIdx + 1;
            if (p < len && (s.charAt(p) == '+' || s.charAt(p) == '-')) p++;
            while (p + 1 < len && s.charAt(p) == '0') p++;
            if (len - p > 5) return true;
            long exp = 0;
            for (int i = p; i < len; i++) {
                int d = s.charAt(i) - '0';
                if (d < 0 || d > 9) return true;
                exp = exp * 10 + d;
            }
            if (exp > 10_000) return true;
        }
        return false;
    }

    /** Overflow/malformed fallback: BigDecimal (bounded), else double/string. */
    private static JqValue convertIntegerFallback(String value) {
        try {
            String clean = value.indexOf('_') < 0 ? value : value.replace("_", "");
            if (clean.length() > 1_000) {
                return JqNumber.of(Double.parseDouble(clean));
            }
            return JqNumber.of(new BigDecimal(clean));
        } catch (NumberFormatException e2) {
            return JqString.of(value); // fallback
        }
    }

    private static JqValue convertFloat(String value) {
        if (value.equals(".inf") || value.equals(".Inf") || value.equals(".INF")) {
            return JqNumber.of(Double.POSITIVE_INFINITY);
        }
        if (value.equals("-.inf") || value.equals("-.Inf") || value.equals("-.INF")) {
            return JqNumber.of(Double.NEGATIVE_INFINITY);
        }
        if (value.equals(".nan") || value.equals(".NaN") || value.equals(".NAN")) {
            return JqNumber.of(Double.NaN);
        }
        try {
            // Underscores stripped only when present (the common case parses
            // directly with zero copying). BigDecimal first for exactness
            // (trailing zeros and long digit runs survive); doubles cannot
            // hold them, and Double.parseDouble silently truncates.
            String clean = value.indexOf('_') < 0 ? value : value.replace("_", "");
            if (exceedsSafeDecimalBounds(clean)) {
                return JqNumber.of(Double.parseDouble(clean), true);
            }
            try {
                BigDecimal parsed = new BigDecimal(clean);
                // Explicit negative zero is a float (matches JSON parsing).
                if (parsed.signum() == 0 && clean.charAt(0) == '-') return JqNumber.of(-0.0, true);
                return JqNumber.of(parsed, true);
            } catch (NumberFormatException e) {
                // Forms BigDecimal rejects but doubles accept (trailing dot).
                return JqNumber.of(Double.parseDouble(clean), true);
            }
        } catch (NumberFormatException e) {
            return JqString.of(value); // fallback
        }
    }
}

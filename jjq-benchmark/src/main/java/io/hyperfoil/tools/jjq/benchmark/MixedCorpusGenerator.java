package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqDocument;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Deterministic generator for a heterogeneous JSON benchmark corpus designed to
 * counter JIT MDO/uncommon-trap overfitting, CPU branch-predictor (TAGE)
 * memorization, L3 cache residency, and internal {@code SymbolTable}/schema-cache
 * warmth that distort single-file JMH benchmarks.
 *
 * <p>Generates {@value #BASE_DOC_COUNT} distinct, RFC 8259-valid (unique-key)
 * documents (~15 KiB mean) evenly split across 8 structural/layout archetypes:</p>
 * <ol>
 *   <li><b>COMPACT_TELEMETRY</b>: pure canonical compact JSON (zero dirty tokens),
 *       dotted metric keys spanning 8–48 B, mix of repeated and varying schemas.</li>
 *   <li><b>JSONB_SPACED</b>: PostgreSQL {@code jsonb::text} spacing ({@code ": "}
 *       and {@code ", "}), keys spanning every length tier (2–64 B), short and
 *       long scalars, 25% with non-ASCII UTF-8 string values and clean ASCII keys.</li>
 *   <li><b>PRETTY_NESTED</b>: multi-line pretty-printed ({@code \n  } and
 *       {@code \r\n\t}) deeply nested configs/schemas incorporating {@code schema-run.json}.</li>
 *   <li><b>ESCAPED_UNICODE</b>: multi-script UTF-8 (Latin-1, CJK, Cyrillic, emoji),
 *       varied escape densities/positions, real {@code twitter.json} status slices,
 *       and ~35% with escaped or non-ASCII UTF-8 object keys.</li>
 *   <li><b>NUMBERS_MIXED</b>: dense numeric arrays/objects (50% root array, 50% root
 *       object) covering ints, 64-bit longs, canonical floats, sparse non-canonical
 *       ({@code .0}, {@code 1e6}, {@code >=1e7}), and BigInteger/BigDecimal literals.</li>
 *   <li><b>WIDE_MULTITENANT</b>: wide 80–150 key objects with unique per-doc tenant
 *       prefixes (~10K unique keys across the corpus, churning {@code SymbolTable}
 *       past its 4,096-slot capacity and stressing strict duplicate checking).</li>
 *   <li><b>PROD_SLICES</b>: real {@code pcp_time_series} + {@code rhivos_config}
 *       slices sampled across all workloads in {@code production-upload-14mb.json},
 *       formatted 50% compact / 50% {@code jsonb::text}-spaced.</li>
 *   <li><b>POLYMORPHIC_API</b>: heterogeneous event arrays/envelopes (50% root array)
 *       where every sibling object has a distinct shuffled key subset, mixed value
 *       tags, empty containers/strings, and varied string lengths (0–320 B).</li>
 * </ol>
 *
 * <p>Three working-set modes share the exact same per-document distribution:</p>
 * <ul>
 *   <li>{@code warm}: the 512 distinct base documents shuffled (~7.5 MiB raw JSON;
 *       exceeds L1/L2, fits in L3, defeats C2 MDO + TAGE + intern overfitting).</li>
 *   <li>{@code cold}: {@value #COLD_SLABS} independently shuffled slabs of those 512
 *       documents ({@code 14,336} physically distinct {@code byte[]} buffers, ~210 MiB
 *       raw JSON — &gt;2x larger than a 96 MiB 3D V-Cache L3, forcing DRAM traffic while
 *       keeping the exact same mean byte size as {@code warm}).</li>
 *   <li>{@code single}: single ~15 KiB representative document repeated every op
 *       (opt-in diagnostic control via {@code -p workingSet=single,warm,cold}).</li>
 * </ul>
 */
final class MixedCorpusGenerator {

    static final int ARCHETYPE_COUNT = 8;
    static final int DOCS_PER_ARCHETYPE = 64;
    static final int BASE_DOC_COUNT = ARCHETYPE_COUNT * DOCS_PER_ARCHETYPE; // 512
    static final int COLD_SLABS = 28; // 14,336 buffers (~210 MiB raw JSON)
    static final long SEED = 0x5EED_CAFE_2026_0369L;

    private static final String SLAB_MARKER = "SLAB_0000";
    private static final byte[] SLAB_MARKER_BYTES = SLAB_MARKER.getBytes(StandardCharsets.US_ASCII);
    private static final int SLAB_DIGITS_REL_OFFSET = 5; // offset of "0000" within SLAB_0000

    private static final String[] ESCAPE_TOKENS = {
            "\\\"", "\\\\", "\\n", "\\t", "\\r", "\\b", "\\f", "\\u001f", "\\u2014"
    };

    private static final String[] UTF8_TOKENS = {
            "caf\u00e9", "na\u00efve", "r\u00e9sum\u00e9", "\u00fcber",
            "\u6771\u4eac\u6027\u80fd", "\u8a08\u6e2c\u30c7\u30fc\u30bf",
            "\u043f\u0440\u043e\u0438\u0437\u0432\u043e\u0434\u0438\u0442\u0435\u043b\u044c\u043d\u043e\u0441\u0442\u044c",
            "\ud83d\ude80", "\ud83d\udd25", "\ud83d\udcca"
    };

    private static final String[] JSONB_KEYS_2_5 = {
            "id", "ts", "cpu", "mem", "tag", "env", "uid", "ver", "seq", "err", "lat", "ops"
    };
    private static final String[] JSONB_KEYS_6_13 = {
            "run_uuid", "build_arch", "kernel_ver", "host_name", "region_id",
            "cluster_tag", "sample_idx", "elapsed_ms", "status_code", "worker_pool"
    };
    private static final String[] JSONB_KEYS_14_21 = {
            "pcp.mem.util.used", "network.rx.packets", "cpu.user.total_pct",
            "disk.io.read_bytes", "jvm.gc.pause_millis", "http.server.latency"
    };
    private static final String[] JSONB_KEYS_22_29 = {
            "kernel.percpu.cpu.user[c00]", "mem.numa.util.active[node0]",
            "network.interface.in.bytes", "scheduler.runqueue.wait_ns"
    };
    private static final String[] JSONB_KEYS_30_37 = {
            "disk.dev.read_bytes.total[nvme0n1]", "kernel.all.pressure.cpu.some.avg10",
            "cgroup.memory.stat.inactive_file"
    };
    private static final String[] JSONB_KEYS_38_45 = {
            "storage.nvme.queue_depth.max_wait_ns[p01]",
            "kernel.percpu.interrupts.local_timer[c07]",
            "network.sockstat.tcp.inuse_connections_v4"
    };
    private static final String[] JSONB_KEYS_46_64 = {
            "telemetry.cluster.region_us_east.node_04.subsystem.counter_total",
            "observability.pipeline.ingest.stage_transform.batch_duration_us"
    };

    private static final String[] TELEMETRY_KEYS = {
            "ts", "host", "node_id", "kernel_ver", "pcp.mem.util.used", "pcp.mem.util.free",
            "pcp.mem.util.cached", "pcp.mem.util.bufmem", "pcp.swap.used", "pcp.load.avg1",
            "pcp.load.avg5", "pcp.load.avg15", "kernel.all.cpu.user", "kernel.all.cpu.sys",
            "kernel.all.cpu.idle", "kernel.all.cpu.wait", "kernel.percpu.cpu.user[c00]",
            "kernel.percpu.cpu.user[c01]", "kernel.percpu.cpu.sys[c00]", "kernel.percpu.cpu.sys[c01]",
            "disk.dev.read_bytes.total[nvme0n1]", "disk.dev.write_bytes.total[nvme0n1]",
            "disk.dev.read_bytes.total[nvme0n1.p1]", "disk.dev.write_bytes.total[nvme0n1.p1]",
            "network.interface.in.bytes[eth0]", "network.interface.out.bytes[eth0]",
            "network.interface.in.packets[eth0]", "network.interface.out.packets[eth0]",
            "storage.nvme.queue_depth.max_wait_ns[p01]", "storage.nvme.queue_depth.avg_wait_ns[p01]",
            "jvm.gc.young.count", "jvm.gc.young.pause_ms"
    };

    private static final String[] POLY_KEY_POOL = {
            "id", "ts", "lvl", "msg", "src", "dst", "uid", "req_id", "trace_id", "span_id",
            "service_name", "environment", "http_method", "http_status", "request_path",
            "response_bytes", "latency_micros", "user_agent", "client_ip", "region_code",
            "availability_zone", "container_id", "pod_namespace", "retry_count", "cache_hit",
            "error_code", "error_detail", "payload_meta", "tags_list", "extra_attrs",
            "feature_flags", "tenant_slug", "billing_tier", "schema_version", "correlation_key",
            "auth_subject", "rate_limit_rem", "upstream_host", "db_query_ms", "queue_depth",
            "telemetry.event.category.primary_label", "telemetry.event.pipeline.stage_name",
            "payload.signature.verification.algorithm", "session.context.locale.display_tag",
            "k1", "k2", "k3", "k4"
    };

    private static final String[] REGIONS = {"us-east-1", "us-west-2", "eu-central-1", "ap-northeast-1"};
    private static final String[] ARCHS = {"x86_64", "aarch64", "s390x", "ppc64le"};
    private static final String[] METHODS = {"GET", "POST", "PUT", "PATCH", "DELETE"};

    private MixedCorpusGenerator() {}

    record Corpus(byte[][] payloads, long totalBytes, int uniqueBaseDocs, int slabs) {
        double avgBytes() {
            return (double) totalBytes / payloads.length;
        }
    }

    static Corpus build(String workingSet) throws IOException {
        SplittableRandom rng = new SplittableRandom(SEED);
        RealFixtures fixtures = RealFixtures.load();

        byte[][] baseDocs = new byte[BASE_DOC_COUNT][];
        int[] slabOffsets = new int[BASE_DOC_COUNT];

        int pos = 0;
        for (int i = 0; i < DOCS_PER_ARCHETYPE; i++) {
            baseDocs[pos++] = generateCompactTelemetry(i, rng);
        }
        for (int i = 0; i < DOCS_PER_ARCHETYPE; i++) {
            baseDocs[pos++] = generateJsonbSpaced(i, rng);
        }
        for (int i = 0; i < DOCS_PER_ARCHETYPE; i++) {
            baseDocs[pos++] = generatePrettyNested(i, rng, fixtures.schemaRunCompact);
        }
        for (int i = 0; i < DOCS_PER_ARCHETYPE; i++) {
            baseDocs[pos++] = generateEscapedUnicode(i, rng, fixtures.twitterStatuses);
        }
        for (int i = 0; i < DOCS_PER_ARCHETYPE; i++) {
            baseDocs[pos++] = generateNumbersMixed(i, rng);
        }
        for (int i = 0; i < DOCS_PER_ARCHETYPE; i++) {
            baseDocs[pos++] = generateWideMultitenant(i, rng);
        }
        for (int i = 0; i < DOCS_PER_ARCHETYPE; i++) {
            baseDocs[pos++] = generateProdSlice(i, rng, fixtures.prodPcpSamples, fixtures.rhivosConfigCompact);
        }
        for (int i = 0; i < DOCS_PER_ARCHETYPE; i++) {
            baseDocs[pos++] = generatePolymorphicApi(i, rng);
        }

        long baseTotalBytes = 0;
        for (int i = 0; i < BASE_DOC_COUNT; i++) {
            slabOffsets[i] = findSlabDigitsOffset(baseDocs[i]);
            baseTotalBytes += baseDocs[i].length;
        }

        switch (workingSet) {
            case "single" -> {
                // Pick the single compact telemetry doc whose size is closest to the
                // overall corpus mean so single-vs-warm-vs-cold latency stays apples-to-apples.
                long meanBytes = baseTotalBytes / BASE_DOC_COUNT;
                byte[] best = baseDocs[0];
                long bestDiff = Math.abs(best.length - meanBytes);
                for (int i = 1; i < DOCS_PER_ARCHETYPE; i++) {
                    long diff = Math.abs(baseDocs[i].length - meanBytes);
                    if (diff < bestDiff) {
                        best = baseDocs[i];
                        bestDiff = diff;
                    }
                }
                return new Corpus(new byte[][]{best}, best.length, 1, 1);
            }
            case "warm" -> {
                int[] perm = shuffledIndices(BASE_DOC_COUNT, new SplittableRandom(SEED ^ 0x1111_2222_3333_4444L));
                byte[][] payloads = new byte[BASE_DOC_COUNT][];
                for (int i = 0; i < BASE_DOC_COUNT; i++) {
                    payloads[i] = baseDocs[perm[i]];
                }
                return new Corpus(payloads, baseTotalBytes, BASE_DOC_COUNT, 1);
            }
            case "cold" -> {
                int totalCount = BASE_DOC_COUNT * COLD_SLABS;
                byte[][] payloads = new byte[totalCount][];
                long totalBytes = 0;
                int out = 0;
                for (int s = 0; s < COLD_SLABS; s++) {
                    int[] perm = shuffledIndices(BASE_DOC_COUNT,
                            new SplittableRandom(SEED ^ ((s + 1L) * 0x9E37_79B9_7F4A_7C15L)));
                    for (int j = 0; j < BASE_DOC_COUNT; j++) {
                        int b = perm[j];
                        byte[] copy = baseDocs[b].clone();
                        patchSlabDigits(copy, slabOffsets[b], s);
                        payloads[out++] = copy;
                        totalBytes += copy.length;
                    }
                }
                return new Corpus(payloads, totalBytes, BASE_DOC_COUNT, COLD_SLABS);
            }
            default -> throw new IllegalArgumentException(
                    "Unknown workingSet '" + workingSet + "' (expected: warm, cold, or single)");
        }
    }

    // ========================================================================
    //  Archetype 0: COMPACT_TELEMETRY (pure canonical compact JSON)
    // ========================================================================

    private static byte[] generateCompactTelemetry(int docIdx, SplittableRandom rng) {
        StringBuilder sb = new StringBuilder(18_000);
        boolean sharedSchema = (docIdx & 1) == 0;
        int rows = 18 + rng.nextInt(10); // ~14-20 KiB
        String cluster = "cluster_" + (docIdx % 16);
        String prefix = sharedSchema ? "" : ("d" + docIdx + ".");

        sb.append("{\"_slab\":\"").append(SLAB_MARKER)
                .append("\",\"doc_id\":").append(10_000 + docIdx)
                .append(",\"cluster\":\"").append(cluster)
                .append("\",\"region\":\"").append(REGIONS[docIdx % REGIONS.length])
                .append("\",\"arch\":\"").append(ARCHS[docIdx % ARCHS.length])
                .append("\",\"canonical\":true,\"samples\":[");

        int baseCols = 22 + rng.nextInt(9);
        for (int r = 0; r < rows; r++) {
            if (r > 0) sb.append(',');
            sb.append('{');
            int cols = sharedSchema ? baseCols : (16 + rng.nextInt(TELEMETRY_KEYS.length - 16));
            for (int c = 0; c < cols; c++) {
                if (c > 0) sb.append(',');
                sb.append('"').append(prefix).append(TELEMETRY_KEYS[c]).append("\":");
                if (c == 0) {
                    sb.append(1_700_000_000L + docIdx * 3600L + r * 15L);
                } else if (c == 1) {
                    sb.append("\"worker-").append(docIdx % 32).append('-').append(r % 8).append('"');
                } else if (c == 2) {
                    sb.append("\"node-").append(100 + (docIdx + r) % 900).append('"');
                } else if (c == 3) {
                    sb.append("\"6.12.").append(docIdx % 20).append("-rhivos\"");
                } else if ((c & 3) == 0) {
                    // Canonical float: < 1e6, non-zero trailing fractional digit
                    appendCanonicalFloat(sb, rng);
                } else if ((c & 7) == 5) {
                    sb.append((rng.nextInt() & 1) == 0 ? "true" : "false");
                } else {
                    sb.append(rng.nextInt(500_000));
                }
            }
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ========================================================================
    //  Archetype 1: JSONB_SPACED (PostgreSQL jsonb::text, all key-length tiers)
    // ========================================================================

    private static byte[] generateJsonbSpaced(int docIdx, SplittableRandom rng) {
        StringBuilder sb = new StringBuilder(16_000);
        boolean includeUtf8Value = (docIdx & 3) == 0;
        int records = 12 + rng.nextInt(6);

        sb.append("{\"_slab\":\"").append(SLAB_MARKER)
                .append("\",\"run_id\":").append(20_000 + docIdx)
                .append(",\"owner\":\"");
        if (includeUtf8Value) {
            sb.append("ci-caf\u00e9-\u6771\u4eac-").append(docIdx);
        } else {
            sb.append("ci-runner-").append(docIdx);
        }
        sb.append("\",\"records\":[");

        for (int r = 0; r < records; r++) {
            if (r > 0) sb.append(',');
            sb.append('{');
            int emitted = 0;
            // Pick keys from every length tier so appendShortScalarFields sees
            // realistic branch distributions across <=5, 6..13, 14..21, 22..29,
            // 30..37, 38..45, and >45 bytes.
            emitted = appendKeyTier(sb, JSONB_KEYS_2_5, 4, emitted, docIdx, r, rng, false);
            emitted = appendKeyTier(sb, JSONB_KEYS_6_13, 4, emitted, docIdx, r, rng, false);
            emitted = appendKeyTier(sb, JSONB_KEYS_14_21, 3, emitted, docIdx, r, rng, false);
            emitted = appendKeyTier(sb, JSONB_KEYS_22_29, 3, emitted, docIdx, r, rng, false);
            emitted = appendKeyTier(sb, JSONB_KEYS_30_37, 2, emitted, docIdx, r, rng, false);
            emitted = appendKeyTier(sb, JSONB_KEYS_38_45, 2, emitted, docIdx, r, rng, false);
            appendKeyTier(sb, JSONB_KEYS_46_64, 2, emitted, docIdx, r, rng, true);
            sb.append('}');
        }
        sb.append("]}");
        return toJsonbSpaced(sb.toString()).getBytes(StandardCharsets.UTF_8);
    }

    private static int appendKeyTier(StringBuilder sb, String[] keys, int count, int emitted,
                                     int docIdx, int row, SplittableRandom rng, boolean allowLongStr) {
        int start = rng.nextInt(keys.length);
        int n = Math.min(count, keys.length);
        for (int i = 0; i < n; i++) {
            if (emitted++ > 0) sb.append(',');
            String key = keys[(start + i) % keys.length];
            sb.append('"').append(key).append("\":");
            int kind = rng.nextInt(10);
            if (kind < 3) {
                sb.append(rng.nextInt(-50_000, 500_000));
            } else if (kind < 5) {
                if (rng.nextInt(4) == 0) {
                    sb.append(rng.nextInt(1000)).append(".0");
                } else {
                    appendCanonicalFloat(sb, rng);
                }
            } else if (kind == 5) {
                sb.append(rng.nextBoolean() ? "true" : "false");
            } else if (kind == 6) {
                sb.append("null");
            } else if (allowLongStr && kind == 9) {
                // > 55 bytes string to exercise the appendShortScalarFields length cap
                sb.append('"');
                appendCleanAscii(sb, 64 + rng.nextInt(72), rng);
                sb.append('"');
            } else {
                // 3..48 byte clean string (within <= 55 byte fast-path)
                sb.append('"');
                appendCleanAscii(sb, 4 + rng.nextInt(44), rng);
                sb.append('"');
            }
        }
        return emitted;
    }

    // ========================================================================
    //  Archetype 2: PRETTY_NESTED (multi-line \n  and \r\n\t deep trees)
    // ========================================================================

    private static byte[] generatePrettyNested(int docIdx, SplittableRandom rng, String schemaRunCompact) {
        StringBuilder sb = new StringBuilder(14_000);
        boolean crlfTab = (docIdx & 1) == 1;
        sb.append("{\"_slab\":\"").append(SLAB_MARKER)
                .append("\",\"deployment\":\"svc-").append(docIdx)
                .append("\",\"empty_meta\":{},\"empty_hooks\":[]");

        if ((docIdx & 3) == 0) {
            // Embed real Hyperfoil schema-run.json + randomized deployment overrides
            sb.append(",\"schema\":").append(schemaRunCompact);
            sb.append(",\"overrides\":");
            appendNestedTree(sb, 0, 4, rng);
        } else {
            sb.append(",\"clusters\":[");
            int clusters = 5 + rng.nextInt(3);
            for (int c = 0; c < clusters; c++) {
                if (c > 0) sb.append(',');
                sb.append("{\"name\":\"cl-").append(docIdx).append('-').append(c)
                        .append("\",\"region\":\"").append(REGIONS[(docIdx + c) % REGIONS.length])
                        .append("\",\"primary\":");
                appendNestedTree(sb, 0, 4 + (c & 1), rng);
                sb.append(",\"fallback\":");
                appendNestedTree(sb, 0, 3 + (c & 1), rng);
                sb.append('}');
            }
            sb.append(']');
        }
        sb.append('}');

        String pretty = crlfTab
                ? toPretty(sb.toString(), "\r\n", "\t")
                : toPretty(sb.toString(), "\n", "  ");
        return pretty.getBytes(StandardCharsets.UTF_8);
    }

    private static void appendNestedTree(StringBuilder sb, int depth, int maxDepth, SplittableRandom rng) {
        sb.append('{');
        int fields = depth < 2 ? (3 + rng.nextInt(2)) : (2 + rng.nextInt(3));
        for (int i = 0; i < fields; i++) {
            if (i > 0) sb.append(',');
            sb.append("\"cfg_d").append(depth).append("_f").append(i).append("\":");
            if (depth < maxDepth && i == fields - 1) {
                appendNestedTree(sb, depth + 1, maxDepth, rng);
            } else if (depth < maxDepth - 1 && i == 0 && rng.nextInt(3) == 0) {
                sb.append('[');
                int arrLen = rng.nextInt(4);
                for (int a = 0; a < arrLen; a++) {
                    if (a > 0) sb.append(',');
                    sb.append("{\"k\":\"v").append(a).append('_').append(rng.nextInt(999))
                            .append("\",\"w\":").append(rng.nextInt(100)).append('}');
                }
                sb.append(']');
            } else {
                int kind = rng.nextInt(5);
                if (kind == 0) {
                    sb.append(rng.nextInt(-1000, 100_000));
                } else if (kind == 1) {
                    appendCanonicalFloat(sb, rng);
                } else if (kind == 2) {
                    sb.append(rng.nextBoolean() ? "true" : "false");
                } else if (kind == 3) {
                    sb.append("null");
                } else {
                    sb.append('"');
                    appendCleanAscii(sb, 8 + rng.nextInt(28), rng);
                    sb.append('"');
                }
            }
        }
        sb.append('}');
    }

    // ========================================================================
    //  Archetype 3: ESCAPED_UNICODE (multi-script, escapes, twitter.json slices)
    // ========================================================================

    private static byte[] generateEscapedUnicode(int docIdx, SplittableRandom rng, String[] twitterStatuses) {
        StringBuilder sb = new StringBuilder(18_000);
        boolean jsonbSpaced = (docIdx & 1) == 1;
        boolean dirtyKey = (docIdx % 3) == 0; // ~33% of archetype 3 (~4% of corpus) has escaped/UTF-8 key

        sb.append("{\"_slab\":\"").append(SLAB_MARKER)
                .append("\",\"locale_doc\":").append(docIdx);

        if (dirtyKey) {
            if ((docIdx & 1) == 0) {
                sb.append(",\"log\\\\path\\t").append(docIdx).append("\":\"/var/log/\\\"app\\\"/run.log\"");
            } else {
                sb.append(",\"r\u00e9sum\u00e9_\u6307\u6a19_").append(docIdx).append("\":\"ok-\\u2014-\ud83d\ude80\"");
            }
        }

        if ((docIdx & 1) == 0 && twitterStatuses.length >= 3) {
            // Real multi-script / URL-escaped slices from twitter.json (3 statuses ≈ 15 KiB)
            sb.append(",\"statuses\":[");
            int base = (docIdx * 3) % twitterStatuses.length;
            for (int k = 0; k < 3; k++) {
                if (k > 0) sb.append(',');
                sb.append(twitterStatuses[(base + k) % twitterStatuses.length]);
            }
            sb.append(']');
        } else {
            // Synthetic escaped + multi-script UTF-8 entries with varied escape densities
            int entries = 28 + rng.nextInt(14);
            sb.append(",\"messages\":[");
            for (int e = 0; e < entries; e++) {
                if (e > 0) sb.append(',');
                sb.append("{\"seq\":").append(e)
                        .append(",\"author\":\"user_").append(UTF8_TOKENS[rng.nextInt(UTF8_TOKENS.length)])
                        .append('_').append(e).append('"')
                        .append(",\"body\":\"");
                appendEscapedAndUtf8Body(sb, 180 + rng.nextInt(260), rng);
                sb.append("\",\"path\":\"/srv/data/\\\"").append(docIdx).append('_').append(e)
                        .append("\\\"/part\\\\").append(e % 10).append('"')
                        .append(",\"clean_tag\":\"");
                appendCleanAscii(sb, 10 + rng.nextInt(20), rng);
                sb.append("\"}");
            }
            sb.append(']');
        }
        sb.append('}');

        String json = jsonbSpaced ? toJsonbSpaced(sb.toString()) : sb.toString();
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static void appendEscapedAndUtf8Body(StringBuilder sb, int approxLen, SplittableRandom rng) {
        // Place escapes at randomized early/middle/late positions with ~2-6% density
        int targetEnd = sb.length() + approxLen;
        while (sb.length() < targetEnd) {
            int roll = rng.nextInt(100);
            if (roll < 5) {
                sb.append(ESCAPE_TOKENS[rng.nextInt(ESCAPE_TOKENS.length)]);
            } else if (roll < 15) {
                sb.append(UTF8_TOKENS[rng.nextInt(UTF8_TOKENS.length)]);
            } else {
                appendCleanAscii(sb, 4 + rng.nextInt(12), rng);
                sb.append(' ');
            }
        }
    }

    // ========================================================================
    //  Archetype 4: NUMBERS_MIXED (50% root array, canonical + non-canonical)
    // ========================================================================

    private static byte[] generateNumbersMixed(int docIdx, SplittableRandom rng) {
        StringBuilder sb = new StringBuilder(18_000);
        boolean rootArray = (docIdx & 1) == 0;
        boolean jsonbSpaced = (docIdx & 2) != 0;
        int rows = 70 + rng.nextInt(30);

        if (rootArray) {
            sb.append("[{\"_slab\":\"").append(SLAB_MARKER)
                    .append("\",\"series_id\":").append(docIdx).append('}');
            for (int r = 0; r < rows; r++) {
                sb.append(",[");
                int cols = 12 + rng.nextInt(8);
                for (int c = 0; c < cols; c++) {
                    if (c > 0) sb.append(',');
                    appendVariedNumber(sb, docIdx, r, c, rng);
                }
                sb.append(']');
            }
            sb.append(']');
        } else {
            sb.append("{\"_slab\":\"").append(SLAB_MARKER)
                    .append("\",\"series_id\":").append(docIdx)
                    .append(",\"points\":[");
            for (int r = 0; r < rows; r++) {
                if (r > 0) sb.append(',');
                sb.append("{\"ts\":").append(1_700_000_000_000L + r * 1000L)
                        .append(",\"i\":");
                appendVariedNumber(sb, docIdx, r, 0, rng);
                sb.append(",\"cpu\":");
                appendVariedNumber(sb, docIdx, r, 1, rng);
                sb.append(",\"mem_bytes\":");
                appendVariedNumber(sb, docIdx, r, 2, rng);
                sb.append(",\"latency_ms\":");
                appendVariedNumber(sb, docIdx, r, 3, rng);
                sb.append(",\"ratio\":");
                appendVariedNumber(sb, docIdx, r, 4, rng);
                sb.append(",\"big_counter\":");
                appendVariedNumber(sb, docIdx, r, 5, rng);
                sb.append('}');
            }
            sb.append("]}");
        }

        String json = jsonbSpaced ? toJsonbSpaced(sb.toString()) : sb.toString();
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static void appendVariedNumber(StringBuilder sb, int docIdx, int row, int col, SplittableRandom rng) {
        int kind = (docIdx + row + col + rng.nextInt(12)) % 12;
        switch (kind) {
            case 0, 1 -> sb.append(rng.nextInt(0, 10_000));
            case 2 -> sb.append(-rng.nextInt(1, 500_000));
            case 3 -> sb.append(1_700_000_000_000L + rng.nextLong(1_000_000_000L));
            case 4 -> sb.append(-9_007_199_254_740_000L + rng.nextLong(1_000_000L));
            case 5, 6 -> appendCanonicalFloat(sb, rng);
            case 7 -> sb.append(rng.nextInt(1, 999)).append(".0"); // sparse non-canonical .0
            case 8 -> sb.append(10_000_000 + rng.nextInt(90_000_000)).append('.').append(1 + rng.nextInt(9)); // >=1e7
            case 9 -> sb.append(1 + rng.nextInt(9)).append('.').append(10 + rng.nextInt(89))
                    .append(rng.nextBoolean() ? "e6" : "e-4");
            case 10 -> sb.append("3.1415926535897932384").append(10 + rng.nextInt(89)); // BigDecimal precision
            default -> sb.append("12345678901234567890").append(1000 + rng.nextInt(9000)); // BigInteger scale
        }
    }

    // ========================================================================
    //  Archetype 5: WIDE_MULTITENANT (high-cardinality keys > SymbolTable 4096)
    // ========================================================================

    private static byte[] generateWideMultitenant(int docIdx, SplittableRandom rng) {
        StringBuilder sb = new StringBuilder(18_000);
        boolean jsonbSpaced = (docIdx & 1) == 1;
        String tenant = String.format("t%02d", docIdx);

        sb.append("{\"_slab\":\"").append(SLAB_MARKER)
                .append("\",\"tenant\":\"").append(tenant)
                .append("\",\"shards\":[");

        int shards = 3;
        for (int s = 0; s < shards; s++) {
            if (s > 0) sb.append(',');
            sb.append('{');
            int keyCount = 90 + rng.nextInt(40); // ~330 unique keys per doc -> >20K across 64 docs
            for (int k = 0; k < keyCount; k++) {
                if (k > 0) sb.append(',');
                sb.append('"');
                int bucket = k % 5;
                switch (bucket) {
                    case 0 -> sb.append(tenant).append('_').append(s).append('_').append(k); // 7-9 B
                    case 1 -> sb.append(tenant).append(".svc").append(s).append(".m_").append(k); // 13-16 B
                    case 2 -> sb.append(tenant).append(".cluster_west.svc_").append(s)
                            .append(".counter_").append(k); // 28-32 B
                    case 3 -> sb.append("tenant_").append(tenant).append(".shard_").append(s)
                            .append(".subsystem_io.metric_").append(k); // 39-44 B
                    default -> sb.append("observability.tenant_").append(tenant).append(".shard_").append(s)
                            .append(".pipeline.stage_ingest.counter_").append(k); // 58-63 B
                }
                sb.append("\":");
                int vKind = rng.nextInt(5);
                if (vKind == 0) {
                    sb.append(rng.nextInt(1_000_000));
                } else if (vKind == 1) {
                    appendCanonicalFloat(sb, rng);
                } else if (vKind == 2) {
                    sb.append(rng.nextBoolean() ? "true" : "false");
                } else if (vKind == 3) {
                    sb.append("null");
                } else {
                    sb.append('"');
                    appendCleanAscii(sb, 6 + rng.nextInt(26), rng);
                    sb.append('"');
                }
            }
            sb.append('}');
        }
        sb.append("]}");

        String json = jsonbSpaced ? toJsonbSpaced(sb.toString()) : sb.toString();
        return json.getBytes(StandardCharsets.UTF_8);
    }

    // ========================================================================
    //  Archetype 6: PROD_SLICES (real production-upload-14mb.json slices)
    // ========================================================================

    private static byte[] generateProdSlice(int docIdx, SplittableRandom rng,
                                            String[] pcpSamples, String rhivosConfigCompact) {
        StringBuilder sb = new StringBuilder(20_000);
        boolean jsonbSpaced = (docIdx & 1) == 1;
        boolean utf8User = (docIdx & 3) == 0;

        sb.append("{\"_slab\":\"").append(SLAB_MARKER)
                .append("\",\"run_id\":\"").append(300_000 + docIdx)
                .append("\",\"user\":\"").append(utf8User ? "ci-caf\u00e9-user" : "ci-user")
                .append("\",\"rhivos_config\":").append(rhivosConfigCompact)
                .append(",\"pcp_time_series\":[");

        int stride = Math.max(1, (pcpSamples.length - 3) / DOCS_PER_ARCHETYPE);
        int start = (docIdx * stride) % Math.max(1, pcpSamples.length - 3);
        int count = Math.min(3, pcpSamples.length);
        for (int k = 0; k < count; k++) {
            if (k > 0) sb.append(',');
            sb.append(pcpSamples[(start + k) % pcpSamples.length]);
        }
        sb.append("]}");

        String json = jsonbSpaced ? toJsonbSpaced(sb.toString()) : sb.toString();
        return json.getBytes(StandardCharsets.UTF_8);
    }

    // ========================================================================
    //  Archetype 7: POLYMORPHIC_API (heterogeneous sibling shapes & value tags)
    // ========================================================================

    private static byte[] generatePolymorphicApi(int docIdx, SplittableRandom rng) {
        StringBuilder sb = new StringBuilder(18_000);
        boolean rootArray = (docIdx & 1) == 0;
        int layout = docIdx % 3; // 0 = compact, 1 = jsonb, 2 = pretty
        int events = (layout == 2) ? (16 + rng.nextInt(8)) : (22 + rng.nextInt(12));
        int[] keyOrder = new int[POLY_KEY_POOL.length];
        for (int i = 0; i < keyOrder.length; i++) keyOrder[i] = i;

        if (rootArray) {
            sb.append("[{\"_slab\":\"").append(SLAB_MARKER)
                    .append("\",\"batch_id\":").append(docIdx).append('}');
        } else {
            sb.append("{\"_slab\":\"").append(SLAB_MARKER)
                    .append("\",\"batch_id\":").append(docIdx)
                    .append(",\"events\":[");
        }

        for (int e = 0; e < events; e++) {
            if (rootArray || e > 0) sb.append(',');
            // Fisher-Yates partial shuffle so every sibling object has a unique shape & key order
            int fields = 6 + rng.nextInt(12);
            sb.append('{');
            for (int f = 0; f < fields; f++) {
                int swap = f + rng.nextInt(keyOrder.length - f);
                int tmp = keyOrder[f];
                keyOrder[f] = keyOrder[swap];
                keyOrder[swap] = tmp;

                if (f > 0) sb.append(',');
                sb.append('"').append(POLY_KEY_POOL[keyOrder[f]]).append("\":");
                appendPolymorphicValue(sb, rng);
            }
            sb.append('}');
        }
        sb.append(rootArray ? "]" : "]}");

        String raw = sb.toString();
        String formatted = switch (layout) {
            case 1 -> toJsonbSpaced(raw);
            case 2 -> toPretty(raw, "\n", "  ");
            default -> raw;
        };
        return formatted.getBytes(StandardCharsets.UTF_8);
    }

    private static void appendPolymorphicValue(StringBuilder sb, SplittableRandom rng) {
        int kind = rng.nextInt(12);
        switch (kind) {
            case 0 -> sb.append("\"\""); // empty string
            case 1, 2 -> {
                sb.append('"');
                appendCleanAscii(sb, 3 + rng.nextInt(36), rng);
                sb.append('"');
            }
            case 3 -> {
                // Longer string with occasional escape or UTF-8
                sb.append('"');
                if (rng.nextInt(3) == 0) {
                    appendEscapedAndUtf8Body(sb, 60 + rng.nextInt(180), rng);
                } else {
                    appendCleanAscii(sb, 60 + rng.nextInt(220), rng);
                }
                sb.append('"');
            }
            case 4 -> sb.append(rng.nextInt(-10_000, 1_000_000));
            case 5 -> sb.append(1_700_000_000_000L + rng.nextLong(500_000_000L));
            case 6 -> appendCanonicalFloat(sb, rng);
            case 7 -> sb.append(rng.nextBoolean() ? "true" : "false");
            case 8 -> sb.append("null");
            case 9 -> sb.append(rng.nextBoolean() ? "{}" : "[]");
            case 10 -> sb.append("{\"m\":\"").append(METHODS[rng.nextInt(METHODS.length)])
                    .append("\",\"code\":").append(200 + rng.nextInt(5) * 100).append('}');
            default -> {
                sb.append('[');
                int n = 1 + rng.nextInt(5);
                for (int i = 0; i < n; i++) {
                    if (i > 0) sb.append(',');
                    if ((i & 1) == 0) sb.append(rng.nextInt(500));
                    else {
                        sb.append('"');
                        appendCleanAscii(sb, 3 + rng.nextInt(10), rng);
                        sb.append('"');
                    }
                }
                sb.append(']');
            }
        }
    }

    // ========================================================================
    //  Formatting, fixture slicing, and slab patching helpers
    // ========================================================================

    private static void appendCanonicalFloat(StringBuilder sb, SplittableRandom rng) {
        if (rng.nextInt(5) == 0) sb.append('-');
        sb.append(rng.nextInt(0, 99_999)).append('.');
        int fracDigits = 1 + rng.nextInt(4);
        for (int i = 0; i < fracDigits - 1; i++) {
            sb.append((char) ('0' + rng.nextInt(10)));
        }
        // Always end on 1..9 so the literal stays canonical (no trailing .0)
        sb.append((char) ('1' + rng.nextInt(9)));
    }

    private static void appendCleanAscii(StringBuilder sb, int len, SplittableRandom rng) {
        for (int i = 0; i < len; i++) {
            int c = rng.nextInt(64);
            if (c < 26) sb.append((char) ('a' + c));
            else if (c < 52) sb.append((char) ('A' + (c - 26)));
            else if (c < 62) sb.append((char) ('0' + (c - 52)));
            else sb.append(c == 62 ? '-' : '_');
        }
    }

    private static String toJsonbSpaced(String compact) {
        StringBuilder sb = new StringBuilder(compact.length() + (compact.length() >>> 3));
        boolean inStr = false;
        boolean esc = false;
        for (int i = 0; i < compact.length(); i++) {
            char c = compact.charAt(i);
            sb.append(c);
            if (inStr) {
                if (esc) {
                    esc = false;
                } else if (c == '\\') {
                    esc = true;
                } else if (c == '"') {
                    inStr = false;
                }
            } else {
                if (c == '"') {
                    inStr = true;
                } else if (c == ':' || c == ',') {
                    sb.append(' ');
                }
            }
        }
        return sb.toString();
    }

    private static String toPretty(String compact, String newline, String indentUnit) {
        StringBuilder sb = new StringBuilder(compact.length() + (compact.length() >>> 1));
        boolean inStr = false;
        boolean esc = false;
        int depth = 0;
        int len = compact.length();
        for (int i = 0; i < len; i++) {
            char c = compact.charAt(i);
            if (inStr) {
                sb.append(c);
                if (esc) {
                    esc = false;
                } else if (c == '\\') {
                    esc = true;
                } else if (c == '"') {
                    inStr = false;
                }
                continue;
            }
            switch (c) {
                case '"' -> {
                    inStr = true;
                    sb.append('"');
                }
                case '{', '[' -> {
                    sb.append(c);
                    char expectedClose = (c == '{') ? '}' : ']';
                    int next = i + 1;
                    while (next < len && compact.charAt(next) <= ' ') next++;
                    if (next < len && compact.charAt(next) == expectedClose) {
                        sb.append(expectedClose);
                        i = next;
                    } else {
                        depth++;
                        sb.append(newline);
                        appendIndent(sb, indentUnit, depth);
                    }
                }
                case '}', ']' -> {
                    depth--;
                    sb.append(newline);
                    appendIndent(sb, indentUnit, depth);
                    sb.append(c);
                }
                case ',' -> {
                    sb.append(',');
                    sb.append(newline);
                    appendIndent(sb, indentUnit, depth);
                }
                case ':' -> sb.append(": ");
                default -> {
                    if (c > ' ') sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    private static void appendIndent(StringBuilder sb, String indentUnit, int depth) {
        for (int i = 0; i < depth; i++) {
            sb.append(indentUnit);
        }
    }

    private static int[] shuffledIndices(int n, SplittableRandom rng) {
        int[] idx = new int[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        for (int i = n - 1; i > 0; i--) {
            int j = rng.nextInt(i + 1);
            int tmp = idx[i];
            idx[i] = idx[j];
            idx[j] = tmp;
        }
        return idx;
    }

    private static int findSlabDigitsOffset(byte[] doc) {
        int limit = doc.length - SLAB_MARKER_BYTES.length;
        outer:
        for (int i = 0; i <= limit; i++) {
            for (int j = 0; j < SLAB_MARKER_BYTES.length; j++) {
                if (doc[i + j] != SLAB_MARKER_BYTES[j]) continue outer;
            }
            return i + SLAB_DIGITS_REL_OFFSET;
        }
        throw new IllegalStateException("Missing slab marker in generated corpus document");
    }

    private static void patchSlabDigits(byte[] doc, int digitOffset, int slabId) {
        doc[digitOffset] = (byte) ('0' + (slabId / 1000) % 10);
        doc[digitOffset + 1] = (byte) ('0' + (slabId / 100) % 10);
        doc[digitOffset + 2] = (byte) ('0' + (slabId / 10) % 10);
        doc[digitOffset + 3] = (byte) ('0' + slabId % 10);
    }

    private static final class RealFixtures {
        final String schemaRunCompact;
        final String[] twitterStatuses;
        final String[] prodPcpSamples;
        final String rhivosConfigCompact;

        private RealFixtures(String schemaRunCompact, String[] twitterStatuses,
                             String[] prodPcpSamples, String rhivosConfigCompact) {
            this.schemaRunCompact = schemaRunCompact;
            this.twitterStatuses = twitterStatuses;
            this.prodPcpSamples = prodPcpSamples;
            this.rhivosConfigCompact = rhivosConfigCompact;
        }

        static RealFixtures load() throws IOException {
            // 1. schema-run.json -> compact string
            byte[] schemaBytes = loadResource("benchmark-data/schema-run.json");
            String schemaCompact = new String(
                    JqValues.parseDocument(schemaBytes).toJsonBytes(), StandardCharsets.UTF_8);

            // 2. twitter.json -> individual status JSON strings
            byte[] twitterBytes = loadResource("benchmark-data/twitter.json");
            JqObject twRoot = (JqObject) JqValues.parseDocument(twitterBytes).toLazyJqValue();
            JqArray statusesArr = (JqArray) twRoot.get("statuses");
            String[] statuses = new String[statusesArr.size()];
            for (int i = 0; i < statuses.length; i++) {
                statuses[i] = serializeCompactString(statusesArr.get(i));
            }

            // 3. production-upload-14mb.json -> rhivos_config + sampled pcp_time_series objects
            byte[] prodBytes = loadResource("benchmark-data/production-upload-14mb.json");
            JqObject prodRoot = (JqObject) JqValues.parseDocument(prodBytes).toLazyJqValue();
            String rhivosCompact = serializeCompactString(prodRoot.get("rhivos_config"));
            List<String> pcp = new ArrayList<>(256);
            int seen = 0;
            for (Map.Entry<String, JqValue> top : prodRoot.objectValue().entrySet()) {
                if (top.getValue() instanceof JqObject wl && wl.get("data") instanceof JqArray dataArr) {
                    for (int i = 0; i < dataArr.size(); i++) {
                        if (dataArr.get(i) instanceof JqObject run
                                && run.get("pcp_time_series") instanceof JqArray ts) {
                            for (int j = 0; j < ts.size(); j++) {
                                // Sample ~256 spread evenly across all 2,583 objects to keep setup fast
                                if ((seen++ % 10) == 0) {
                                    pcp.add(serializeCompactString(ts.get(j)));
                                }
                            }
                        }
                    }
                }
            }

            return new RealFixtures(schemaCompact, statuses, pcp.toArray(new String[0]), rhivosCompact);
        }

        private static String serializeCompactString(JqValue value) {
            JqValues.SerializedBytes sb = JqValues.serializeToByteOutput(value);
            return new String(sb.data(), 0, sb.length(), StandardCharsets.UTF_8);
        }

        private static byte[] loadResource(String path) throws IOException {
            try (InputStream in = MixedCorpusGenerator.class.getClassLoader().getResourceAsStream(path)) {
                if (in == null) throw new IOException("Missing resource: " + path);
                return in.readAllBytes();
            }
        }
    }

    /**
     * Standalone sanity check: builds {@code warm}, {@code cold}, and {@code single}
     * corpora, validates every unique document against strict jjq tape/eager parsers
     * and Jackson 3, and prints corpus statistics.
     */
    public static void main(String[] args) throws IOException {
        long t0 = System.nanoTime();
        Corpus warm = build("warm");
        long tWarm = System.nanoTime() - t0;

        ParseOptions strict = ParseOptions.defaults();
        ObjectMapper mapper = new ObjectMapper();

        int min = Integer.MAX_VALUE;
        int max = 0;
        int rootArrays = 0;
        int compactCount = 0;
        int prettyCount = 0;
        int jsonbCount = 0;
        int canonicalZeroCopyCount = 0;

        for (int i = 0; i < warm.payloads().length; i++) {
            byte[] docBytes = warm.payloads()[i];
            min = Math.min(min, docBytes.length);
            max = Math.max(max, docBytes.length);
            if (docBytes[0] == '[') rootArrays++;
            String s = new String(docBytes, StandardCharsets.UTF_8);
            if (s.indexOf('\n') >= 0) prettyCount++;
            else if (s.contains("\": ")) jsonbCount++;
            else compactCount++;

            // Verify strict parse + eager strict parse + Jackson + canonical round-trip
            JqDocument doc = JqValues.parseDocumentStrict(docBytes, strict);
            JqValue eager = JqValues.parseStrict(docBytes, strict);
            mapper.readTree(docBytes);

            JqValues.SerializedBytes lazyOut = JqValues.serializeToByteOutput(doc.toLazyJqValue());
            if (lazyOut.data() == docBytes) canonicalZeroCopyCount++;

            byte[] reDoc = doc.toJsonBytes();
            byte[] reEager = eager.toJsonString().getBytes(StandardCharsets.UTF_8);
            if (!Arrays.equals(reDoc, reEager)) {
                throw new AssertionError("Doc vs eager serialize mismatch on warm[" + i + "]");
            }
        }

        Corpus single = build("single");
        long tCold0 = System.nanoTime();
        Corpus cold = build("cold");
        long tCold = System.nanoTime() - tCold0;

        // Spot-check first and last slab entries in cold mode
        JqValues.parseDocumentStrict(cold.payloads()[0], strict);
        JqValues.parseDocumentStrict(cold.payloads()[cold.payloads().length - 1], strict);

        System.out.printf("single: %d doc, %.2f KiB%n",
                single.payloads().length, single.totalBytes() / 1024.0);
        System.out.printf("warm:   %d docs, %.2f MiB (min=%.1f KiB, avg=%.1f KiB, max=%.1f KiB), setup=%.0f ms%n",
                warm.payloads().length, warm.totalBytes() / (1024.0 * 1024.0),
                min / 1024.0, warm.avgBytes() / 1024.0, max / 1024.0, tWarm / 1e6);
        System.out.printf("        layouts: compact=%d (zeroCopy=%d), jsonb=%d, pretty=%d | rootArrays=%d/%d%n",
                compactCount, canonicalZeroCopyCount, jsonbCount, prettyCount, rootArrays, warm.payloads().length);
        System.out.printf("cold:   %d docs (%d slabs), %.2f MiB (avg=%.1f KiB), setup=%.0f ms%n",
                cold.payloads().length, cold.slabs(), cold.totalBytes() / (1024.0 * 1024.0),
                cold.avgBytes() / 1024.0, tCold / 1e6);
        System.out.println("Validation PASSED: all 512 unique docs strict-parsed & round-tripped identically.");
    }
}

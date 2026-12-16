package io.hyperfoil.tools.jjq.cli;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.evaluator.Environment;
import io.hyperfoil.tools.jjq.value.BytOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.JsonStreamReader;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Opt-in parallel NDJSON processing for large regular files (issue #314).
 *
 * <p>The file is split after newline bytes into 256 KiB-1 MiB chunks; worker
 * threads filter each chunk into its own {@link BytOutput}, and the main
 * thread writes completed chunks in order with a bounded in-flight window.
 * If a chunk fails (a newline cut inside a multi-line document, malformed
 * record, or runtime error), its worker output is discarded and the caller
 * resumes sequentially at the start of that chunk. Earlier chunks are only
 * written when they succeeded, so records before any failure are emitted
 * exactly as in single-threaded mode.</p>
 */
final class ParallelNdjson {

    static final long MIN_FILE_SIZE = 1L << 20;
    private static final int MIN_CHUNK = 256 << 10;
    private static final int MAX_CHUNK = 1 << 20;
    private static final int READ_SCAN_BUFFER = 64 << 10;

    private ParallelNdjson() {}

    private record ChunkOutput(byte[] data, int length, boolean ok, boolean anyOutput) {}

    /**
     * Process one regular file in parallel. Returns {@code fileSize} when all
     * chunks completed, or the byte offset at which sequential processing
     * must resume after a failed chunk.
     */
    static long run(Path path, long fileSize, int threads, JqProgram program,
                    boolean hasEnv, Map<String, JqValue> envVars,
                    CliFormatter formatter, CliOutput output, boolean[] anyOutput) throws IOException {
        long[] starts = planChunks(path, fileSize, threads);
        int chunkCount = starts.length - 1;
        if (chunkCount <= 0) return fileSize;
        int workerCount = Math.min(threads, chunkCount);
        workerCount = (int) Math.min(workerCount, Math.max(1L, fileSize >> 19));
        int window = Math.max(1, workerCount * 4);

        ExecutorService pool = Executors.newFixedThreadPool(workerCount, r -> {
            Thread t = new Thread(r, "jjq-ndjson-worker");
            t.setDaemon(true);
            return t;
        });
        ConcurrentLinkedQueue<byte[]> outputPool = new ConcurrentLinkedQueue<>();
        ThreadLocal<byte[]> inputScratch = ThreadLocal.withInitial(() -> new byte[0]);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            int next = 0;
            while (next < chunkCount) {
                int batchEnd = Math.min(chunkCount, next + window);
                List<Future<ChunkOutput>> futures = new ArrayList<>(batchEnd - next);
                for (int k = next; k < batchEnd; k++) {
                    final long start = starts[k];
                    final int length = Math.toIntExact(starts[k + 1] - start);
                    futures.add(pool.submit(() -> {
                        byte[] input = inputScratch.get();
                        if (input.length < length) {
                            input = new byte[length];
                            inputScratch.set(input);
                        }
                        int read = readChunk(channel, start, length, input);
                        byte[] outBuffer = outputPool.poll();
                        if (outBuffer == null) outBuffer = new byte[4096];
                        return evaluateChunk(input, read, program, hasEnv, envVars, formatter, outBuffer);
                    }));
                }
                for (int k = next; k < batchEnd; k++) {
                    ChunkOutput result;
                    try {
                        result = futures.get(k - next).get();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        pool.shutdownNow();
                        throw new IOException("parallel NDJSON interrupted", e);
                    } catch (ExecutionException e) {
                        result = new ChunkOutput(null, 0, false, false);
                    }
                    if (!result.ok()) {
                        pool.shutdownNow();
                        return starts[k];
                    }
                    if (result.anyOutput()) anyOutput[0] = true;
                    output.writeRaw(result.data(), 0, result.length());
                    outputPool.offer(result.data());
                }
                next = batchEnd;
            }
            return fileSize;
        } finally {
            pool.shutdownNow();
            try {
                pool.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static ChunkOutput evaluateChunk(byte[] chunk, int length, JqProgram program,
                                             boolean hasEnv, Map<String, JqValue> envVars,
                                             CliFormatter formatter, byte[] outputBuffer) {
        BytOutput out = new BytOutput(outputBuffer);
        boolean[] produced = {false};
        try {
            if (!hasEnv) {
                program.applyStream(new ByteArrayInputStream(chunk, 0, length), result -> {
                    formatter.appendValue(result, true, out);
                    produced[0] = true;
                });
            } else {
                Environment localEnv = Environment.withVariables(envVars);
                try (JsonStreamReader reader = JqValues.stream(new ByteArrayInputStream(chunk, 0, length))) {
                    JqValue input;
                    while ((input = reader.nextValue()) != null) {
                        for (JqValue result : program.applyAll(input, localEnv)) {
                            formatter.appendValue(result, true, out);
                            produced[0] = true;
                        }
                    }
                }
            }
            byte[] data = out.rawBytes();
            int size = out.size();
            return new ChunkOutput(data, size, true, produced[0]);
        } catch (Throwable failure) {
            return new ChunkOutput(null, 0, false, produced[0]);
        }
    }

    private static long[] planChunks(Path path, long fileSize, int threads) throws IOException {
        long target = fileSize / Math.max(1L, (long) threads * 8L);
        int chunkTarget = (int) Math.max(MIN_CHUNK, Math.min(MAX_CHUNK, target));
        List<Long> starts = new ArrayList<>();
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            ByteBuffer buf = ByteBuffer.allocate(READ_SCAN_BUFFER);
            long pos = 0;
            while (pos < fileSize) {
                starts.add(pos);
                long cut = pos + chunkTarget;
                if (cut >= fileSize) break;
                long newline = findNewline(channel, cut, fileSize, buf);
                if (newline < 0) break;
                pos = newline + 1;
                // Never start a chunk at a mid-stream UTF-8 BOM: a fresh
                // JsonStreamReader would treat it as a leading BOM and strip it,
                // while the sequential stream treats it as a scalar record.
                boolean bomStart = true;
                while (bomStart && pos < fileSize && hasBomAt(channel, pos, fileSize)) {
                    long next = findNewline(channel, pos, fileSize, buf);
                    if (next < 0) {
                        bomStart = false;
                        pos = fileSize;
                        break;
                    }
                    pos = next + 1;
                }
            }
        }
        starts.add(fileSize);
        long[] result = new long[starts.size()];
        for (int i = 0; i < starts.size(); i++) result[i] = starts.get(i);
        return result;
    }

    private static boolean hasBomAt(FileChannel channel, long pos, long fileSize) throws IOException {
        if (pos + 3 > fileSize) return false;
        ByteBuffer bom = ByteBuffer.allocate(3);
        while (bom.hasRemaining()) {
            int n = channel.read(bom, pos + bom.position());
            if (n <= 0) return false;
        }
        byte[] b = bom.array();
        return (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF;
    }

    private static long findNewline(FileChannel channel, long from, long fileSize,
                                    ByteBuffer buf) throws IOException {
        long pos = from;
        while (pos < fileSize) {
            int want = (int) Math.min(buf.capacity(), fileSize - pos);
            buf.clear();
            int filled = 0;
            while (filled < want) {
                int n = channel.read(buf, pos + filled);
                if (n < 0) break;
                if (n > 0) filled += n;
            }
            if (filled == 0) return -1;
            byte[] array = buf.array();
            for (int i = 0; i < filled; i++) {
                if (array[i] == '\n') return pos + i;
            }
            pos += filled;
        }
        return -1;
    }

    private static int readChunk(FileChannel channel, long start, int length, byte[] dst)
            throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(dst, 0, length);
        long pos = start;
        while (buf.hasRemaining()) {
            int n = channel.read(buf, pos);
            if (n < 0) break;
            pos += n;
        }
        return buf.position();
    }
}

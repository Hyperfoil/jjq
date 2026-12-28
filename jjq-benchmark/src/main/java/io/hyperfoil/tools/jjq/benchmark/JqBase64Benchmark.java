package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * Benchmarks byte-direct RFC 4648 Base64 encoding and decoding for {@code byte[]}
 * and {@link ByteBuffer} (issue #354) across small (32 B), medium (4 KB), and
 * large (64 KB) binary payloads against the previous JDK {@link Base64} String
 * paths, plus an end-to-end {@code @JqMapped} DTO.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Fork(2)
@State(Scope.Benchmark)
public class JqBase64Benchmark {

    @JqMapped
    public record BinaryDto(String id, byte[] payload, ByteBuffer buffer) {}

    @Param({"32", "4096", "65536"})
    public int size;

    private byte[] payload;
    private ByteBuffer heapBuffer;
    private ByteBuffer directBuffer;
    private byte[] quotedBase64Json;

    private BinaryDto dto;
    private byte[] dtoJson;

    private ByteOutput out;
    private JqMapper directMapper;
    private JqMapper treeMapper;

    @Setup
    public void setup() {
        Random rnd = new Random(35400 + size);
        payload = new byte[size];
        rnd.nextBytes(payload);

        byte[] heapBacking = new byte[size + 16];
        System.arraycopy(payload, 0, heapBacking, 7, size);
        heapBuffer = ByteBuffer.wrap(heapBacking, 7, size);

        directBuffer = ByteBuffer.allocateDirect(size);
        directBuffer.put(payload).flip();

        String b64 = Base64.getEncoder().encodeToString(payload);
        quotedBase64Json = ("\"" + b64 + "\"").getBytes(StandardCharsets.UTF_8);

        directMapper = JqMapper.create();
        treeMapper = JqMapper.builder().generatedMappingsEnabled(false).build();
        dto = new BinaryDto("blob-" + size, payload, heapBuffer);
        dtoJson = directMapper.toJsonBytes(dto);

        out = new ByteOutput(Math.max(4096, ((size + 2) / 3) * 8 + 256));
    }

    // ------------------------------------------------------------------
    //  Encoders: direct ByteOutput.writeBase64 vs JDK Base64 + writeJsonString
    // ------------------------------------------------------------------

    @Benchmark
    public int encode_bytes_direct() {
        out.reset();
        out.writeBase64(payload);
        return out.size();
    }

    @Benchmark
    public int encode_bytes_baseline() {
        out.reset();
        out.writeJsonString(Base64.getEncoder().encodeToString(payload));
        return out.size();
    }

    @Benchmark
    public int encode_heapBuf_direct() {
        out.reset();
        out.writeBase64(heapBuffer);
        return out.size();
    }

    @Benchmark
    public int encode_heapBuf_baseline() {
        out.reset();
        ByteBuffer dup = heapBuffer.duplicate();
        byte[] tmp = new byte[dup.remaining()];
        dup.get(tmp);
        out.writeJsonString(Base64.getEncoder().encodeToString(tmp));
        return out.size();
    }

    @Benchmark
    public int encode_directBuf_direct() {
        out.reset();
        out.writeBase64(directBuffer);
        return out.size();
    }

    @Benchmark
    public int encode_directBuf_baseline() {
        out.reset();
        ByteBuffer dup = directBuffer.duplicate();
        byte[] tmp = new byte[dup.remaining()];
        dup.get(tmp);
        out.writeJsonString(Base64.getEncoder().encodeToString(tmp));
        return out.size();
    }

    // ------------------------------------------------------------------
    //  Decoders: direct JqCursor.readBase64 vs readString + JDK Base64
    // ------------------------------------------------------------------

    @Benchmark
    public byte[] decode_bytes_direct() {
        JqValues.JqCursor c = JqValues.strictCursor(quotedBase64Json);
        c.beginDocument();
        return c.readBase64();
    }

    @Benchmark
    public byte[] decode_bytes_baseline() {
        JqValues.JqCursor c = JqValues.strictCursor(quotedBase64Json);
        c.beginDocument();
        return Base64.getDecoder().decode(c.readString());
    }

    // ------------------------------------------------------------------
    //  End-to-end BinaryDto (@JqMapped)
    // ------------------------------------------------------------------

    @Benchmark
    public int dto_serialize_directBytes() {
        out.reset();
        directMapper.appendJsonBytes(dto, out);
        return out.size();
    }

    @Benchmark
    public String dto_serialize_toJsonString() {
        return directMapper.toJson(dto);
    }

    @Benchmark
    public BinaryDto dto_deserialize_direct() {
        return directMapper.fromJsonStrict(dtoJson, BinaryDto.class);
    }

    @Benchmark
    public BinaryDto dto_deserialize_tree() {
        return treeMapper.fromJqValue(JqValues.parseStrict(dtoJson), BinaryDto.class);
    }
}

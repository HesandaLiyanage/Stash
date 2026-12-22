package dev.stash.erasure;

import com.backblaze.erasure.ReedSolomon;
import com.backblaze.erasure.CodingLoop;
import dev.stash.erasure.error.NotEnoughShardsException;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reed-Solomon erasure coding, one block at a time.
 *
 * <p>An object is read in blocks of {@code blockSize} bytes. Each block is cut into {@code dataShards} equal slices
 * (the data shards), and {@code parityShards} extra slices are computed from them. Any {@code dataShards} of the
 * slices give the block back. Shard {@code i} of every block is appended to the same shard file, so each file ends up
 * about {@code 1 / dataShards} of the object.
 *
 * <p>The code is systematic: data shards are plain slices of the block, so a read with all data shards present
 * joins them without any math. The last block is padded with zeros only up to a multiple of {@code dataShards}
 * ({@link #shardLength}), never to a full block, so small objects stay small; the real length comes from the label.
 *
 * <p>Thread-safe: one instance is shared; buffers belong to the caller.
 */
public final class ErasureCodec {

    /** 4 data + 2 parity shards, 1 MiB blocks: survives losing any 2 shards, uses 1.5x the object size on disk. */
    public static final ErasureCodec STANDARD = new ErasureCodec(4, 2, 1 << 20);

    /** Returns the shared standard instance when parameters match, avoiding per-request matrix construction. */
    public static ErasureCodec forParams(int dataShards, int parityShards, int blockSize) {
        if (dataShards == STANDARD.dataShards && parityShards == STANDARD.parityShards && blockSize == STANDARD.blockSize) {
            return STANDARD;
        }
        return new ErasureCodec(dataShards, parityShards, blockSize);
    }

    private final int dataShards;
    private final int parityShards;
    private final int blockSize;
    private final ReedSolomon reedSolomon;

    /**
     * Settings come from an object's label when reading, so objects written with other settings stay readable.
     */
    public ErasureCodec(int dataShards, int parityShards, int blockSize) {
        this(dataShards, parityShards, blockSize, Integer.getInteger("stash.codingLoop", 7));
    }

    ErasureCodec(int dataShards, int parityShards, int blockSize, int loop) {
        if (loop < 0 || loop >= CodingLoop.ALL_CODING_LOOPS.length)
            throw new IllegalArgumentException("unknown coding loop " + loop);
        if (dataShards < 1 || parityShards < 1 || dataShards + parityShards > 256) {
            throw new IllegalArgumentException("need 1+ data and 1+ parity shards, at most 256 in total: "
                    + dataShards + "+" + parityShards);
        }
        if (blockSize < dataShards || blockSize % dataShards != 0) {
            throw new IllegalArgumentException("block size " + blockSize + " must be a multiple of " + dataShards);
        }
        this.dataShards = dataShards;
        this.parityShards = parityShards;
        this.blockSize = blockSize;
        this.reedSolomon = new ReedSolomon(dataShards, parityShards, CodingLoop.ALL_CODING_LOOPS[loop]);
    }

    public int dataShards() { return dataShards; }
    public int parityShards() { return parityShards; }
    public int totalShards() { return dataShards + parityShards; }
    public int blockSize() { return blockSize; }

    /** Bytes of each shard for a block of {@code blockLength} bytes: the block split evenly, rounded up. */
    public int shardLength(int blockLength) {
        checkBlockLength(blockLength);
        return (blockLength + dataShards - 1) / dataShards;
    }

    /** One buffer per shard, big enough for a full block; allocate once per stream and reuse. */
    public byte[][] newShardBuffers() {
        return new byte[totalShards()][blockSize / dataShards];
    }

    /** One buffer per shard sized for a block of {@code blockLength} bytes (avoids 1.5 MiB allocs for small objects). */
    public byte[][] newShardBuffers(int blockLength) {
        return new byte[totalShards()][shardLength(blockLength)];
    }

    /**
     * Splits {@code block[0..length)} into the data shards (zero padding at the end) and computes the parity shards.
     * Only the first {@link #shardLength}{@code (length)} bytes of each shard are meaningful.
     */
    public void encode(byte[] block, int length, byte[][] shards) {
        int shardLength = shardLength(length);
        checkShards(shards, shardLength);
        if (block.length < length) throw new IllegalArgumentException("block holds " + block.length + " bytes, not " + length);
        for (int i = 0; i < dataShards; i++) {
            int start = i * shardLength;
            int copied = Math.clamp(length - start, 0, shardLength);
            System.arraycopy(block, start, shards[i], 0, copied);
            Arrays.fill(shards[i], copied, shardLength, (byte) 0);   // buffers are reused: clear the last block's tail
        }
        reedSolomon.encodeParity(shards, 0, shardLength);
    }

    /**
     * Gives back the block of {@code length} bytes in {@code out}. Shards marked not present are rebuilt in place
     * (their buffer contents are ignored). With every data shard present the slices are just joined.
     *
     * @throws NotEnoughShardsException fewer than {@link #dataShards()} shards are present
     */
    public void decode(byte[][] shards, boolean[] present, int length, byte[] out) throws NotEnoughShardsException {
        int shardLength = shardLength(length);
        checkShards(shards, shardLength);
        if (present.length != totalShards()) {
            throw new IllegalArgumentException("present has " + present.length + " flags, not " + totalShards());
        }
        if (out.length < length) throw new IllegalArgumentException("out holds " + out.length + " bytes, not " + length);

        int availableCount = 0;
        boolean dataMissing = false;
        for (int i = 0; i < present.length; i++) {
            if (present[i]) availableCount++;
            else if (i < dataShards) dataMissing = true;
        }
        if (availableCount < dataShards) {
            List<Integer> available = new ArrayList<>(availableCount);
            for (int i = 0; i < present.length; i++) if (present[i]) available.add(i);
            throw new NotEnoughShardsException("only " + available.size() + " of " + totalShards()
                    + " shards present (need " + dataShards + "): present " + available);
        }
        if (dataMissing) {
            reedSolomon.decodeMissing(shards, present, 0, shardLength);
        }
        for (int i = 0; i < dataShards; i++) {
            int start = i * shardLength;
            int count = Math.clamp(length - start, 0, shardLength);
            if (count > 0) System.arraycopy(shards[i], 0, out, start, count);
        }
    }

    /** Receives each encoded block. The shard arrays are reused for the next block: copy or write them out now. */
    @FunctionalInterface
    public interface BlockSink {
        void accept(long blockIndex, byte[][] shards, int shardLength) throws IOException;
    }

    /**
     * Reads {@code in} to the end in full blocks, encodes each one and hands it to {@code sink}. Only the last
     * block can be short. Memory is one block plus one set of shard buffers, whatever the stream's size.
     *
     * @return the number of bytes read
     */
    public long encodeStream(InputStream in, BlockSink sink) throws IOException {
        byte[] block = new byte[blockSize];
        byte[][] shards = newShardBuffers();
        long total = 0;
        for (long index = 0; ; index++) {
            int length = in.readNBytes(block, 0, blockSize);   // waits for a full block unless the stream ends
            if (length == 0) return total;
            encode(block, length, shards);
            sink.accept(index, shards, shardLength(length));
            total += length;
            if (length < blockSize) return total;
        }
    }

    private void checkBlockLength(int blockLength) {
        if (blockLength < 0 || blockLength > blockSize) {
            throw new IllegalArgumentException("block length " + blockLength + " outside 0.." + blockSize);
        }
    }

    private void checkShards(byte[][] shards, int requiredShardLength) {
        if (shards.length != totalShards()) {
            throw new IllegalArgumentException(shards.length + " shard buffers, not " + totalShards());
        }
        for (byte[] shard : shards) {
            if (shard.length < requiredShardLength) {
                throw new IllegalArgumentException("shard buffer of " + shard.length + " bytes, need at least " + requiredShardLength);
            }
        }
    }
}

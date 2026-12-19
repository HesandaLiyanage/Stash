package dev.stash.erasure;

import com.backblaze.erasure.ReedSolomon;
import dev.stash.erasure.error.NotEnoughShardsException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class ErasureCodecTest {

    private static final ErasureCodec CODEC = ErasureCodec.STANDARD;
    private static final int BLOCK = CODEC.blockSize();
    private static final int SHARD = BLOCK / 4;

    private static byte[] randomBytes(long seed, int size) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    private static byte[][] encoded(byte[] block, int length) {
        byte[][] shards = CODEC.newShardBuffers();
        CODEC.encode(block, length, shards);
        return shards;
    }

    /** Copies the shards and wipes the lost ones, so a test can't pass by reading a "lost" shard. */
    private static byte[][] lose(byte[][] shards, boolean[] present) {
        byte[][] copy = new byte[shards.length][];
        for (int i = 0; i < shards.length; i++) {
            copy[i] = present[i] ? shards[i].clone() : new byte[shards[i].length];
            if (!present[i]) Arrays.fill(copy[i], (byte) 0x5A);
        }
        return copy;
    }

    private static boolean[] allPresentExcept(int... lost) {
        boolean[] present = new boolean[6];
        Arrays.fill(present, true);
        for (int i : lost) present[i] = false;
        return present;
    }

    private static byte[] decoded(byte[][] shards, boolean[] present, int length) throws NotEnoughShardsException {
        byte[] out = new byte[BLOCK];
        CODEC.decode(shards, present, length, out);
        return Arrays.copyOf(out, length);
    }

    @Test
    void standardSettings() {
        assertEquals(4, CODEC.dataShards());
        assertEquals(2, CODEC.parityShards());
        assertEquals(6, CODEC.totalShards());
        assertEquals(1 << 20, BLOCK);
        assertEquals(256 * 1024, CODEC.shardLength(BLOCK));
    }

    @Test
    void dataShardsArePlainSlicesOfTheBlock() throws Exception {
        byte[] block = randomBytes(1, BLOCK);
        byte[][] shards = encoded(block, BLOCK);
        for (int i = 0; i < 4; i++) {
            assertArrayEquals(Arrays.copyOfRange(block, i * SHARD, (i + 1) * SHARD), shards[i], "data shard " + i);
        }
        assertArrayEquals(block, decoded(shards, allPresentExcept(), BLOCK));
    }

    @Test
    void everyWayToLoseOneOrTwoShardsStillGivesTheBlockBack() throws Exception {
        byte[] block = randomBytes(2, BLOCK);
        byte[][] shards = encoded(block, BLOCK);
        int patterns = 0;
        for (int a = 0; a < 6; a++) {
            assertArrayEquals(block, decoded(lose(shards, allPresentExcept(a)), allPresentExcept(a), BLOCK), "lost " + a);
            patterns++;
            for (int b = a + 1; b < 6; b++) {
                boolean[] present = allPresentExcept(a, b);
                assertArrayEquals(block, decoded(lose(shards, present), present, BLOCK), "lost " + a + " and " + b);
                patterns++;
            }
        }
        assertEquals(6 + 15, patterns);
    }

    @Test
    void losingThreeShardsIsAClearError() {
        byte[][] shards = encoded(randomBytes(3, BLOCK), BLOCK);
        boolean[] present = allPresentExcept(0, 2, 5);
        NotEnoughShardsException e = assertThrows(NotEnoughShardsException.class,
                () -> CODEC.decode(lose(shards, present), present, BLOCK, new byte[BLOCK]));
        assertEquals("only 3 of 6 shards present (need 4): present [1, 3, 4]", e.getMessage());
    }

    @Test
    void lastBlockIsPaddedOnlyToAMultipleOfFourWithZeros() throws Exception {
        for (int length : new int[] {1, 3, 4, 5, 10, BLOCK - 1}) {
            byte[] block = randomBytes(length, BLOCK);
            int shardLength = CODEC.shardLength(length);
            assertEquals((length + 3) / 4, shardLength, "shard length for " + length);

            // Encode a full block first, so stale bytes sit in the reused buffers.
            byte[][] shards = encoded(randomBytes(99, BLOCK), BLOCK);
            CODEC.encode(block, length, shards);
            byte[] joined = new byte[4 * shardLength];
            for (int i = 0; i < 4; i++) System.arraycopy(shards[i], 0, joined, i * shardLength, shardLength);
            assertArrayEquals(Arrays.copyOf(block, length), Arrays.copyOf(joined, length), "data for " + length);
            for (int p = length; p < joined.length; p++) assertEquals(0, joined[p], "padding byte " + p + " for " + length);

            boolean[] present = allPresentExcept(1, 3);
            assertArrayEquals(Arrays.copyOf(block, length), decoded(lose(shards, present), present, length), "decode " + length);
        }
    }

    @Test
    void emptyStreamGivesNoBlocks() throws IOException {
        List<Long> blocks = new ArrayList<>();
        long total = CODEC.encodeStream(new ByteArrayInputStream(new byte[0]), (index, shards, len) -> blocks.add(index));
        assertEquals(0, total);
        assertEquals(List.of(), blocks);
    }

    @Test
    void streamsOfManySizesSurviveTwoRandomLostShardsPerBlock() throws Exception {
        long seed = 20261216L;
        Random random = new Random(seed);
        for (int size : new int[] {1, BLOCK - 1, BLOCK, BLOCK + 1, 3 * BLOCK + BLOCK / 2}) {
            byte[] object = randomBytes(size, size);
            ByteArrayOutputStream back = new ByteArrayOutputStream();
            long[] expectedIndex = {0};
            long total = CODEC.encodeStream(new ByteArrayInputStream(object), (index, shards, shardLength) -> {
                assertEquals(expectedIndex[0]++, index);
                int length = (int) Math.min(BLOCK, size - index * BLOCK);
                assertEquals(CODEC.shardLength(length), shardLength);
                int a = random.nextInt(6), b = (a + 1 + random.nextInt(5)) % 6;
                boolean[] present = allPresentExcept(a, b);
                try {
                    back.write(decoded(lose(shards, present), present, length));
                } catch (NotEnoughShardsException e) {
                    throw new AssertionError(e);
                }
            });
            assertEquals(size, total);
            assertEquals((size + BLOCK - 1) / BLOCK, expectedIndex[0], "block count for " + size);
            assertArrayEquals(object, back.toByteArray(), "size " + size + ", seed " + seed);
        }
    }

    @Test
    void aStreamThatGivesOneByteAtATimeStillMakesFullBlocks() throws IOException {
        byte[] object = randomBytes(4, 2 * BLOCK + 7);
        InputStream trickle = new InputStream() {
            int pos;
            @Override public int read() { return pos < object.length ? object[pos++] & 0xFF : -1; }
            @Override public int read(byte[] b, int off, int len) {
                if (pos >= object.length) return -1;
                if (len == 0) return 0;
                b[off] = object[pos++];
                return 1;
            }
        };
        List<Integer> fast = new ArrayList<>(), slow = new ArrayList<>();
        List<byte[]> fastShards = new ArrayList<>(), slowShards = new ArrayList<>();
        CODEC.encodeStream(new ByteArrayInputStream(object), (i, s, len) -> { fast.add(len); fastShards.add(s[4].clone()); });
        CODEC.encodeStream(trickle, (i, s, len) -> { slow.add(len); slowShards.add(s[4].clone()); });
        assertEquals(List.of(SHARD, SHARD, 2), slow);
        assertEquals(fast, slow);
        for (int i = 0; i < fast.size(); i++) assertArrayEquals(fastShards.get(i), slowShards.get(i), "parity of block " + i);
    }

    @Test
    void theSameBuffersAreReusedForEveryBlock() throws IOException {
        List<byte[][]> seen = new ArrayList<>();
        CODEC.encodeStream(new ByteArrayInputStream(new byte[3 * BLOCK]), (i, shards, len) -> seen.add(shards));
        assertEquals(3, seen.size());
        assertSame(seen.get(0), seen.get(1));
        assertSame(seen.get(0), seen.get(2));
    }

    @Test
    void oneSharedCodecIsSafeAcrossThreads() throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                long seed = 100 + t;
                results.add(pool.submit(() -> {
                    for (int round = 0; round < 10; round++) {
                        byte[] block = randomBytes(seed * 31 + round, BLOCK);
                        boolean[] present = allPresentExcept((int) (seed % 6), (int) ((seed + 1 + round % 5) % 6));
                        if (!Arrays.equals(block, decoded(lose(encoded(block, BLOCK), present), present, BLOCK))) return false;
                    }
                    return true;
                }));
            }
            for (Future<Boolean> result : results) assertTrue(result.get());
        }
    }

    @Test
    void parityIsPinnedSoShardsOnDiskStayReadableForever() throws Exception {
        // Shards written today must decode with every later build. If this hash changes, the library or
        // the split changed, and objects already on disk would decode to garbage.
        byte[][] shards = encoded(randomBytes(42, BLOCK), BLOCK);
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update(shards[4]);
        sha.update(shards[5]);
        assertEquals("ed441a2e1008aa996fb6f189e967ef271e491422fc063f1d018266e7fba26964", HexFormat.of().formatHex(sha.digest()));
    }

    @Test
    void everyBenchmarkLoopPreservesDiskParity() throws Exception {
        var data = randomBytes(42, BLOCK);
        for (int i=0; i<12; i++) {
            var codec = new ErasureCodec(4,2,BLOCK,i);
            var shards = codec.newShardBuffers();
            codec.encode(data,BLOCK,shards);
            var sha = MessageDigest.getInstance("SHA-256");
            sha.update(shards[4]);
            sha.update(shards[5]);
            assertEquals("ed441a2e1008aa996fb6f189e967ef271e491422fc063f1d018266e7fba26964",
                    HexFormat.of().formatHex(sha.digest()),"loop "+i);
        }
    }

    @Test
    void copiedLibraryMatchesItsOwnPublishedExample() {
        // Upstream ReedSolomonTest.testOneEncode, run against the copied files.
        ReedSolomon rs = ReedSolomon.create(5, 5);
        byte[][] shards = {{0, 1}, {4, 5}, {2, 3}, {6, 7}, {8, 9}, new byte[2], new byte[2], new byte[2], new byte[2], new byte[2]};
        rs.encodeParity(shards, 0, 2);
        assertArrayEquals(new byte[] {12, 13}, shards[5]);
        assertArrayEquals(new byte[] {10, 11}, shards[6]);
        assertArrayEquals(new byte[] {14, 15}, shards[7]);
        assertArrayEquals(new byte[] {90, 91}, shards[8]);
        assertArrayEquals(new byte[] {94, 95}, shards[9]);
    }

    @Test
    void settingsAndArgumentsAreChecked() {
        assertThrows(IllegalArgumentException.class, () -> new ErasureCodec(4, 2, 1000 + 1));   // not divisible by 4
        assertThrows(IllegalArgumentException.class, () -> new ErasureCodec(0, 2, 1024));
        assertThrows(IllegalArgumentException.class, () -> new ErasureCodec(4, 0, 1024));
        assertThrows(IllegalArgumentException.class, () -> new ErasureCodec(200, 100, 1024 * 300));
        assertThrows(IllegalArgumentException.class, () -> CODEC.encode(new byte[BLOCK], BLOCK + 1, CODEC.newShardBuffers()));
        assertThrows(IllegalArgumentException.class, () -> CODEC.encode(new byte[BLOCK], -1, CODEC.newShardBuffers()));
        assertThrows(IllegalArgumentException.class, () -> CODEC.encode(new byte[BLOCK], BLOCK, new byte[5][SHARD]));
        assertThrows(IllegalArgumentException.class, () -> CODEC.decode(CODEC.newShardBuffers(), new boolean[5], BLOCK, new byte[BLOCK]));
        assertThrows(IllegalArgumentException.class, () -> CODEC.decode(CODEC.newShardBuffers(), allPresentExcept(), BLOCK, new byte[10]));
    }
}

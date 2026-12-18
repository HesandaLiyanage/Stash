package dev.stash.erasure;

import dev.stash.erasure.error.NotEnoughShardsException;
import dev.stash.node.LogCapture;
import dev.stash.storage.ObjectMeta;
import dev.stash.storage.error.StorageException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static dev.stash.storage.error.StorageException.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

class ErasureStoreTest {

    private static final int MiB = 1 << 20;
    private static final int PIECE = MiB / 4;

    @TempDir
    Path tmp;

    private Path dataDir;
    private ErasureStore store;

    @BeforeEach
    void setUp() throws IOException {
        freshStore();
    }

    /** A new, empty node data folder with the bucket "photos". */
    private void freshStore() throws IOException {
        dataDir = Files.createTempDirectory(tmp, "data");
        store = new ErasureStore(dataDir);
        store.recover();
        store.createBucket("photos");
    }

    // ---- helpers ----

    private static byte[] random(int size) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return bytes;
    }

    private ObjectMeta put(String key, byte[] bytes) throws IOException {
        return store.put("photos", key, "application/octet-stream", new ByteArrayInputStream(bytes));
    }

    private byte[] get(String key) throws IOException {
        try (InputStream in = store.get("photos", key).body()) {
            return in.readAllBytes();
        }
    }

    private Path disk(int i) {
        return dataDir.resolve("disk-" + i);
    }

    /** The one object folder of the bucket on disk i (tests use a single key). */
    private Path objectDir(int disk) throws IOException {
        try (Stream<Path> dirs = Files.list(disk(disk).resolve("photos"))) {
            return dirs.findFirst().orElseThrow();
        }
    }

    private Path shardFile(int disk) throws IOException {
        try (Stream<Path> files = Files.list(objectDir(disk))) {
            return files.filter(f -> f.getFileName().toString().startsWith("data-")).findFirst().orElseThrow();
        }
    }

    private void deleteDisk(int i) throws IOException {
        try (Stream<Path> walk = Files.walk(disk(i))) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    /** Flips one bit of the byte at {@code position} in the file. */
    private static void flip(Path file, long position) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer b = ByteBuffer.allocate(1);
            channel.read(b, position);
            b.put(0, (byte) (b.get(0) ^ 0x10)).rewind();
            channel.write(b, position);
        }
    }

    /** Where block {@code block}'s piece starts in a shard file of full blocks (after its 4-byte CRC). */
    private static long pieceStart(int block) {
        return (long) block * (4 + PIECE) + 4;
    }

    private static long dataFiles(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(f -> f.getFileName().toString().startsWith("data-")).count();
        }
    }

    private static String md5(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
    }

    // ---- the happy path ----

    @Test
    void roundTripsObjectsOfEverySize() throws Exception {
        for (int size : new int[] {0, 1, 10, MiB - 1, MiB, MiB + 1, 3 * MiB + MiB / 2}) {
            byte[] bytes = random(size);
            ObjectMeta meta = put("k" + size, bytes);
            assertEquals(size, meta.size());
            assertEquals(md5(bytes), meta.etag(), "ETag is the MD5 of the whole object");
            assertArrayEquals(bytes, get("k" + size), "size " + size);
            assertEquals(meta.etag(), store.head("photos", "k" + size).etag());
        }
    }

    @Test
    void eachDiskHoldsOneShardWithACrcPerBlock() throws Exception {
        int size = 2 * MiB + 10;   // 2 full blocks + a 10-byte block (pieces of 3 bytes)
        put("cat.jpg", random(size));
        long expectedShardFile = 2 * (4 + PIECE) + (4 + 3);
        long total = 0;
        for (int i = 0; i < 6; i++) {
            Path shard = shardFile(i);
            assertEquals(expectedShardFile, Files.size(shard), "shard file on disk " + i);
            assertEquals(1, dataFiles(disk(i)), "one shard file on disk " + i);
            total += Files.size(shard);
        }
        assertEquals(1.5, (double) total / size, 0.01, "4+2 stores 1.5x the object");
        // every disk's label names the same version and its own shard index
        String version = shardFile(0).getFileName().toString();
        for (int i = 0; i < 6; i++) {
            assertEquals(version, shardFile(i).getFileName().toString());
            assertTrue(Files.readString(objectDir(i).resolve("meta")).contains("shardIndex=" + i), "label on disk " + i);
        }
    }

    // ---- losing and damaging shards ----

    @Test
    void survivesLosingAnyTwoDisks() throws Exception {
        byte[] bytes = random(2 * MiB + 77);
        for (int a = 0; a < 6; a++) {
            for (int b = a + 1; b < 6; b++) {
                freshStore();
                put("cat.jpg", bytes);
                deleteDisk(a);
                deleteDisk(b);
                assertArrayEquals(bytes, get("cat.jpg"), "lost disks " + a + " and " + b);
                assertEquals(bytes.length, store.head("photos", "cat.jpg").size());
            }
        }
    }

    @Test
    void losingThreeDisksIsAClearErrorNotWrongBytes() throws Exception {
        put("cat.jpg", random(MiB));
        deleteDisk(0);
        deleteDisk(2);
        deleteDisk(5);
        NotEnoughShardsException e = assertThrows(NotEnoughShardsException.class, () -> store.get("photos", "cat.jpg"));
        assertTrue(e.getMessage().contains("photos/cat.jpg"), e.getMessage());
        assertThrows(NotEnoughShardsException.class, () -> store.head("photos", "cat.jpg"));
    }

    @Test
    void bitRotInAPieceIsFoundByItsCrcAndRebuilt() throws Exception {
        byte[] bytes = random(3 * MiB);
        put("cat.jpg", bytes);
        flip(shardFile(1), pieceStart(1) + 1000);   // data shard 1, block 1
        try (LogCapture log = new LogCapture()) {
            assertArrayEquals(bytes, get("cat.jpg"));
            assertTrue(log.text().contains("bad block 1 in shard 1 of photos/cat.jpg"), log.text());
        }
    }

    @Test
    void bitRotInAStoredCrcIsAlsoCaught() throws Exception {
        byte[] bytes = random(2 * MiB);
        put("cat.jpg", bytes);
        flip(shardFile(2), 0);   // the CRC of block 0 in data shard 2
        assertArrayEquals(bytes, get("cat.jpg"));
    }

    @Test
    void rotInTwoShardsOfTheSameBlockIsRebuilt() throws Exception {
        byte[] bytes = random(2 * MiB);
        put("cat.jpg", bytes);
        flip(shardFile(0), pieceStart(0) + 5);
        flip(shardFile(3), pieceStart(0) + 9);
        assertArrayEquals(bytes, get("cat.jpg"));
    }

    @Test
    void aTruncatedShardFileIsTreatedAsMissingFromTheCut() throws Exception {
        byte[] bytes = random(3 * MiB);
        put("cat.jpg", bytes);
        try (FileChannel channel = FileChannel.open(shardFile(2), StandardOpenOption.WRITE)) {
            channel.truncate(pieceStart(1) + 100);   // block 0 whole, block 1 cut, block 2 gone
        }
        assertArrayEquals(bytes, get("cat.jpg"));
    }

    @Test
    void threeBadPiecesInBlockZeroFailBeforeAnyByteIsReturned() throws Exception {
        put("cat.jpg", random(2 * MiB));
        for (int i : new int[] {0, 1, 4}) flip(shardFile(i), pieceStart(0) + 7);
        assertThrows(NotEnoughShardsException.class, () -> store.get("photos", "cat.jpg"));
    }

    @Test
    void threeBadPiecesInALaterBlockFailTheStreamNeverWithWrongBytes() throws Exception {
        put("cat.jpg", random(3 * MiB));
        for (int i : new int[] {0, 1, 4}) flip(shardFile(i), pieceStart(2) + 7);
        try (InputStream in = store.get("photos", "cat.jpg").body()) {   // block 0 is fine: the reply can start
            assertThrows(NotEnoughShardsException.class, in::readAllBytes);
        }
    }

    // ---- overwrite, delete, listing ----

    @Test
    void overwriteReplacesEveryShardAndRemovesTheOldOnes() throws Exception {
        put("cat.jpg", random(MiB + 5));
        byte[] v2 = random(2 * MiB + 9);
        put("cat.jpg", v2);
        assertArrayEquals(v2, get("cat.jpg"));
        for (int i = 0; i < 6; i++) assertEquals(1, dataFiles(disk(i)), "disk " + i);
    }

    @Test
    void deleteRemovesTheObjectFromEveryDisk() throws Exception {
        put("cat.jpg", random(100));
        store.delete("photos", "cat.jpg");
        assertEquals(NO_SUCH_KEY, assertThrows(StorageException.class, () -> store.get("photos", "cat.jpg")).reason());
        assertEquals(NO_SUCH_KEY, assertThrows(StorageException.class, () -> store.head("photos", "cat.jpg")).reason());
        for (int i = 0; i < 6; i++) assertEquals(0, dataFiles(disk(i)), "disk " + i);
        store.delete("photos", "cat.jpg");   // deleting a missing key is fine (S3)
        store.deleteBucket("photos");        // and the bucket is really empty
    }

    @Test
    void listingMergesTheDisksAndSurvivesTwoLost() throws Exception {
        for (String key : List.of("b.txt", "a.txt", "c/d.txt")) put(key, key.getBytes());
        deleteDisk(0);
        deleteDisk(4);
        List<String> keys = store.listObjects("photos", "").stream().map(ObjectMeta::key).toList();
        assertEquals(List.of("a.txt", "b.txt", "c/d.txt"), keys);
        assertEquals(List.of("c/d.txt"), store.listObjects("photos", "c/").stream().map(ObjectMeta::key).toList());
    }

    @Test
    void bucketsLiveOnEveryDisk() throws Exception {
        assertEquals(BUCKET_EXISTS, assertThrows(StorageException.class, () -> store.createBucket("photos")).reason());
        for (int i = 0; i < 6; i++) assertTrue(Files.isDirectory(disk(i).resolve("photos")), "disk " + i);
        assertEquals(List.of("photos"), store.listBuckets().stream().map(b -> b.name()).toList());

        put("cat.jpg", random(10));
        assertEquals(BUCKET_NOT_EMPTY, assertThrows(StorageException.class, () -> store.deleteBucket("photos")).reason());
        assertEquals(NO_SUCH_BUCKET, assertThrows(StorageException.class, () -> put("nope", "x", random(1))).reason());
        assertEquals(NO_SUCH_BUCKET, assertThrows(StorageException.class, () -> store.get("nope", "x")).reason());
    }

    private ObjectMeta put(String bucket, String key, byte[] bytes) throws IOException {
        return store.put(bucket, key, "text/plain", new ByteArrayInputStream(bytes));
    }

    @Test
    void aBucketCreatedOnOnlySomeDisksIsCompletedByTheNextCreate() throws Exception {
        Files.delete(disk(3).resolve("photos"));
        Files.delete(disk(5).resolve("photos"));
        store.createBucket("photos");   // not "already exists": it wasn't on every disk
        for (int i = 0; i < 6; i++) assertTrue(Files.isDirectory(disk(i).resolve("photos")), "disk " + i);
    }

    // ---- failed uploads and crashes ----

    @Test
    void aFailedUploadLeavesNoShardAndKeepsTheOldVersion() throws Exception {
        byte[] v1 = random(MiB + 3);
        put("cat.jpg", v1);
        InputStream breaksAfterTwoBlocks = new FilterInputStream(new ByteArrayInputStream(random(4 * MiB))) {
            long read;
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (read >= 2L * MiB) throw new IOException("client went away");
                int n = super.read(b, off, (int) Math.min(len, 2L * MiB - read));
                read += Math.max(n, 0);
                return n;
            }
        };
        assertThrows(IOException.class, () -> store.put("photos", "cat.jpg", "x", breaksAfterTwoBlocks));
        assertArrayEquals(v1, get("cat.jpg"));
        for (int i = 0; i < 6; i++) assertEquals(1, dataFiles(disk(i)), "only v1's shard on disk " + i);
    }

    @Test
    void crashBetweenDiskCommitsIsRolledForwardByRecovery() throws Exception {
        put("cat.jpg", random(MiB + 1));
        List<Path> v1Labels = new ArrayList<>(), v1Shards = new ArrayList<>();
        Path saved = Files.createDirectory(tmp.resolve("saved"));
        for (int i = 3; i < 6; i++) {
            v1Labels.add(Files.copy(objectDir(i).resolve("meta"), saved.resolve("meta-" + i)));
            v1Shards.add(Files.copy(shardFile(i), saved.resolve(shardFile(i).getFileName() + "-" + i)));
        }
        byte[] v2 = random(2 * MiB + 1);
        put("cat.jpg", v2);
        // Make disks 3-5 look as if the crash hit before their label switch: v1 label + v1 shard + v2 shard.
        for (int i = 3; i < 6; i++) {
            Path v1Shard = v1Shards.get(i - 3);
            String v1Name = v1Shard.getFileName().toString().replaceFirst("-" + i + "$", "");
            Files.copy(v1Shard, objectDir(i).resolve(v1Name));
            assertTrue(Files.readString(v1Labels.get(i - 3)).contains("dataFile=" + v1Name));
            Files.copy(v1Labels.get(i - 3), objectDir(i).resolve("meta"), StandardCopyOption.REPLACE_EXISTING);
        }

        ErasureStore restarted = new ErasureStore(dataDir);
        restarted.recover();
        try (InputStream in = restarted.get("photos", "cat.jpg").body()) {
            assertArrayEquals(v2, in.readAllBytes());
        }
        for (int i = 0; i < 6; i++) assertEquals(1, dataFiles(disk(i)), "only v2's shard left on disk " + i);
    }

    @Test
    void recoveryRemovesAnUploadThatNeverReachedItsCommit() throws Exception {
        byte[] v1 = random(100);
        put("cat.jpg", v1);
        for (int i = 0; i < 6; i++) {
            Files.write(objectDir(i).resolve("data-9999999999999-00000000-0000-0000-0000-000000000000"), random(50));
        }
        store.recover();
        assertArrayEquals(v1, get("cat.jpg"));
        for (int i = 0; i < 6; i++) assertEquals(1, dataFiles(disk(i)), "disk " + i);
    }

    @Test
    void recoveryPreservesSurvivorsUntilDisksReturn() throws Exception {
        put("cat", random(100));
        for (int i = 0; i < 3; i++) Files.move(disk(i), tmp.resolve("offline" + i));
        store.recover();
        assertEquals(3, dataFiles(dataDir));
        for (int i = 0; i < 3; i++) {
            deleteDisk(i);
            Files.move(tmp.resolve("offline" + i), disk(i));
        }
        assertArrayEquals(random(100), get("cat"));
    }

    @Test
    void legacyBucketRefused() throws Exception {
        Files.createDirectory(dataDir.resolve("photos"));
        assertThrows(IOException.class, store::recover);
    }

    private void damage(int i, String field, String value) throws IOException {
        Files.writeString(objectDir(i).resolve("meta"), field + "=" + value + "\n", StandardOpenOption.APPEND);
    }

    @Test
    void wrongPositionCannotDisplaceParity() throws Exception {
        put("cat", random(7));
        damage(0, "shardIndex", "4");
        assertArrayEquals(random(7), get("cat"));
    }

    @Test
    void outlierDoesNotDecideLength() throws Exception {
        put("cat", random(7));
        damage(0, "size", "6");
        assertEquals(7, store.head("photos","cat").size());
        assertEquals(7, store.listObjects("photos","").getFirst().size());
        assertArrayEquals(random(7), get("cat"));
    }

    @Test
    void invalidSettingsAndPathsAreCorrupt() throws Exception {
        put("cat", random(7));
        damage(0, "blockSize", "0");
        damage(5, "dataFile", "../meta");
        for (int i : new int[]{0,5}) {
            var local = new dev.stash.storage.LocalStore(disk(i));
            assertThrows(dev.stash.storage.error.CorruptLabelException.class, () -> local.label("photos","cat"));
        }
        assertArrayEquals(random(7), get("cat"));
    }

    @Test
    void noOpenShardsIsNotAbsence() throws Exception {
        put("cat", random(7));
        for (int i = 0; i < 6; i++) Files.delete(shardFile(i));
        assertThrows(NotEnoughShardsException.class, () -> get("cat"));
    }

    @Test
    void labelIoFailureDoesNotHideHealthyCopies() throws Exception {
        put("cat", random(7));
        Path label = objectDir(2).resolve("meta");
        Files.delete(label);
        Files.createDirectory(label);
        assertEquals(7, store.head("photos","cat").size());
        assertEquals(1, store.listObjects("photos","").size());
    }

    @Test
    void splitCommitKeepsBothShardSets() throws Exception {
        put("cat", random(7));
        for (int i=3; i<6; i++) {
            Path label = objectDir(i).resolve("meta");
            Files.move(label, tmp.resolve("old"+i));
            Files.createDirectory(label);
        }
        assertThrows(IOException.class, () -> put("cat", random(8)));
        assertEquals(12, dataFiles(dataDir));
        for (int i=3; i<6; i++) {
            Path label = objectDir(i).resolve("meta");
            Files.delete(label);
            Files.move(tmp.resolve("old"+i), label);
        }
        store.recover();
        assertArrayEquals(random(8), get("cat"));
    }

    @Test
    void recoveryExcludesUnpublishableShard() throws Exception {
        put("cat", random(7));
        Path other = tmp.resolve("other");
        Files.move(dataDir, other);
        freshStore();
        put("cat", random(10));
        for (int i=1; i<6; i++) {
            Path dir = objectDir(i);
            Path old = other.resolve(dataDir.relativize(dir));
            if (i==3 || i==4) Files.delete(shardFile(i));
            for (var file : old.toFile().listFiles())
                Files.copy(file.toPath(), dir.resolve(file.getName()), StandardCopyOption.REPLACE_EXISTING);
        }
        damage(5,"size","broken");
        store.recover();
        assertArrayEquals(random(7), get("cat"));
    }

    @Test
    void laterCommitGetsLaterVersion() throws Exception {
        var first = new ObjectMeta[1];
        var slow = new FilterInputStream(new ByteArrayInputStream(random(8))) {
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (first[0] == null) first[0] = put("cat", random(7));
                return super.read(b,off,len);
            }
        };
        var last = store.put("photos","cat","x",slow);
        assertTrue(last.dataFile().compareTo(first[0].dataFile()) > 0);
    }

    @Test
    void recoveryRecreatesALostDisk() throws Exception {
        deleteDisk(4);
        store.recover();
        assertTrue(Files.isDirectory(disk(4)));
    }

    // ---- concurrency ----

    /**
     * Readers racing overwrites always get one whole version, never an error. Small objects make each write
     * fast, so readers often land between two disks' label switches (the per-key lock is what prevents a
     * reader from seeing 3 old and 3 new labels there).
     */
    @Test
    void readersNeverSeeAMixOfTwoVersions() throws Exception {
        byte[] v1 = random(11), v2 = random(12);
        put("cat.jpg", v1);
        AtomicBoolean stop = new AtomicBoolean();
        try (ExecutorService pool = Executors.newFixedThreadPool(5)) {
            var ready = new java.util.concurrent.CountDownLatch(4);
            Future<?> writer = pool.submit(() -> {
                try {
                    assertTrue(ready.await(10, java.util.concurrent.TimeUnit.SECONDS));
                    for (int n = 0; n < 120; n++) put("cat.jpg", n % 2 == 0 ? v2 : v1);
                } finally {
                    stop.set(true);
                }
                return null;
            });
            List<Future<Integer>> readers = new ArrayList<>();
            for (int r = 0; r < 4; r++) {
                readers.add(pool.submit(() -> {
                    int reads = 0;
                    while (!stop.get()) {
                        byte[] seen = get("cat.jpg");
                        assertTrue(java.util.Arrays.equals(seen, v1) || java.util.Arrays.equals(seen, v2), "mixed versions");
                        assertEquals(1, store.listObjects("photos", "").size());
                        if (++reads == 1) ready.countDown();
                    }
                    return reads;
                }));
            }
            writer.get();
            for (Future<Integer> reader : readers) assertTrue(reader.get() > 0);
        }
    }
}

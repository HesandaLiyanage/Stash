package dev.stash.storage;

import dev.stash.storage.error.CorruptLabelException;
import dev.stash.storage.error.StorageException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static dev.stash.storage.error.StorageException.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

class LocalStoreTest {

    @TempDir
    Path root;

    private LocalStore store;

    @BeforeEach
    void setUp() throws IOException {
        store = new LocalStore(root);
        store.createBucket("photos");
    }

    private static InputStream bytes(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    private String read(String key) throws IOException {
        try (InputStream in = get("photos", key)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** One whole write the way ErasureStore drives each disk: begin, stream, seal, commit. */
    private ObjectMeta put(String bucket, String key, String contentType, InputStream body) throws Exception {
        String dataFile = "data-" + String.format("%013d", System.currentTimeMillis()) + "-" + UUID.randomUUID();
        LocalStore.PendingWrite write = store.begin(bucket, key, dataFile);
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        long size;
        try {
            size = body.transferTo(new java.security.DigestOutputStream(write.out(), md5));
            store.seal(write);
        } catch (IOException | RuntimeException e) {
            store.abort(write, e);
            throw e;
        }
        ObjectMeta meta = new ObjectMeta(key, size, HexFormat.of().formatHex(md5.digest()), contentType,
                Instant.now().truncatedTo(ChronoUnit.SECONDS), dataFile, 0, 4, 2, 1 << 20);
        store.commit(write, meta);
        return meta;
    }

    /** The current version's bytes, or NO_SUCH_KEY. */
    private InputStream get(String bucket, String key) throws IOException {
        LocalStore.OpenData open = store.open(bucket, key);
        if (open == null) {
            throw new StorageException(NO_SUCH_KEY, "no label");
        }
        return Channels.newInputStream(open.channel());
    }

    private ObjectMeta head(String bucket, String key) throws IOException {
        ObjectMeta meta = store.label(bucket, key);
        if (meta == null) {
            throw new StorageException(NO_SUCH_KEY, "no label");
        }
        return meta;
    }

    private static StorageException.Reason reasonOf(ThrowingAction action) {
        return assertThrows(StorageException.class, action::run).reason();
    }

    interface ThrowingAction {
        void run() throws Exception;
    }

    /** Every file below the bucket folder, relative to it. */
    private List<String> filesInBucket() throws IOException {
        Path bucket = root.resolve("photos");
        try (Stream<Path> files = Files.walk(bucket)) {
            return files.filter(Files::isRegularFile).map(p -> bucket.relativize(p).toString()).toList();
        }
    }

    @Test
    void putGetHeadDelete() throws Exception {
        ObjectMeta meta = put("photos", "cat.jpg", "image/jpeg", bytes("hello"));
        assertEquals("cat.jpg", meta.key());
        assertEquals(5, meta.size());
        assertEquals("5d41402abc4b2a76b9719d911017c592", meta.etag());   // MD5("hello")
        assertEquals("image/jpeg", meta.contentType());

        assertEquals("hello", read("cat.jpg"));
        assertEquals(meta, head("photos", "cat.jpg"));

        store.delete("photos", "cat.jpg");
        assertEquals(NO_SUCH_KEY, reasonOf(() -> get("photos", "cat.jpg")));
        assertEquals(NO_SUCH_KEY, reasonOf(() -> head("photos", "cat.jpg")));
        assertEquals(List.of(), filesInBucket());
    }

    @Test
    void overwriteKeepsOnlyTheNewVersion() throws Exception {
        put("photos", "cat.jpg", "image/jpeg", bytes("version 1"));
        put("photos", "cat.jpg", "image/jpeg", bytes("version 2"));

        assertEquals("version 2", read("cat.jpg"));
        assertEquals(2, filesInBucket().size(), "one meta + one data file: " + filesInBucket());
    }

    @Test
    void openReaderKeepsOldVersionDuringOverwrite() throws Exception {
        put("photos", "cat.jpg", "image/jpeg", bytes("version 1"));
        InputStream opened = get("photos", "cat.jpg");

        put("photos", "cat.jpg", "image/jpeg", bytes("version 2"));   // deletes the old data file

        try (InputStream in = opened) {
            assertEquals("version 1", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertEquals("version 2", read("cat.jpg"));
    }

    @Test
    void anyKeyStaysInsideItsBucket() throws Exception {
        for (String key : new String[]{"../escape", "../../etc/passwd", "a//b", "/abs", "2024/cat.jpg", "x".repeat(1024)}) {
            put("photos", key, "text/plain", bytes(key));
            assertEquals(key, read(key));
        }
        assertEquals(List.of("photos"), Files.list(root).map(p -> p.getFileName().toString()).toList());
        for (String file : filesInBucket()) {
            assertTrue(file.matches("[0-9a-f]{64}/(meta|data-\\d{13}-[0-9a-f-]{36})"), file);
        }
    }

    @Test
    void deleteMissingKeyIsNotAnError() throws IOException {
        store.delete("photos", "never-existed");
    }

    @Test
    void missingBucket() {
        assertEquals(NO_SUCH_BUCKET, reasonOf(() -> put("nope", "k", "text/plain", bytes("x"))));
        assertEquals(NO_SUCH_BUCKET, reasonOf(() -> get("nope", "k")));
        assertEquals(NO_SUCH_BUCKET, reasonOf(() -> store.deleteBucket("nope")));
    }

    @Test
    void bucketLifecycle() throws Exception {
        assertEquals(BUCKET_EXISTS, reasonOf(() -> store.createBucket("photos")));

        put("photos", "cat.jpg", "image/jpeg", bytes("x"));
        assertEquals(BUCKET_NOT_EMPTY, reasonOf(() -> store.deleteBucket("photos")));

        store.delete("photos", "cat.jpg");
        store.deleteBucket("photos");
        assertFalse(Files.exists(root.resolve("photos")));
    }

    @Test
    void invalidBucketNames() {
        for (String name : new String[]{"..", "ab", "Photos", "a/b", "a..b", "-ab", "ab-", "a_b", "x".repeat(64)}) {
            assertEquals(INVALID_BUCKET_NAME, reasonOf(() -> store.createBucket(name)), name);
        }
    }

    @Test
    void listObjectsFiltersByPrefixAndSortsByKey() throws Exception {
        for (String key : List.of("b.txt", "cats/tom.jpg", "a.txt", "cats/kit.jpg", "dogs/rex.jpg")) {
            put("photos", key, "text/plain", bytes(key));
        }
        assertEquals(List.of("a.txt", "b.txt", "cats/kit.jpg", "cats/tom.jpg", "dogs/rex.jpg"),
                store.listObjects("photos", "").stream().map(ObjectMeta::key).toList());
        assertEquals(List.of("cats/kit.jpg", "cats/tom.jpg"),
                store.listObjects("photos", "cats/").stream().map(ObjectMeta::key).toList());
        assertEquals(NO_SUCH_BUCKET, reasonOf(() -> store.listObjects("nope", "")));
    }

    @Test
    void keysSortByUtf8BytesLikeS3() {
        // U+E000 comes before the emoji U+1F600 in UTF-8 byte order (what S3 uses),
        // but after it in Java's String.compareTo, which compares UTF-16 surrogates (0xD83D < 0xE000).
        assertTrue(LocalStore.compareUtf8("\uE000", "\uD83D\uDE00") < 0);
        assertTrue("\uE000".compareTo("\uD83D\uDE00") > 0);
    }

    @Test
    void listBucketsSkipsFoldersThatAreNotBuckets() throws IOException {
        store.createBucket("archive");
        Files.createDirectory(root.resolve(".Trash"));
        Files.writeString(root.resolve("notes.txt"), "x");
        assertEquals(List.of("archive", "photos"),
                store.listBuckets().stream().map(LocalStore.BucketInfo::name).toList());
    }

    // ---- crash leftovers and recovery ----
    // A power cut can't be faked in a unit test, so each test builds by hand the files a crash would leave.

    /** The object folder of a key: SHA-256 of the key, like LocalStore names it. */
    private Path objectDir(String key) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        return root.resolve("photos").resolve(HexFormat.of().formatHex(hash));
    }

    private static String strayDataFile() {
        return "data-" + UUID.randomUUID();
    }

    @Test
    void orphanDataFileIsIgnoredAndRemoved() throws Exception {
        // Crash after a new data file was written but before the label pointed to it
        // (or after the label switched but before the old data file was deleted): same files on disk.
        put("photos", "cat.jpg", "image/jpeg", bytes("version 1"));
        Files.writeString(objectDir("cat.jpg").resolve(strayDataFile()), "version 2, never labelled");

        assertEquals("version 1", read("cat.jpg"));
        assertEquals(new LocalStore.Recovery(0, 1, 0, 0), store.recover());
        assertEquals("version 1", read("cat.jpg"));
        assertEquals(2, filesInBucket().size(), "one meta + one data file: " + filesInBucket());
    }

    @Test
    void leftoverTmpLabelIsIgnoredAndRemoved() throws Exception {
        // Crash while writing a new label, before the rename.
        put("photos", "cat.jpg", "image/jpeg", bytes("hello"));
        Files.writeString(objectDir("cat.jpg").resolve("meta.tmp-" + UUID.randomUUID()), "half a label");

        assertEquals("hello", read("cat.jpg"));
        assertEquals(List.of("cat.jpg"), store.listObjects("photos", "").stream().map(ObjectMeta::key).toList());
        assertEquals(new LocalStore.Recovery(1, 0, 0, 0), store.recover());
        assertEquals("hello", read("cat.jpg"));
    }

    @Test
    void crashedFirstUploadDoesNotBlockDeleteBucket() throws Exception {
        // Crash during the first upload of a key: a folder with a data file and no label.
        Path dir = Files.createDirectory(objectDir("cat.jpg"));
        Files.writeString(dir.resolve(strayDataFile()), "partial");

        assertEquals(NO_SUCH_KEY, reasonOf(() -> get("photos", "cat.jpg")));
        assertEquals(List.of(), store.listObjects("photos", ""));
        assertEquals(BUCKET_NOT_EMPTY, reasonOf(() -> store.deleteBucket("photos")));

        assertEquals(new LocalStore.Recovery(0, 1, 1, 0), store.recover());
        store.deleteBucket("photos");
    }

    @Test
    void emptyObjectFolderIsRemoved() throws Exception {
        Files.createDirectory(objectDir("cat.jpg"));
        assertEquals(new LocalStore.Recovery(0, 0, 1, 0), store.recover());
        assertFalse(Files.exists(objectDir("cat.jpg")));
    }

    @Test
    void corruptLabelIsSkippedByListingAndKeptByRecovery() throws Exception {
        put("photos", "good.txt", "text/plain", bytes("good"));
        put("photos", "bad.txt", "text/plain", bytes("bad"));
        Files.writeString(objectDir("bad.txt").resolve("meta"), "junk that is not a label");

        assertEquals(List.of("good.txt"), store.listObjects("photos", "").stream().map(ObjectMeta::key).toList());
        assertThrows(CorruptLabelException.class, () -> get("photos", "bad.txt"));

        // Without a readable label nobody knows which data file is current, so nothing in that folder is touched.
        assertEquals(new LocalStore.Recovery(0, 0, 0, 1), store.recover());
        assertEquals(4, filesInBucket().size(), filesInBucket().toString());
    }

    @Test
    void labelWithInvalidUtf8IsCorruptNotFatal() throws Exception {
        // Bit rot can turn a label into bytes that aren't UTF-8 at all. That must not stop the node from starting.
        put("photos", "good.txt", "text/plain", bytes("good"));
        put("photos", "bad.txt", "text/plain", bytes("bad"));
        Files.write(objectDir("bad.txt").resolve("meta"), new byte[]{'k', 'e', 'y', '=', (byte) 0xFF, '\n'});

        assertEquals(List.of("good.txt"), store.listObjects("photos", "").stream().map(ObjectMeta::key).toList());
        assertThrows(CorruptLabelException.class, () -> get("photos", "bad.txt"));
        assertEquals(new LocalStore.Recovery(0, 0, 0, 1), store.recover());
        assertEquals("good", read("good.txt"));
    }

    @Test
    void recoveryKeepsHealthyObjectsAndIsIdempotent() throws Exception {
        put("photos", "a.txt", "text/plain", bytes("a"));
        put("photos", "b.txt", "text/plain", bytes("b"));
        put("photos", "b.txt", "text/plain", bytes("b2"));
        Files.writeString(objectDir("a.txt").resolve(strayDataFile()), "stray");

        assertEquals(new LocalStore.Recovery(0, 1, 0, 0), store.recover());
        assertEquals(new LocalStore.Recovery(0, 0, 0, 0), store.recover());
        assertEquals("a", read("a.txt"));
        assertEquals("b2", read("b.txt"));
    }

    @Test
    void recoveryCreatesTheDataFolder() throws Exception {
        Path fresh = root.resolve("new/deeper/node-data");   // three folders that don't exist yet
        assertEquals(new LocalStore.Recovery(0, 0, 0, 0), new LocalStore(fresh).recover());
        assertTrue(Files.isDirectory(fresh));
    }

    // ---- failure handling: undo before the commit point, succeed after it, never hide the first error ----

    private Path dataFileOf(String key) throws Exception {
        try (Stream<Path> files = Files.list(objectDir(key))) {
            return files.filter(f -> f.getFileName().toString().startsWith("data-")).findFirst().orElseThrow();
        }
    }

    /** Turns a data file into a folder with something inside, so deleting it fails. */
    private static void makeUndeletable(Path file) throws IOException {
        Files.delete(file);
        Files.createDirectory(file);
        Files.writeString(file.resolve("blocker"), "x");
    }

    @Test
    void cleanupFailureIsAttachedToTheOriginalError() {
        IOException original = new IOException("disk failed while writing");
        IOException cleanupFailure = new IOException("could not delete data file");
        boolean[] secondStepRan = {false};

        LocalStore.cleanUp(original, () -> { throw cleanupFailure; }, () -> secondStepRan[0] = true);

        assertArrayEquals(new Throwable[]{cleanupFailure}, original.getSuppressed());
        assertTrue(secondStepRan[0], "a failed step must not stop the next one");
    }

    @Test
    void failedLabelSwitchRemovesTheNewDataFile() throws Exception {
        Path dir = Files.createDirectories(objectDir("cat.jpg"));
        Files.createDirectory(dir.resolve("meta"));   // a non-empty folder named "meta": the rename can't replace it
        Files.writeString(dir.resolve("meta").resolve("blocker"), "x");

        assertThrows(IOException.class, () -> put("photos", "cat.jpg", "image/jpeg", bytes("version 2")));

        assertEquals(List.of("blocker"), filesInBucket().stream().map(f -> Path.of(f).getFileName().toString()).toList(),
                "no data file and no temp label left: " + filesInBucket());
    }

    @Test
    void anUploadReplacesACorruptLabel() throws Exception {
        put("photos", "cat.jpg", "image/jpeg", bytes("version 1"));
        Files.writeString(objectDir("cat.jpg").resolve("meta"), "junk that is not a label");

        put("photos", "cat.jpg", "image/jpeg", bytes("version 2"));   // the new version is the truth now

        assertEquals("version 2", read("cat.jpg"));
    }

    @Test
    void abortedWriteLeavesNothing() throws Exception {
        LocalStore.PendingWrite write = store.begin("photos", "cat.jpg", "data-0000000000001-x");
        write.out().write(new byte[100]);
        store.abort(write, new IOException("client went away"));
        assertEquals(List.of(), filesInBucket());
    }

    @Test
    void commitRefusesAnUnsealedOrDifferentDataFile() throws Exception {
        LocalStore.PendingWrite write = store.begin("photos", "cat.jpg", "data-0000000000001-x");
        ObjectMeta meta = new ObjectMeta("cat.jpg", 0, "e", "t", Instant.EPOCH, "data-0000000000001-x", 0, 4, 2, 1 << 20);
        assertThrows(IllegalStateException.class, () -> store.commit(write, meta));
        store.seal(write);
        assertThrows(IllegalStateException.class,
                () -> store.commit(write, new ObjectMeta("cat.jpg", 0, "e", "t", Instant.EPOCH, "data-other", 0, 4, 2, 1 << 20)));
        store.commit(write, meta);
        assertEquals(meta, head("photos", "cat.jpg"));
    }

    @Test
    void oldDataThatCannotBeRemovedDoesNotFailTheUpload() throws Exception {
        put("photos", "cat.jpg", "image/jpeg", bytes("version 1"));
        makeUndeletable(dataFileOf("cat.jpg"));

        put("photos", "cat.jpg", "image/jpeg", bytes("version 2"));   // committed: must not throw

        assertEquals("version 2", read("cat.jpg"));
    }

    @Test
    void dataThatCannotBeRemovedDoesNotFailTheDelete() throws Exception {
        put("photos", "cat.jpg", "image/jpeg", bytes("version 1"));
        makeUndeletable(dataFileOf("cat.jpg"));

        store.delete("photos", "cat.jpg");   // label gone and synced: must not throw

        assertEquals(NO_SUCH_KEY, reasonOf(() -> head("photos", "cat.jpg")));
    }

    @Test
    void rejectsLabelsWithInvalidFieldValues() throws Exception {
        put("photos", "cat.jpg", "image/jpeg", bytes("hello"));
        Path meta = objectDir("cat.jpg").resolve("meta");
        String valid = Files.readString(meta);

        List<String> invalidLabels = List.of(
                valid.replace("size=5", "size=-1"),
                valid.replace("blockSize=1048576", "blockSize=0"),
                valid.replace("dataShards=4", "dataShards=0"),
                valid.replace("parityShards=2", "parityShards=-1"),
                valid.replace("shardIndex=0", "shardIndex=-1"),
                valid.replace("shardIndex=0", "shardIndex=6"),
                valid.replaceFirst("dataFile=.*", "dataFile=../escape"),
                valid.replaceFirst("dataFile=.*", "dataFile=not-a-shard"));

        for (String bad : invalidLabels) {
            Files.writeString(meta, bad);
            assertThrows(CorruptLabelException.class, () -> store.label("photos", "cat.jpg"),
                    "expected CorruptLabelException for:\n" + bad);
        }
    }

    @Test
    void removeOldDataIgnoresMissingBucketAfterCommit() {
        assertDoesNotThrow(() -> store.removeOldData("gone-bucket", "cat.jpg", "data-0000000000001-x"));
    }
}

package dev.stash.storage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static dev.stash.storage.StorageException.Reason.*;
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
        LocalStore.StoredObject object = store.get("photos", key);
        try (InputStream in = object.body()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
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
    void putGetHeadDelete() throws IOException {
        ObjectMeta meta = store.put("photos", "cat.jpg", "image/jpeg", bytes("hello"));
        assertEquals("cat.jpg", meta.key());
        assertEquals(5, meta.size());
        assertEquals("5d41402abc4b2a76b9719d911017c592", meta.etag());   // MD5("hello")
        assertEquals("image/jpeg", meta.contentType());

        assertEquals("hello", read("cat.jpg"));
        assertEquals(meta, store.head("photos", "cat.jpg"));

        store.delete("photos", "cat.jpg");
        assertEquals(NO_SUCH_KEY, reasonOf(() -> store.get("photos", "cat.jpg")));
        assertEquals(NO_SUCH_KEY, reasonOf(() -> store.head("photos", "cat.jpg")));
        assertEquals(List.of(), filesInBucket());
    }

    @Test
    void overwriteKeepsOnlyTheNewVersion() throws IOException {
        store.put("photos", "cat.jpg", "image/jpeg", bytes("version 1"));
        store.put("photos", "cat.jpg", "image/jpeg", bytes("version 2"));

        assertEquals("version 2", read("cat.jpg"));
        assertEquals(2, filesInBucket().size(), "one meta + one data file: " + filesInBucket());
    }

    @Test
    void openReaderKeepsOldVersionDuringOverwrite() throws IOException {
        store.put("photos", "cat.jpg", "image/jpeg", bytes("version 1"));
        LocalStore.StoredObject opened = store.get("photos", "cat.jpg");

        store.put("photos", "cat.jpg", "image/jpeg", bytes("version 2"));   // deletes the old data file

        try (InputStream in = opened.body()) {
            assertEquals("version 1", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertEquals("version 2", read("cat.jpg"));
    }

    @Test
    void anyKeyStaysInsideItsBucket() throws IOException {
        for (String key : new String[]{"../escape", "../../etc/passwd", "a//b", "/abs", "2024/cat.jpg", "x".repeat(1024)}) {
            store.put("photos", key, "text/plain", bytes(key));
            assertEquals(key, read(key));
        }
        assertEquals(List.of("photos"), Files.list(root).map(p -> p.getFileName().toString()).toList());
        for (String file : filesInBucket()) {
            assertTrue(file.matches("[0-9a-f]{64}/(meta|data-[0-9a-f-]{36})"), file);
        }
    }

    @Test
    void deleteMissingKeyIsNotAnError() throws IOException {
        store.delete("photos", "never-existed");
    }

    @Test
    void missingBucket() {
        assertEquals(NO_SUCH_BUCKET, reasonOf(() -> store.put("nope", "k", "text/plain", bytes("x"))));
        assertEquals(NO_SUCH_BUCKET, reasonOf(() -> store.get("nope", "k")));
        assertEquals(NO_SUCH_BUCKET, reasonOf(() -> store.deleteBucket("nope")));
    }

    @Test
    void bucketLifecycle() throws IOException {
        assertEquals(BUCKET_EXISTS, reasonOf(() -> store.createBucket("photos")));

        store.put("photos", "cat.jpg", "image/jpeg", bytes("x"));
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
    void listObjectsFiltersByPrefixAndSortsByKey() throws IOException {
        for (String key : List.of("b.txt", "cats/tom.jpg", "a.txt", "cats/kit.jpg", "dogs/rex.jpg")) {
            store.put("photos", key, "text/plain", bytes(key));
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
}

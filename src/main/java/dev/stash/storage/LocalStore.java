package dev.stash.storage;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.Writer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static dev.stash.storage.StorageException.Reason.*;

/**
 * Buckets and objects on this node's own disk. Knows nothing about HTTP.
 *
 * <pre>
 * root/
 *   photos/                    bucket = folder
 *     3b7e...a9/               object folder = SHA-256 of the key (any key becomes 64 safe characters)
 *       meta                   the label: key, size, etag, ..., dataFile=data-5c1d...
 *       data-5c1d...           the bytes; every upload gets a new random name
 * </pre>
 *
 * The rule that keeps objects consistent: bytes are written to a new data file first, and the object only
 * changes when "meta" is replaced by one atomic rename. A reader therefore sees the whole old version or
 * the whole new one, and a crash can at worst leave an unreferenced data file behind.
 */
public final class LocalStore {

    private static final Logger LOG = LoggerFactory.getLogger(LocalStore.class);
    private static final String META = "meta";

    private final Path root;

    /**
     * Serialises the short "swap meta + delete old data" step per object folder on this node, so two
     * overwrites of the same key cannot each delete the other's data file. Uploads stream outside the lock.
     */
    private final ReentrantLock[] locks = new ReentrantLock[64];

    public LocalStore(Path root) {
        this.root = root;
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new ReentrantLock();
        }
    }

    /** An open object: its label and a stream of its bytes. The caller must close the stream. */
    public record StoredObject(ObjectMeta meta, InputStream body) {
    }

    // ---- buckets ----

    public void createBucket(String bucket) throws IOException {
        BucketName.validate(bucket);
        try {
            Files.createDirectory(root.resolve(bucket));
            LOG.info("   created folder {}/", bucket);
        } catch (FileAlreadyExistsException e) {
            throw new StorageException(BUCKET_EXISTS, "Bucket already exists: " + bucket);
        }
    }

    public void deleteBucket(String bucket) throws IOException {
        Path dir = bucketDir(bucket);
        try {
            Files.delete(dir);
            LOG.info("   removed folder {}/", bucket);
        } catch (DirectoryNotEmptyException e) {
            throw new StorageException(BUCKET_NOT_EMPTY, "The bucket you tried to delete is not empty: " + bucket);
        }
    }

    /** A bucket as ListBuckets shows it. */
    public record BucketInfo(String name, Instant created) {
    }

    /** Every bucket on this node, sorted by name. */
    public List<BucketInfo> listBuckets() throws IOException {
        List<BucketInfo> buckets = new ArrayList<>();
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(root, Files::isDirectory)) {
            for (Path dir : dirs) {
                String name = dir.getFileName().toString();
                if (BucketName.isValid(name)) {   // skip stray folders such as ".Trash"
                    buckets.add(new BucketInfo(name, Files.readAttributes(dir, BasicFileAttributes.class)
                            .creationTime().toInstant().truncatedTo(ChronoUnit.SECONDS)));
                }
            }
        }
        buckets.sort(Comparator.comparing(BucketInfo::name));
        LOG.info("   found   {} buckets", buckets.size());
        return buckets;
    }

    /**
     * Labels of every object in the bucket whose key starts with {@code prefix}, sorted by key the way S3
     * sorts (by UTF-8 bytes). The folder names are hashes, so this has to open every label in the bucket.
     */
    public List<ObjectMeta> listObjects(String bucket, String prefix) throws IOException {
        Path dir = bucketDir(bucket);
        List<ObjectMeta> found = new ArrayList<>();
        int labels = 0;
        try (DirectoryStream<Path> objects = Files.newDirectoryStream(dir)) {
            for (Path objectDir : objects) {
                ObjectMeta meta = readMeta(objectDir);   // null: first upload still writing, or just deleted
                if (meta != null) {
                    labels++;
                    if (meta.key().startsWith(prefix)) {
                        found.add(meta);
                    }
                }
            }
        }
        found.sort((a, b) -> compareUtf8(a.key(), b.key()));
        LOG.info("   read    {} labels in {}/  ({} match prefix \"{}\")", labels, bucket, found.size(), prefix);
        return found;
    }

    /** Compares as UTF-8 bytes would. Same as comparing code points, which differs from String.compareTo. */
    public static int compareUtf8(String a, String b) {
        return Arrays.compare(a.codePoints().toArray(), b.codePoints().toArray());
    }

    // ---- objects ----

    /** Streams {@code body} to disk and makes it the current version of the key. Does not close {@code body}. */
    public ObjectMeta put(String bucket, String key, String contentType, InputStream body) throws IOException {
        Path dir = objectDir(bucket, key);
        String dataFile = "data-" + UUID.randomUUID();
        Path data = dir.resolve(dataFile);

        // 1. Write the bytes to a new data file, computing size and MD5 on the way.
        MessageDigest md5 = digest("MD5");
        long size;
        try (FileOutputStream file = openNew(dir, data)) {
            size = body.transferTo(new DigestOutputStream(file, md5));
            file.getFD().sync();   // bytes are on the disk, not only in the OS cache
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(data);
            deleteIfEmpty(dir);   // a failed first upload must not leave a folder that blocks DeleteBucket
            throw e;
        }
        String etag = HexFormat.of().formatHex(md5.digest());
        LOG.info("   wrote   {}  ({} bytes, md5 {})", show(data), size, etag);
        ObjectMeta meta = new ObjectMeta(key, size, etag, contentType,
                Instant.now().truncatedTo(ChronoUnit.SECONDS), dataFile);

        // 2. Switch the label to the new data file, then remove the old data file.
        ReentrantLock lock = lockFor(dir);
        lock.lock();
        try {
            ObjectMeta old = readMeta(dir);
            writeMeta(dir, meta);
            LOG.info("   label   {}  now points to {}", show(dir.resolve(META)), show(dataFile));
            if (old != null) {
                Files.deleteIfExists(dir.resolve(old.dataFile()));
                LOG.info("   removed old version {}", show(old.dataFile()));
            }
        } finally {
            lock.unlock();
        }
        return meta;
    }

    public StoredObject get(String bucket, String key) throws IOException {
        Path dir = objectDir(bucket, key);
        for (int attempt = 0; attempt < 3; attempt++) {
            ObjectMeta meta = requireMeta(dir, key);
            try {
                // Once open, the stream keeps reading this version even if an overwrite deletes the file.
                InputStream body = Files.newInputStream(dir.resolve(meta.dataFile()));
                LOG.info("   label   {}  points to {}, reading it ({} bytes)",
                        show(dir.resolve(META)), show(meta.dataFile()), meta.size());
                return new StoredObject(meta, body);
            } catch (NoSuchFileException e) {
                // Overwritten or deleted between reading the label and opening the data: read the label again.
            }
        }
        throw new IOException("Object kept changing while being opened: " + key);
    }

    public ObjectMeta head(String bucket, String key) throws IOException {
        Path dir = objectDir(bucket, key);
        ObjectMeta meta = requireMeta(dir, key);
        LOG.info("   label   {}  read ({} bytes, md5 {})", show(dir.resolve(META)), meta.size(), meta.etag());
        return meta;
    }

    /** Deleting a key that does not exist is not an error (same as S3). */
    public void delete(String bucket, String key) throws IOException {
        Path dir = objectDir(bucket, key);
        ReentrantLock lock = lockFor(dir);
        lock.lock();
        try {
            ObjectMeta meta = readMeta(dir);
            if (meta == null) {
                LOG.info("   nothing to delete");
                return;
            }
            Files.delete(dir.resolve(META));                   // the object is gone from this moment
            Files.deleteIfExists(dir.resolve(meta.dataFile()));
            LOG.info("   removed {} and {}", show(dir.resolve(META)), show(meta.dataFile()));
            deleteIfEmpty(dir);   // not empty = a concurrent upload of the same key is writing; leave it the folder
        } finally {
            lock.unlock();
        }
    }

    // ---- helpers ----

    private Path bucketDir(String bucket) {
        BucketName.validate(bucket);
        Path dir = root.resolve(bucket);
        if (!Files.isDirectory(dir)) {
            throw new StorageException(NO_SUCH_BUCKET, "The specified bucket does not exist: " + bucket);
        }
        return dir;
    }

    private Path objectDir(String bucket, String key) {
        byte[] hash = digest("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        return bucketDir(bucket).resolve(HexFormat.of().formatHex(hash));
    }

    /** Creates the object folder if needed; retries once if a concurrent delete removed the empty folder. */
    private static FileOutputStream openNew(Path dir, Path data) throws IOException {
        for (int attempt = 0; ; attempt++) {
            Files.createDirectories(dir);
            try {
                return new FileOutputStream(Files.createFile(data).toFile());
            } catch (NoSuchFileException e) {
                if (attempt == 1) {
                    throw e;
                }
            }
        }
    }

    private static void deleteIfEmpty(Path dir) throws IOException {
        try {
            Files.deleteIfExists(dir);
        } catch (DirectoryNotEmptyException e) {
            // still in use
        }
    }

    private static ObjectMeta requireMeta(Path dir, String key) throws IOException {
        ObjectMeta meta = readMeta(dir);
        if (meta == null) {
            throw new StorageException(NO_SUCH_KEY, "The specified key does not exist: " + key);
        }
        return meta;
    }

    /** The current label, or null if the object does not exist. */
    private static ObjectMeta readMeta(Path dir) throws IOException {
        try (Reader in = Files.newBufferedReader(dir.resolve(META), StandardCharsets.UTF_8)) {
            return ObjectMeta.readFrom(in);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    /** Writes the label to a temp file, syncs it, then renames it over "meta" in one atomic step. */
    private static void writeMeta(Path dir, ObjectMeta meta) throws IOException {
        Path tmp = dir.resolve(META + ".tmp-" + UUID.randomUUID());
        try {
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                 Writer out = Channels.newWriter(channel, StandardCharsets.UTF_8)) {
                meta.writeTo(out);
                out.flush();
                channel.force(true);
            }
            Files.move(tmp, dir.resolve(META), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
    }

    /** Path relative to the data folder, shortened for log lines. */
    private String show(Path file) {
        return show(root.relativize(file).toString());
    }

    /** Shortens the 64-character key hash and the random data-file id to their first 8 characters. */
    private static String show(String name) {
        return name.replaceAll("([0-9a-f]{8})[0-9a-f]{56}", "$1…")
                .replaceAll("data-([0-9a-f]{8})-[0-9a-f-]{27}", "data-$1…");
    }

    private ReentrantLock lockFor(Path dir) {
        return locks[Math.floorMod(dir.hashCode(), locks.length)];
    }

    private static MessageDigest digest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algorithm + " is always available in the JDK", e);
        }
    }
}

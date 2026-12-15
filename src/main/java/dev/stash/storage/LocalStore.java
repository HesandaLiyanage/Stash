package dev.stash.storage;

import dev.stash.storage.error.CorruptLabelException;
import dev.stash.storage.error.CorruptObjectException;
import dev.stash.storage.error.StorageException;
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

import static dev.stash.storage.error.StorageException.Reason.*;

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
            fsyncDir(root);   // the new name "photos/" is on disk before we say "created"
            LOG.info("   created folder {}/", bucket);
        } catch (FileAlreadyExistsException e) {
            throw new StorageException(BUCKET_EXISTS, "Bucket already exists: " + bucket);
        }
    }

    public void deleteBucket(String bucket) throws IOException {
        Path dir = bucketDir(bucket);
        try {
            Files.delete(dir);
            fsyncDir(root);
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
                ObjectMeta meta;
                try {
                    meta = readMeta(objectDir);   // null: first upload still writing, or just deleted
                } catch (CorruptLabelException e) {
                    LOG.warn("   skipped {}: {}", show(objectDir), e.getMessage());   // one bad label must not hide the rest
                    continue;
                }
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
            fsyncDir(dir);         // and so is the name "data-..." in the folder
        } catch (IOException | RuntimeException e) {
            // a failed first upload must not leave a folder that blocks DeleteBucket
            cleanUp(e, () -> Files.deleteIfExists(data), () -> deleteIfEmpty(dir));
            throw e;
        }
        String etag = HexFormat.of().formatHex(md5.digest());
        LOG.info("   wrote   {}  ({} bytes, md5 {})", show(data), size, etag);
        ObjectMeta meta = new ObjectMeta(key, size, etag, contentType,
                Instant.now().truncatedTo(ChronoUnit.SECONDS), dataFile);

        // 2. Switch the label to the new data file. The rename is the commit point:
        //    - failure before it: the label still points to the old version, so delete our data file and fail;
        //    - failure after it (the folder sync): the label may point to our file, so keep it and fail,
        //      because we can't promise the new version survives a crash;
        //    - once synced, the upload has succeeded, whatever happens to the old data file.
        ReentrantLock lock = lockFor(dir);
        lock.lock();
        try {
            ObjectMeta old;
            Path tmp = null;
            boolean renamed = false;
            try {
                old = readMeta(dir);
                tmp = writeTmpMeta(dir, meta);
                Files.move(tmp, dir.resolve(META), StandardCopyOption.ATOMIC_MOVE);
                renamed = true;
                fsyncDir(dir);   // the rename is on disk: from here the new version survives a crash
            } catch (IOException | RuntimeException e) {
                Path leftoverTmp = tmp;   // set only if the rename itself failed
                CleanupStep removeTmp = () -> {
                    if (leftoverTmp != null) {
                        Files.deleteIfExists(leftoverTmp);
                    }
                };
                if (renamed) {
                    cleanUp(e, removeTmp);   // the label may point to our data file: keep it
                } else {
                    cleanUp(e, removeTmp, () -> Files.deleteIfExists(data), () -> deleteIfEmpty(dir));
                }
                throw e;
            }
            LOG.info("   label   {}  now points to {}", show(dir.resolve(META)), show(dataFile));
            if (old != null) {
                tidyAfterCommit("old version " + show(old.dataFile()), () -> {
                    Files.deleteIfExists(dir.resolve(old.dataFile()));
                    LOG.info("   removed old version {}", show(old.dataFile()));
                });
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
            FileChannel channel;
            try {
                // Once open, the file keeps reading this version even if an overwrite deletes it.
                channel = FileChannel.open(dir.resolve(meta.dataFile()), StandardOpenOption.READ);
            } catch (NoSuchFileException e) {
                continue;   // overwritten or deleted between reading the label and opening the data: read the label again
            }
            try {
                checkSize(channel, meta, bucket, key);
                LOG.info("   label   {}  points to {}, reading it ({} bytes)",
                        show(dir.resolve(META)), show(meta.dataFile()), meta.size());
                return new StoredObject(meta, Channels.newInputStream(channel));
            } catch (IOException | RuntimeException e) {
                cleanUp(e, channel::close);
                throw e;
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
            fsyncDir(dir);                                     // ... also after a crash, before we say "deleted"
            tidyAfterCommit(show(meta.dataFile()), () -> {
                Files.deleteIfExists(dir.resolve(meta.dataFile()));
                LOG.info("   removed {} and {}", show(dir.resolve(META)), show(meta.dataFile()));
                deleteIfEmpty(dir);   // not empty = a concurrent upload of the same key is writing; leave it the folder
            });
        } finally {
            lock.unlock();
        }
    }

    // ---- crash recovery ----

    /** What {@link #recover()} cleaned up. */
    public record Recovery(int tmpLabels, int orphanDataFiles, int emptyFolders, int corruptLabels) {
    }

    /**
     * Creates the data folder if needed and removes what a crash can leave behind: half-written labels
     * ("meta.tmp-..."), data files no label points to, and empty object folders.
     *
     * <p>Must run before the node serves requests: it takes no locks and assumes no upload is in progress.
     * It only removes files no label points to, so it never deletes an object. A folder whose label can't be
     * read is left untouched. Removals are not synced: if a crash undoes one, the next start removes it again.
     */
    public Recovery recover() throws IOException {
        createDurably(root);
        int tmpLabels = 0, orphans = 0, emptyFolders = 0, corrupt = 0;
        for (Path bucket : subfolders(root)) {
            if (!BucketName.isValid(bucket.getFileName().toString())) {
                continue;   // not ours (".Trash" and the like)
            }
            for (Path dir : subfolders(bucket)) {
                ObjectMeta meta;
                try {
                    meta = readMeta(dir);
                } catch (CorruptLabelException e) {
                    LOG.warn("recovery: kept {} untouched: {}", show(dir), e.getMessage());
                    corrupt++;
                    continue;
                }
                List<Path> files;
                try (var listing = Files.list(dir)) {
                    files = listing.toList();
                }
                for (Path file : files) {
                    String name = file.getFileName().toString();
                    if (name.startsWith(META + ".tmp-")) {
                        Files.delete(file);
                        tmpLabels++;
                    } else if (name.startsWith("data-") && (meta == null || !name.equals(meta.dataFile()))) {
                        Files.delete(file);
                        orphans++;
                    } else if (!name.equals(META) && !name.startsWith("data-")) {
                        LOG.warn("recovery: kept unknown file {}", show(file));
                    }
                }
                if (deleteIfEmpty(dir)) {   // not empty = holds a live object
                    emptyFolders++;
                }
            }
        }
        Recovery result = new Recovery(tmpLabels, orphans, emptyFolders, corrupt);
        LOG.info("recovery: removed {} tmp labels, {} orphan data files, {} empty folders; kept {} unreadable labels",
                tmpLabels, orphans, emptyFolders, corrupt);
        return result;
    }

    /**
     * Creates the folder and any missing parents, then syncs the parent of each folder it created, so every new
     * name (not only the last one) survives a crash. Folders that already existed are left as they are.
     */
    private static void createDurably(Path dir) throws IOException {
        List<Path> missing = new ArrayList<>();
        for (Path p = dir.toAbsolutePath(); p != null && !Files.isDirectory(p); p = p.getParent()) {
            missing.add(p);
        }
        Files.createDirectories(dir);
        for (Path created : missing) {
            fsyncDir(created.getParent());
        }
    }

    private static List<Path> subfolders(Path dir) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, Files::isDirectory)) {
            List<Path> folders = new ArrayList<>();
            stream.forEach(folders::add);
            return folders;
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
        ObjectKey.validate(key);
        byte[] hash = digest("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        return bucketDir(bucket).resolve(HexFormat.of().formatHex(hash));
    }

    /**
     * Creates the object folder if needed; retries once if a concurrent delete removed the empty folder.
     * The bucket folder is synced every time: a folder that already exists may have just been created by a
     * concurrent upload that hasn't synced it yet, and there is no way to tell.
     */
    private static FileOutputStream openNew(Path dir, Path data) throws IOException {
        for (int attempt = 0; ; attempt++) {
            Files.createDirectories(dir);
            fsyncDir(dir.getParent());
            try {
                return new FileOutputStream(Files.createFile(data).toFile());
            } catch (NoSuchFileException e) {
                if (attempt == 1) {
                    throw e;
                }
            }
        }
    }

    /**
     * Makes the folder's list of names durable: created, renamed and deleted entries. fsync on a file only
     * covers the file's bytes, not its name in the folder.
     * (On macOS fsync does not flush the drive's own cache; Linux, where nodes run, is the target.)
     */
    private static void fsyncDir(Path dir) throws IOException {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    /** One step of undoing a failed operation. */
    interface CleanupStep {
        void run() throws IOException;
    }

    /**
     * Runs every step even if one fails, and never lets a cleanup failure replace the original one:
     * it is attached to {@code failure} (shown as "Suppressed:" in the stack trace) instead.
     */
    static void cleanUp(Throwable failure, CleanupStep... steps) {
        for (CleanupStep step : steps) {
            try {
                step.run();
            } catch (IOException | RuntimeException e) {
                failure.addSuppressed(e);
            }
        }
    }

    /**
     * A data file whose size differs from its label is corrupt: refuse it before a single byte is sent.
     * The size comes from the open file itself, so a concurrent overwrite can't swap the file in between.
     */
    private static void checkSize(FileChannel channel, ObjectMeta meta, String bucket, String key) throws IOException {
        long actual = channel.size();
        if (actual != meta.size()) {
            throw new CorruptObjectException(bucket + "/" + key + ": label says "
                    + meta.size() + " bytes, " + meta.dataFile() + " has " + actual);
        }
    }

    /** @return true if the folder was empty and is now gone */
    private static boolean deleteIfEmpty(Path dir) throws IOException {
        try {
            return Files.deleteIfExists(dir);
        } catch (DirectoryNotEmptyException e) {
            return false;   // still in use
        }
    }

    /**
     * Runs tidy-up steps after the commit point. The request has already succeeded, so a failure here is
     * only a leftover: logged as a WARN, and recovery removes it at the next start.
     */
    private void tidyAfterCommit(String what, CleanupStep step) {
        try {
            step.run();
        } catch (IOException | RuntimeException e) {
            LOG.warn("   could not remove {} ({}); recovery will", what, e.toString());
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

    /** Writes the label to a new temp file and syncs it; the caller renames it over "meta". Deletes it on failure. */
    private static Path writeTmpMeta(Path dir, ObjectMeta meta) throws IOException {
        Path tmp = dir.resolve(META + ".tmp-" + UUID.randomUUID());
        try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
             Writer out = Channels.newWriter(channel, StandardCharsets.UTF_8)) {
            meta.writeTo(out);
            out.flush();
            channel.force(true);
        } catch (IOException | RuntimeException e) {
            cleanUp(e, () -> Files.deleteIfExists(tmp));
            throw e;
        }
        return tmp;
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
